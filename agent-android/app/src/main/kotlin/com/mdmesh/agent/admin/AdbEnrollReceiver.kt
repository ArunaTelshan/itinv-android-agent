package com.mdmesh.agent.admin

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.mdmesh.agent.service.CheckInService
import com.mdmesh.core.config.ServerConfigStore
import com.mdmesh.core.store.AgentDataStores
import com.mdmesh.core.sync.CheckInWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * IT Inventory addition: enrollment over USB (ADB), for devices with no QR provisioning (Android TV boxes, phones
 * set up without a factory reset). After `dpm set-device-owner`, the enrolment kit sends:
 *
 * `adb shell am broadcast -a com.itinventory.agent.ENROLL -n <pkg>/com.mdmesh.agent.admin.AdbEnrollReceiver
 *   --es token <enrolment token> --es server https://host/inventory`
 *
 * Only the shell (ADB) or the system can send it: the manifest guards the receiver with `android.permission.DUMP`,
 * which ordinary apps can't hold. It acts only while this app is Device Owner and the device has not enrolled yet,
 * so it can't move an enrolled device to another server.
 */
class AdbEnrollReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        if (dpm == null || !dpm.isDeviceOwnerApp(context.packageName)) {
            Log.w(TAG, "ignored: not Device Owner")
            return
        }
        val token = intent.getStringExtra(EXTRA_TOKEN)?.trim().orEmpty()
        val server = intent.getStringExtra(EXTRA_SERVER)?.trim().orEmpty()
        if (token.isEmpty() || server.isEmpty()) {
            Log.w(TAG, "ignored: token and server are both required")
            return
        }
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val stores = AgentDataStores.stores(context)
                if (stores.deviceIdStore().current() != null) {
                    Log.w(TAG, "ignored: already enrolled")
                    return@launch
                }
                AdminReceiver.setStableOrganizationId(context)
                // QR setup grants these in AdminPolicyComplianceActivity; ADB setup has no such step, so serial and IMEI
                // (used to match the device to its asset) would never be reported.
                val admin = AdminReceiver.componentName(context)
                for (p in listOf(android.Manifest.permission.READ_PHONE_STATE, android.Manifest.permission.READ_PHONE_NUMBERS)) {
                    runCatching {
                        dpm.setPermissionGrantState(admin, context.packageName, p, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
                    }
                }
                ServerConfigStore(context.applicationContext).save(server)
                stores.enrollTokenStore().save(token)
                CheckInWorker.schedule(context)
                CheckInWorker.scheduleNow(context)
                CheckInService.start(context)
                Log.i(TAG, "enrollment token saved; enrolling")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION = "com.itinventory.agent.ENROLL"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_SERVER = "server"
        private const val TAG = "AdbEnroll"
    }
}
