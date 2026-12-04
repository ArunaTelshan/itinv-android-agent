package com.mdmesh.policy.wifi

import android.os.Build
import com.mdmesh.policy.PolicyOutcome
import com.mdmesh.policy.TogglePolicy
import com.mdmesh.policy.UserRestrictions

/**
 * IT Inventory addition (agent 1.16.0): `wifiShare` protects the Wi-Fi networks this agent saved (a policy's company
 * networks), and only those. People keep full use of Wi-Fi settings for everything else: joining a hotspot, switching
 * networks, forgetting their own networks.
 *
 *  - `false` = protected:
 *     - API 30+: configured-networks lockdown: the admin's networks can't be edited or forgotten.
 *     - API 33+: also `DISALLOW_SHARING_ADMIN_CONFIGURED_WIFI`: no Share / QR code for them, which is where Settings
 *       shows a saved network's password.
 *  - `true` = not protected: both lifted (the Android default).
 *
 * Android 11 and 12 get the lockdown only (the server says so in the results). Android 10 has neither API, so the key
 * is not advertised there. The platform calls are injected so the decision is testable on the JVM.
 */
class WifiSharePolicy(
    private val lockdown: (Boolean) -> Unit,
    private val restriction: (String, Boolean) -> Unit,
    private val sdk: Int,
    private val isDeviceOwner: () -> Boolean,
) : TogglePolicy {

    override val capabilityKey: String = CAPABILITY_KEY

    override fun isSupported(): Boolean = sdk >= 30 && isDeviceOwner()

    override fun setEnabled(enabled: Boolean): PolicyOutcome = runCatching {
        if (sdk >= 30) lockdown(!enabled)
        if (sdk >= 33) restriction(UserRestrictions.DISALLOW_SHARING_ADMIN_CONFIGURED_WIFI, !enabled)
        PolicyOutcome.Applied
    }.getOrElse { PolicyOutcome.Failed(it.message ?: "wifiShare setEnabled failed") }

    companion object {
        const val CAPABILITY_KEY = "wifiShare"
    }
}

/** Wires [WifiSharePolicy] to the device policy manager; null (never advertised) below Android 11 or when not Device Owner. */
object WifiSharePolicyFactory {
    fun create(handle: DpmHandle): WifiSharePolicy? = WifiSharePolicy(
        lockdown = { on ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) handle.dpm.setConfiguredNetworksLockdownState(handle.admin, on)
        },
        restriction = { key, add ->
            if (add) handle.dpm.addUserRestriction(handle.admin, key) else handle.dpm.clearUserRestriction(handle.admin, key)
        },
        sdk = Build.VERSION.SDK_INT,
        isDeviceOwner = { handle.dpm.isDeviceOwnerApp(handle.admin.packageName) },
    ).takeIf { it.isSupported() }
}
