package com.linkjuiced.beam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Display
import android.view.Surface
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.audio.JavaAudioDeviceModule
import android.Manifest
import android.media.AudioManager
import android.media.MediaRecorder
import android.content.pm.PackageManager
import java.net.Inet4Address
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** Captures the phone screen and streams it to the projector page over WebRTC. */
class BeamService : Service(), MiniServer.Listener {

    companion object {
        const val PORT = 8080
        const val EXTRA_DATA = "projection"
        const val ACTION_STOP = "com.linkjuiced.beam.STOP"
        // Sound is switched off until phone-audio capture is verified: the microphone must never be sent
        const val SEND_AUDIO = true
        const val PREFS = "beam"
        const val PREF_MUTE = "mutePhone"
        const val PREF_FILL = "fillScreen"
        private const val TAG = "Beam"
        private const val NOTIF_ID = 1
        @Volatile var running = false
        /** The running service, for "Send to projector" while beaming. */
        @Volatile var current: BeamService? = null
        @Volatile var statusText = "Not beaming"
        private var webrtcReady = false

        fun lanIp(ctx: Context): String? {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
            val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
            return lp.linkAddresses.map { it.address }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        }
    }

    private class Peer(val pc: PeerConnection) {
        val pending = ArrayList<IceCandidate>()       // projector's candidates, until its answer is set
        val outgoing = ArrayList<JSONObject>()        // our candidates, until the offer has been sent
        var remoteSet = false
        var offerSent = false
    }

    private val exec = Executors.newSingleThreadExecutor()
    private var server: MiniServer? = null
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var capturer: ProjectionCapturer? = null
    private var projection: MediaProjection? = null
    private var helper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var adm: JavaAudioDeviceModule? = null
    private var phoneAudio: PhoneAudio? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private val peers = HashMap<String, Peer>()
    private var wifiLock: WifiManager.WifiLock? = null
    private var capW = 0
    private var capH = 0
    private var lastDiag: JSONObject? = null
    private var lastDiagAt = 0L
    private var savedVolume = -1

    private fun post(block: () -> Unit) {
        if (exec.isShutdown) return
        try {
            exec.execute {
                try { block() } catch (e: Exception) { Log.e(TAG, "error", e) }
            }
        } catch (e: RejectedExecutionException) { }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        current = this
    }

    /** Tell the projector page to open a link, then stop beaming (the projector takes over). */
    fun openOnProjector(msg: JSONObject): Int {
        val n = server?.broadcast(msg) ?: 0
        if (n > 0) Handler(Looper.getMainLooper()).postDelayed({ stopSelf() }, 1500)
        return n
    }

