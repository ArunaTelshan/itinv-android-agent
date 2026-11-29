package com.mdmesh.agent.remote

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.Executors

/*
 * IT Inventory addition: remote assistance over a direct connection (WebRTC).
 *
 * The technician's browser offers a connection through the session's relay socket ({"t":"rtc-offer"} / "rtc-ice");
 * this side answers ("rtc-answer" / "rtc-ice"). When the direct link is up, the screen mirror is switched from the
 * relay encoder to [surface] and WebRTC carries the picture (UDP, its own congestion control, TURN when the network
 * needs it); the browser's taps come over the "in" data channel. When the link drops, the relay takes over again.
 * Media is encrypted end to end (DTLS-SRTP); the relay and any TURN server only see ciphertext.
 */
internal class RtcLink(
    context: Context,
    iceJson: String,
    width: Int,
    height: Int,
    private val fps: Int,
    private val maxBitrate: Int,
    private val signal: (String) -> Unit,
    private val input: (String) -> Unit,
    private val onUp: (Boolean) -> Unit,
) {
    private val ice = parseIce(iceJson)
    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val egl: EglBase
    private val factory: PeerConnectionFactory
    private val helper: SurfaceTextureHelper
    private val source: VideoSource
    private val track: VideoTrack

    /** The screen mirror draws here while the direct link is up. */
    val surface: Surface

    private var pc: PeerConnection? = null
    private val pending = mutableListOf<IceCandidate>()
    private var remoteSet = false
    @Volatile private var closed = false

    init {
        initOnce(context)
        egl = EglBase.create()
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, false))
            .createPeerConnectionFactory()
        helper = SurfaceTextureHelper.create("itinv-rtc", egl.eglBaseContext)
        helper.setTextureSize(width, height)
        source = factory.createVideoSource(true)          // a screen: sharp text over smooth motion
        source.adaptOutputFormat(width, height, fps)
        surface = Surface(helper.surfaceTexture)
        source.capturerObserver.onCapturerStarted(true)
        helper.startListening { frame -> source.capturerObserver.onFrameCaptured(frame) }
        track = factory.createVideoTrack("screen", source)
    }

    /** A signalling message from the browser (through the relay). */
    fun handle(j: JSONObject) {
        if (closed) return
        exec.execute {
            runCatching {
                when (j.optString("t")) {
                    "rtc-offer" -> offer(j.optString("sdp"))
                    "rtc-ice" -> {
                        val c = j.optJSONObject("c") ?: return@runCatching
                        val cand = IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex"), c.optString("candidate"))
                        if (remoteSet) pc?.addIceCandidate(cand) else pending.add(cand)
                    }
                }
            }.onFailure { Log.w(RemoteSessions.TAG, "rtc signalling", it) }
        }
    }

    private fun offer(sdp: String) {
        if (sdp.isEmpty() || sdp.length > 64_000) return
        pc?.dispose(); pc = null; remoteSet = false
        val cfg = PeerConnection.RTCConfiguration(ice).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val p = factory.createPeerConnection(cfg, observer) ?: return
        pc = p
        p.setRemoteDescription(object : Sdp() {
            override fun onSetSuccess() { exec.execute { if (pc === p) answer(p) } }
        }, SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    private fun answer(p: PeerConnection) {
        remoteSet = true
        // the browser offered to receive video: our screen track goes on that line
        val sender = p.addTrack(track, listOf("screen"))
        runCatching {
            val prm = sender.parameters
            // a screen: keep the picture size (text stays readable), drop frames when the link is short
            prm.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            prm.encodings.forEach { it.maxBitrateBps = maxBitrate; it.maxFramerate = fps }
            sender.setParameters(prm)
        }
        p.createAnswer(object : Sdp() {
            override fun onCreateSuccess(d: SessionDescription) {
                p.setLocalDescription(object : Sdp() {
                    override fun onSetSuccess() { signal(JSONObject().put("t", "rtc-answer").put("sdp", d.description).toString()) }
                }, d)
            }
        }, MediaConstraints())
        pending.forEach { p.addIceCandidate(it) }
        pending.clear()
    }

    private val observer = object : PeerConnection.Observer {
        override fun onIceCandidate(c: IceCandidate) {
            signal(JSONObject().put("t", "rtc-ice").put("c", JSONObject().put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex).put("candidate", c.sdp)).toString())
        }
        override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
            Log.i(RemoteSessions.TAG, "direct link: $s")
            when (s) {
                PeerConnection.PeerConnectionState.CONNECTED -> onUp(true)
                PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.CLOSED -> onUp(false)
                // often only a moment (Wi-Fi roaming): give it 3 s before the relay takes over
                PeerConnection.PeerConnectionState.DISCONNECTED -> main.postDelayed({
                    if (!closed && pc?.connectionState() != PeerConnection.PeerConnectionState.CONNECTED) onUp(false)
                }, 3000)
                else -> {}
            }
        }
        override fun onDataChannel(dc: DataChannel) {
            dc.registerObserver(object : DataChannel.Observer {
                override fun onMessage(b: DataChannel.Buffer) {
                    if (b.binary || b.data.remaining() > 8192) return
                    val bytes = ByteArray(b.data.remaining()); b.data.get(bytes)
                    input(String(bytes, Charsets.UTF_8))
                }
                override fun onBufferedAmountChange(previous: Long) {}
                override fun onStateChange() {}
            })
        }
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onRenegotiationNeeded() {}
    }

    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        exec.execute {
            runCatching { pc?.dispose() }
            pc = null
            runCatching { helper.stopListening() }
            runCatching { source.capturerObserver.onCapturerStopped() }
            runCatching { track.dispose() }
            runCatching { source.dispose() }
            runCatching { helper.dispose() }
            runCatching { surface.release() }
            runCatching { factory.dispose() }
            runCatching { egl.release() }
        }
        exec.shutdown()
    }

    private abstract class Sdp : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) { Log.w(RemoteSessions.TAG, "rtc sdp: $e") }
        override fun onSetFailure(e: String?) { Log.w(RemoteSessions.TAG, "rtc sdp: $e") }
    }

    companion object {
        @Volatile private var inited = false

        private fun initOnce(ctx: Context) {
            if (inited) return
            synchronized(this) {
                if (!inited) {
                    PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext).createInitializationOptions())
                    inited = true
                }
            }
        }

        /** The server's ICE servers (RTCPeerConnection iceServers JSON). */
        fun parseIce(json: String): List<PeerConnection.IceServer> = runCatching {
            val a = JSONArray(json)
            (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val u = o.optJSONArray("urls")
                val urls = if (u != null) (0 until u.length()).map { u.getString(it) } else listOf(o.optString("urls"))
                val ok = urls.filter { it.startsWith("stun:") || it.startsWith("turn:") || it.startsWith("turns:") }
                if (ok.isEmpty()) null
                else PeerConnection.IceServer.builder(ok).setUsername(o.optString("username", "")).setPassword(o.optString("credential", "")).createIceServer()
            }
        }.getOrDefault(emptyList())
    }
}
