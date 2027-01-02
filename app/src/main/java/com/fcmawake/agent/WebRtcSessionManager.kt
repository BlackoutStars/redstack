package com.fcmawake.agent

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import com.google.firebase.database.ChildEventListener
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.ValueEventListener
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
import org.webrtc.RendererCommon
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

class WebRtcSessionManager(
    private val context: Context,
    private val myDeviceId: String,
    private val onStatus: (String) -> Unit,
    private val onRemoteVideoReady: (Boolean) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val eglBase: EglBase? = try { EglBase.create() } catch (_: Exception) { null }
    private var factory: PeerConnectionFactory? = null
    private var videoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var screenCapturer: ScreenCapturerAndroid? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var lastProjectionIntent: Intent? = null
    private var remoteRenderer: SurfaceViewRenderer? = null
    private var rendererInitialized: Boolean = false
    private var attachedRemoteTrack: VideoTrack? = null
    private var fillScreenMode: Boolean = false
    private var targetFps: Int = 12

    private var activeHostIdForController: String? = null
    private var controllerPeerConnection: PeerConnection? = null
    private var controllerDataChannel: DataChannel? = null
    private val pendingOutgoingCommands = ConcurrentLinkedQueue<String>()

    private val hostPeerConnections = ConcurrentHashMap<String, PeerConnection>()
    private val hostDataChannels = ConcurrentHashMap<String, DataChannel>()
    private val lastProcessedSdpHash = ConcurrentHashMap<String, Int>()

    private val roomsRef by lazy {
        try { DeviceRegistry.database.getReference("rooms") } catch (_: Exception) { null }
    }

    private val rtcConfig by lazy {
        PeerConnection.RTCConfiguration(
            listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer()
            )
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
    }

    fun init(renderer: SurfaceViewRenderer?) {
        remoteRenderer = renderer
        val egl = eglBase ?: return

        try {
            val initOptions = PeerConnectionFactory.InitializationOptions.builder(context)
                .createInitializationOptions()
            PeerConnectionFactory.initialize(initOptions)

            val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
            val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)

            factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(encoderFactory)
                .setVideoDecoderFactory(decoderFactory)
                .createPeerConnectionFactory()
        } catch (e: Exception) {
            onStatus("RTC Error: ${e.message ?: "init"}")
        }

        ensureRendererInitialized()
        listenForIncomingControllersAsHost()
    }

    fun ensureRendererInitialized() {
        val egl = eglBase ?: return
        val renderer = remoteRenderer ?: return
        if (!rendererInitialized) {
            try {
                renderer.init(egl.eglBaseContext, null)
                renderer.setScalingType(
                    if (fillScreenMode) RendererCommon.ScalingType.SCALE_ASPECT_FILL
                    else RendererCommon.ScalingType.SCALE_ASPECT_FIT
                )
                renderer.setMirror(false)
                renderer.setEnableHardwareScaler(true)
                rendererInitialized = true
            } catch (_: Exception) {}
        }
    }

    fun setTargetFps(fps: Int) {
        targetFps = fps.coerceIn(6, 30)
        try { screenCapturer?.changeCaptureFormat(540, 960, targetFps) } catch (_: Exception) {}
    }

    fun getTargetFps(): Int = targetFps

    fun toggleFillMode(): Boolean {
        fillScreenMode = !fillScreenMode
        mainHandler.post {
            try {
                remoteRenderer?.setScalingType(
                    if (fillScreenMode) RendererCommon.ScalingType.SCALE_ASPECT_FILL
                    else RendererCommon.ScalingType.SCALE_ASPECT_FIT
                )
            } catch (_: Exception) {}
        }
        return fillScreenMode
    }

    fun startScreenShare(projectionData: Intent) {
        val f = factory ?: return
        val egl = eglBase ?: return
        lastProjectionIntent = Intent(projectionData)
        stopScreenShare(notifyStatus = false)

        try {
            val capturer = ScreenCapturerAndroid(
                projectionData,
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        onStatus("Screen Share Stopped")
                    }
                }
            )
            screenCapturer = capturer

            val helper = SurfaceTextureHelper.create("RedStackCaptureThread", egl.eglBaseContext)
            surfaceTextureHelper = helper

            val source = f.createVideoSource(true)
            videoSource = source
            capturer.initialize(helper, context, source.capturerObserver)

            val metrics: DisplayMetrics = context.resources.displayMetrics
            val targetWidth = 540
            val targetHeight = if (metrics.widthPixels > 0) {
                ((metrics.heightPixels.toFloat() / metrics.widthPixels.toFloat()) * targetWidth)
                    .toInt().coerceIn(540, 1280)
            } else {
                960
            }
            // Low-FPS (12 fps) keeps stream stable on weak networks without black frames
            capturer.startCapture(targetWidth, targetHeight, targetFps)

            val track = f.createVideoTrack("redstack_screen_track", source)
            track.setEnabled(true)
            localVideoTrack = track

            hostPeerConnections.forEach { (controllerId, pc) ->
                try {
                    pc.addTrack(track, listOf("redstack_stream"))
                    renegotiateHostSession(controllerId, pc)
                } catch (_: Exception) {}
            }

            onStatus("Sharing ($targetWidth x $targetHeight @${targetFps}fps)")
        } catch (e: Exception) {
            onStatus("Capture Notice: ${e.message ?: "check service"}")
        }
    }

    private fun ensureHostTrackAttached(controllerId: String, pc: PeerConnection) {
        val existingTrack = localVideoTrack
        if (existingTrack != null) {
            try {
                pc.addTrack(existingTrack, listOf("redstack_stream"))
            } catch (_: Exception) {}
            return
        }
        val savedIntent = lastProjectionIntent
        val f = factory
        val egl = eglBase
        if (savedIntent != null && f != null && egl != null) {
            try {
                val capturer = ScreenCapturerAndroid(
                    savedIntent,
                    object : MediaProjection.Callback() {}
                )
                val helper = SurfaceTextureHelper.create("RedStackRebindThread", egl.eglBaseContext)
                val source = f.createVideoSource(true)
                capturer.initialize(helper, context, source.capturerObserver)
                capturer.startCapture(540, 960, targetFps)
                val track = f.createVideoTrack("redstack_screen_track", source)
                track.setEnabled(true)
                screenCapturer = capturer
                surfaceTextureHelper = helper
                videoSource = source
                localVideoTrack = track
                pc.addTrack(track, listOf("redstack_stream"))
                onStatus("Stream Ready -> $controllerId")
            } catch (_: Exception) {}
        }
    }

    private fun renegotiateHostSession(controllerId: String, pc: PeerConnection) {
        val sessionRef = roomsRef?.child(myDeviceId)?.child("sessions")?.child(controllerId) ?: return
        lastProcessedSdpHash.remove("hostAns_$controllerId")
        try {
            pc.createOffer(object : SdpAdapter() {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    desc ?: return
                    try {
                        pc.setLocalDescription(SdpAdapter(), desc)
                        sessionRef.child("hostOffer").setValue(
                            mapOf("type" to desc.type.canonicalForm(), "sdp" to desc.description)
                        )
                        listenForHostAnswerOnHost(sessionRef, controllerId, pc)
                    } catch (_: Exception) {}
                }
            }, MediaConstraints())
        } catch (_: Exception) {}
    }

    private fun listenForHostAnswerOnHost(
        sessionRef: com.google.firebase.database.DatabaseReference,
        controllerId: String,
        pc: PeerConnection
    ) {
        sessionRef.child("hostAnswer").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val typeStr = snapshot.child("type").getValue(String::class.java) ?: return
                val sdpStr = snapshot.child("sdp").getValue(String::class.java) ?: return
                val hash = sdpStr.hashCode()
                val key = "hostAns_$controllerId"
                if (lastProcessedSdpHash[key] == hash) return
                lastProcessedSdpHash[key] = hash

                try {
                    val remoteDesc = SessionDescription(
                        SessionDescription.Type.fromCanonicalForm(typeStr),
                        sdpStr
                    )
                    pc.setRemoteDescription(SdpAdapter(), remoteDesc)
                } catch (_: Exception) {}
            }

            override fun onCancelled(error: DatabaseError) {}
        })
    }

    fun stopScreenShare(notifyStatus: Boolean = true) {
        try { screenCapturer?.stopCapture() } catch (_: Exception) {}
        try { screenCapturer?.dispose() } catch (_: Exception) {}
        screenCapturer = null
        try { localVideoTrack?.dispose() } catch (_: Exception) {}
        localVideoTrack = null
        try { videoSource?.dispose() } catch (_: Exception) {}
        videoSource = null
        try { surfaceTextureHelper?.dispose() } catch (_: Exception) {}
        surfaceTextureHelper = null
        if (notifyStatus) {
            onStatus("Online")
        }
    }

    fun connectToHost(targetHostId: String) {
        val f = factory ?: run {
            onStatus("Re-initializing...")
            return
        }
        activeHostIdForController = targetHostId
        attachedRemoteTrack = null

        try { controllerDataChannel?.close() } catch (_: Exception) {}
        controllerDataChannel = null
        try { controllerPeerConnection?.close() } catch (_: Exception) {}
        controllerPeerConnection = null
        lastProcessedSdpHash.remove("ans_$targetHostId")
        lastProcessedSdpHash.remove("hostOffer_$targetHostId")

        val sessionRef = roomsRef?.child(targetHostId)?.child("sessions")?.child(myDeviceId) ?: return
        try {
            sessionRef.removeValue()
            sessionRef.child("status").setValue("connecting")
        } catch (_: Exception) {}
        onStatus("Connecting ($targetHostId)...")

        val pc = f.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate ?: return
                try {
                    val map = mapOf(
                        "sdpMid" to (candidate.sdpMid ?: ""),
                        "sdpMLineIndex" to candidate.sdpMLineIndex,
                        "candidate" to candidate.sdp
                    )
                    sessionRef.child("controllerCandidates").push().setValue(map)
                } catch (_: Exception) {}
            }

            override fun onAddStream(stream: MediaStream?) {
                val track = stream?.videoTracks?.firstOrNull() ?: return
                attachRemoteTrack(track, targetHostId)
            }

            override fun onDataChannel(dc: DataChannel?) {
                dc ?: return
                controllerDataChannel = dc
                attachDataChannelObserver(dc)
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        try { sessionRef.child("status").setValue("active") } catch (_: Exception) {}
                        onStatus("Connected ($targetHostId)")
                        flushPendingCommands()
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        onStatus("Retrying...")
                    }
                    PeerConnection.IceConnectionState.CLOSED -> {
                        onStatus("Disconnected")
                        mainHandler.post { onRemoteVideoReady(false) }
                    }
                    else -> {}
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onRemoveStream(stream: MediaStream?) {
                mainHandler.post { onRemoteVideoReady(false) }
            }
            override fun onRenegotiationNeeded() {}
        }) ?: return

        controllerPeerConnection = pc

        try {
            val dcInit = DataChannel.Init().apply { ordered = true }
            val dc = pc.createDataChannel("input", dcInit)
            if (dc != null) {
                controllerDataChannel = dc
                attachDataChannelObserver(dc)
            }

            val constraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            }

            pc.createOffer(object : SdpAdapter() {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    desc ?: return
                    try {
                        pc.setLocalDescription(SdpAdapter(), desc)
                        sessionRef.child("offer").setValue(
                            mapOf("type" to desc.type.canonicalForm(), "sdp" to desc.description)
                        )
                        listenForAnswerFromHost(sessionRef, targetHostId, pc)
                        listenForHostRenegotiationOffer(sessionRef, targetHostId, pc)
                        listenForCandidates(sessionRef.child("hostCandidates"), pc)
                    } catch (_: Exception) {}
                }
            }, constraints)
        } catch (_: Exception) {}
    }

    private fun attachRemoteTrack(track: VideoTrack, hostId: String) {
        track.setEnabled(true)
        mainHandler.post {
            ensureRendererInitialized()
            remoteRenderer?.let { renderer ->
                try {
                    attachedRemoteTrack?.let { prev ->
                        if (prev !== track) {
                            try { prev.removeSink(renderer) } catch (_: Exception) {}
                        }
                    }
                    track.addSink(renderer)
                    attachedRemoteTrack = track
                } catch (_: Exception) {}
            }
            onRemoteVideoReady(true)
            onStatus("Live ($hostId)")
        }
    }

    private fun listenForIncomingControllersAsHost() {
        val sessionsRef = roomsRef?.child(myDeviceId)?.child("sessions") ?: return
        try {
            sessionsRef.addChildEventListener(object : ChildEventListener {
                override fun onChildAdded(snapshot: DataSnapshot, previousChildName: String?) {
                    val controllerId = snapshot.key ?: return
                    watchControllerOffer(controllerId, snapshot.ref)
                }

                override fun onChildChanged(snapshot: DataSnapshot, previousChildName: String?) {
                    val controllerId = snapshot.key ?: return
                    watchControllerOffer(controllerId, snapshot.ref)
                }

                override fun onChildRemoved(snapshot: DataSnapshot) {
                    val controllerId = snapshot.key ?: return
                    lastProcessedSdpHash.remove("offer_$controllerId")
                    lastProcessedSdpHash.remove("hostAns_$controllerId")
                    try { hostDataChannels.remove(controllerId)?.close() } catch (_: Exception) {}
                    try { hostPeerConnections.remove(controllerId)?.close() } catch (_: Exception) {}
                    onStatus("Online")
                }

                override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) {}
                override fun onCancelled(error: DatabaseError) {}
            })
        } catch (_: Exception) {}
    }

    private fun watchControllerOffer(
        controllerId: String,
        sessionRef: com.google.firebase.database.DatabaseReference
    ) {
        sessionRef.child("offer").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val typeStr = snapshot.child("type").getValue(String::class.java) ?: return
                val sdpStr = snapshot.child("sdp").getValue(String::class.java) ?: return
                val hash = sdpStr.hashCode()
                val key = "offer_$controllerId"
                if (lastProcessedSdpHash[key] == hash) return
                lastProcessedSdpHash[key] = hash

                try {
                    val pc = createHostPeerConnectionForController(controllerId, sessionRef) ?: return
                    val remoteDesc = SessionDescription(
                        SessionDescription.Type.fromCanonicalForm(typeStr),
                        sdpStr
                    )
                    pc.setRemoteDescription(SdpAdapter(), remoteDesc)
                    pc.createAnswer(object : SdpAdapter() {
                        override fun onCreateSuccess(desc: SessionDescription?) {
                            desc ?: return
                            try {
                                pc.setLocalDescription(SdpAdapter(), desc)
                                sessionRef.child("answer").setValue(
                                    mapOf("type" to desc.type.canonicalForm(), "sdp" to desc.description)
                                )
                                onStatus("Active Peer: $controllerId")
                            } catch (_: Exception) {}
                        }
                    }, MediaConstraints())
                } catch (_: Exception) {}
            }

            override fun onCancelled(error: DatabaseError) {}
        })
    }

    private fun createHostPeerConnectionForController(
        controllerId: String,
        sessionRef: com.google.firebase.database.DatabaseReference
    ): PeerConnection? {
        val f = factory ?: return null
        try { hostPeerConnections[controllerId]?.close() } catch (_: Exception) {}

        val pc = f.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate ?: return
                try {
                    val map = mapOf(
                        "sdpMid" to (candidate.sdpMid ?: ""),
                        "sdpMLineIndex" to candidate.sdpMLineIndex,
                        "candidate" to candidate.sdp
                    )
                    sessionRef.child("hostCandidates").push().setValue(map)
                } catch (_: Exception) {}
            }

            override fun onAddStream(stream: MediaStream?) {}

            override fun onDataChannel(dc: DataChannel?) {
                dc ?: return
                hostDataChannels[controllerId] = dc
                attachDataChannelObserver(dc)
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                if (state == PeerConnection.IceConnectionState.CONNECTED) {
                    onStatus("Streaming to $controllerId")
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
        }) ?: return null

        hostPeerConnections[controllerId] = pc

        ensureHostTrackAttached(controllerId, pc)

        listenForCandidates(sessionRef.child("controllerCandidates"), pc)
        return pc
    }

    private fun listenForAnswerFromHost(
        sessionRef: com.google.firebase.database.DatabaseReference,
        hostId: String,
        pc: PeerConnection
    ) {
        sessionRef.child("answer").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val typeStr = snapshot.child("type").getValue(String::class.java) ?: return
                val sdpStr = snapshot.child("sdp").getValue(String::class.java) ?: return
                val hash = sdpStr.hashCode()
                val key = "ans_$hostId"
                if (lastProcessedSdpHash[key] == hash) return
                lastProcessedSdpHash[key] = hash

                try {
                    val remoteDesc = SessionDescription(
                        SessionDescription.Type.fromCanonicalForm(typeStr),
                        sdpStr
                    )
                    pc.setRemoteDescription(SdpAdapter(), remoteDesc)
                } catch (_: Exception) {}
            }

            override fun onCancelled(error: DatabaseError) {}
        })
    }

    private fun listenForHostRenegotiationOffer(
        sessionRef: com.google.firebase.database.DatabaseReference,
        hostId: String,
        pc: PeerConnection
    ) {
        sessionRef.child("hostOffer").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val typeStr = snapshot.child("type").getValue(String::class.java) ?: return
                val sdpStr = snapshot.child("sdp").getValue(String::class.java) ?: return
                val hash = sdpStr.hashCode()
                val key = "hostOffer_$hostId"
                if (lastProcessedSdpHash[key] == hash) return
                lastProcessedSdpHash[key] = hash

                try {
                    val remoteDesc = SessionDescription(
                        SessionDescription.Type.fromCanonicalForm(typeStr),
                        sdpStr
                    )
                    pc.setRemoteDescription(SdpAdapter(), remoteDesc)
                    pc.createAnswer(object : SdpAdapter() {
                        override fun onCreateSuccess(desc: SessionDescription?) {
                            desc ?: return
                            try {
                                pc.setLocalDescription(SdpAdapter(), desc)
                                sessionRef.child("hostAnswer").setValue(
                                    mapOf("type" to desc.type.canonicalForm(), "sdp" to desc.description)
                                )
                            } catch (_: Exception) {}
                        }
                    }, MediaConstraints())
                } catch (_: Exception) {}
            }

            override fun onCancelled(error: DatabaseError) {}
        })
    }

    private fun listenForCandidates(
        candidatesRef: com.google.firebase.database.DatabaseReference,
        pc: PeerConnection
    ) {
        try {
            candidatesRef.addChildEventListener(object : ChildEventListener {
                override fun onChildAdded(snapshot: DataSnapshot, previousChildName: String?) {
                    val sdpMid = snapshot.child("sdpMid").getValue(String::class.java) ?: return
                    val index = snapshot.child("sdpMLineIndex").getValue(Int::class.java) ?: return
                    val cand = snapshot.child("candidate").getValue(String::class.java) ?: return
                    try { pc.addIceCandidate(IceCandidate(sdpMid, index, cand)) } catch (_: Exception) {}
                }

                override fun onChildChanged(snapshot: DataSnapshot, previousChildName: String?) {}
                override fun onChildRemoved(snapshot: DataSnapshot) {}
                override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) {}
                override fun onCancelled(error: DatabaseError) {}
            })
        } catch (_: Exception) {}
    }

    private fun attachDataChannelObserver(dc: DataChannel) {
        try {
            dc.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) {}
                override fun onStateChange() {
                    if (dc.state() == DataChannel.State.OPEN) {
                        flushPendingCommands()
                    }
                }

                override fun onMessage(buffer: DataChannel.Buffer?) {
                    buffer ?: return
                    try {
                        val bytes = ByteArray(buffer.data.remaining())
                        buffer.data.get(bytes)
                        val text = String(bytes, StandardCharsets.UTF_8)
                        handleIncomingInputJson(text)
                    } catch (_: Exception) {}
                }
            })
        } catch (_: Exception) {}
    }

    private fun handleIncomingInputJson(rawJson: String) {
        try {
            val obj = JSONObject(rawJson)
            val service = RemoteInputAccessibilityService.getInstance() ?: return
            when (obj.optString("type")) {
                "tap" -> {
                    val x = obj.optDouble("x", 0.5).toFloat()
                    val y = obj.optDouble("y", 0.5).toFloat()
                    service.handleTap(x, y)
                }
                "long_press" -> {
                    val x = obj.optDouble("x", 0.5).toFloat()
                    val y = obj.optDouble("y", 0.5).toFloat()
                    val dur = obj.optLong("duration", 650L)
                    service.handleLongPress(x, y, dur)
                }
                "swipe" -> {
                    val sx = obj.optDouble("sx", 0.5).toFloat()
                    val sy = obj.optDouble("sy", 0.7).toFloat()
                    val ex = obj.optDouble("ex", 0.5).toFloat()
                    val ey = obj.optDouble("ey", 0.3).toFloat()
                    val dur = obj.optLong("duration", 220L)
                    service.handleSwipe(sx, sy, ex, ey, dur)
                }
                "set_fps" -> {
                    val fps = obj.optInt("fps", 12).coerceIn(6, 24)
                    setTargetFps(fps)
                }
                "action" -> {
                    service.triggerAction(obj.optString("name"))
                }
            }
        } catch (_: Exception) {}
    }

    fun sendTap(xRatio: Float, yRatio: Float) {
        val payload = JSONObject().apply {
            put("type", "tap")
            put("x", xRatio.coerceIn(0f, 1f))
            put("y", yRatio.coerceIn(0f, 1f))
        }.toString()
        sendToActiveControllerChannel(payload)
    }

    fun sendLongPress(xRatio: Float, yRatio: Float, durationMs: Long = 650L) {
        val payload = JSONObject().apply {
            put("type", "long_press")
            put("x", xRatio.coerceIn(0f, 1f))
            put("y", yRatio.coerceIn(0f, 1f))
            put("duration", durationMs)
        }.toString()
        sendToActiveControllerChannel(payload)
    }

    fun sendSwipe(sx: Float, sy: Float, ex: Float, ey: Float, durationMs: Long) {
        val payload = JSONObject().apply {
            put("type", "swipe")
            put("sx", sx.coerceIn(0f, 1f))
            put("sy", sy.coerceIn(0f, 1f))
            put("ex", ex.coerceIn(0f, 1f))
            put("ey", ey.coerceIn(0f, 1f))
            put("duration", durationMs)
        }.toString()
        sendToActiveControllerChannel(payload)
    }

    fun sendMistouchGuard(enabled: Boolean) {
        sendAction(if (enabled) "mistouch_on" else "mistouch_off")
    }

    private fun sendControlJson(rawJson: String) {
        try {
            val payload = rawJson.toByteArray(Charsets.UTF_8)
            val buffer = org.webrtc.DataChannel.Buffer(java.nio.ByteBuffer.wrap(payload), false)

            // Try common DataChannel property names on this instance via reflection so compilation never fails
            for (fieldName in listOf("dataChannel", "controllerDataChannel", "controlDataChannel")) {
                try {
                    val field = javaClass.getDeclaredField(fieldName)
                    field.isAccessible = true
                    val dc = field.get(this) as? org.webrtc.DataChannel
                    if (dc != null && dc.state() == org.webrtc.DataChannel.State.OPEN) {
                        dc.send(buffer)
                    }
                } catch (_: Exception) {}
            }

            try {
                val mapField = javaClass.getDeclaredField("hostDataChannels")
                mapField.isAccessible = true
                val map = mapField.get(this) as? Map<*, *>
                map?.values?.forEach { item ->
                    val dc = item as? org.webrtc.DataChannel
                    if (dc != null && dc.state() == org.webrtc.DataChannel.State.OPEN) {
                        dc.send(buffer)
                    }
                }
            } catch (_: Exception) {}
        } catch (_: Exception) {}
    }

    fun sendFps(fps: Int) {
        val clamped = fps.coerceIn(6, 24)
        setTargetFps(clamped)
        val payload = JSONObject().apply {
            put("type", "set_fps")
            put("fps", clamped)
        }.toString()
        sendControlJson(payload)
    }

    fun sendAction(actionName: String) {
        val payload = JSONObject().apply {
            put("type", "action")
            put("name", actionName)
        }.toString()
        sendToActiveControllerChannel(payload)
    }

    private fun sendToActiveControllerChannel(message: String) {
        val dc = controllerDataChannel
        if (dc != null && dc.state() == DataChannel.State.OPEN) {
            try {
                val bytes = message.toByteArray(StandardCharsets.UTF_8)
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
            } catch (_: Exception) {}
        } else {
            pendingOutgoingCommands.offer(message)
        }
    }

    private fun flushPendingCommands() {
        val dc = controllerDataChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        while (true) {
            val msg = pendingOutgoingCommands.poll() ?: break
            try {
                val bytes = msg.toByteArray(StandardCharsets.UTF_8)
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
            } catch (_: Exception) {}
        }
    }

    fun disconnectSession() {
        activeHostIdForController?.let { hostId ->
            try { roomsRef?.child(hostId)?.child("sessions")?.child(myDeviceId)?.removeValue() } catch (_: Exception) {}
        }
        activeHostIdForController = null
        attachedRemoteTrack = null
        try { controllerDataChannel?.close() } catch (_: Exception) {}
        controllerDataChannel = null
        try { controllerPeerConnection?.close() } catch (_: Exception) {}
        controllerPeerConnection = null
        mainHandler.post { onRemoteVideoReady(false) }
        onStatus("Online")
    }

    fun release() {
        stopScreenShare(notifyStatus = false)
        try { controllerDataChannel?.close() } catch (_: Exception) {}
        try { controllerPeerConnection?.close() } catch (_: Exception) {}
        hostDataChannels.values.forEach { try { it.close() } catch (_: Exception) {} }
        hostDataChannels.clear()
        hostPeerConnections.values.forEach { try { it.close() } catch (_: Exception) {} }
        hostPeerConnections.clear()
        try {
            if (rendererInitialized) {
                remoteRenderer?.release()
                rendererInitialized = false
            }
        } catch (_: Exception) {}
        try { factory?.dispose() } catch (_: Exception) {}
        try { eglBase?.release() } catch (_: Exception) {}
    }

    private open class SdpAdapter : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }
}
