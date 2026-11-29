package com.mdmesh.agent.service

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.Serializable

/**
 * IT Inventory addition: the app that opens by itself when the device starts (a policy setting).
 *
 * `itinv.autostart.set {package: "com.example.app" | null}` keeps the choice; [BootReceiver] opens the app a few
 * seconds after each start-up, once the home screen (or the kiosk) is up. A single-app kiosk opens its own app anyway.
 * Advertised as device.itinvAutoStart.
 */
object ItinvAutoStart {
    private const val PREFS = "itinv_autostart"
    private const val KEY = "package"
    private const val TAG = "ItinvAutoStart"
    private const val DELAY_MS = 8000L

    fun get(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)?.takeIf { it.isNotBlank() }

    fun set(context: Context, pkg: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (pkg.isNullOrBlank()) remove(KEY) else putString(KEY, pkg)
        }.commit()
    }

    /** After a start-up: open the chosen app (a device owner may start an activity from the background). */
    fun launchAfterBoot(context: Context) {
        val pkg = get(context) ?: return
        val app = context.applicationContext
        Handler(Looper.getMainLooper()).postDelayed({
            runCatching {
                val pm = app.packageManager
                val intent = pm.getLaunchIntentForPackage(pkg) ?: pm.getLeanbackLaunchIntentForPackage(pkg)
                if (intent == null) { Log.w(TAG, "$pkg is not installed or has no launcher entry"); return@runCatching }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                app.startActivity(intent)
            }.onFailure { Log.w(TAG, "could not open $pkg after start-up", it) }
        }, DELAY_MS)
    }
}

class ItinvAutoStartHandler(private val context: Context) : CommandHandler {
    override val type: String = "itinv.autostart.set"

    @Serializable
    private data class Payload(val `package`: String? = null)

    override suspend fun handle(command: CommandEnvelope): CommandResult = runCatching {
        val pkg = command.payload?.let { ProtocolJson.json.decodeFromJsonElement(Payload.serializer(), it) }?.`package`?.trim()
        if (!pkg.isNullOrEmpty() && !pkg.matches(Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$"))) {
            return CommandResults.failed(command, "not an app package name: $pkg")
        }
        ItinvAutoStart.set(context, pkg?.ifEmpty { null })
        CommandResults.done(command, if (pkg.isNullOrEmpty()) "no app opens at start-up" else "$pkg opens at start-up")
    }.getOrElse { CommandResults.failed(command, it.message ?: "auto-start not set") }
}
