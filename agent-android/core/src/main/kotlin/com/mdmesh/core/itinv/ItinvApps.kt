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
 *  - install: "" | "unknown" (no APK files) | "block" (no installs at all; the agent's own still work, [whileInstalling]).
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
)

object ItinvApps {
    private const val TAG = "ItinvApps"
    private const val PREFS = "itinv_apps"
    private const val K_DOC = "doc"
    private const val K_HIDDEN = "hidden"
    private const val K_LOCKED = "locked"
    private const val K_KEPT = "kept"
    private const val K_RESTR = "restrictions"
    private const val ASSIST = "com.itinventory.assist"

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

    /** Keep and apply a new document. Returns the outcome (JSON). */
    fun store(c: Context, doc: AppsDoc): JSONObject {
        prefs(c).edit().putString(K_DOC, ProtocolJson.json.encodeToString(AppsDoc.serializer(), doc)).commit()
        return apply(c, doc)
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
        doc.apps.forEach { (pkg, rule) -> if (rule == "hide") hide += pkg else if (rule == "lock") lock += pkg }
        if (doc.mode == "only") {
            (launchable(c) + set(c, K_HIDDEN)).forEach { if (it !in doc.apps && it !in prot) hide += it }
        }
        for (pkg in (hide + lock).toList()) {
            if (pkg in prot || isSystemPart(c, pkg)) {
                hide -= pkg; lock -= pkg
                if (pkg in doc.apps) kept0.put(pkg)
            } else if (!installed(c, pkg)) {
                hide -= pkg; lock -= pkg
                if (pkg in doc.apps) missing.put(pkg)
            }
        }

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

        // uninstall protection (a kiosk protects its own apps: leave those to it)
        val wantKeep = doc.keep.toSet(); val wasKept = set(c, K_KEPT)
        val kiosk = runCatching { dpm.getLockTaskPackages(admin).toSet() }.getOrDefault(emptySet())
        (wasKept - wantKeep).filter { it !in kiosk }.forEach { runCatching { dpm.setUninstallBlocked(admin, it, false) } }
        wantKeep.forEach { runCatching { dpm.setUninstallBlocked(admin, it, true) }.onFailure { e -> failed.put("keep:$it", e.message ?: "failed") } }

        val restr = setRestrictions(dpm, admin, doc.install, set(c, K_RESTR), kiosk.isNotEmpty())
        prefs(c).edit().putStringSet(K_HIDDEN, nowHidden).putStringSet(K_LOCKED, nowLocked)
            .putStringSet(K_KEPT, wantKeep).putStringSet(K_RESTR, restr).commit()
        Log.i(TAG, "applied: ${nowHidden.size} hidden, ${nowLocked.size} locked, ${failed.length()} not possible")
        return JSONObject().put("rev", doc.rev).put("hidden", JSONArray(nowHidden.toList())).put("locked", JSONArray(nowLocked.toList()))
            .put("protected", kept0).put("missing", missing).put("failed", failed)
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
