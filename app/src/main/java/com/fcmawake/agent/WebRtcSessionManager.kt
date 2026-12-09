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
import org.webrtc.RtpReceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

class WebRtcSessionManager(
    private val context: Context,
    private val roomId: String,
    private val onStatus: (String) -> Unit,
    private val onRemoteVideoReady: (VideoTrack) -> Unit
) {
    private val eglBase: EglBase = EglBase.create()
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var videoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var screenCapturer: ScreenCapturerAndroid? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null

    private val roomRef = DeviceRegistry.database.getReference("rooms").child(roomId)

    fun init(remoteRenderer: SurfaceViewRenderer?) {
        remoteRenderer?.init(eglBase.eglBaseContext, null)
        remoteRenderer?.setMirror(false)

        val initOptions = PeerConnectionFactory.InitializationOptions.builder(context)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(initOptions)

        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)

        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()

        val rtcConfig = PeerConnection.RTCConfiguration(
            listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
            )
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }

        peerConnection = factory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate ?: return
                val map = mapOf(
                    "sdpMid" to (candidate.sdpMid ?: ""),
                    "sdpMLineIndex" to candidate.sdpMLineIndex,
                    "candidate" to candidate.sdp
                )
                roomRef.child("candidates").push().setValue(map)
            }

            override fun onTrack(transceiver: RtpReceiver?) {
                val track = transceiver?.track()
                if (track is VideoTrack) {
                    track.setEnabled(true)
                    remoteRenderer?.let { track.addSink(it) }
                    onRemoteVideoReady(track)
                    onStatus("Remote screen stream live")
                }
            }

            override fun onDataChannel(dc: DataChannel?) {
                dc ?: return
                dataChannel = dc
                attachDataChannelObserver(dc)
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                onStatus("ICE: ${state?.name ?: "UNKNOWN"}")
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
        })

        createInputDataChannel()
        listenForRemoteCandidates()
    }

    fun startScreenShare(projectionData: Intent) {
        val f = factory ?: return
        val pc = peerConnection ?: return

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
        pc.addTrack(track, listOf("redstack_stream"))
        onStatus("Screen capturer started (${targetWidth}x${targetHeight} @20fps)")
    }

    private fun createInputDataChannel() {
        val init = DataChannel.Init().apply {
            ordered = true
        }
        val dc = peerConnection?.createDataChannel("input", init)
        if (dc != null) {
            dataChannel = dc
            attachDataChannelObserver(dc)
        }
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
        sendRawData(payload)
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
        sendRawData(payload)
    }

    private fun sendRawData(message: String) {
        val dc = dataChannel
        if (dc == null || dc.state() != DataChannel.State.OPEN) return
        val bytes = message.toByteArray(StandardCharsets.UTF_8)
        val buf = DataChannel.Buffer(ByteBuffer.wrap(bytes), false)
        dc.send(buf)
    }

    fun createAndSendOffer() {
        val pc = peerConnection ?: return
        val constraints = MediaConstraints()
        pc.createOffer(object : SdpAdapter() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                desc ?: return
                pc.setLocalDescription(SdpAdapter(), desc)
                roomRef.child("offer").setValue(
                    mapOf("type" to desc.type.canonicalForm(), "sdp" to desc.description)
                )
                listenForAnswer()
                onStatus("Offer sent to room $roomId")
            }
        }, constraints)
    }

    fun listenForOfferAndCreateAnswer() {
        val pc = peerConnection ?: return
        roomRef.child("offer").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val typeStr = snapshot.child("type").getValue(String::class.java) ?: return
                val sdpStr = snapshot.child("sdp").getValue(String::class.java) ?: return
                val remoteDesc = SessionDescription(SessionDescription.Type.fromCanonicalForm(typeStr), sdpStr)
                pc.setRemoteDescription(SdpAdapter(), remoteDesc)
                pc.createAnswer(object : SdpAdapter() {
                    override fun onCreateSuccess(desc: SessionDescription?) {
                        desc ?: return
                        pc.setLocalDescription(SdpAdapter(), desc)
                        roomRef.child("answer").setValue(
                            mapOf("type" to desc.type.canonicalForm(), "sdp" to desc.description)
                        )
                        onStatus("Answer sent to room $roomId")
                    }
                }, MediaConstraints())
            }

            override fun onCancelled(error: DatabaseError) {}
        })
    }

    private fun listenForAnswer() {
        val pc = peerConnection ?: return
        roomRef.child("answer").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val typeStr = snapshot.child("type").getValue(String::class.java) ?: return
                val sdpStr = snapshot.child("sdp").getValue(String::class.java) ?: return
                val remoteDesc = SessionDescription(SessionDescription.Type.fromCanonicalForm(typeStr), sdpStr)
                pc.setRemoteDescription(SdpAdapter(), remoteDesc)
                onStatus("Remote answer applied")
            }

            override fun onCancelled(error: DatabaseError) {}
        })
    }

    private fun listenForRemoteCandidates() {
        val pc = peerConnection ?: return
        roomRef.child("candidates").addChildEventListener(object : ChildEventListener {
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

    fun release() {
        try {
            screenCapturer?.stopCapture()
        } catch (_: Exception) {}
        screenCapturer?.dispose()
        localVideoTrack?.dispose()
        videoSource?.dispose()
        dataChannel?.close()
        peerConnection?.close()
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
