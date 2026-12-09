package com.fcmawake.agent

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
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

class WebRtcSessionManager(
    private val context: Context,
    private val myDeviceId: String,
    private val onStatus: (String) -> Unit,
    private val onRemoteVideoReady: (VideoTrack) -> Unit
) {
    private val eglBase: EglBase = EglBase.create()
    private var factory: PeerConnectionFactory? = null
    private var videoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var screenCapturer: ScreenCapturerAndroid? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var remoteRenderer: SurfaceViewRenderer? = null

    private var activeHostIdForController: String? = null
    private var controllerPeerConnection: PeerConnection? = null
    private var controllerDataChannel: DataChannel? = null

    private val hostPeerConnections = ConcurrentHashMap<String, PeerConnection>()
    private val hostDataChannels = ConcurrentHashMap<String, DataChannel>()
    private val handledOffers = ConcurrentHashMap.newKeySet<String>()

    private val roomsRef = DeviceRegistry.database.getReference("rooms")

    private val rtcConfig by lazy {
        PeerConnection.RTCConfiguration(
            listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
            )
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
    }

    fun init(renderer: SurfaceViewRenderer?) {
        remoteRenderer = renderer
        renderer?.init(eglBase.eglBaseContext, null)
        renderer?.setMirror(false)

        val initOptions = PeerConnectionFactory.InitializationOptions.builder(context)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(initOptions)

        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)

        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()

        listenForIncomingControllersAsHost()
    }

    fun startScreenShare(projectionData: Intent) {
        val f = factory ?: return
        if (screenCapturer != null) return

        val capturer = ScreenCapturerAndroid(
            projectionData,
            object : MediaProjection.Callback() {
                override fun onStop() {
                    onStatus("Screen capture stopped")
                }
            }
        )
        screenCapturer = capturer

        val helper = SurfaceTextureHelper.create("ScreenCaptureThread", eglBase.eglBaseContext)
        surfaceTextureHelper = helper

        val source = f.createVideoSource(true)
        videoSource = source
        capturer.initialize(helper, context, source.capturerObserver)

        val metrics: DisplayMetrics = context.resources.displayMetrics
        val targetWidth = 720
        val targetHeight = if (metrics.widthPixels > 0) {
            ((metrics.heightPixels.toFloat() / metrics.widthPixels.toFloat()) * targetWidth)
                .toInt().coerceAtLeast(480)
        } else {
            1280
        }
        capturer.startCapture(targetWidth, targetHeight, 20)

        val track = f.createVideoTrack("redstack_screen_track", source)
        track.setEnabled(true)
        localVideoTrack = track

        // Attach local screen track to any already-connected controller peers
        hostPeerConnections.values.forEach { pc ->
            pc.addTrack(track, listOf("redstack_stream"))
        }

        onStatus("Screen share active (${targetWidth}x${targetHeight} @20fps)")
    }

    // Controller side: connect to targetHostId and stream controller's screen + input channel
    fun connectToHost(targetHostId: String) {
        val f = factory ?: return
        activeHostIdForController = targetHostId

        controllerDataChannel?.close()
        controllerPeerConnection?.close()

        val sessionRef = roomsRef.child(targetHostId).child("sessions").child(myDeviceId)
        sessionRef.child("status").setValue("connecting")

        val pc = f.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate ?: return
                val map = mapOf(
                    "sdpMid" to (candidate.sdpMid ?: ""),
                    "sdpMLineIndex" to candidate.sdpMLineIndex,
                    "candidate" to candidate.sdp
                )
                sessionRef.child("controllerCandidates").push().setValue(map)
            }

            override fun onAddStream(stream: MediaStream?) {
                val track = stream?.videoTracks?.firstOrNull() ?: return
                track.setEnabled(true)
                remoteRenderer?.let { track.addSink(it) }
                onRemoteVideoReady(track)
                onStatus("Viewing host $targetHostId")
            }

            override fun onDataChannel(dc: DataChannel?) {
                dc ?: return
                controllerDataChannel = dc
                attachDataChannelObserver(dc)
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                onStatus("Peer ($targetHostId) ICE: ${state?.name ?: "UNKNOWN"}")
                if (state == PeerConnection.IceConnectionState.CONNECTED) {
                    sessionRef.child("status").setValue("active")
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
        }) ?: return

        controllerPeerConnection = pc

        localVideoTrack?.let { track ->
            pc.addTrack(track, listOf("redstack_stream"))
        }

        val dcInit = DataChannel.Init().apply { ordered = true }
        val dc = pc.createDataChannel("input", dcInit)
        if (dc != null) {
            controllerDataChannel = dc
            attachDataChannelObserver(dc)
        }

        pc.createOffer(object : SdpAdapter() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                desc ?: return
                pc.setLocalDescription(SdpAdapter(), desc)
                sessionRef.child("offer").setValue(
                    mapOf("type" to desc.type.canonicalForm(), "sdp" to desc.description)
                )
                listenForAnswerFromHost(sessionRef, pc)
                listenForCandidates(sessionRef.child("hostCandidates"), pc)
                onStatus("Offer sent to $targetHostId")
            }
        }, MediaConstraints())
    }

    // Host side: listen for multiple controllers under rooms/<myDeviceId>/sessions
    private fun listenForIncomingControllersAsHost() {
        val sessionsRef = roomsRef.child(myDeviceId).child("sessions")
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
                handledOffers.remove(controllerId)
                hostDataChannels.remove(controllerId)?.close()
                hostPeerConnections.remove(controllerId)?.close()
                onStatus("Peer $controllerId disconnected")
            }

            override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onCancelled(error: DatabaseError) {}
        })
    }

    private fun watchControllerOffer(
        controllerId: String,
        sessionRef: com.google.firebase.database.DatabaseReference
    ) {
        sessionRef.child("offer").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val typeStr = snapshot.child("type").getValue(String::class.java) ?: return
                val sdpStr = snapshot.child("sdp").getValue(String::class.java) ?: return
                val fingerprint = "$controllerId:${sdpStr.hashCode()}"
                if (!handledOffers.add(fingerprint)) return

                val pc = createHostPeerConnectionForController(controllerId, sessionRef) ?: return
                val remoteDesc = SessionDescription(
                    SessionDescription.Type.fromCanonicalForm(typeStr),
                    sdpStr
                )
                pc.setRemoteDescription(SdpAdapter(), remoteDesc)
                pc.createAnswer(object : SdpAdapter() {
                    override fun onCreateSuccess(desc: SessionDescription?) {
                        desc ?: return
                        pc.setLocalDescription(SdpAdapter(), desc)
                        sessionRef.child("answer").setValue(
                            mapOf("type" to desc.type.canonicalForm(), "sdp" to desc.description)
                        )
                        onStatus("Connected with peer $controllerId (Total: ${hostPeerConnections.size})")
                    }
                }, MediaConstraints())
            }

            override fun onCancelled(error: DatabaseError) {}
        })
    }

    private fun createHostPeerConnectionForController(
        controllerId: String,
        sessionRef: com.google.firebase.database.DatabaseReference
    ): PeerConnection? {
        val f = factory ?: return null
        hostPeerConnections[controllerId]?.close()

        val pc = f.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate ?: return
                val map = mapOf(
                    "sdpMid" to (candidate.sdpMid ?: ""),
                    "sdpMLineIndex" to candidate.sdpMLineIndex,
                    "candidate" to candidate.sdp
                )
                sessionRef.child("hostCandidates").push().setValue(map)
            }

            override fun onAddStream(stream: MediaStream?) {
                val track = stream?.videoTracks?.firstOrNull() ?: return
                track.setEnabled(true)
                remoteRenderer?.let { track.addSink(it) }
                onRemoteVideoReady(track)
                onStatus("Receiving screen from $controllerId")
            }

            override fun onDataChannel(dc: DataChannel?) {
                dc ?: return
                hostDataChannels[controllerId] = dc
                attachDataChannelObserver(dc)
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                onStatus("Peer $controllerId ICE: ${state?.name ?: "UNKNOWN"}")
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
        }) ?: return null

        hostPeerConnections[controllerId] = pc

        localVideoTrack?.let { track ->
            pc.addTrack(track, listOf("redstack_stream"))
        }

        listenForCandidates(sessionRef.child("controllerCandidates"), pc)
        return pc
    }

    private fun listenForAnswerFromHost(
        sessionRef: com.google.firebase.database.DatabaseReference,
        pc: PeerConnection
    ) {
        sessionRef.child("answer").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val typeStr = snapshot.child("type").getValue(String::class.java) ?: return
                val sdpStr = snapshot.child("sdp").getValue(String::class.java) ?: return
                val remoteDesc = SessionDescription(
                    SessionDescription.Type.fromCanonicalForm(typeStr),
                    sdpStr
                )
                pc.setRemoteDescription(SdpAdapter(), remoteDesc)
                onStatus("Session answer applied")
            }

            override fun onCancelled(error: DatabaseError) {}
        })
    }

    private fun listenForCandidates(
        candidatesRef: com.google.firebase.database.DatabaseReference,
        pc: PeerConnection
    ) {
        candidatesRef.addChildEventListener(object : ChildEventListener {
            override fun onChildAdded(snapshot: DataSnapshot, previousChildName: String?) {
                val sdpMid = snapshot.child("sdpMid").getValue(String::class.java) ?: return
                val index = snapshot.child("sdpMLineIndex").getValue(Int::class.java) ?: return
                val cand = snapshot.child("candidate").getValue(String::class.java) ?: return
                pc.addIceCandidate(IceCandidate(sdpMid, index, cand))
            }

            override fun onChildChanged(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onChildRemoved(snapshot: DataSnapshot) {}
            override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onCancelled(error: DatabaseError) {}
        })
    }

    private fun attachDataChannelObserver(dc: DataChannel) {
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                onStatus("Input channel: ${dc.state().name}")
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                buffer ?: return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val text = String(bytes, StandardCharsets.UTF_8)
                handleIncomingInputJson(text)
            }
        })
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
                "swipe" -> {
                    val sx = obj.optDouble("sx", 0.5).toFloat()
                    val sy = obj.optDouble("sy", 0.7).toFloat()
                    val ex = obj.optDouble("ex", 0.5).toFloat()
                    val ey = obj.optDouble("ey", 0.3).toFloat()
                    val dur = obj.optLong("duration", 200L)
                    service.handleSwipe(sx, sy, ex, ey, dur)
                }
            }
        } catch (_: Exception) {
            // Ignore malformed input payload
        }
    }

    fun sendTap(xRatio: Float, yRatio: Float) {
        val payload = JSONObject().apply {
            put("type", "tap")
            put("x", xRatio.coerceIn(0f, 1f))
            put("y", yRatio.coerceIn(0f, 1f))
        }.toString()
        broadcastDataChannel(payload)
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
        broadcastDataChannel(payload)
    }

    private fun broadcastDataChannel(message: String) {
        val bytes = message.toByteArray(StandardCharsets.UTF_8)
        controllerDataChannel?.let { dc ->
            if (dc.state() == DataChannel.State.OPEN) {
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
            }
        }
        hostDataChannels.values.forEach { dc ->
            if (dc.state() == DataChannel.State.OPEN) {
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
            }
        }
    }

    fun release() {
        try {
            screenCapturer?.stopCapture()
        } catch (_: Exception) {}
        screenCapturer?.dispose()
        localVideoTrack?.dispose()
        videoSource?.dispose()
        controllerDataChannel?.close()
        controllerPeerConnection?.close()
        hostDataChannels.values.forEach { it.close() }
        hostDataChannels.clear()
        hostPeerConnections.values.forEach { it.close() }
        hostPeerConnections.clear()
        surfaceTextureHelper?.dispose()
        factory?.dispose()
        eglBase.release()
    }

    private open class SdpAdapter : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }
}
