package com.mdmesh.core.itinv

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import org.json.JSONObject

/*
 * IT Inventory addition: accessibility services a policy keeps switched on (AppsDoc.a11y, a list of packages).
 *
 * Android has no Device Owner call for this: only an app holding WRITE_SECURE_SETTINGS can switch an accessibility
 * service on, and only adb can give an app that (once: `adb shell pm grant <agent> android.permission.WRITE_SECURE_SETTINGS`;
 * it stays through agent updates). Without it each app is reported "grant", so IT knows to run that command.
 *
 * Services are only ever added to the device's list, never removed (other services, Remote Support among them, stay as
 * they are). Run when the rules arrive, when an app is installed or updated (a reinstall forgets the switch), when the
 * list changes (someone or something switched it off: it goes back on within a second) and at each screen-off.
 * Advertised as device.itinvA11y.
 */
object ItinvA11y {
    private const val TAG = "ItinvA11y"

    fun canWrite(c: Context): Boolean =
        c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** The accessibility services an app declares. */
    @Suppress("DEPRECATION")
    fun services(c: Context, pkg: String): List<ComponentName> = runCatching {
        c.packageManager.queryIntentServices(Intent(AccessibilityService.SERVICE_INTERFACE).setPackage(pkg), PackageManager.GET_META_DATA)
            .mapNotNull { it.serviceInfo?.let { s -> ComponentName(s.packageName, s.name) } }
    }.getOrDefault(emptyList())

    private fun enabled(c: Context): List<String> =
        Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            .split(':').map { it.trim() }.filter { it.isNotEmpty() }

    private fun isOn(list: List<String>, cn: ComponentName): Boolean =
        list.any { ComponentName.unflattenFromString(it) == cn }

    /**
     * Switch on every service of [pkgs] that is off. Returns package -> "on" | "missing" (not installed) | "none" (the
     * app has no accessibility service) | "grant" (the agent needs WRITE_SECURE_SETTINGS) | "failed: …".
     */
    @Synchronized
    fun ensure(c: Context, pkgs: Collection<String>): JSONObject {
        val out = JSONObject()
        if (pkgs.isEmpty()) return out
        val list = enabled(c).toMutableList()
        var changed = false
        val write = canWrite(c)
        for (pkg in pkgs.distinct()) {
            val installed = runCatching { c.packageManager.getApplicationInfo(pkg, 0); true }.getOrDefault(false)
            if (!installed) { out.put(pkg, "missing"); continue }
            val svc = services(c, pkg)
            if (svc.isEmpty()) { out.put(pkg, "none"); continue }
            val off = svc.filter { !isOn(list, it) }
            if (off.isEmpty()) { out.put(pkg, "on"); continue }
            if (!write) { out.put(pkg, "grant"); continue }
            off.forEach { list += it.flattenToString() }
            changed = true
            out.put(pkg, "on")
        }
        if (changed) {
            val ok = runCatching {
                Settings.Secure.putString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list.joinToString(":"))
                Settings.Secure.putInt(c.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }
            ok.onFailure { e ->
                Log.w(TAG, "could not switch on", e)
                out.keys().asSequence().toList().forEach { if (out.optString(it) == "on") out.put(it, "failed: " + (e.message ?: "not allowed")) }
            }.onSuccess { Log.i(TAG, "switched on: ${out}") }
        }
        return out
    }

    /** The kept document's services again (an app came back, the list changed, the screen went off). */
    fun keep(c: Context) {
        val pkgs = ItinvApps.doc(c)?.a11y.orEmpty()
        if (pkgs.isEmpty()) return
        runCatching { ensure(c, pkgs) }.onFailure { Log.w(TAG, "keep failed", it) }
    }
}
