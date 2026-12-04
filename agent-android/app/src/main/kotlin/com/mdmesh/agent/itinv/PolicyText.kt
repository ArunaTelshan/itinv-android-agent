package com.mdmesh.agent.itinv

import android.content.Context
import com.mdmesh.agent.R
import com.mdmesh.agent.service.ItinvAutoStart
import com.mdmesh.core.itinv.ItinvApps
import com.mdmesh.core.itinv.ItinvLift
import com.mdmesh.core.store.SharedPrefsConfigStateStore

/**
 * IT Inventory addition: what the company's policies set on this device, in words, for the person holding it (the status
 * screen). Reads what is kept on the device, so it is right offline too. Empty when nothing is managed.
 */
object PolicyText {
    private val NAMES = linkedMapOf(
        "camera" to R.string.it_lift_cam, "screenshots" to R.string.it_lift_shot, "usbStorage" to R.string.it_lift_usb,
        "bluetooth" to R.string.it_lift_bt, "wifi" to R.string.it_lift_wifi, "wifiRadio" to R.string.it_lift_radio,
        "locationServices" to R.string.it_lift_loc, "factoryReset" to R.string.pol_reset, "safeBoot" to R.string.pol_safe,
    )

    /** An app's name on this device, else its package name. */
    fun appLabel(c: Context, pkg: String): String = runCatching {
        c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    fun of(c: Context): String = runCatching { lines(c).joinToString("\n") }.getOrDefault("")

    private fun lines(c: Context): List<String> {
        val doc = SharedPrefsConfigStateStore(c).let { it.delivered ?: it.load() }
        val apps = ItinvApps.doc(c)
        val lifted = ItinvLift.now()
        val out = ArrayList<String>()
        fun add(id: Int, vararg a: Any) { out += c.getString(id, *a) }

        apps?.info?.policies.orEmpty().takeIf { it.isNotEmpty() }?.let { add(R.string.pol_names, it.joinToString(", ")) }
        val p = doc?.policies.orEmpty()
        val blocked = NAMES.filterKeys { p[it] == false && it !in lifted }.values.map { c.getString(it) }
        if (blocked.isNotEmpty()) add(R.string.pol_blocked, blocked.joinToString(", "))
        val on = listOf("wifiRadio", "locationServices").filter { p[it] == true }.map { c.getString(NAMES.getValue(it)) }
        if (on.isNotEmpty()) add(R.string.pol_on, on.joinToString(", "))
        val now = NAMES.filterKeys { p[it] == false && it in lifted }.values.map { c.getString(it) } +
            (if (ItinvLift.INSTALL in lifted) listOf(c.getString(R.string.it_lift_install)) else emptyList()) +
            ItinvLift.uninstallAllowed().map { c.getString(R.string.it_lift_uninstall, appLabel(c, it)) }
        if (now.isNotEmpty()) add(R.string.pol_lifted, now.joinToString(", "))
        doc?.kiosk?.let { k -> if (k.mode == "single") add(R.string.pol_kiosk_one) else add(R.string.pol_kiosk_grid, k.allowedPackages.size) }
        if (apps?.mode == "only") add(R.string.pol_only)
        val hidden = ItinvApps.hidden(c).size
        val locked = ItinvApps.locked(c).size
        if (hidden > 0) add(R.string.pol_hidden, hidden)
        if (locked > 0) add(R.string.pol_locked, locked)
        if (apps?.hours.orEmpty().isNotEmpty()) add(R.string.pol_hours, apps!!.hours.size)
        if (apps?.settings == true && apps.it != null) add(R.string.pol_settings)
        if (apps?.keep.orEmpty().isNotEmpty()) add(R.string.pol_keep, apps!!.keep.size)
        if (apps?.run.orEmpty().isNotEmpty()) add(R.string.pol_run, apps!!.run.size)
        when (apps?.install) {
            "block" -> add(R.string.pol_install_block)
            "unknown" -> add(R.string.pol_install_store)
        }
        doc?.appPermissions.orEmpty().takeIf { it.isNotEmpty() }?.let { add(R.string.pol_perms, it.size) }
        apps?.info?.wifi.orEmpty().takeIf { it.isNotEmpty() }?.let { add(R.string.pol_wifi, it.joinToString(", ")) }
        if (p["wifiShare"] == false) add(R.string.pol_wifi_protect)
        apps?.info?.dns.orEmpty().takeIf { it.isNotEmpty() }?.let { add(R.string.pol_dns, it) }
        when (doc?.location?.mode) {
            "active" -> add(R.string.pol_loc_active)
            "passive" -> add(R.string.pol_loc_passive)
            "off" -> add(R.string.pol_loc_off)
        }
        when (doc?.connectivity?.mode) {
            "alwaysOn" -> add(R.string.pol_conn_always)
            "adaptive" -> add(R.string.pol_conn_adaptive)
        }
        ItinvAutoStart.get(c)?.let { pkg ->
            val label = runCatching { c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
            add(R.string.pol_start, label)
        }
        return out
    }
}
