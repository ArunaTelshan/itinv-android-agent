package com.mdmesh.agent

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.mdmesh.agent.service.CheckInService
import com.mdmesh.agent.ui.DialogSlot
import com.mdmesh.agent.ui.MdmDialog
import com.mdmesh.agent.ui.StatusScreen
import com.mdmesh.core.action.NotificationPermissionAccess
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * MDMesh agent home / status screen. Doubles as the kiosk HOME surface
 * (`android:lockTaskMode="if_whitelisted"` + HOME intent filter), so when the agent's
 * package is lock-task-allowlisted the system auto-enters lock task here.
 *
 * Shows the real managed state — Device-Owner status, server-issued device id, kiosk state,
 * and the server URL — so a person looking at the device can see it's managed by MDMesh.
 * The state lives in [StatusViewModel] (one [com.mdmesh.agent.ui.StatusUiState]); [StatusScreen] draws it.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var notificationPermission: NotificationPermissionAccess

    private val model: StatusViewModel by viewModels()
    /** The Return to kiosk confirmation; reopened after a rotation. */
    private val dialogs = DialogSlot("dialog")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_status)
        val screen = StatusScreen(this, onReturn = ::confirmReturnToKiosk, onCopy = model::copy)
        screen.render(model.state.value)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.state.collect(screen::render)
            }
        }
        // IT Inventory: updates and the IT settings
        val say = findViewById<android.widget.TextView>(R.id.status_update_text)
        say.text = getString(R.string.update_version, BuildConfig.VERSION_NAME)
        findViewById<android.view.View>(R.id.status_update).setOnClickListener { b ->
            b.isEnabled = false
            say.text = getString(R.string.update_checking)
            lifecycleScope.launch {
                say.text = checkForUpdate()
                b.isEnabled = true
            }
        }
        findViewById<android.view.View>(R.id.status_it).setOnClickListener {
            startActivity(Intent(this, com.mdmesh.agent.itinv.ItSettingsActivity::class.java))
        }
        // Grant our own POST_NOTIFICATIONS as Device Owner BEFORE starting the foreground
        // service, so the "MDMesh active" notification is visible on Android 13+.
        notificationPermission.ensure()
        // NOTE: we intentionally do NOT pop the battery-optimization request dialog here. As a
        // foreground-service Device Owner we survive Doze well enough, and that full-screen system
        // dialog used to sit on top and pause the kiosk launcher, so a kiosk.enter wouldn't take
        // visible effect until the user dismissed it. There is no public Device-Owner API to grant
        // the Doze exemption silently, so the safest behaviour is to not interrupt.
        // Start the near-real-time command channel (foreground poll loop). Starting from the
        // launcher activity keeps us in the foreground-start allowance on Android 12+.
        ContextCompat.startForegroundService(this, Intent(this, CheckInService::class.java))
        // Reopen the confirmation a rotation closed, if returning is still possible (the button says so).
        dialogs.restore(savedInstanceState)
        if (dialogs.takeRestored() == DIALOG_RETURN && model.state.value.kiosk.returnEnabled) confirmReturnToKiosk()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        dialogs.save(outState)
    }

    override fun onResume() {
        super.onResume()
        model.refresh()
        findViewById<android.view.View>(R.id.status_it).visibility =
            if (com.mdmesh.core.itinv.ItinvUnlock.available(this)) android.view.View.VISIBLE else android.view.View.GONE
        val policies = com.mdmesh.agent.itinv.PolicyText.of(this)
        findViewById<android.widget.TextView>(R.id.status_policies_text).text = policies
        findViewById<android.view.View>(R.id.status_policies).visibility =
            if (policies.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
    }

    /** Ask the server for its newest agent; when there is one, a check-in now makes it install at once. */
    private suspend fun checkForUpdate(): String {
        val found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val base = com.mdmesh.core.config.ServerConfigStore(applicationContext).baseUrl()
                val con = java.net.URL("$base/api/android/agent_version.php").openConnection() as java.net.HttpURLConnection
                con.connectTimeout = 10_000
                con.readTimeout = 10_000
                try {
                    if (con.responseCode != 200) null
                    else org.json.JSONObject(con.inputStream.bufferedReader().use { it.readText().take(2000) }).optString("version").ifEmpty { null }
                } finally {
                    con.disconnect()
                }
            }.getOrNull()
        } ?: return getString(R.string.update_failed)
        fun parts(v: String) = v.split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(found)
        val b = parts(BuildConfig.VERSION_NAME)
        val newer = (0 until maxOf(a.size, b.size)).map { (a.getOrElse(it) { 0 }).compareTo(b.getOrElse(it) { 0 }) }.firstOrNull { it != 0 } ?: 0
        if (newer <= 0) return getString(R.string.update_none, BuildConfig.VERSION_NAME)
        com.mdmesh.core.telemetry.EventLog(applicationContext).record("itinvUpdateCheck")
        com.mdmesh.core.sync.CheckInWorker.scheduleAfterCurrent(applicationContext)
        return getString(R.string.update_found, found)
    }

    override fun onStop() {
        super.onStop()
        // Leaving the screen (not rotating): an old return failure no longer applies when the person comes back.
        if (!isChangingConfigurations) model.screenLeft()
    }

    override fun onDestroy() {
        dialogs.dismiss()
        super.onDestroy()
    }

    /** Ask first: returning locks the device, and some kiosks have no exit on the device at all. */
    private fun confirmReturnToKiosk() {
        if (model.state.value.kiosk.returning || dialogs.showing != null) return
        val kiosk = model.configuredKiosk() ?: return model.refresh()
        val prompt = KioskReturnPrompt.of(kiosk)
        val spec = MdmDialog.Spec(
            title = getString(prompt.title),
            message = getString(prompt.message),
            confirm = getString(prompt.confirm),
            cancel = getString(R.string.action_cancel),
            // No exit on the device: an alert-tone lock in the header and a danger confirm.
            icon = if (prompt.danger) R.drawable.ic_v2_lock else 0,
            danger = prompt.danger,
        )
        val dialog = MdmDialog.create(this, spec) {
            it.dismiss()
            model.returnToKiosk(kiosk)
        }
        dialogs.show(DIALOG_RETURN, dialog)
    }

    private companion object {
        const val DIALOG_RETURN = "return"
    }
}
