package com.mdmesh.core.itinv

import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import android.telecom.TelecomManager
import android.util.Log
import android.view.inputmethod.InputMethodManager
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.Serializable
import org.json.JSONArray
import org.json.JSONObject

/*
 * IT Inventory addition: app control (policies and per-device rules).
 *
 * itinv.apps.set {rev, mode, apps, keep, install}: the whole wanted state, replacing the one before.
 *  - apps: package -> "hide" (gone: no icon, can't run, data kept), "lock" (icon greyed, Android says IT blocked it) or
 *    "allow".
 *  - mode "only": every other app a person could open is hidden, also ones installed later. "list": others are left alone.
 *  - keep: packages that can't be uninstalled.
 *  - run: apps that must keep running: people can't force stop them, clear their data or uninstall them, and Android and
 *    phone makers leave them out of their own background limits (Android 11+). A person can still change an app's battery
 *    use: Android lets no one block that, so it is watched and reported ([checkBattery]).
 *  - a11y: apps whose accessibility services stay switched on ([ItinvA11y]; the agent needs WRITE_SECURE_SETTINGS).
 *  - install: "" | "unknown" (no APK files) | "block" (no installs at all; the agent's own still work, [whileInstalling]).
 *  - policy: the packages a policy decides (they can't be changed on the device for good). temp: package -> until (ms):
 *    allowed for a while whatever the rules say. it: the IT settings on the device ({minutes, change: "all" | "temp"}),
 *    null = off. ack: the newest on-device change this document already takes into account.
 *
 * Changes made on the device ([setLocal], [setTemp]) apply at once, are reported as events, and stay until a document
 * acknowledges them.
 *
 * What this set is remembered, so leaving a rule out takes back exactly that and nothing else. What a device needs to
 * stay usable (home screen, phone, Settings, keyboards, system parts, the agent and Remote Support, kiosk apps) is never
 * hidden or locked, whatever the document says. Advertised as device.itinvApps.
 */

@Serializable
data class AppsDoc(
    val rev: String = "",
    val mode: String = "list",
    val apps: Map<String, String> = emptyMap(),
    val keep: List<String> = emptyList(),
    val install: String = "",
    val policy: List<String> = emptyList(),
    val temp: Map<String, Long> = emptyMap(),
    val ack: Long = 0,
    val it: ItDoc? = null,
    val info: InfoDoc? = null,
    /** package -> the hours a locked or hidden app is open. */
    val hours: Map<String, Hours> = emptyMap(),
    /** Lock the Settings app too (only while the IT settings are on). */
    val settings: Boolean = false,
    /** Apps that must keep running. */
    val run: List<String> = emptyList(),
    /** Apps whose accessibility services stay switched on (ItinvA11y). */
    val a11y: List<String> = emptyList(),
)

/** [d] = weekdays (1 = Monday), [f] and [t] = minutes of the day; t before f runs past midnight. */
@Serializable
data class Hours(val d: String = "1234567", val f: Int = 0, val t: Int = 1440) {
    fun open(now: java.util.Calendar): Boolean {
        val day = (now.get(java.util.Calendar.DAY_OF_WEEK) + 5) % 7 + 1
        val m = now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE)
        val before = if (day == 1) 7 else day - 1
        return if (f <= t) day.toString() in d && m in f until t
        else (day.toString() in d && m >= f) || (before.toString() in d && m < t)
    }

    /** When it may change next (ms). */
    fun next(now: java.util.Calendar): Long = listOf(f, t).flatMap { min ->
        (0..1).map { plus ->
            (now.clone() as java.util.Calendar).apply {
                add(java.util.Calendar.DAY_OF_YEAR, plus)
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
                add(java.util.Calendar.MINUTE, min)
            }.timeInMillis
        }
    }.filter { it > now.timeInMillis }.minOrNull() ?: (now.timeInMillis + 60 * 60_000L)

    fun text(): String = "%02d:%02d–%02d:%02d".format(f / 60 % 24, f % 60, t / 60 % 24, t % 60)
}

/** For the person holding the device: the names of the policies, the Wi-Fi networks and the DNS server they set. */
@Serializable
data class InfoDoc(val policies: List<String> = emptyList(), val wifi: List<String> = emptyList(), val dns: String = "")

/** The IT settings on the device: how long an unlock lasts, and whether rules can be changed or only suspended. */
@Serializable
data class ItDoc(val minutes: Int = 15, val change: String = "all")

