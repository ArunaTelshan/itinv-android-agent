package com.mdmesh.core.itinv

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import com.mdmesh.core.sync.ConfigReapplyWorker
import com.mdmesh.core.telemetry.EventLog
import org.json.JSONObject

/*
 * IT Inventory addition: a setting a policy blocks, allowed for a while from the IT settings on the device (for example
 * changing Wi-Fi during a network outage). Works offline; it ends by itself, and with a restart. Counted from start-up,
 * so changing the device's clock does not make it longer. ConfigApplier asks [now] each time it applies the policy.
 * Factory reset and safe mode can not be lifted. An app a policy keeps from being uninstalled can be let go the same way
 * (key "uninstall:<package>"), so IT can remove or reinstall it; the protection comes back when the hour ends.
 */
object ItinvLift {
    /** Policy keys that may be lifted, and the app-install block. */
    val KEYS = listOf("wifi", "wifiRadio", "bluetooth", "locationServices", "usbStorage", "camera", "screenshots")
    const val INSTALL = "installApps"
    /** Prefix of a key that lets one protected app be uninstalled. */
    const val UNINSTALL = "uninstall:"
    private val PKG = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    private fun valid(k: String) = k in KEYS || k == INSTALL || (k.startsWith(UNINSTALL) && PKG.matches(k.removePrefix(UNINSTALL)))

    private const val PREFS = "itinv_lift"
    private const val K_BOOT = "boot"
    private const val MAX_MS = 60 * 60_000L

    @Volatile private var app: Context? = null

    /** At process start (the application). */
    fun init(c: Context) { app = c.applicationContext }

    private fun boot(c: Context): Int = Settings.Global.getInt(c.contentResolver, Settings.Global.BOOT_COUNT, 0)
    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Key -> milliseconds left. */
    fun left(): Map<String, Long> {
        val c = app ?: return emptyMap()
        val p = prefs(c)
        if (p.getInt(K_BOOT, -1) != boot(c)) return emptyMap()
        val t = SystemClock.elapsedRealtime()
        return p.all.keys.filter { it != K_BOOT && valid(it) }.associateWith { runCatching { p.getLong(it, 0L) }.getOrDefault(0L) - t }
            .filterValues { it in 1..MAX_MS }
    }

    /** What is allowed right now whatever the policy says. */
    fun now(): Set<String> = left().keys

    /** Protected apps that may be uninstalled right now. */
    fun uninstallAllowed(): Set<String> = now().filter { it.startsWith(UNINSTALL) }.map { it.removePrefix(UNINSTALL) }.toSet()

    /** Allow [key] for an hour, or end that. */
    @Synchronized
    fun set(c: Context, key: String, on: Boolean, ref: String) {
        if (!valid(key)) return
        app = c.applicationContext
        val keep = left()
        val t = SystemClock.elapsedRealtime()
        prefs(c).edit().apply {
            clear()
            putInt(K_BOOT, boot(c))
            keep.forEach { (k, ms) -> if (k != key) putLong(k, t + ms) }
            if (on) putLong(key, t + MAX_MS)
        }.commit()
        EventLog(c).record("itinvLift", JSONObject().put("k", key).put("on", on).put("u", ref).toString())
        apply(c)
    }

    /** Bring the device in line, and come back when the next one ends. */
    fun apply(c: Context) {
        val next = left().values.minOrNull()
        val am = c.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = PendingIntent.getBroadcast(
            c, 7412, Intent("com.itinventory.agent.LIFT_END").setClassName(c.packageName, "com.mdmesh.agent.itinv.ItinvAppsAlarm"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (next == null) am?.cancel(pi)
        else am?.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + next + 500L, pi)
        ConfigReapplyWorker.scheduleAfterHold(c)
        ItinvApps.reapply(c)
    }
}
