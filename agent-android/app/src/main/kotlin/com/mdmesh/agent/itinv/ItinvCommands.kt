package com.mdmesh.agent.itinv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mdmesh.agent.remote.RemoteScreen
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.itinv.ItinvApps
import com.mdmesh.core.itinv.ItinvLift
import com.mdmesh.core.itinv.ItinvUnlock
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.Serializable

/** itinv.unlock.key {key}: the device's unlock key (sent encrypted at rest, inside a signed check-in). */
class ItinvUnlockKeyHandler(private val context: Context) : CommandHandler {
    override val type: String = "itinv.unlock.key"

    /** [techs]: JSON {technician id: key made for this device}. */
    @Serializable private data class Payload(val key: String = "", val id: Long = 0, val techs: String = "{}")

    override suspend fun handle(command: CommandEnvelope): CommandResult = runCatching {
        val p = command.payload?.let { ProtocolJson.json.decodeFromJsonElement(Payload.serializer(), it) } ?: Payload()
        val hex = Regex("^[0-9a-f]{64}$")
        if (!p.key.matches(hex)) return CommandResults.failed(command, "bad key")
        val j = org.json.JSONObject(p.techs.ifEmpty { "{}" })
        val techs = j.keys().asSequence().mapNotNull { k -> k.toLongOrNull()?.let { id -> id to j.optString(k) } }
            .filter { (_, k) -> k.matches(hex) }.take(200).toMap()
        ItinvUnlock.setKeys(context, p.key, p.id, techs)
        CommandResults.done(command)
    }.getOrElse { CommandResults.failed(command, "key not stored") }
}

/** itinv.unlock.open {id}: IT unlocks the IT settings from the inventory. */
class ItinvUnlockOpenHandler(private val context: Context) : CommandHandler {
    override val type: String = "itinv.unlock.open"

    @Serializable private data class Payload(val id: Long = 0)

    override suspend fun handle(command: CommandEnvelope): CommandResult = runCatching {
        val id = command.payload?.let { ProtocolJson.json.decodeFromJsonElement(Payload.serializer(), it) }?.id ?: 0L
        if (id <= 0 || !ItinvUnlock.openRemote(context, id)) return CommandResults.failed(command, "IT settings are not switched on for this device")
        RemoteScreen.wake(context)
        context.startActivity(Intent(context, ItSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        CommandResults.done(command, "IT settings unlocked")
    }.getOrElse { CommandResults.failed(command, it.message ?: "not unlocked") }
}

/** The end of a temporary permission, or the start or end of an app's hours: the rules apply again. */
class ItinvAppsAlarm : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                if (intent.action == "com.itinventory.agent.LIFT_END") ItinvLift.apply(context.applicationContext)
                else ItinvApps.reapply(context.applicationContext)
            } finally { pending.finish() }
        }.start()
    }
}
