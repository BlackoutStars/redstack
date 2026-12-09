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
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.ScreenCapturerAndroid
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
                    "sdpMid" to candidate.sdpMid,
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
            override fun onAddStream(stream: org.webrtc.MediaStream?) {}
            override fun onRemoveStream(stream: org.webrtc.MediaStream?) {}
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
        pc.addTrack(track)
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
        dc.registerObserver

cat << 'EOF' > app/src/main/java/com/fcmawake/agent/MainActivity.kt
package com.fcmawake.agent

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.webrtc.SurfaceViewRenderer
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var tvDeviceId: TextView
    private lateinit var tvStatus: TextView
    private lateinit var etRemoteId: EditText
    private lateinit var btnRequestSession: Button
    private lateinit var btnOpenAccessibility: Button
    private lateinit var remoteVideoView: SurfaceViewRenderer

    private var myDeviceId: String = ""
    private var sessionManager: WebRtcSessionManager? = null
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                val serviceIntent = Intent(this, ScreenCaptureService::class.java)
                startForegroundService(serviceIntent)

                val mgr = ensureSessionManager(myDeviceId)
                mgr.startScreenShare(result.data!!)
                mgr.createAndSendOffer()
            } else {
                tvStatus.text = "Status: Screen share permission denied"
            }
        }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvDeviceId = findViewById(R.id.tvDeviceId)
        tvStatus = findViewById(R.id.tvStatus)
        etRemoteId = findViewById(R.id.etRemoteId)
        btnRequestSession = findViewById(R.id.btnRequestSession)
        btnOpenAccessibility = findViewById(R.id.btnOpenAccessibility)
        remoteVideoView = findViewById(R.id.remoteVideoView)

        myDeviceId = DeviceRegistry.generateNineDigitId()
        tvDeviceId.text = myDeviceId

        val mgr = ensureSessionManager(myDeviceId)
        mgr.listenForOfferAndCreateAnswer()

        DeviceRegistry.goOnline(myDeviceId) { ok ->
            runOnUiThread {
                tvStatus.text = if (ok) {
                    "Status: Online in Firebase RTDB"
                } else {
                    "Status: RTDB registration failed"
                }
            }
        }

        btnRequestSession.setOnClickListener {
            val targetId = etRemoteId.text.toString().trim()
            if (targetId.length != 9) {
                Toast.makeText(this, "Enter valid 9-digit ID", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            DeviceRegistry.sendConnectionRequest(targetId, myDeviceId)
            requestScreenCapture()
        }

        btnOpenAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        remoteVideoView.setOnTouchListener { v, event ->
            val w = v.width.toFloat()
            val h = v.height.toFloat()
            if (w <= 0f || h <= 0f) return@setOnTouchListener false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTime = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    val dt = (System.currentTimeMillis() - downTime).coerceAtLeast(100L)
                    val sx = (downX / w).coerceIn(0f, 1f)
                    val sy = (downY / h).coerceIn(0f, 1f)
                    val ex = (event.x / w).coerceIn(0f, 1f)
                    val ey = (event.y / h).coerceIn(0f, 1f)

                    if (abs(dx) < 18f && abs(dy) < 18f) {
                        sessionManager?.sendTap(ex, ey)
                        RemoteInputAccessibilityService.getInstance()?.handleTap(ex, ey)
                    } else {
                        sessionManager?.sendSwipe(sx, sy, ex, ey, dt)
                        RemoteInputAccessibilityService.getInstance()
                            ?.handleSwipe(sx, sy, ex, ey, dt)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun ensureSessionManager(roomId: String): WebRtcSessionManager {
        sessionManager?.let { return it }
        return WebRtcSessionManager(
            context = applicationContext,
            roomId = roomId,
            onStatus = { status -> runOnUiThread { tvStatus.text = "Status: $status" } },
            onRemoteVideoReady = { /* Track attached to remoteVideoView */ }
        ).also {
            it.init(remoteVideoView)
            sessionManager = it
        }
    }

    private fun requestScreenCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    override fun onDestroy() {
        sessionManager?.release()
        super.onDestroy()
    }
}
