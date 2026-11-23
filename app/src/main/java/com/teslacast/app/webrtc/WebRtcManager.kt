package com.teslacast.app.webrtc

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.google.gson.Gson
import com.teslacast.app.model.CastConfig
import com.teslacast.app.util.FileLog
import org.webrtc.*

class WebRtcManager private constructor() {

    companion object {
        private const val TAG = "TC-WebRTC"

        @Volatile
        private var instance: WebRtcManager? = null

        fun getInstance(): WebRtcManager {
            if (instance == null) {
                synchronized(WebRtcManager::class.java) {
                    if (instance == null) instance = WebRtcManager()
                }
            }
            return instance!!
        }
    }

    interface SignalingCallback {
        fun onSignalingMessage(json: String)
        fun onConnected()
        fun onDisconnected()
        fun onIceConnectionStateChange(state: String)
    }

    private val gson = Gson()
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var eglBase: EglBase? = null
    private var signalingCallback: SignalingCallback? = null
    private var captureSurface: Surface? = null
    private var config: CastConfig? = null
    private var isInitialized = false
    private var frameCapturer: ScreenCapturer? = null
    private var factoryInitialized = false

    @Synchronized
    fun initialize(context: Context, config: CastConfig, callback: SignalingCallback): Surface? {
        if (isInitialized) {
            FileLog.w(TAG, "Already initialized, releasing first")
            release()
        }

        this.config = config
        this.signalingCallback = callback

        return try {
            eglBase = EglBase.create()
            if (!factoryInitialized) {
                val initOptions = PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false)
                    .setFieldTrials("WebRTC-H264HighProfile/Enabled/")
                    .createInitializationOptions()
                PeerConnectionFactory.initialize(initOptions)
                factoryInitialized = true
            }

            val encoderFactory = DefaultVideoEncoderFactory(eglBase!!.eglBaseContext, true, true)
            val decoderFactory = DefaultVideoDecoderFactory(eglBase!!.eglBaseContext)
            factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(encoderFactory)
                .setVideoDecoderFactory(decoderFactory)
                .createPeerConnectionFactory()

            FileLog.i(TAG, "PeerConnectionFactory created")

            surfaceTextureHelper = SurfaceTextureHelper.create("CaptureThread", eglBase!!.eglBaseContext)

            videoSource = factory!!.createVideoSource(false)
            videoTrack = factory!!.createVideoTrack("screen_track", videoSource).apply {
                setEnabled(true)
            }

            frameCapturer = ScreenCapturer(surfaceTextureHelper!!, videoSource!!, config)
            captureSurface = frameCapturer?.surface

            videoSource?.adaptOutputFormat(config.width, config.height, config.fps)

            createPeerConnection()

            isInitialized = true
            FileLog.i(TAG, "WebRtcManager initialized, surface=${captureSurface != null}, ${config.width}x${config.height}@${config.fps}fps")
            Log.i(TAG, "WebRtcManager initialized")
            captureSurface
        } catch (e: Exception) {
            FileLog.e(TAG, "Failed to initialize WebRtcManager", e)
            Log.e(TAG, "Failed to initialize WebRtcManager", e)
            release()
            null
        }
    }

    @Volatile private var iceGatheringComplete = false
    @Volatile private var pendingOffer: SessionDescription? = null
    @Volatile private var offerSent = false
    private val signalingThread = HandlerThread("WRTCSignal").apply { start() }
    private val signalHandler = Handler(signalingThread.looper)
    private var gatheringTimeout: Runnable? = null

    private fun createPeerConnection() {
        iceGatheringComplete = false
        pendingOffer = null
        offerSent = false
        gatheringTimeout?.let { signalHandler.removeCallbacks(it) }
        gatheringTimeout = null
        val iceServers = mutableListOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun3.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun4.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.qq.com:3478").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.miwifi.com:3478").createIceServer()
        )
        val turnServers = listOf(
            Triple("turn:openrelay.metered.ca:80", "openrelayproject", "openrelayproject"),
            Triple("turn:openrelay.metered.ca:443", "openrelayproject", "openrelayproject"),
            Triple("turn:openrelay.metered.ca:443?transport=tcp", "openrelayproject", "openrelayproject"),
            Triple("turn:relay1.expressturn.com:3478", "efNONXWCJ2P6ZD4N1V", "o3iZhylDn5FwtLqH"),
            Triple("turn:relay1.expressturn.com:3478?transport=tcp", "efNONXWCJ2P6ZD4N1V", "o3iZhylDn5FwtLqH"),
            Triple("turn:turn.anyfirewall.com:443?transport=tcp", "webrtc", "webrtc"),
            Triple("turn:global.turn.twilio.com:3478?transport=udp", "f41e891e72abbf23d82e0e3572b22293ea0c0c69e0c359c2d9ba2bd90ba0ce11", "B6nOY7xYF8B9K9O6X1n7K9N6b6iB5N5wE3vE8rB5iK2pW7vS0b"),
            Triple("turn:numb.viagenie.ca:3478", "louis@louisstow.com", "hspuser"),
            Triple("turn:turn.bistri.com:80", "homeo", "homeo"),
            Triple("turn:turn.voiparound.com:3478", "free", "free")
        )
        for ((url, user, pass) in turnServers) {
            try {
                iceServers.add(
                    PeerConnection.IceServer.builder(url)
                        .setUsername(user)
                        .setPassword(pass)
                        .createIceServer()
                )
                FileLog.i(TAG, "Added TURN server: $url")
            } catch (e: Exception) {
                FileLog.w(TAG, "Failed to add TURN $url: ${e.message}")
            }
        }

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            keyType = PeerConnection.KeyType.ECDSA
            candidateNetworkPolicy = PeerConnection.CandidateNetworkPolicy.ALL
        }

        FileLog.i(TAG, "Creating PeerConnection with ${iceServers.size} ICE servers (${turnServers.size} TURN)")

        peerConnection = factory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {
                FileLog.i(TAG, "Signaling state: $state")
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                FileLog.i(TAG, "ICE connection state: $state")
                val stateStr = when (state) {
                    PeerConnection.IceConnectionState.CONNECTED -> "connected"
                    PeerConnection.IceConnectionState.COMPLETED -> "connected"
                    PeerConnection.IceConnectionState.FAILED -> "failed"
                    PeerConnection.IceConnectionState.DISCONNECTED -> "disconnected"
                    PeerConnection.IceConnectionState.CLOSED -> "closed"
                    PeerConnection.IceConnectionState.CHECKING -> "checking"
                    PeerConnection.IceConnectionState.NEW -> "new"
                    else -> state?.name ?: "unknown"
                }
                signalingCallback?.onIceConnectionStateChange(stateStr)
                if (state == PeerConnection.IceConnectionState.CONNECTED || state == PeerConnection.IceConnectionState.COMPLETED) {
                    signalingCallback?.onConnected()
                } else if (state == PeerConnection.IceConnectionState.DISCONNECTED || state == PeerConnection.IceConnectionState.FAILED || state == PeerConnection.IceConnectionState.CLOSED) {
                    signalingCallback?.onDisconnected()
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {
                FileLog.i(TAG, "ICE receiving: $receiving")
            }

            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                FileLog.i(TAG, "ICE gathering: $state")
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    iceGatheringComplete = true
                    gatheringTimeout?.let { signalHandler.removeCallbacks(it) }
                    gatheringTimeout = null
                    sendPendingOffer()
                }
            }

            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null) {
                    FileLog.i(TAG, "End of ICE candidates")
                    signalingCallback?.onSignalingMessage(gson.toJson(mapOf(
                        "type" to "ice-candidate",
                        "candidate" to "",
                        "sdpMid" to "0",
                        "sdpMLineIndex" to 0
                    )))
                    return
                }
                try {
                    val sdp = candidate.sdp
                    val candType = when {
                        sdp.contains(" typ relay") -> "relay"
                        sdp.contains(" typ srflx") -> "srflx"
                        sdp.contains(" typ host") -> "host"
                        sdp.contains(" typ prflx") -> "prflx"
                        else -> "other"
                    }
                    FileLog.i(TAG, "Local ICE[$candType]: ${sdp.take(120)}")
                    val msg = gson.toJson(mapOf(
                        "type" to "ice-candidate",
                        "candidate" to sdp,
                        "sdpMid" to candidate.sdpMid,
                        "sdpMLineIndex" to candidate.sdpMLineIndex
                    ))
                    signalingCallback?.onSignalingMessage(msg)
                } catch (e: Exception) {
                    FileLog.e(TAG, "Failed to serialize ICE candidate", e)
                }
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {
                FileLog.i(TAG, "Renegotiation needed")
            }
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
            override fun onTrack(transceiver: RtpTransceiver?) {}
            override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent?) {
                if (event != null) {
                    FileLog.i(TAG, "Selected pair: local=${event.local?.sdpMid} remote=${event.remote?.sdp}")
                }
            }
        })

        peerConnection?.addTrack(videoTrack, listOf("screen_stream"))
        FileLog.i(TAG, "PeerConnection created, video track added")
    }

    private fun sendPendingOffer() {
        val offer = pendingOffer ?: return
        if (offerSent) return
        offerSent = true
        try {
            val msg = gson.toJson(mapOf("type" to "offer", "sdp" to offer.description))
            FileLog.i(TAG, "Sending offer (gathering ${if (iceGatheringComplete) "complete" else "timeout fallback"}), sdp len=${offer.description.length}")
            signalingCallback?.onSignalingMessage(msg)
        } catch (e: Exception) {
            FileLog.e(TAG, "Failed to serialize offer", e)
        }
    }

    fun createOffer(isIceRestart: Boolean = false) {
        val pc = peerConnection ?: return
        pendingOffer = null
        offerSent = false
        iceGatheringComplete = false
        gatheringTimeout?.let { signalHandler.removeCallbacks(it) }
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            if (isIceRestart) {
                mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
        }
        FileLog.i(TAG, "Creating offer (iceRestart=$isIceRestart), will wait for ICE gathering...")
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) {
                val pcNow = peerConnection ?: return
                pcNow.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        FileLog.i(TAG, "Local description set, waiting for ICE gathering to complete")
                        pendingOffer = desc
                        if (iceGatheringComplete) {
                            sendPendingOffer()
                        } else {
                            val timeout = Runnable {
                                FileLog.w(TAG, "ICE gathering timeout (8s), sending offer anyway")
                                iceGatheringComplete = true
                                sendPendingOffer()
                            }
                            gatheringTimeout = timeout
                            signalHandler.postDelayed(timeout, 8000)
                        }
                    }
                    override fun onSetFailure(error: String?) {
                        FileLog.e(TAG, "setLocalDescription failed: $error")
                    }
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onCreateFailure(p0: String?) {}
                }, desc)
            }
            override fun onCreateFailure(error: String?) {
                FileLog.e(TAG, "createOffer failed: $error")
            }
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {}
        }, constraints)
    }

    fun handleAnswer(sdp: String) {
        val pc = peerConnection ?: return
        val desc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        pc.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                FileLog.i(TAG, "Remote answer set successfully")
            }
            override fun onSetFailure(error: String?) {
                FileLog.e(TAG, "setRemoteDescription(answer) failed: $error")
            }
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onCreateFailure(p0: String?) {}
        }, desc)
    }

    fun handleRemoteIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
        val pc = peerConnection ?: return
        if (candidate.isEmpty()) return
        val iceCandidate = IceCandidate(sdpMid ?: "0", sdpMLineIndex, candidate)
        pc.addIceCandidate(iceCandidate, object : AddIceObserver {
            override fun onAddSuccess() {
                FileLog.i(TAG, "Remote ICE candidate added: $sdpMid")
            }
            override fun onAddFailure(error: String?) {
                FileLog.w(TAG, "Add ICE candidate failed: $error")
            }
        })
    }

    @Synchronized
    fun resetPeerConnection() {
        if (!isInitialized) return
        FileLog.i(TAG, "Resetting PeerConnection for new client")
        gatheringTimeout?.let { signalHandler.removeCallbacks(it) }
        gatheringTimeout = null
        try {
            peerConnection?.close()
            peerConnection?.dispose()
            peerConnection = null
        } catch (e: Exception) { FileLog.w(TAG, "pc close: ${e.message}") }
        createPeerConnection()
    }

    fun restartIce() {
        val pc = peerConnection ?: return
        FileLog.i(TAG, "Restarting ICE...")
        pc.restartIce()
        createOffer(isIceRestart = true)
    }

    fun isConnected(): Boolean {
        return try {
            val state = peerConnection?.iceConnectionState()
            state == PeerConnection.IceConnectionState.CONNECTED || state == PeerConnection.IceConnectionState.COMPLETED
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun release() {
        isInitialized = false
        gatheringTimeout?.let { signalHandler.removeCallbacks(it) }
        gatheringTimeout = null
        try {
            signalingCallback = null
            peerConnection?.close()
            peerConnection?.dispose()
            peerConnection = null
        } catch (e: Exception) { FileLog.w(TAG, "pc dispose: ${e.message}") }
        try { frameCapturer?.dispose() } catch (e: Exception) { FileLog.w(TAG, "capturer dispose: ${e.message}") }
        frameCapturer = null
        try {
            videoSource?.dispose()
            videoSource = null
        } catch (e: Exception) { FileLog.w(TAG, "vs dispose: ${e.message}") }
        try {
            videoTrack?.dispose()
            videoTrack = null
        } catch (e: Exception) { FileLog.w(TAG, "vt dispose: ${e.message}") }
        try {
            surfaceTextureHelper?.dispose()
            surfaceTextureHelper = null
        } catch (e: Exception) { FileLog.w(TAG, "sth dispose: ${e.message}") }
        try {
            captureSurface?.release()
            captureSurface = null
        } catch (e: Exception) { FileLog.w(TAG, "surface release: ${e.message}") }
        try {
            factory?.dispose()
            factory = null
        } catch (e: Exception) { FileLog.w(TAG, "factory dispose: ${e.message}") }
        try {
            eglBase?.release()
            eglBase = null
        } catch (e: Exception) { FileLog.w(TAG, "egl release: ${e.message}") }
        config = null
        try { PeerConnectionFactory.stopInternalTracingCapture() } catch (_: Exception) {}
        try { PeerConnectionFactory.shutdownInternalTracer() } catch (_: Exception) {}
        FileLog.i(TAG, "WebRtcManager released")
        synchronized(WebRtcManager::class.java) {
            if (instance === this) instance = null
        }
    }

    private class ScreenCapturer(
        private val surfaceTextureHelper: SurfaceTextureHelper,
        private val videoSource: VideoSource,
        private val config: CastConfig
    ) {
        val surface: Surface = Surface(surfaceTextureHelper.surfaceTexture)
        private var started = false

        init {
            start()
        }

        private fun start() {
            if (started) return
            surfaceTextureHelper.startListening { videoFrame ->
                videoSource.capturerObserver.onFrameCaptured(videoFrame)
            }
            videoSource.capturerObserver.onCapturerStarted(true)
            videoSource.adaptOutputFormat(config.width, config.height, config.fps)
            started = true
        }

        fun dispose() {
            if (started) {
                try { videoSource.capturerObserver.onCapturerStopped() } catch (_: Exception) {}
                try { surfaceTextureHelper.stopListening() } catch (_: Exception) {}
            }
            try { surface.release() } catch (_: Exception) {}
            started = false
        }
    }
}
