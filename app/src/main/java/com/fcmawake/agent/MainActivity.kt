package com.fcmawake.agent

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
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
    private lateinit var btnCopyId: Button
    private lateinit var btnRequestSession: Button
    private lateinit var btnOpenAccessibility: Button
    private lateinit var remoteVideoView: SurfaceViewRenderer

    private var myDeviceId: String = ""
    private var pendingTargetHostId: String? = null
    private var sessionManager: WebRtcSessionManager? = null
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                val serviceIntent = Intent(this, ScreenCaptureService::class.java)
                startForegroundService(serviceIntent)

                val mgr = ensureSessionManager()
                mgr.startScreenShare(result.data!!)
                pendingTargetHostId?.let { targetId ->
                    mgr.connectToHost(targetId)
                }
            } else {
                tvStatus.text = "Permission Denied"
            }
        }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvDeviceId = findViewById(R.id.tvDeviceId)
        tvStatus = findViewById(R.id.tvStatus)
        etRemoteId = findViewById(R.id.etRemoteId)
        btnCopyId = findViewById(R.id.btnCopyId)
        btnRequestSession = findViewById(R.id.btnRequestSession)
        btnOpenAccessibility = findViewById(R.id.btnOpenAccessibility)
        remoteVideoView = findViewById(R.id.remoteVideoView)

        myDeviceId = DeviceRegistry.generateNineDigitId()
        tvDeviceId.text = myDeviceId

        btnCopyId.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("RedStack ID", myDeviceId))
            Toast.makeText(this, "Copied ID: $myDeviceId", Toast.LENGTH_SHORT).show()
        }

        ensureSessionManager()

        DeviceRegistry.goOnline(myDeviceId) { ok ->
            runOnUiThread {
                tvStatus.text = if (ok) "Online" else "Offline"
            }
        }

        btnRequestSession.setOnClickListener {
            val targetId = etRemoteId.text.toString().trim()
            if (targetId.length != 9) {
                Toast.makeText(this, "Enter valid 9-digit ID", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (targetId == myDeviceId) {
                Toast.makeText(this, "Enter another user's 9-digit ID", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pendingTargetHostId = targetId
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

    private fun ensureSessionManager(): WebRtcSessionManager {
        sessionManager?.let { return it }
        return WebRtcSessionManager(
            context = applicationContext,
            myDeviceId = myDeviceId,
            onStatus = { status -> runOnUiThread { tvStatus.text = status } },
            onRemoteVideoReady = { /* Remote video attached to remoteVideoView */ }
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
