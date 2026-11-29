package com.mdmesh.agent.service

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.mdmesh.core.capability.CapabilitySource
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.config.ServerConfigStore
import com.mdmesh.core.config.ServerUrls
import com.mdmesh.core.net.ReplySignatureInterceptor
import com.mdmesh.core.store.AgentDataStores
import com.mdmesh.core.sync.CheckInWorker
import com.mdmesh.core.sync.HardwareIdSource
import com.mdmesh.proto.AgentEnrollRequest
import com.mdmesh.proto.AgentEnrollResponse
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ProtocolJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/*
 * IT Inventory addition: move this device to another IT Inventory server without a factory reset.
 *
 * itinv.server.move {server, token_enc -> token}: only the current server can send it (its check-in answers are
 * signed with this device's secret). The agent first enrols on the new server with the enrolment code made there
 * (that answer must be signed with the code, so it really is that server); if that fails nothing changes and the
 * command fails with the reason. If it works, the result goes back to the current server at once (which then stops
 * managing the device), and a minute later [MoveWorker] switches the agent over: new address, new identity, the old
 * server's other addresses forgotten.
 */

@Serializable
data class ServerMove(val server: String = "", val token: String = "")

class ItinvServerMoveHandler(
    private val context: Context,
    private val capabilities: CapabilitySource,
    private val hardwareId: HardwareIdSource,
) : CommandHandler {
    override val type: String = "itinv.server.move"

    override suspend fun handle(command: CommandEnvelope): CommandResult {
        val p = command.payload?.let { runCatching { ProtocolJson.json.decodeFromJsonElement(ServerMove.serializer(), it) }.getOrNull() }
            ?: return CommandResults.failed(command, "bad payload")
        val base = ServerUrls.normalize(p.server.trim())
        if (base == null || !base.startsWith("https://")) return CommandResults.failed(command, "the new server's address must start with https://")
        if (p.token.isBlank()) return CommandResults.failed(command, "no enrolment code")
        if (base.equals(ServerConfigStore(context).baseUrl(), ignoreCase = true)) return CommandResults.failed(command, "already on that server")
        val enrolled = runCatching { withContext(Dispatchers.IO) { enroll(base, p.token.trim()) } }.getOrElse {
            return CommandResults.failed(command, "the new server did not take this device: ${it.message ?: it.javaClass.simpleName}")
        }
        val secret = enrolled.deviceSecret ?: return CommandResults.failed(command, "the new server sent no device secret")
        MoveWorker.save(context, base, enrolled.deviceId, secret)
        // report this result to the current server now (it stops managing the device), then switch
        CheckInWorker.scheduleAfterCurrent(context)
        MoveWorker.schedule(context)
        return CommandResults.done(command, "Enrolled on ${base.substringAfter("://").substringBefore('/')}; switching over now")
    }

    private fun enroll(base: String, token: String): AgentEnrollResponse {
        val matrix = capabilities.matrix(deviceId = "")
        val req = AgentEnrollRequest(
            enrollToken = token,
            agent = matrix.agent,
            device = matrix.device,
            capabilities = matrix.capabilities,
            hardwareId = runCatching { hardwareId.get() }.getOrNull(),
        )
        val body = ProtocolJson.json.encodeToString(AgentEnrollRequest.serializer(), req)
        // its own client: no current-server address rewriting; the answer must be signed with the enrolment code
        val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(ReplySignatureInterceptor())
            .build()
        val call = Request.Builder().url("$base$ENROLL_PATH")
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(call).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val root = runCatching { ProtocolJson.json.parseToJsonElement(text).jsonObject }
                .getOrElse { error("not an IT Inventory server (HTTP ${resp.code})") }
            val status = root["status"]?.jsonPrimitive?.contentOrNull
            val data = root["data"]?.takeIf { it is JsonObject }
            if (status != "OK" || data == null) error(root["message"]?.jsonPrimitive?.contentOrNull ?: "refused")
            return ProtocolJson.json.decodeFromJsonElement(AgentEnrollResponse.serializer(), data)
        }
    }

    private companion object { const val ENROLL_PATH = "/rest/public/agent/v1/enroll" }
}

/** Switches the agent to the new server a minute after the move was accepted (the old server has heard by then). */
class MoveWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val prefs = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val server = prefs.getString(K_SERVER, null)
        val id = prefs.getString(K_ID, null)
        val secret = prefs.getString(K_SECRET, null)
        if (server.isNullOrEmpty() || id.isNullOrEmpty() || secret.isNullOrEmpty()) return Result.success()
        val config = ServerConfigStore(ctx)
        if (!config.save(server)) return Result.retry()
        config.saveFallbacks(emptyList())
        AgentDataStores.stores(ctx).deviceIdStore().saveCredentials(id, secret)
        prefs.edit().clear().commit()
        Log.i(TAG, "moved to ${server.substringAfter("://").substringBefore('/')}")
        CheckInWorker.scheduleAfterCurrent(ctx)
        runCatching { CheckInService.start(ctx) }
        return Result.success()
    }

    companion object {
        private const val FILE = "itinv_move"
        private const val K_SERVER = "server"
        private const val K_ID = "id"
        private const val K_SECRET = "secret"
        private const val TAG = "ItinvMove"
        private const val WORK = "itinv-server-move"

        fun save(context: Context, server: String, id: String, secret: String) {
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                .putString(K_SERVER, server).putString(K_ID, id).putString(K_SECRET, secret).commit()
        }

        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<MoveWorker>().setInitialDelay(45, TimeUnit.SECONDS).build(),
            )
        }
    }
}
