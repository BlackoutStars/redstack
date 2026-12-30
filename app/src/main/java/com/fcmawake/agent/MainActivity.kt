package com.fcmawake.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.webrtc.SurfaceViewRenderer
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var homePanel: ScrollView
    private lateinit var stagePanel: View
    private lateinit var tvDeviceId: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvStageStatus: TextView
    private lateinit var etRemoteId: EditText
    private lateinit var btnCopyId: Button
    private lateinit var btnShareOnly: Button
    private lateinit var btnRequestSession: Button
    private lateinit var btnOpenAccessibility: Button
    private lateinit var btnOpenFullStage: Button
    private lateinit var btnReconnectStage: Button
    private lateinit var btnToggleFill: Button
    private lateinit var btnExitStage: Button
    private lateinit var btnBack: Button
    private lateinit var btnHome: Button
    private lateinit var btnMistouchGuard: Button
    private lateinit var btnPowerMenu: Button
    private lateinit var btnDisconnect: Button
    private lateinit var remoteVideoView: SurfaceViewRenderer
    private lateinit var touchPulseView: View

    private var myDeviceId: String = ""
    private var lastConnectedHostId: String? = null
    private var sessionManager: WebRtcSessionManager? = null
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            promptAccessibilityIfNeeded()
        }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                val captureIntent = Intent(result.data!!)
                try {
                    startForegroundService(Intent(this, ScreenCaptureService::class.java))
                } catch (_: Exception) {}

                window.decorView.postDelayed({
                    try {
                        ensureSessionManager()?.startScreenShare(captureIntent)
                    } catch (_: Exception) {}
                }, 350L)
            } else {
                updateStatus("Share Cancelled")
            }
        }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        homePanel = findViewById(R.id.homePanel)
        stagePanel = findViewById(R.id.stagePanel)
        tvDeviceId = findViewById(R.id.tvDeviceId)
        tvStatus = findViewById(R.id.tvStatus)
        tvStageStatus = findViewById(R.id.tvStageStatus)
        etRemoteId = findViewById(R.id.etRemoteId)
        btnCopyId = findViewById(R.id.btnCopyId)
        btnShareOnly = findViewById(R.id.btnShareOnly)
        btnRequestSession = findViewById(R.id.btnRequestSession)
        btnOpenAccessibility = findViewById(R.id.btnOpenAccessibility)
        btnOpenFullStage = findViewById(R.id.btnOpenFullStage)
        btnReconnectStage = findViewById(R.id.btnReconnectStage)
        btnToggleFill = findViewById(R.id.btnToggleFill)
        btnExitStage = findViewById(R.id.btnExitStage)
        btnBack = findViewById(R.id.btnBack)
        btnHome = findViewById(R.id.btnHome)
        btnMistouchGuard = findViewById(R.id.btnMistouchGuard)
        btnPowerMenu = findViewById(R.id.btnPowerMenu)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        remoteVideoView = findViewById(R.id.remoteVideoView)
        touchPulseView = findViewById(R.id.touchPulseView)

        myDeviceId = DeviceRegistry.getOrCreateDeviceId(this)
        tvDeviceId.text = myDeviceId

        btnCopyId.setOnClickListener {
            try {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("RedStack ID", myDeviceId))
                Toast.makeText(this, "Copied: $myDeviceId", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {}
        }

        ensureSessionManager()

        DeviceRegistry.goOnline(myDeviceId) { ok ->
            runOnUiThread {
                updateStatus(if (ok) "Online" else "Offline")
            }
        }

        btnShareOnly.setOnClickListener {
            requestScreenCapture()
        }

        btnRequestSession.setOnClickListener {
            val targetId = etRemoteId.text.toString().trim()
            if (targetId.length != 9) {
                Toast.makeText(this, "Enter valid 9-digit ID", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (targetId == myDeviceId) {
                Toast.makeText(this, "Enter another device's 9-digit ID", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lastConnectedHostId = targetId
            DeviceRegistry.notifyConnectAttempt(targetId, myDeviceId)
            showStage(true)
            ensureSessionManager()?.connectToHost(targetId)
        }

        btnReconnectStage.setOnClickListener {
            val targetId = etRemoteId.text.toString().trim().ifEmpty { lastConnectedHostId ?: "" }
            if (targetId.length == 9 && targetId != myDeviceId) {
                lastConnectedHostId = targetId
                ensureSessionManager()?.connectToHost(targetId)
            } else {
                Toast.makeText(this, "Enter remote 9-digit ID first", Toast.LENGTH_SHORT).show()
            }
        }

        btnOpenFullStage.setOnClickListener { showStage(true) }
        btnExitStage.setOnClickListener { showStage(false) }

        btnToggleFill.setOnClickListener {
            val isFill = sessionManager?.toggleFillMode() ?: false
            Toast.makeText(
                this,
                if (isFill) "Mode: Full Fill" else "Mode: Aspect Fit",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnDisconnect.setOnClickListener {
            sessionManager?.disconnectSession()
            showStage(false)
        }

        btnOpenAccessibility.setOnClickListener {
            openAccessibilitySettingsSafe()
        }

        btnBack.setOnClickListener { sessionManager?.sendAction("back") }
        btnHome.setOnClickListener { sessionManager?.sendAction("home") }

        remoteVideoView.setOnTouchListener { v, event ->
            val w = v.width.toFloat()
            val h = v.height.toFloat()
            if (w <= 0f || h <= 0f) return@setOnTouchListener false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTime = System.currentTimeMillis()
                    showTouchPulse(event.x, event.y)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    val heldMs = (System.currentTimeMillis() - downTime).coerceAtLeast(80L)
                    val sx = (downX / w).coerceIn(0f, 1f)
                    val sy = (downY / h).coerceIn(0f, 1f)
                    val ex = (event.x / w).coerceIn(0f, 1f)
                    val ey = (event.y / h).coerceIn(0f, 1f)
                    showTouchPulse(event.x, event.y)

                    if (abs(dx) < 20f && abs(dy) < 20f) {
                        if (heldMs >= 550L) {
                            sessionManager?.sendLongPress(ex, ey, heldMs)
                        } else {
                            sessionManager?.sendTap(ex, ey)
                        }
                    } else {
                        sessionManager?.sendSwipe(sx, sy, ex, ey, heldMs.coerceIn(120L, 600L))
                    }
                    true
                }
                else -> false
            }
        }

        startBackgroundKeepAliveService()
        requestBatteryOptimizationExemptionIfNeeded()
        requestStartupPermissions()
    }

    private fun requestStartupPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        promptAccessibilityIfNeeded()
    }

    private fun promptAccessibilityIfNeeded() {
        if (RemoteInputAccessibilityService.getInstance() != null) return
        try {
            AlertDialog.Builder(this)
                .setTitle("Enable Remote Control")
                .setMessage("Allow RedStack in Accessibility settings so remote touch, Back, and Home work on this device.")
                .setPositiveButton("Open Settings") { _, _ -> openAccessibilitySettingsSafe() }
                .setNegativeButton("Later", null)
                .show()
        } catch (_: Exception) {}
    }

    private fun openAccessibilitySettingsSafe() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Exception) {}
    }

    private fun showTouchPulse(x: Float, y: Float) {
        try {
            touchPulseView.translationX = (x - touchPulseView.width / 2f).coerceAtLeast(0f)
            touchPulseView.translationY = (y - touchPulseView.height / 2f).coerceAtLeast(0f)
            touchPulseView.visibility = View.VISIBLE
            touchPulseView.removeCallbacks(hidePulseRunnable)
            touchPulseView.postDelayed(hidePulseRunnable, 280L)
        } catch (_: Exception) {}
    }

    private val hidePulseRunnable = Runnable {
        touchPulseView.visibility = View.GONE
    }

    private fun showStage(fullScreen: Boolean) {
        homePanel.visibility = if (fullScreen) View.GONE else View.VISIBLE
        stagePanel.visibility = if (fullScreen) View.VISIBLE else View.GONE
        if (fullScreen) {
            sessionManager?.ensureRendererInitialized()
        }
    }

    private fun updateStatus(status: String) {
        tvStatus.text = status
        tvStageStatus.text = status
    }

    private fun ensureSessionManager(): WebRtcSessionManager? {
        sessionManager?.let { return it }
        return try {
            WebRtcSessionManager(
                context = applicationContext,
                myDeviceId = myDeviceId,
                onStatus = { status -> runOnUiThread { updateStatus(status) } },
                onRemoteVideoReady = { ready ->
                    runOnUiThread {
                        if (ready) showStage(true)
                    }
                }
            ).also {
                it.init(remoteVideoView)
                sessionManager = it
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun requestScreenCapture() {
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (_: Exception) {
            updateStatus("Capture Unavailable")
        }
    }


    private fun startBackgroundKeepAliveService() {
        try {
            startForegroundService(Intent(this, ScreenCaptureService::class.java))
        } catch (_: Exception) {}
    }

    private fun requestBatteryOptimizationExemptionIfNeeded() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        try { touchPulseView.removeCallbacks(hidePulseRunnable) } catch (_: Exception) {}
        try { sessionManager?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
