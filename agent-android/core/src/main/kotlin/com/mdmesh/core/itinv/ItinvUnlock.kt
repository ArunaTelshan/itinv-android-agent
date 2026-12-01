package com.mdmesh.core.itinv

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.mdmesh.core.telemetry.EventLog
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/*
 * IT Inventory addition: unlocking the IT settings on the device, without any password to keep.
 *
 *  - Online: IT presses Unlock in the inventory; the signed itinv.unlock.open opens them here.
 *  - Offline: the screen shows a one-time number. IT types it in the inventory and reads back a code, which is an HMAC of
 *    that number with a key only this device and its server hold. It works once, here, for that number.
 *
 *  - Without the inventory: a technician's own IT Unlock tool makes the code from the device number and the one-time
 *    number. Each technician has a secret of their own; this device only holds keys made from those secrets for this
 *    device, so nothing here helps anywhere else, and the server can take one technician out.
 *
 * An unlock lives in memory only (a restart locks), for the minutes the policy allows. Five wrong codes make a new number
 * and a five-minute pause. Every unlock and change is reported with who was behind it ([ref]).
 */
object ItinvUnlock {
    enum class Outcome { OPEN, WRONG, WAIT, OFF }

    private const val PREFS = "itinv_unlock"
    private const val K_KEY = "key"
    private const val K_NUM = "number"
    private const val K_DEVICE = "device"
    private const val K_TECHS = "techs"
    private const val K_NUM_AT = "number_at"
    private const val K_TRIES = "tries"
    private const val K_WAIT = "wait_until"
    private const val NUM_MS = 15 * 60_000L
    private const val WAIT_MS = 5 * 60_000L
    private const val MAX_TRIES = 5
    private const val MOD = 100_000_000L

    @Volatile private var openUntil = 0L
    @Volatile private var openRef = ""

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** [techs]: technician id -> the key made for this device. */
    fun setKeys(c: Context, key: String, device: Long, techs: Map<Long, String>) {
        val t = JSONObject()
        techs.forEach { (id, k) -> t.put(id.toString(), k) }
        prefs(c).edit().putString(K_KEY, key).putLong(K_DEVICE, device).putString(K_TECHS, t.toString()).commit()
    }

    /** This device's number in the inventory (the IT Unlock tool needs it). */
    fun device(c: Context): Long = prefs(c).getLong(K_DEVICE, 0L)

    private fun techs(c: Context): Map<String, String> =
        prefs(c).getString(K_TECHS, null)?.let { s -> runCatching { JSONObject(s) }.getOrNull() }
            ?.let { j -> j.keys().asSequence().associateWith { k -> j.optString(k) } }.orEmpty()

    /** A policy switched the IT settings on, and the server has given this device its key. */
    fun available(c: Context): Boolean = ItinvApps.itDoc(c) != null && !prefs(c).getString(K_KEY, null).isNullOrEmpty()

    fun isOpen(c: Context): Boolean = ItinvApps.itDoc(c) != null && SystemClock.elapsedRealtime() < openUntil
    fun secondsLeft(): Long = maxOf(0L, (openUntil - SystemClock.elapsedRealtime()) / 1000)
    fun ref(): String = openRef
    fun lock() { openUntil = 0L; openRef = "" }

    /** The number to give IT, e.g. 48213907. A new one every 15 minutes and after each use. */
    @Synchronized
    fun number(c: Context): String {
        val p = prefs(c); val now = System.currentTimeMillis()
        val n = p.getString(K_NUM, null); val age = now - p.getLong(K_NUM_AT, 0L)
        if (n != null && age in 0 until NUM_MS) return n
        return fresh(c, now)
    }

    private fun fresh(c: Context, now: Long): String {
        val n = "%08d".format(SecureRandom().nextInt(MOD.toInt()))
        prefs(c).edit().putString(K_NUM, n).putLong(K_NUM_AT, now).putInt(K_TRIES, 0).commit()
        return n
    }

    fun waitSeconds(c: Context): Long = ((prefs(c).getLong(K_WAIT, 0L) - System.currentTimeMillis()) / 1000).coerceIn(0, WAIT_MS / 1000)

    @Synchronized
    fun enter(c: Context, typed: String): Outcome {
        val it = ItinvApps.itDoc(c) ?: return Outcome.OFF
        val key = prefs(c).getString(K_KEY, null)?.takeIf { k -> k.isNotEmpty() } ?: return Outcome.OFF
        if (waitSeconds(c) > 0) return Outcome.WAIT
        val n = number(c)
        val given = typed.filter(Char::isDigit).toByteArray()
        // every key is tried, so the time taken says nothing
        var ref = if (MessageDigest.isEqual(code(key, n).toByteArray(), given)) "c:$n" else ""
        techs(c).forEach { (id, k) -> if (MessageDigest.isEqual(code(k, n).toByteArray(), given) && ref.isEmpty()) ref = "t:$id:$n" }
        val ok = ref.isNotEmpty()
        val now = System.currentTimeMillis()
        if (!ok) {
            val tries = prefs(c).getInt(K_TRIES, 0) + 1
            prefs(c).edit().putInt(K_TRIES, tries).commit()
            if (tries >= MAX_TRIES) {
                EventLog(c).record("itinvWrongCode", JSONObject().put("n", tries).toString())
                fresh(c, now); prefs(c).edit().putLong(K_WAIT, now + WAIT_MS).commit()
                return Outcome.WAIT
            }
            return Outcome.WRONG
        }
        fresh(c, now)
        open(c, ref, it.minutes)
        return Outcome.OPEN
    }

    /** The signed order from the inventory. */
    fun openRemote(c: Context, id: Long): Boolean {
        val it = ItinvApps.itDoc(c) ?: return false
        open(c, "r:$id", it.minutes)
        return true
    }

    private fun open(c: Context, ref: String, minutes: Int) {
        openRef = ref
        openUntil = SystemClock.elapsedRealtime() + minutes.coerceIn(1, 60) * 60_000L
        EventLog(c).record("itinvUnlock", JSONObject().put("u", ref).toString())
        Log.i("ItinvUnlock", "IT settings unlocked")
    }

    /** The 8-digit code for a number. The server computes the same (includes/android_unlock.php). */
    fun code(key: String, number: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
        val hex = mac.doFinal("itinv-unlock|$number".toByteArray()).joinToString("") { "%02x".format(it) }
        return "%08d".format(hex.substring(0, 15).toLong(16) % MOD)
    }
}
