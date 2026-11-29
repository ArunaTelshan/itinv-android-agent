package com.mdmesh.agent.remote

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import com.mdmesh.agent.R
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/*
 * IT Inventory addition: remote assistance, screen view (step 1).
 *
 * itinv.remote.start {session, url, token_enc→token, maxSize?, fps?, bitrate?}: asks Android for screen capture
 * (RemoteConsentActivity; on a device prepared over USB Android does not ask), then RemoteCaptureService encodes the
 * screen as H.264 and streams it over a WebSocket to the inventory's relay (url, Bearer token), which passes it to the
 * technician's browser. The person always sees a notification with Stop. itinv.remote.stop ends it.
 *
 * Frames to the viewer (binary): 1 byte type (0 = codec config, 1 = key frame, 2 = frame) + 8 bytes presentation time
 * (µs, big-endian) + H.264 Annex-B data. Text: {"t":"info","w":..,"h":..}. From the viewer (text): {"t":"key"} asks
 * for a key frame, {"t":"stop"} ends the session.
 */

@Serializable
data class RemoteStart(
    val session: String = "",
    val url: String = "",
    val token: String = "",
    val maxSize: Int = 1280,
    val fps: Int = 12,
    val bitrate: Int = 1_000_000,
)

object RemoteSessions {
    @Volatile var pending: RemoteStart? = null
    const val TAG = "ItinvRemote"
}

class ItinvRemoteStartHandler(private val context: Context) : CommandHandler {
    override val type: String = "itinv.remote.start"

    override suspend fun handle(command: CommandEnvelope): CommandResult = runCatching {
        val p = command.payload?.let { ProtocolJson.json.decodeFromJsonElement(RemoteStart.serializer(), it) }
            ?: return CommandResults.failed(command, "bad payload")
        if (!p.url.startsWith("wss://") || p.token.isEmpty() || !p.session.matches(Regex("^[0-9a-f]{32}$"))) {
            return CommandResults.failed(command, "bad session")
        }
        RemoteSessions.pending = p
        context.startActivity(
            Intent(context, RemoteConsentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS),
        )
        CommandResults.done(command, "screen sharing requested")
    }.getOrElse { CommandResults.failed(command, it.message ?: "remote start failed") }
}

class ItinvRemoteStopHandler(private val context: Context) : CommandHandler {
    override val type: String = "itinv.remote.stop"
    override suspend fun handle(command: CommandEnvelope): CommandResult {
        context.startService(Intent(context, RemoteCaptureService::class.java).setAction(RemoteCaptureService.ACTION_STOP))
        return CommandResults.done(command, "stopped")
    }
}

/** Asks Android for screen capture, hands the grant to the service, and closes. Shows nothing of its own. */
class RemoteConsentActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ && resultCode == RESULT_OK && data != null && RemoteSessions.pending != null) {
            val i = Intent(this, RemoteCaptureService::class.java)
                .putExtra(RemoteCaptureService.EXTRA_CODE, resultCode)
                .putExtra(RemoteCaptureService.EXTRA_DATA, data)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
        } else {
            Log.w(RemoteSessions.TAG, "screen sharing not allowed on the device")
            RemoteSessions.pending = null
        }
        finish()
    }

    private companion object { const val REQ = 4711 }
}

class RemoteCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var socket: WebSocket? = null
    private var worker: HandlerThread? = null
    @Volatile private var running = false
    private var csd: ByteArray? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopAll("stopped"); return START_NOT_STICKY }
        val s = RemoteSessions.pending
        RemoteSessions.pending = null
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        if (s == null || data == null || running) { if (!running) stopSelf(); return START_NOT_STICKY }
        // Android 14: the foreground service (type mediaProjection) must run before the projection is taken
        val n = notification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NOTE_ID, n)
        runCatching { start(s, code, data) }.onFailure { Log.w(RemoteSessions.TAG, "remote start failed", it); stopAll("failed") }
        return START_NOT_STICKY
    }

    private fun start(s: RemoteStart, code: Int, data: Intent) {
        running = true
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(code, data) ?: error("no projection")
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopAll("capture ended") }
        }, main)

        // size: the screen scaled down so its longer side is at most maxSize, even numbers (16-aligned for encoders)
        val wm = getSystemService(WindowManager::class.java)
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        val scale = minOf(1.0, s.maxSize.toDouble() / maxOf(dm.widthPixels, dm.heightPixels))
        val w = ((dm.widthPixels * scale).toInt() / 16) * 16
        val h = ((dm.heightPixels * scale).toInt() / 16) * 16

        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, s.bitrate.coerceIn(200_000, 4_000_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, s.fps.coerceIn(2, 30))
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 250_000L)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = enc.createInputSurface()
        enc.start()
        codec = enc

        val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
        socket = client.newWebSocket(
            Request.Builder().url(s.url).header("Authorization", "Bearer " + s.token).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(JSONObject().put("t", "info").put("w", w).put("h", h).put("control", assistReady()).toString())
                    keyFrame()
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val t = runCatching { JSONObject(text).optString("t") }.getOrDefault("")
                    when (t) {
                        // a viewer that joins after the device asks for a key frame: it gets the screen info again too
                        "key" -> { webSocket.send(JSONObject().put("t", "info").put("w", w).put("h", h).put("control", assistReady()).toString()); keyFrame() }
                        "stop" -> main.post { stopAll("stopped by IT") }
                        // the technician's input: performed by IT Inventory Remote Support (accessibility service)
                        "tap", "long", "swipe", "in", "text", "enter" -> sendInput(text)
                    }
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { main.post { stopAll("closed") } }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.w(RemoteSessions.TAG, "relay connection failed", t)
                    main.post { stopAll("connection lost") }
                }
            },
        )

        display = mp.createVirtualDisplay("itinv-remote", w, h, dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)

        val t = HandlerThread("itinv-remote-enc").also { it.start() }
        worker = t
        Handler(t.looper).post { drain(enc) }
        main.postDelayed({ stopAll("time limit") }, MAX_SESSION_MS)
    }

    /** IT Inventory Remote Support is installed and switched on (Settings -> Accessibility). */
    private fun assistReady(): Boolean = runCatching {
        android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty().contains("$ASSIST_PKG/")
    }.getOrDefault(false)

    private fun sendInput(json: String) {
        // "in" is a key ({"t":"in","k":"back"}): the Remote Support app calls it "key"
        val payload = if (json.contains("\"t\":\"in\"")) json.replace("\"t\":\"in\"", "\"t\":\"key\"") else json
        // foreground: delivered at once (a background broadcast waits about half a second)
        sendBroadcast(Intent(ASSIST_ACTION).setPackage(ASSIST_PKG).putExtra("json", payload).addFlags(Intent.FLAG_RECEIVER_FOREGROUND), ASSIST_PERMISSION)
        Log.i(RemoteSessions.TAG, "input -> Remote Support: ${payload.take(60)}")
    }

    private fun keyFrame() {
        runCatching { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    private fun drain(enc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val idx = runCatching { enc.dequeueOutputBuffer(info, 20_000) }.getOrDefault(-1)
            if (idx < 0) continue
            val buf: ByteBuffer? = enc.getOutputBuffer(idx)
            if (buf == null) { enc.releaseOutputBuffer(idx, false); continue }
            val bytes = ByteArray(info.size)
            buf.position(info.offset); buf.limit(info.offset + info.size); buf.get(bytes)
            enc.releaseOutputBuffer(idx, false)
            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            if (config) { csd = bytes; send(0, info.presentationTimeUs, bytes); continue }
            val ws = socket ?: continue
            // a slow link: skip frames until a key frame (never let the queue grow)
            if (ws.queueSize() > MAX_QUEUE && !key) continue
            val payload = if (key && csd != null) csd!! + bytes else bytes
            send(if (key) 1 else 2, info.presentationTimeUs, payload)
        }
    }

    private fun send(type: Int, pts: Long, data: ByteArray) {
        val ws = socket ?: return
        val b = ByteBuffer.allocate(9 + data.size)
        b.put(type.toByte()); b.putLong(pts); b.put(data)
        ws.send(b.array().toByteString())
    }

    private fun stopAll(why: String) {
        if (!running && projection == null) { stopSelf(); return }
        Log.i(RemoteSessions.TAG, "remote session ends: $why")
        running = false
        runCatching { socket?.close(1000, why) }
        socket = null
        runCatching { display?.release() }
        display = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { projection?.stop() }
        projection = null
        worker?.quitSafely(); worker = null
        main.removeCallbacksAndMessages(null)
        @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() { if (running) stopAll("service ended"); super.onDestroy() }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Remote support", NotificationManager.IMPORTANCE_HIGH))
        }
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RemoteCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_stat_mdmesh)
            .setContentTitle("Your IT team is viewing this screen")
            .setContentText("Tap Stop to end it.")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.itinventory.agent.remote.STOP"
        private const val ASSIST_PKG = "com.itinventory.assist"
        private const val ASSIST_ACTION = "com.itinventory.assist.INPUT"
        private const val ASSIST_PERMISSION = "com.itinventory.permission.REMOTE_INPUT"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "itinv_remote"
        private const val NOTE_ID = 7311
        private const val MAX_QUEUE = 1_500_000L
        private const val MAX_SESSION_MS = 30 * 60 * 1000L
    }
}