object ItinvApps {
    private const val TAG = "ItinvApps"
    private const val PREFS = "itinv_apps"
    private const val K_DOC = "doc"
    private const val K_HIDDEN = "hidden"
    private const val K_LOCKED = "locked"
    private const val K_KEPT = "kept"
    private const val K_RESTR = "restrictions"
    private const val K_LOCAL = "local"
    private const val K_LAST_TS = "last_ts"
    private const val K_SCREEN = "until_screen_off"
    private const val K_AUTOTIME = "auto_time"
    private const val K_BATTERY = "battery_limited"
    private const val ASSIST = "com.itinventory.assist"
    private const val SCREEN_MS = 4L * 60 * 60_000
    private const val MAX_TEMP_MS = 7L * 24 * 60 * 60_000

    /** Never hidden or locked, besides what [protectedPackages] finds on this device. */
    private val ALWAYS = setOf(
        "android", "com.android.systemui", "com.android.settings", "com.android.phone", "com.android.server.telecom",
        "com.android.incallui", "com.samsung.android.incallui", "com.android.emergency", "com.android.shell",
        "com.google.android.gms", "com.google.android.gsf", "com.google.android.webview", "com.android.webview",
        "com.android.packageinstaller", "com.google.android.packageinstaller",
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
    )

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun set(c: Context, key: String): Set<String> = prefs(c).getStringSet(key, null)?.toSet().orEmpty()

    private fun dpm(c: Context) = c.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private fun admin(c: Context): ComponentName? =
        dpm(c).takeIf { it.isDeviceOwnerApp(c.packageName) }?.activeAdmins?.firstOrNull { it.packageName == c.packageName }

    /** Packages hidden here (an app list has to ask for them by name). */
    fun hidden(c: Context): Set<String> = set(c, K_HIDDEN)
    fun locked(c: Context): Set<String> = set(c, K_LOCKED)

    /** The document in force. */
    fun doc(c: Context): AppsDoc? = prefs(c).getString(K_DOC, null)
        ?.let { runCatching { ProtocolJson.json.decodeFromString(AppsDoc.serializer(), it) }.getOrNull() }

    fun itDoc(c: Context): ItDoc? = doc(c)?.it

    /** Keep and apply a new document. Returns the outcome (JSON). */
    @Synchronized
    fun store(c: Context, doc: AppsDoc): JSONObject {
        // changes made here that the document already takes into account (or a policy now decides) are done with
        val local = local(c)
        for (k in local.keys().asSequence().toList()) {
            val e = local.optJSONObject(k)
            if (e == null || e.optLong("t") <= doc.ack || (k.startsWith("r:") && k.substring(2) in doc.policy)) local.remove(k)
        }
        prefs(c).edit().putString(K_DOC, ProtocolJson.json.encodeToString(AppsDoc.serializer(), doc)).putString(K_LOCAL, local.toString()).commit()
        return apply(c, doc)
    }

