package com.mdmesh.agent.remote

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import com.mdmesh.agent.R
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ProtocolJson
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/*
 * IT Inventory addition: remote assistance, screen view (step 1).
 *
 * itinv.remote.start {session, url, token_enc→token, maxSize?, fps?, bitrate?}: asks Android for screen capture
 * (RemoteConsentActivity; on a device prepared over USB Android does not ask), then RemoteCaptureService encodes the
 * screen as H.264 and streams it over a WebSocket to the inventory's relay (url, Bearer token), which passes it to the
 * technician's browser. The person always sees a notification with Stop. itinv.remote.stop ends it.
 *
 * Frames to the viewer (binary): 1 byte type (1 = key frame with the codec setup in front, 2 = frame) + 8 bytes
 * presentation time (µs, big-endian) + H.264 Annex-B data. Text to the viewer: {"t":"info","w","h","control"} (again
 * whenever the picture size changes), {"t":"dping","c"} (echo it as {"t":"dpong","c"}), {"t":"stat",...} every 2 s.
 * From the viewer (text): {"t":"key"} asks for a key frame, {"t":"stop"} ends the session, input (see sendInput),
 * {"t":"wake"} turns the screen on (and opens a lock screen that has no PIN). {"t":"screen","on","locked","secure"} to
 * the viewer whenever the screen goes off, comes on or is unlocked.
 *
 * Latency first: the phone measures how long its frames wait (send queue + ping echo) and adapts the bitrate, and
 * between quality steps the picture size and frame rate; frames that would arrive late are skipped, never queued.
 * maxSize / fps / bitrate from the server are upper limits.
 */

@Serializable
data class RemoteStart(
    val session: String = "",
    val url: String = "",
    val token: String = "",
    val maxSize: Int = 1280,
    val fps: Int = 15,
    val bitrate: Int = 1_500_000,
    /** ICE servers (JSON) when a direct connection (WebRTC) may be tried; null = through the relay only. */
    val ice: String? = null,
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
        // asleep: Android would hold the screen-sharing step back until someone wakes the device
        if (!RemoteScreen.isOn(context)) {
            RemoteScreen.wake(context)
            for (i in 0 until WAKE_STEPS) { delay(WAKE_WAIT_MS); if (RemoteScreen.isOn(context)) break }
            delay(WAKE_WAIT_MS)
            Log.i(RemoteSessions.TAG, "woken: ${RemoteScreen.isOn(context)}")
        }
        context.startActivity(
            Intent(context, RemoteConsentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS),
        )
        CommandResults.done(command, "screen sharing requested")
    }.getOrElse { CommandResults.failed(command, it.message ?: "remote start failed") }

    private companion object {
        const val WAKE_WAIT_MS = 300L
        const val WAKE_STEPS = 10
    }
}

/** The device's screen: on or off, locked or not, and waking it. */
object RemoteScreen {
    fun isOn(context: Context): Boolean = context.getSystemService(PowerManager::class.java)?.isInteractive != false
    fun isLocked(context: Context): Boolean = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
    /** Locked with a PIN, pattern or password: only the person (or a reset) can open it. */
    fun isSecure(context: Context): Boolean = context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    /** Turn the screen on now, for at least [WAKE_MS]. */
    @Suppress("DEPRECATION")
    fun wake(context: Context) {
        runCatching {
            context.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE, "itinv:wake")
                .acquire(WAKE_MS)
        }.onFailure { Log.w(RemoteSessions.TAG, "wake", it) }
        // newer Android ignores a wake lock without the turn-screen-on permission; an activity that declares it works
        if (!isOn(context)) {
            runCatching {
                context.startActivity(
                    Intent(context, RemoteWakeActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS),
                )
            }.onFailure { Log.w(RemoteSessions.TAG, "wake screen", it) }
        }
    }

    private const val WAKE_MS = 15_000L
}

/** Turns the screen on (declared in the manifest: showWhenLocked, turnScreenOn) and closes. Shows nothing of its own. */
class RemoteWakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLock(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Handler(Looper.getMainLooper()).postDelayed({ if (!isFinishing) finish() }, 2_500L)
    }
}