    /** Switch the projector page between filling the screen and showing the whole phone screen. */
    fun setFill(on: Boolean) = post {
        for (id in peers.keys) signal(id, JSONObject().put("fill", on))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
        }
        // Must go foreground (as a screen-capture service) before touching MediaProjection
        // Also declare "microphone": since Android 14 an app in the background only keeps receiving
        // real audio (incl. other apps' playback) if its service has the microphone type; otherwise
        // Android feeds it silence as soon as you switch to YouTube etc.
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (SEND_AUDIO && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        startForeground(NOTIF_ID, notification("Starting…"), type)
        if (data == null || running) return START_NOT_STICKY
        running = true
        statusText = "Starting…"

        // Optional: silence the phone's own speaker while beaming (restored on stop)
        if (getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_MUTE, true)) {
            val am = getSystemService(AudioManager::class.java)
            savedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) }
        }

        val wm = getSystemService(WifiManager::class.java)
        wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "beam")?.apply { acquire() }

        post {
            startCapture(data)
            server = MiniServer(applicationContext, PORT, this).also { it.start() }
            updateStatus()
            Thread {
                while (running) { try { Thread.sleep(2000) } catch (e: InterruptedException) { break }; post { updateStatus() } }
            }.start()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(data: Intent) {
        if (!webrtcReady) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions()
            )
            webrtcReady = true
        }
        val e = EglBase.create()
        egl = e
        val enc = DefaultVideoEncoderFactory(e.eglBaseContext, true, true)
        Log.i(TAG, "Encoders: " + enc.supportedCodecs.joinToString { it.name })
        // Sound: only with the microphone permission (Android requires it for capturing other apps' audio)
        val canAudio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val pa = if (canAudio && SEND_AUDIO) PhoneAudio() else null
        phoneAudio = pa
        val builder = JavaAudioDeviceModule.builder(applicationContext)
            // Plain MIC source: the default VOICE_COMMUNICATION puts the phone in "call" mode,
            // which ducks/cuts other apps' media and applies call processing
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setUseStereoInput(true)
            .setSampleRate(48000)
        if (pa != null) builder.setAudioRecordStateCallback(pa).setSamplesReadyCallback(pa)
        val module = builder.createAudioDeviceModule()
        // Silent until PhoneAudio has swapped the microphone for phone playback
        module.setMicrophoneMute(true)
        pa?.module = module
        adm = module
        val f = PeerConnectionFactory.builder()
            .setAudioDeviceModule(module)
            .setVideoEncoderFactory(enc)
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(e.eglBaseContext))
            .createPeerConnectionFactory()
        factory = f

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = mpm.getMediaProjection(Activity.RESULT_OK, data)
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }   // user ended sharing from the system UI
            // Android 14+: the shared screen/app changed size (rotation, switching apps)
            override fun onCapturedContentResize(width: Int, height: Int) = post { resizeTo(width, height) }
        }, Handler(Looper.getMainLooper()))
        projection = proj
        val cap = ProjectionCapturer(proj)
        val src = f.createVideoSource(true)
        val h = SurfaceTextureHelper.create("BeamCapture", e.eglBaseContext)
        cap.initialize(h, applicationContext, src.capturerObserver)
        val (w, hh) = captureSize()
        capW = w; capH = hh
        cap.startCapture(w, hh, 30)
        capturer = cap; helper = h; source = src
        track = f.createVideoTrack("beam-video", src)

        if (pa != null) {
            pa.projection = proj
            val off = MediaConstraints().apply {
                for (k in listOf("googEchoCancellation", "googAutoGainControl", "googNoiseSuppression", "googHighpassFilter")) {
                    mandatory.add(MediaConstraints.KeyValuePair(k, "false"))
                }
            }
            val asrc = f.createAudioSource(off)
            audioSource = asrc
            audioTrack = f.createAudioTrack("beam-audio", asrc)
        }
    }

    /** Current screen size in its current orientation, scaled so the long side is at most 1920. */
    private fun captureSize(): Pair<Int, Int> {
        val d = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        var w = d.mode.physicalWidth
        var h = d.mode.physicalHeight
        val sideways = d.rotation == Surface.ROTATION_90 || d.rotation == Surface.ROTATION_270
        if (sideways) { val t = w; w = h; h = t }
        val scale = minOf(1f, 1920f / maxOf(w, h))
        return ((w * scale).toInt() / 2 * 2) to ((h * scale).toInt() / 2 * 2)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        post { val (w, h) = captureSize(); resizeTo(w, h) }
    }

    /** Resize the capture (keeping the long side at most 1920) without restarting the share. */
    private fun resizeTo(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val scale = minOf(1f, 1920f / maxOf(width, height))
        val w = (width * scale).toInt() / 2 * 2
        val h = (height * scale).toInt() / 2 * 2
        if (w == capW && h == capH) return
        capW = w; capH = h
        capturer?.changeCaptureFormat(w, h, 30)
    }

    // ---------- projector connections ----------

    override fun onViewerJoin(id: String) = post { if (track != null) newPeer(id); updateStatus() }

    override fun onViewerLeave(id: String) = post {
        peers.remove(id)?.let { runCatching { it.pc.dispose() } }
        updateStatus()
    }

    override fun onSignal(from: String, data: JSONObject) = post {
        if (data.has("diag")) {
            lastDiag = data.getJSONObject("diag"); lastDiagAt = System.currentTimeMillis()
            updateStatus(); return@post
        }
        val peer = peers[from] ?: return@post
        if (data.has("sdp")) {
            val o = data.getJSONObject("sdp")
            val answer = SessionDescription(SessionDescription.Type.ANSWER, Sdp.tuneOpus(Sdp.boostVideo(o.getString("sdp"))))
            peer.pc.setRemoteDescription(object : SdpAdapter() {
                override fun onSetSuccess() = post {
                    peer.remoteSet = true
                    for (c in peer.pending) peer.pc.addIceCandidate(c)
                    peer.pending.clear()
                }
            }, answer)
        } else if (data.has("candidate")) {
            val c = data.getJSONObject("candidate")
            val cand = IceCandidate(c.optString("sdpMid", "0"), c.optInt("sdpMLineIndex", 0), c.getString("candidate"))
            if (peer.remoteSet) peer.pc.addIceCandidate(cand) else peer.pending.add(cand)
        }
    }

    private fun signal(id: String, data: JSONObject) {
        server?.send(id, JSONObject().put("type", "signal").put("from", "sender").put("data", data))
    }

    private fun newPeer(id: String) {
        val f = factory ?: return
        val t = track ?: return
        peers.remove(id)?.let { runCatching { it.pc.dispose() } }

        val cfg = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val pc = f.createPeerConnection(cfg, object : PeerConnection.Observer {
            // The projector page drops candidates that arrive before the offer, so hold them until it's sent
            override fun onIceCandidate(c: IceCandidate) = post {
                val p = peers[id] ?: return@post
                val msg = JSONObject().put("candidate", JSONObject()
                    .put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex))
                if (p.offerSent) signal(id, msg) else p.outgoing.add(msg)
            }
            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) = post { updateStatus() }
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(channel: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        }) ?: return
        val peer = Peer(pc)
        peers[id] = peer
        signal(id, JSONObject().put("initial", true)
            .put("fill", getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_FILL, true)))
        pc.addTrack(t, listOf("beam"))
        audioTrack?.let { pc.addTrack(it, listOf("beam")) }

        pc.createOffer(object : SdpAdapter() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                desc ?: return
                val offer = SessionDescription(desc.type, Sdp.tuneOpus(Sdp.preferH264(desc.description)))
                pc.setLocalDescription(object : SdpAdapter() {
                    override fun onSetSuccess() = post {
                        if (peers[id] !== peer) return@post
                        signal(id, JSONObject().put("sdp", JSONObject().put("type", "offer").put("sdp", offer.description)))
                        peer.offerSent = true
                        for (m in peer.outgoing) signal(id, m)
                        peer.outgoing.clear()
                        tuneSender(pc)
                    }
                }, offer)
            }
        }, MediaConstraints())
    }

    /** High bitrate, and keep the picture sharp (drop frames rather than resolution). */
    private fun tuneSender(pc: PeerConnection) {
        for (s in pc.senders) {
            if (s.track()?.kind() != "video") continue
            val p = s.parameters
            p.encodings.firstOrNull()?.let { it.maxBitrateBps = 10_000_000; it.maxFramerate = 30 }
            p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            s.setParameters(p)
        }
    }

    // ---------- status ----------

    private fun updateStatus() {
        if (!running) return
        val connected = peers.values.count {
            it.pc.connectionState() == PeerConnection.PeerConnectionState.CONNECTED
        }
        val head = when {
            connected > 0 -> "Beaming to projector"
            (server?.viewerCount() ?: 0) > 0 -> "Projector found, connecting…"
            else -> "Waiting for projector"
        }
        val d = lastDiag
        val diag = if (d != null && System.currentTimeMillis() - lastDiagAt < 6000) {
            val dec = when (d.opt("hw")) { true -> "hardware decoder"; false -> "software decoder"; else -> d.optString("impl") }
            "\n\nProjector: ${d.optString("codec")} · $dec\n${d.optInt("w")}×${d.optInt("h")} · ${d.optInt("fps")} fps · " +
                String.format("%.1f ms/frame · %.1f%% dropped", d.optDouble("decodeMs", 0.0), d.optDouble("dropPct", 0.0))
        } else ""
        val pa = phoneAudio
        val sound = when {
            pa == null -> if (SEND_AUDIO) "\n\nSound: off (microphone permission not granted)" else "\n\nSound: temporarily off"
            connected == 0 -> ""
            else -> {
                val proj = if (d != null && System.currentTimeMillis() - lastDiagAt < 6000 && d.has("aKbps")) {
                    val on = when (d.optString("aState")) { "running" -> "playing"; "" -> "?"; else -> "blocked, press OK on the remote" }
                    "\nProjector sound: ${d.optInt("aKbps")} kbps received · level ${d.optInt("aLevel")}% · $on"
                } else ""
                "\n\n" + pa.status + proj
            }
        }
        statusText = head + diag + sound
        getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notification(head))
    }

    private fun notification(title: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel("beam") == null) {
            nm.createNotificationChannel(NotificationChannel("beam", "Beam", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, BeamService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "beam")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(title)
            .setContentText("Projector address: http://${lanIp(this) ?: "?"}:$PORT")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null as Icon?, "Stop", stop).build())
            .build()
    }

    override fun onDestroy() {
        running = false
        if (current === this) current = null
        if (savedVolume >= 0) {
            runCatching { getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0) }
            savedVolume = -1
        }
        statusText = "Not beaming"
        post {
            for (id in peers.keys) signal(id, JSONObject().put("bye", true))
            server?.stop(); server = null
            for (p in peers.values) runCatching { p.pc.dispose() }
            peers.clear()
            runCatching { capturer?.stopCapture() }
            runCatching { capturer?.dispose() }
            runCatching { projection?.stop() }
            runCatching { phoneAudio?.release() }
            runCatching { audioTrack?.dispose() }
            runCatching { audioSource?.dispose() }
            runCatching { track?.dispose() }
            runCatching { source?.dispose() }
            runCatching { helper?.dispose() }
            runCatching { factory?.dispose() }
            runCatching { adm?.release() }
            runCatching { egl?.release() }
            runCatching { wifiLock?.release() }
        }
        exec.shutdown()
        super.onDestroy()
    }
}