    private fun local(c: Context): JSONObject =
        prefs(c).getString(K_LOCAL, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

    private fun keepLocal(c: Context, key: String, value: JSONObject, event: JSONObject) {
        val ts = maxOf(prefs(c).getLong(K_LAST_TS, 0L) + 1, System.currentTimeMillis())
        val local = local(c).put(key, value.put("t", ts))
        prefs(c).edit().putLong(K_LAST_TS, ts).putString(K_LOCAL, local.toString()).commit()
        com.mdmesh.core.telemetry.EventLog(c).record("itinvAppRule", event.put("t", ts).toString())
        reapply(c)
    }

    /** A change made on the device: hide, lock or allow an app (not one a policy decides). */
    @Synchronized
    fun setLocal(c: Context, pkg: String, rule: String, ref: String) {
        if (rule !in setOf("hide", "lock", "allow") || pkg in doc(c)?.policy.orEmpty()) return
        keepLocal(c, "r:$pkg", JSONObject().put("r", rule), JSONObject().put("p", pkg).put("r", rule).put("u", ref))
    }

    /** Allow an app for a while (until, ms), or end that (0). */
    @Synchronized
    fun setTemp(c: Context, pkg: String, until: Long, ref: String) {
        keepLocal(c, "t:$pkg", JSONObject().put("e", until), JSONObject().put("p", pkg).put("e", until).put("u", ref))
    }

    /** Open an app until the screen goes off (at most 4 hours). */
    @Synchronized
    fun openUntilScreenOff(c: Context, pkg: String, ref: String) {
        prefs(c).edit().putStringSet(K_SCREEN, set(c, K_SCREEN) + "$pkg|$ref").commit()
        setTemp(c, pkg, System.currentTimeMillis() + SCREEN_MS, ref)
    }

    /** The screen went off (or the device started): those apps are closed again. */
    @Synchronized
    fun screenOff(c: Context) {
        val open = set(c, K_SCREEN)
        if (open.isEmpty()) return
        prefs(c).edit().remove(K_SCREEN).commit()
        val temp = doc(c)?.let { temps(c, it, System.currentTimeMillis()) }.orEmpty()
        open.map { it.substringBefore('|') to it.substringAfter('|') }.filter { it.first in temp }.forEach { (pkg, ref) -> setTemp(c, pkg, 0L, ref) }
    }

    /** The Settings app (its package differs on TVs and some phones). */
    private fun settingsPackages(c: Context): Set<String> = runCatching {
        c.packageManager.queryIntentActivities(Intent(Settings.ACTION_SETTINGS), 0).mapNotNull { it.activityInfo?.packageName }
            .filter { p -> p != c.packageName && (info(c, p)?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0 }.toSet()
    }.getOrDefault(emptySet())

    private fun locksSettings(doc: AppsDoc) = doc.settings && doc.it != null

    /** Apps allowed for now: package -> until. */
    private fun temps(c: Context, doc: AppsDoc, now: Long): Map<String, Long> {
        val out = HashMap(doc.temp)
        val local = local(c)
        local.keys().forEach { k -> if (k.startsWith("t:")) out[k.substring(2)] = local.optJSONObject(k)?.optLong("e") ?: 0L }
        // an hour means an hour: a wrong clock can't stretch it past a week
        return out.filterValues { it > now && it < now + MAX_TEMP_MS }
    }

    /** The rules in force: the document's, the changes made here, and what is allowed for now. */
    private fun rules(c: Context, doc: AppsDoc): Map<String, String> {
        val out = LinkedHashMap(doc.apps)
        val local = local(c)
        local.keys().forEach { k ->
            val pkg = k.substring(2)
            if (k.startsWith("r:") && pkg !in doc.policy) local.optJSONObject(k)?.optString("r")?.let { out[pkg] = it }
        }
        val now = java.util.Calendar.getInstance()
        doc.hours.forEach { (pkg, h) -> if (h.open(now)) out[pkg] = "allow" }
        temps(c, doc, System.currentTimeMillis()).keys.forEach { out[it] = "allow" }
        return out
    }

    /** Must keep running, and its battery use is limited. */
    fun batteryLimited(c: Context, pkg: String): Boolean = pkg in doc(c)?.run.orEmpty() && !batteryFree(c, pkg)

    data class AppState(val pkg: String, val label: String, val hidden: Boolean, val locked: Boolean, val byPolicy: Boolean, val tempUntil: Long,
        val hours: String = "", val screenOff: Boolean = false, val run: Boolean = false, val batteryLimited: Boolean = false,
    )

    /** The apps a person can open, and the hidden ones, for the IT settings screen. */
    fun list(c: Context): List<AppState> {
        val doc = doc(c) ?: AppsDoc()
        val hidden = set(c, K_HIDDEN); val locked = set(c, K_LOCKED)
        val temp = temps(c, doc, System.currentTimeMillis())
        val st = if (locksSettings(doc)) settingsPackages(c) else emptySet()
        val prot = protectedPackages(c, dpm(c)) - st
        val screen = set(c, K_SCREEN).map { it.substringBefore('|') }.toSet()
        return (launchable(c) + hidden).filter { it !in prot && installed(c, it) }.map { pkg ->
            val label = info(c, pkg)?.let { runCatching { c.packageManager.getApplicationLabel(it).toString() }.getOrNull() } ?: pkg
            AppState(pkg, label, pkg in hidden, pkg in locked, pkg in doc.policy || pkg in st, temp[pkg] ?: 0L,
                doc.hours[pkg]?.text().orEmpty(), pkg in screen && pkg in temp, pkg in doc.run, pkg in doc.run && !batteryFree(c, pkg))
        }.sortedWith(compareBy({ !(it.hidden || it.locked || it.tempUntil > 0) }, { it.label.lowercase() }))
    }

    /** Wake up when the next temporary permission ends. */
    private fun schedule(c: Context, next: Long?) {
        val am = c.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager ?: return
        val pi = android.app.PendingIntent.getBroadcast(
            c, 7411, Intent().setClassName(c.packageName, "com.mdmesh.agent.itinv.ItinvAppsAlarm"),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        if (next == null) am.cancel(pi)
        else am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, next + 1000L, pi)
    }

    /** Apply the kept document again (start-up, an agent update, an app was installed). */
    fun reapply(c: Context) {
        val doc = prefs(c).getString(K_DOC, null) ?: return
        runCatching { apply(c, ProtocolJson.json.decodeFromString(AppsDoc.serializer(), doc)) }
            .onFailure { Log.w(TAG, "re-apply failed", it) }
    }

    @Synchronized
    private fun apply(c: Context, doc: AppsDoc): JSONObject {
        val admin = admin(c) ?: error("not the device owner")
        val dpm = dpm(c)
        val prot = protectedPackages(c, dpm)
        val failed = JSONObject()
        val missing = JSONArray()
        val kept0 = JSONArray()                     // rules not applied because the device needs the app

        val hide = LinkedHashSet<String>()
        val lock = LinkedHashSet<String>()
        val rules = rules(c, doc)
        val cal = java.util.Calendar.getInstance()
        schedule(c, (temps(c, doc, System.currentTimeMillis()).values + doc.hours.values.map { it.next(cal) }).minOrNull())
        // hours need a clock people can't change
        val autoTime = doc.hours.isNotEmpty()
        if (autoTime != prefs(c).getBoolean(K_AUTOTIME, false)) {
            @Suppress("DEPRECATION")
            runCatching { dpm.setAutoTimeRequired(admin, autoTime) }.onSuccess { prefs(c).edit().putBoolean(K_AUTOTIME, autoTime).commit() }
        }
        rules.forEach { (pkg, rule) -> if (rule == "hide") hide += pkg else if (rule == "lock") lock += pkg }
        if (doc.mode == "only") {
            (launchable(c) + set(c, K_HIDDEN)).forEach { if (it !in rules && it !in prot) hide += it }
        }
        for (pkg in (hide + lock).toList()) {
            if (pkg in prot || isSystemPart(c, pkg)) {
                hide -= pkg; lock -= pkg
                if (pkg in rules) kept0.put(pkg)
            } else if (!installed(c, pkg)) {
                hide -= pkg; lock -= pkg
                if (pkg in rules) missing.put(pkg)
            }
        }

        // the Settings app, only while IT has a way in on the device itself
        if (locksSettings(doc)) settingsPackages(c).forEach { if (rules[it] != "allow") lock += it }

        // take back what is not wanted any more
        val wasHidden = set(c, K_HIDDEN); val wasLocked = set(c, K_LOCKED)
        val nowHidden = LinkedHashSet<String>(); val nowLocked = LinkedHashSet<String>()
        (wasHidden - hide).forEach { pkg ->
            runCatching { dpm.setApplicationHidden(admin, pkg, false) }
            if (runCatching { dpm.isApplicationHidden(admin, pkg) }.getOrDefault(false)) { nowHidden += pkg; failed.put(pkg, "could not be shown again") }
        }
        val unlock = (wasLocked - lock).filter { installed(c, it) }
        if (unlock.isNotEmpty()) suspend(dpm, admin, unlock, false).forEach { nowLocked += it; failed.put(it, "could not be unlocked") }

        hide.forEach { pkg ->
            val ok = runCatching { dpm.isApplicationHidden(admin, pkg) || dpm.setApplicationHidden(admin, pkg, true) || dpm.isApplicationHidden(admin, pkg) }
                .getOrDefault(false)
            if (ok) nowHidden += pkg else failed.put(pkg, "Android does not allow hiding it")
        }
        if (lock.isNotEmpty()) {
            val no = suspend(dpm, admin, lock.toList(), true)
            lock.forEach { if (it in no) failed.put(it, "Android does not allow locking it") else nowLocked += it }
        }

        // apps that must keep running
        val run = doc.run.filter { installed(c, it) }
        doc.run.filter { it !in run && it !in doc.apps }.forEach { missing.put(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { dpm.setUserControlDisabledPackages(admin, userControlDisabled(c, doc)) }
                .onFailure { e -> run.forEach { failed.put("run:$it", e.message ?: "failed") } }
        } else {
            run.forEach { failed.put("run:$it", "needs Android 11") }
        }
        val battery = JSONObject()
        run.forEach { battery.put(it, batteryFree(c, it)) }
        prefs(c).edit().putStringSet(K_BATTERY, run.filter { !batteryFree(c, it) }.toSet()).commit()

        // uninstall protection (a kiosk protects its own apps: leave those to it); an app IT let go for an hour on the
        // device itself (ItinvLift) is not protected until that ends
        val wantKeep = (doc.keep + doc.run).toSet() - ItinvLift.uninstallAllowed(); val wasKept = set(c, K_KEPT)
        val kiosk = runCatching { dpm.getLockTaskPackages(admin).toSet() }.getOrDefault(emptySet())
        (wasKept - wantKeep).filter { it !in kiosk }.forEach { runCatching { dpm.setUninstallBlocked(admin, it, false) } }
        wantKeep.forEach { runCatching { dpm.setUninstallBlocked(admin, it, true) }.onFailure { e -> failed.put("keep:$it", e.message ?: "failed") } }

        val restr = setRestrictions(dpm, admin, if (ItinvLift.INSTALL in ItinvLift.now()) "" else doc.install, set(c, K_RESTR), kiosk.isNotEmpty())
        prefs(c).edit().putStringSet(K_HIDDEN, nowHidden).putStringSet(K_LOCKED, nowLocked)
            .putStringSet(K_KEPT, wantKeep).putStringSet(K_RESTR, restr).commit()
        Log.i(TAG, "applied: ${nowHidden.size} hidden, ${nowLocked.size} locked, ${failed.length()} not possible")
        // accessibility services that stay on
        val a11y = runCatching { ItinvA11y.ensure(c, doc.a11y) }.getOrElse { JSONObject() }
        return JSONObject().put("rev", doc.rev).put("hidden", JSONArray(nowHidden.toList())).put("locked", JSONArray(nowLocked.toList()))
            .put("protected", kept0).put("missing", missing).put("failed", failed).put("battery", battery).put("a11y", a11y)
    }

    /** People can't stop these or clear their data: the agent, Remote Support and the apps that must keep running. */
    fun userControlDisabled(c: Context, doc: AppsDoc? = doc(c)): List<String> =
        (listOf(c.packageName, ASSIST) + (doc?.run.orEmpty() - ItinvLift.uninstallAllowed())).distinct().filter { it == c.packageName || installed(c, it) }

    /** Battery use "Unrestricted" (not limited by Android). */
    private fun batteryFree(c: Context, pkg: String): Boolean =
        (c.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isIgnoringBatteryOptimizations(pkg) == true

    /** The battery use of an app that must keep running was changed: tell IT. */
    @Synchronized
    fun checkBattery(c: Context) {
        val run = doc(c)?.run.orEmpty().filter { installed(c, it) }
        val was = set(c, K_BATTERY)
        val now = run.filter { !batteryFree(c, it) }.toSet()
        if (now == was.filter { it in run }.toSet()) return
        prefs(c).edit().putStringSet(K_BATTERY, now).commit()
        run.filter { (it in now) != (it in was) }.forEach {
            com.mdmesh.core.telemetry.EventLog(c).record("itinvBattery", JSONObject().put("p", it).put("ok", it !in now).toString())
        }
    }

    private fun suspend(dpm: DevicePolicyManager, admin: ComponentName, pkgs: List<String>, on: Boolean): Set<String> =
        runCatching { dpm.setPackagesSuspended(admin, pkgs.toTypedArray(), on).toSet() }
            .getOrElse { Log.w(TAG, "suspend", it); pkgs.toSet() }

    private fun wanted(install: String): Set<String> = when (install) {
        "block" -> setOf(UserManager.DISALLOW_INSTALL_APPS) + unknownSources()
        "unknown" -> unknownSources()
        else -> emptySet()
    }

    private fun unknownSources(): Set<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setOf(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY)
        else setOf(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)

    private fun setRestrictions(dpm: DevicePolicyManager, admin: ComponentName, install: String, was: Set<String>, kiosk: Boolean): Set<String> {
        val want = wanted(install)
        (was - want).forEach { r ->
            // a running kiosk blocks unknown sources itself
            if (!(kiosk && r != UserManager.DISALLOW_INSTALL_APPS)) runCatching { dpm.clearUserRestriction(admin, r) }
        }
        want.forEach { r -> runCatching { dpm.addUserRestriction(admin, r) }.onFailure { Log.w(TAG, r, it) } }
        return want
    }

    /**
     * Run one of the agent's own installs: "no installs" would stop the device owner too, so it is lifted meanwhile. An
     * agent update ends this process: the restriction comes back when the new agent starts ([reapply]).
     */
    /** Runs [block] (an uninstall by the agent) with [pkg]'s uninstall protection lifted; the protection comes back after. */
    suspend fun <T> whileUninstallAllowed(c: Context, pkg: String, block: suspend () -> T): T {
        val admin = runCatching { admin(c) }.getOrNull()
        val blocked = admin != null && runCatching { dpm(c).isUninstallBlocked(admin, pkg) }.getOrDefault(false)
        if (blocked) runCatching { dpm(c).setUninstallBlocked(admin!!, pkg, false) }
        try {
            return block()
        } finally {
            if (blocked) runCatching { dpm(c).setUninstallBlocked(admin!!, pkg, true) }
        }
    }

    suspend fun <T> whileInstalling(c: Context, block: suspend () -> T): T {
        val admin = runCatching { admin(c) }.getOrNull()
        val lifted = admin != null && UserManager.DISALLOW_INSTALL_APPS in set(c, K_RESTR)
        if (lifted) runCatching { dpm(c).clearUserRestriction(admin!!, UserManager.DISALLOW_INSTALL_APPS) }
        try {
            return block()
        } finally {
            if (lifted) runCatching { dpm(c).addUserRestriction(admin!!, UserManager.DISALLOW_INSTALL_APPS) }
        }
    }

    /** What this device needs to stay usable and managed. */
    private fun protectedPackages(c: Context, dpm: DevicePolicyManager): Set<String> {
        val pm = c.packageManager
        val out = HashSet(ALWAYS)
        out += c.packageName
        out += ASSIST
        fun handlers(i: Intent) = runCatching { pm.queryIntentActivities(i, 0).mapNotNull { it.activityInfo?.packageName } }.getOrDefault(emptyList())
        out += handlers(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
        out += handlers(Intent(Settings.ACTION_SETTINGS))
        runCatching {
            val tm = c.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            tm?.defaultDialerPackage?.let { out += it }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tm?.systemDialerPackage?.let { out += it }
        }
        runCatching {
            (c.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.enabledInputMethodList?.forEach { out += it.packageName }
        }
        runCatching { dpm.activeAdmins?.forEach { out += it.packageName } }
        runCatching {
            Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
                .split(':').mapNotNull { ComponentName.unflattenFromString(it)?.packageName }.forEach { out += it }
        }
        admin(c)?.let { a -> runCatching { dpm.getLockTaskPackages(a).forEach { out += it } } }
        return out
    }

    @SuppressLint("QueryPermissionsNeeded")
    @Suppress("DEPRECATION")
    private fun launchable(c: Context): Set<String> = listOf(Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_LEANBACK_LAUNCHER).flatMap { cat ->
        runCatching {
            c.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(cat), PackageManager.MATCH_UNINSTALLED_PACKAGES)
                .mapNotNull { it.activityInfo?.packageName }
        }.getOrDefault(emptyList())
    }.toSet()

    @Suppress("DEPRECATION")
    private fun info(c: Context, pkg: String): ApplicationInfo? =
        runCatching { c.packageManager.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES) }.getOrNull()

    /** Installed, hidden or not (an uninstalled app whose data was kept is not). */
    private fun installed(c: Context, pkg: String): Boolean =
        info(c, pkg)?.let { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 } ?: false

    /** A built-in package no person can open: a part of Android, not an app. */
    private fun isSystemPart(c: Context, pkg: String): Boolean =
        info(c, pkg)?.let { it.flags and ApplicationInfo.FLAG_SYSTEM != 0 } == true && pkg !in launchable(c)
}

class ItinvAppsSetHandler(private val context: Context) : CommandHandler {
    override val type: String = "itinv.apps.set"

    override suspend fun handle(command: CommandEnvelope): CommandResult = runCatching {
        val doc = command.payload?.let { ProtocolJson.json.decodeFromJsonElement(AppsDoc.serializer(), it) }
            ?: return CommandResults.failed(command, "bad payload")
        val ok = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
        if (doc.mode !in setOf("list", "only") || doc.install !in setOf("", "unknown", "block") || doc.apps.size > 1000 || doc.keep.size > 1000 ||
            (doc.apps.keys + doc.keep).any { !ok.matches(it) } || doc.apps.values.any { it !in setOf("hide", "lock", "allow") }
        ) return CommandResults.failed(command, "bad app rules")
        CommandResults.done(command, ItinvApps.store(context, doc).toString())
    }.getOrElse { CommandResults.failed(command, it.message ?: "app rules not applied") }
}