/** Opens a lock screen that has no PIN (Android shows the PIN screen when there is one). Shows nothing of its own. */
class RemoteUnlockActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLock(this)
        val km = getSystemService(KeyguardManager::class.java)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || km == null || !km.isKeyguardLocked) { finish(); return }
        km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() { finish() }
            override fun onDismissCancelled() { finish() }
            override fun onDismissError() { finish() }
        })
        Handler(Looper.getMainLooper()).postDelayed({ if (!isFinishing) finish() }, 8_000L)
    }
}

/** This activity may appear over the lock screen and turns the screen on. */
private fun showOverLock(a: Activity) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
        a.setShowWhenLocked(true)
        a.setTurnScreenOn(true)
    } else {
        @Suppress("DEPRECATION")
        a.window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
    }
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
        showOverLock(this)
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
    @Volatile private var codec: MediaCodec? = null
    private var surface: Surface? = null
    @Volatile private var socket: WebSocket? = null
    private var worker: HandlerThread? = null
    @Volatile private var running = false
    private var csd: ByteArray? = null
    private val main = Handler(Looper.getMainLooper())

    // screen + current quality step (see LEVELS)
    private var screenW = 0
    private var screenH = 0
    private var dpi = 0
    private var caps = RemoteStart()
    @Volatile private var w = 0
    @Volatile private var h = 0
    @Volatile private var level = START_LEVEL
    private var bitrate = START_BITRATE

    // link measurement: the phone sends {"t":"dping","c":ms} every half second, the viewer echoes {"t":"dpong","c":ms}.
    // The echo waits behind any video still queued, so its round trip is the delay the technician sees.
    private val lock = Any()
    private val pings = ArrayDeque<Long>()
    @Volatile private var viewer = false
    private var rtt = -1L
    private var baseCur = Long.MAX_VALUE
    private var basePrev = Long.MAX_VALUE
    private var baseAt = 0L

    // adaptation state (drain thread only)
    // direct connection (WebRTC, ItinvRtc.kt): made on the browser's first offer
    @Volatile private var rtc: RtcLink? = null
    private var screenLock: PowerManager.WakeLock? = null
    private var screenReceiver: BroadcastReceiver? = null
    @Volatile private var rtcWanted = false
    private var rtcActive = false

    @Volatile private var keyWanted = false
    private var lastKeyAsk = 0L
    private var needKey = false
    private var keyAsked = false
    private var sentBytes = 0L
    private var dropped = 0
    private var lastDown = 0L
    private var lastUp = 0L
    private var atFloor = 0
    private var goodSince = 0L
    private var holdUntil = 0L
    private var keyLeft = 0L          // bytes of the last key frame that may still be waiting to go (a burst, not congestion)
    private var lastKeySize = 0L
    private var lastPongAt = 0L
    private var stalled = false
    private var lastLevelAt = 0L
    private var nextTick = 0L
    private var nextStat = 0L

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
        caps = s
        keepScreenOn()
        watchScreen()
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(code, data) ?: error("no projection")
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopAll("capture ended") }
        }, main)

        val wm = getSystemService(WindowManager::class.java)
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels; screenH = dm.heightPixels; dpi = dm.densityDpi

        level = START_LEVEL
        bitrate = START_BITRATE.coerceIn(LEVELS[level].min, capBitrate(LEVELS[level]))
        val (ww, hh) = sizeFor(LEVELS[level])
        val (enc, surf) = makeEncoder(ww, hh, levelFps(LEVELS[level]), bitrate)
        codec = enc; surface = surf; w = ww; h = hh

        // a small socket send buffer: video waits in our queue (where we can see it and skip frames), not in the network stack
        val client = OkHttpClient.Builder()
            .socketFactory(SmallBufferSocketFactory())
            .pingInterval(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        socket = client.newWebSocket(
            Request.Builder().url(s.url).header("Authorization", "Bearer " + s.token).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(infoJson())
                    keyWanted = true
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val j = runCatching { JSONObject(text) }.getOrNull() ?: return
                    when (j.optString("t")) {
                        "dpong" -> onPong(j.optLong("c", -1))
                        "rtc-offer", "rtc-ice" -> { seen(); rtcLink()?.handle(j) }
                        "live" -> seen()
                        // a key frame (the viewer joined, or it lost its place): the screen info goes with it
                        "key" -> { seen(); webSocket.send(infoJson()); keyWanted = true }
                        "stop" -> main.post { stopAll("stopped by IT") }
                        // the technician's input: performed by IT Inventory Remote Support (accessibility service)
                        "wake" -> { seen(); main.post { wakeScreen() } }
                        in INPUT_TYPES -> { seen(); input(text) }
                    }
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { main.post { stopAll("closed") } }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.w(RemoteSessions.TAG, "relay connection failed", t)
                    main.post { stopAll("connection lost") }
                }
            },
        )

        display = mp.createVirtualDisplay("itinv-remote", ww, hh, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surf, null, null)

        val t = HandlerThread("itinv-remote-enc").also { it.start() }
        worker = t
        Handler(t.looper).post { drain() }
        main.postDelayed({ stopAll("time limit") }, MAX_SESSION_MS)
    }

    private fun infoJson(): String =
        JSONObject().put("t", "info").put("w", w).put("h", h).put("control", assistReady()).put("rtc", caps.ice != null)
            .put("on", RemoteScreen.isOn(this)).put("locked", RemoteScreen.isLocked(this)).put("secure", RemoteScreen.isSecure(this)).toString()

    private fun sendScreen() {
        socket?.send(
            JSONObject().put("t", "screen").put("on", RemoteScreen.isOn(this))
                .put("locked", RemoteScreen.isLocked(this)).put("secure", RemoteScreen.isSecure(this)).toString(),
        )
    }

    /** Tell the viewer when the screen goes off, comes on or is unlocked. */
    private fun watchScreen() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { sendScreen() }
        }
        registerReceiver(
            r,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT)
            },
        )
        screenReceiver = r
    }

    /** The technician's Wake: screen on, and a lock screen without a PIN is opened (main thread). */
    private fun wakeScreen() {
        if (!running) return
        Log.i(RemoteSessions.TAG, "wake")
        // a held wake lock does not turn the screen on again: take it anew
        runCatching { screenLock?.takeIf { it.isHeld }?.release() }
        keepScreenOn()
        RemoteScreen.wake(this)
        keyWanted = true
        main.postDelayed({
            if (running && RemoteScreen.isLocked(this) && !RemoteScreen.isSecure(this)) {
                runCatching {
                    startActivity(
                        Intent(this, RemoteUnlockActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS),
                    )
                }.onFailure { Log.w(RemoteSessions.TAG, "unlock", it) }
            }
            sendScreen()
        }, 500L)
    }

    /** A tap or key: with the screen off it wakes the device (and does nothing else), like its power button. */
    private fun input(text: String) {
        if (!RemoteScreen.isOn(this)) main.post { wakeScreen() } else sendInput(text)
    }

    /** The direct link, made on first use (only when the server allows it). */
    @Synchronized
    private fun rtcLink(): RtcLink? {
        rtc?.let { return it }
        val ice = caps.ice ?: return null
        if (!running) return null
        val (rw, rh) = sizeFor(LEVELS[0])
        return runCatching {
            RtcLink(
                this, ice, rw, rh, levelFps(LEVELS[0]), capBitrate(LEVELS[0]),
                signal = { m -> socket?.send(m) },
                input = { m -> onDirectInput(m) },
                onUp = { up -> rtcWanted = up },
            )
        }.onFailure { Log.w(RemoteSessions.TAG, "direct link not available", it) }.getOrNull().also { rtc = it }
    }

    private fun onDirectInput(text: String) {
        val t = runCatching { JSONObject(text).optString("t") }.getOrDefault("")
        if (t == "wake") main.post { wakeScreen() } else if (t in INPUT_TYPES) input(text)
    }

    /** Point the screen mirror at the direct link or back at the relay encoder (drain thread). */
    private fun switchRtc(on: Boolean, now: Long) {
        val link = rtc
        if (on && link != null) {
            val (rw, rh) = sizeFor(LEVELS[0])
            runCatching { display?.resize(rw, rh, dpi); display?.surface = link.surface }
            rtcActive = true
            socket?.send("{\"t\":\"rtc-on\",\"w\":$rw,\"h\":$rh}")
        } else {
            runCatching { display?.resize(w, h, dpi); display?.surface = surface }
            rtcActive = false
            needKey = true; keyAsked = true; requestKey(now, force = true)
            holdUntil = now + 2000
            socket?.send("{\"t\":\"rtc-off\"}")
        }
        Log.i(RemoteSessions.TAG, if (rtcActive) "picture over the direct link" else "picture over the relay")
    }

    /**
     * The screen stays on for the whole session (and comes on now): the technician sees and works on it while the
     * person is away from the device. Released when the session ends; the device then sleeps as usual.
     */
    @Suppress("DEPRECATION")
    private fun keepScreenOn() {
        runCatching {
            val pm = getSystemService(android.os.PowerManager::class.java)
            screenLock = pm.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or android.os.PowerManager.ON_AFTER_RELEASE,
                "itinv:remote",
            ).apply { setReferenceCounted(false); acquire(MAX_SESSION_MS + 60_000L) }
        }.onFailure { Log.w(RemoteSessions.TAG, "keep screen on", it) }
    }

    /** The viewer is there: start measuring the link (before, pings would only pile up). */
    private fun seen() {
        if (viewer) return
        synchronized(lock) { pings.clear() }
        viewer = true
    }

    private fun onPong(c: Long) {
        if (c <= 0) return
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            while (pings.isNotEmpty() && pings.first() <= c) pings.removeFirst()
            val r = now - c
            if (r < 0) return
            rtt = r
            lastPongAt = now
            // the link's own delay: the lowest round trip of the last 10-20 s
            if (now - baseAt > BASE_WINDOW_MS) { basePrev = baseCur; baseCur = Long.MAX_VALUE; baseAt = now }
            if (r < baseCur) baseCur = r
        }
    }

    /** Current delay estimate (ms): the last round trip, or longer when the oldest ping is still unanswered. -1 = unknown. */
    private fun delay(now: Long): Long = synchronized(lock) {
        val waiting = pings.firstOrNull()?.let { now - it } ?: 0L
        if (rtt < 0) (if (waiting > 1000) waiting else -1L) else maxOf(rtt, waiting)
    }

    private fun base(): Long = synchronized(lock) { minOf(baseCur, basePrev).let { if (it == Long.MAX_VALUE) -1L else it } }

    private fun capBitrate(lv: Level) = minOf(lv.max, caps.bitrate.coerceIn(100_000, 4_000_000)).coerceAtLeast(lv.min)
    private fun levelFps(lv: Level) = minOf(lv.fps, caps.fps.coerceIn(2, 30))

    private fun sizeFor(lv: Level): Pair<Int, Int> {
        val long = minOf(lv.long, caps.maxSize.coerceIn(320, 1920))
        val scale = minOf(1.0, long.toDouble() / maxOf(screenW, screenH))
        // even, 16-aligned sizes suit every encoder
        return maxOf(16, ((screenW * scale).toInt() / 16) * 16) to maxOf(16, ((screenH * scale).toInt() / 16) * 16)
    }

    private fun makeEncoder(ww: Int, hh: Int, fps: Int, br: Int): Pair<MediaCodec, Surface> {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, ww, hh).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, br)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            // full pictures are big: only now and then, and whenever the viewer asks
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
            // a still screen: one refresh a second (sharpens it), nothing in between
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L)
            // the screen draws up to 60-120 times a second while scrolling: hand the encoder only what we can send
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surf = enc.createInputSurface()
        enc.start()
        return enc to surf
    }

    /** Move to another quality step: a new encoder at the new size; the screen mirror switches over to it. */
    private fun applyLevel(i: Int, now: Long) {
        val lv = LEVELS[i]
        val (ww, hh) = sizeFor(lv)
        val br = bitrate.coerceIn(lv.min, capBitrate(lv))
        val (enc, surf) = runCatching { makeEncoder(ww, hh, levelFps(lv), br) }.getOrElse {
            Log.w(RemoteSessions.TAG, "quality change failed", it); return
        }
        val old = codec; val oldSurf = surface
        if (!rtcActive) runCatching { display?.resize(ww, hh, dpi); display?.surface = surf }
        codec = enc; surface = surf; csd = null
        runCatching { old?.stop() }; runCatching { old?.release() }; runCatching { oldSurf?.release() }
        level = i; bitrate = br; w = ww; h = hh; lastLevelAt = now; keyLeft = 0
        needKey = false; keyAsked = false; atFloor = 0
        holdUntil = now + 2000; goodSince = now; lastDown = now; lastUp = now
        socket?.send(infoJson())
        Log.i(RemoteSessions.TAG, "quality step $i: ${ww}x$hh ${levelFps(lv)} fps ${br / 1000} kbit/s")
    }

    private fun setBitrate(br: Int) {
        if (br == bitrate) return
        bitrate = br
        runCatching { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, br) }) }
    }

    /**
     * Every half second: measure, then adapt. Like the established tools: back off fast when frames start to wait
     * (bitrate x0.75; at the step's floor, a smaller picture at fewer frames), creep back slowly when the link is clear
     * and the screen is actually using what it has (x1.1 a second; at the step's top, the next step up).
     */
    private fun control(now: Long) {
        val ws = socket ?: return
        if (viewer) { synchronized(lock) { pings.addLast(now); while (pings.size > 40) pings.removeFirst() }; ws.send("{\"t\":\"dping\",\"c\":$now}") }
        val q = ws.queueSize()
        val d = delay(now)
        val b = base()
        val used = sentBytes * 8 * 1000 / TICK_MS
        sentBytes = 0
        if (rtcActive) return                                             // WebRTC adapts by itself
        if (needKey && !keyAsked && q < RESUME_QUEUE) { keyAsked = true; requestKey(now, force = true) }

        if (now >= nextStat && viewer) {
            nextStat = now + 2000
            ws.send(JSONObject().put("t", "stat").put("d", d).put("kbps", bitrate / 1000).put("lv", level).put("lvs", LEVELS.size)
                .put("fps", levelFps(LEVELS[level])).put("w", w).put("h", h).put("drop", dropped).toString())
        }
        // the network stopped answering altogether (Wi-Fi gap): no bitrate can help, so change nothing; after it, wait
        // 2 s for the backlog of late answers to clear before judging the link again
        val pongAge = synchronized(lock) { if (lastPongAt == 0L) 0L else now - lastPongAt }
        if (d > STALL_MS && pongAge > 2000) { stalled = true; goodSince = now; return }
        if (stalled) { stalled = false; holdUntil = now + 2000 }
        if (now < holdUntil) return

        // video waiting to go, in ms of the current bitrate, leaving out a key frame that just went in (a burst)
        keyLeft = minOf(keyLeft, q)
        val qMs = maxOf(0L, q - keyLeft) * 8000 / maxOf(bitrate, 1)
        val extra = if (d >= 0 && b >= 0) d - b else 0L
        val congested = qMs > QUEUE_MS || extra > maxOf(150L, b / 2)
        val clear = qMs < 100 && extra < 60
        val lv = LEVELS[level]
        if (congested) {
            goodSince = now
            if (now - lastDown < 600) return
            lastDown = now
            if (bitrate <= lv.min) {
                if (++atFloor >= 2 && level < LEVELS.size - 1 && now - lastLevelAt > 4000) applyLevel(level + 1, now)
            } else {
                setBitrate(maxOf(lv.min, (bitrate * 0.75).toInt()))
            }
            return
        }
        atFloor = 0
        if (!clear) { goodSince = now; return }
        // only raise when the screen is moving enough to use it (a still screen tells nothing about the link)
        val busy = used > bitrate / 2
        if (!busy || now - lastDown < 3000 || now - lastUp < 1000) return
        lastUp = now
        val top = capBitrate(lv)
        if (bitrate < top) setBitrate(minOf(top, (bitrate * 1.1).toInt()))
        else if (level > 0 && now - goodSince > 6000) applyLevel(level - 1, now)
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
    }

    /** At most one key frame a second (each is many times bigger than a normal frame). */
    private fun requestKey(now: Long, force: Boolean = false) {
        if (!force && now - lastKeyAsk < 1000) return
        lastKeyAsk = now
        runCatching { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val now = SystemClock.elapsedRealtime()
            if (now >= nextTick) { nextTick = now + TICK_MS; runCatching { control(now) }.onFailure { Log.w(RemoteSessions.TAG, "control", it) } }
            if (keyWanted) { keyWanted = false; requestKey(now) }
            if (rtcWanted != rtcActive) switchRtc(rtcWanted, now)
            val enc = codec ?: break
            val idx = runCatching { enc.dequeueOutputBuffer(info, 20_000) }.getOrDefault(-1)
            if (idx < 0) continue
            val buf: ByteBuffer? = runCatching { enc.getOutputBuffer(idx) }.getOrNull()
            if (buf == null) { runCatching { enc.releaseOutputBuffer(idx, false) }; continue }
            val bytes = ByteArray(info.size)
            buf.position(info.offset); buf.limit(info.offset + info.size); buf.get(bytes)
            runCatching { enc.releaseOutputBuffer(idx, false) }
            if (enc !== codec || rtcActive) continue                      // the old encoder's last frames; the direct link has the picture
            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            if (config) { csd = bytes; continue }                         // sent in front of each key frame
            val ws = socket ?: continue
            val q = ws.queueSize()
            if (key) { needKey = false; keyAsked = false }
            else if (needKey || q > maxOf(HARD_QUEUE, lastKeySize * 2)) {
                // the link is behind: skip frames (they would only arrive late) until a fresh key frame fits
                if (!needKey) { needKey = true; keyAsked = false }
                dropped++
                if (!keyAsked && q < RESUME_QUEUE) { keyAsked = true; requestKey(now, force = true) }
                continue
            }
            val payload = if (key && csd != null) csd!! + bytes else bytes
            send(if (key) 1 else 2, info.presentationTimeUs, payload)
            sentBytes += payload.size
            if (key) { keyLeft = payload.size.toLong(); lastKeySize = keyLeft }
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
        worker?.quitSafely(); worker = null
        rtc?.close(); rtc = null
        val c = codec; codec = null
        runCatching { c?.stop() }
        runCatching { c?.release() }
        runCatching { surface?.release() }
        surface = null
        runCatching { screenLock?.takeIf { it.isHeld }?.release() }
        screenLock = null
        screenReceiver?.let { r -> runCatching { unregisterReceiver(r) } }
        screenReceiver = null
        runCatching { projection?.stop() }
        projection = null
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

    /** A quality step: longest picture side, frames a second, bitrate range. */
    private data class Level(val long: Int, val fps: Int, val min: Int, val max: Int)

    /** Sockets with a small send buffer (64 KB) and no Nagle delay. */
    private class SmallBufferSocketFactory(private val d: SocketFactory = SocketFactory.getDefault()) : SocketFactory() {
        private fun Socket.tune(): Socket = apply { runCatching { sendBufferSize = SNDBUF; tcpNoDelay = true } }
        override fun createSocket(): Socket = d.createSocket().tune()
        override fun createSocket(host: String?, port: Int): Socket = d.createSocket(host, port).tune()
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            d.createSocket(host, port, localHost, localPort).tune()
        override fun createSocket(host: InetAddress?, port: Int): Socket = d.createSocket(host, port).tune()
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            d.createSocket(address, port, localAddress, localPort).tune()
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
        private const val MAX_SESSION_MS = 30 * 60 * 1000L
        private val INPUT_TYPES = setOf("tap", "long", "swipe", "in", "text", "enter")

        // quality steps, best first: sharp text when the link allows, still usable on a poor one
        private val LEVELS = listOf(
            Level(1280, 15, 300_000, 1_500_000),
            Level(960, 10, 150_000, 700_000),
            Level(720, 6, 80_000, 350_000),
            Level(540, 3, 40_000, 160_000),
        )
        private const val START_LEVEL = 1
        private const val START_BITRATE = 400_000

        private const val TICK_MS = 500L
        private const val BASE_WINDOW_MS = 10_000L
        private const val SNDBUF = 64 * 1024
        private const val QUEUE_MS = 400L                // frames wait longer than this to go: lower the bitrate
        private const val STALL_MS = 2500L               // no answer at all for this long: the network paused
        private const val HARD_QUEUE = 128L * 1024       // too far behind: skip frames until a key frame
        private const val RESUME_QUEUE = 16L * 1024      // caught up: ask for that key frame
    }
}
