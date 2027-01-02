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
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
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
    private lateinit var tvGuardBadge: TextView
    private lateinit var etRemoteId: EditText
    private lateinit var btnCopyId: Button
    private lateinit var btnFps6: Button
    private lateinit var btnFps12: Button
    private lateinit var btnFps24: Button
    private lateinit var btnShareOnly: Button
    private lateinit var btnRequestSession: Button
    private lateinit var btnOpenAccessibility: Button
    private lateinit var btnOpenFullStage: Button
    private lateinit var btnReconnectStage: Button
    private lateinit var btnToggleFill: Button
    private lateinit var btnExitStage: Button
    private lateinit var btnMistouchGuard: Button
    private lateinit var btnWakeScreen: Button
    private lateinit var btnStageFps: Button
    private lateinit var btnPowerMenu: Button
    private lateinit var btnVolUp: Button
    private lateinit var btnVolDown: Button
    private lateinit var btnBack: Button
    private lateinit var btnHome: Button
    private lateinit var btnRecents: Button
    private lateinit var btnDisconnect: Button
    private lateinit var remoteVideoView: SurfaceViewRenderer
    private lateinit var touchPulseView: View

    private var myDeviceId: String = ""
    private var lastConnectedHostId: String? = null
    private var sessionManager: WebRtcSessionManager? = null

    private var currentZoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var isScalingOrPanning = false
    private var mistouchGuardEnabled = false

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

    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var doubleTapDetector: GestureDetector

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        homePanel = findViewById(R.id.homePanel)
        stagePanel = findViewById(R.id.stagePanel)
        tvDeviceId = findViewById(R.id.tvDeviceId)
        tvStatus = findViewById(R.id.tvStatus)
        tvStageStatus = findViewById(R.id.tvStageStatus)
        tvGuardBadge = findViewById(R.id.tvGuardBadge)
        etRemoteId = findViewById(R.id.etRemoteId)
        btnCopyId = findViewById(R.id.btnCopyId)
        btnFps6 = findViewById(R.id.btnFps6)
        btnFps12 = findViewById(R.id.btnFps12)
        btnFps24 = findViewById(R.id.btnFps24)
        btnShareOnly = findViewById(R.id.btnShareOnly)
        btnRequestSession = findViewById(R.id.btnRequestSession)
        btnOpenAccessibility = findViewById(R.id.btnOpenAccessibility)
        btnOpenFullStage = findViewById(R.id.btnOpenFullStage)
        btnReconnectStage = findViewById(R.id.btnReconnectStage)
        btnToggleFill = findViewById(R.id.btnToggleFill)
        btnExitStage = findViewById(R.id.btnExitStage)
        btnMistouchGuard = findViewById(R.id.btnMistouchGuard)
        btnWakeScreen = findViewById(R.id.btnWakeScreen)
        btnStageFps = findViewById(R.id.btnStageFps)
        btnPowerMenu = findViewById(R.id.btnPowerMenu)
        btnVolUp = findViewById(R.id.btnVolUp)
        btnVolDown = findViewById(R.id.btnVolDown)
        btnBack = findViewById(R.id.btnBack)
        btnHome = findViewById(R.id.btnHome)
        btnRecents = findViewById(R.id.btnRecents)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        remoteVideoView = findViewById(R.id.remoteVideoView)
        touchPulseView = findViewById(R.id.touchPulseView)

        myDeviceId = DeviceRegistry.getOrCreateDeviceId(this)
        tvDeviceId.text = myDeviceId
        syncGuardUi()
        updateFpsButtons(12)

        setupZoomAndTapDetectors()

        btnCopyId.setOnClickListener {
            try {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("RedStack ID", myDeviceId))
                Toast.makeText(this, "Copied: $myDeviceId", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {}
        }

        btnFps6.setOnClickListener { applyFps(6) }
        btnFps12.setOnClickListener { applyFps(12) }
        btnFps24.setOnClickListener { applyFps(24) }

        ensureSessionManager()

        DeviceRegistry.goOnline(myDeviceId) { ok ->
            runOnUiThread { updateStatus(if (ok) "Online" else "Offline") }
        }

        btnShareOnly.setOnClickListener { requestScreenCapture() }

        btnRequestSession.setOnClickListener {
            val targetId = etRemoteId.text.toString().trim()
            if (targetId.length != 9 || targetId == myDeviceId) {
                Toast.makeText(this, "Enter another device's 9-digit ID", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lastConnectedHostId = targetId
            DeviceRegistry.notifyConnectAttempt(targetId, myDeviceId)
            resetZoom()
            showStage(true)
            ensureSessionManager()?.connectToHost(targetId)
        }

        btnReconnectStage.setOnClickListener {
            val targetId = etRemoteId.text.toString().trim().ifEmpty { lastConnectedHostId ?: "" }
            if (targetId.length == 9 && targetId != myDeviceId) {
                lastConnectedHostId = targetId
                ensureSessionManager()?.connectToHost(targetId)
            }
        }

        btnOpenFullStage.setOnClickListener { showStage(true) }
        btnExitStage.setOnClickListener { showStage(false) }

        btnToggleFill.setOnClickListener {
            val isFill = sessionManager?.toggleFillMode() ?: false
            btnToggleFill.text = if (isFill) "Fill" else "Fit"
        }

        btnDisconnect.setOnClickListener {
            if (mistouchGuardEnabled) {
                mistouchGuardEnabled = false
                sessionManager?.sendMistouchGuard(false)
                syncGuardUi()
            }
            sessionManager?.disconnectSession()
            resetZoom()
            showStage(false)
        }

        btnOpenAccessibility.setOnClickListener { openAccessibilitySettingsSafe() }

        btnWakeScreen.setOnClickListener { sessionManager?.sendAction("wake_screen") }
        btnStageFps.setOnClickListener {
            val next = when (sessionManager?.getTargetFps() ?: 12) {
                6 -> 12
                12 -> 24
                else -> 6
            }
            applyFps(next)
        }
        btnBack.setOnClickListener { sessionManager?.sendAction("back") }
        btnHome.setOnClickListener { sessionManager?.sendAction("home") }
        btnRecents.setOnClickListener { sessionManager?.sendAction("recents") }
        btnVolUp.setOnClickListener { sessionManager?.sendAction("vol_up") }
        btnVolDown.setOnClickListener { sessionManager?.sendAction("vol_down") }

        btnPowerMenu.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Lock / Power Actions")
                .setItems(arrayOf("Lock Screen (Android 9+)", "Power Menu Dialog")) { _, which ->
                    if (which == 0) sessionManager?.sendAction("lock_screen")
                    else sessionManager?.sendAction("power_dialog")
                }
                .show()
        }

        btnMistouchGuard.setOnClickListener {
            if (!mistouchGuardEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } catch (_: Exception) {}
                Toast.makeText(this, "Enable Display over other apps first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            mistouchGuardEnabled = !mistouchGuardEnabled
            sessionManager?.sendMistouchGuard(mistouchGuardEnabled)
            syncGuardUi()
        }

        remoteVideoView.setOnTouchListener { v, event ->
            val w = v.width.toFloat()
            val h = v.height.toFloat()
            if (w <= 0f || h <= 0f) return@setOnTouchListener false

            scaleDetector.onTouchEvent(event)
            doubleTapDetector.onTouchEvent(event)

            if (event.pointerCount > 1) {
                isScalingOrPanning = true
                return@setOnTouchListener true
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTime = System.currentTimeMillis()
                    isScalingOrPanning = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (currentZoom > 1.05f) {
                        val moveDx = event.x - downX
                        val moveDy = event.y - downY
                        if (abs(moveDx) > 10f || abs(moveDy) > 10f) {
                            isScalingOrPanning = true
                            panX = (panX + moveDx).coerceIn(-w * 0.7f, w * 0.7f)
                            panY = (panY + moveDy).coerceIn(-h * 0.7f, h * 0.7f)
                            remoteVideoView.translationX = panX
                            remoteVideoView.translationY = panY
                            downX = event.x
                            downY = event.y
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (isScalingOrPanning) {
                        isScalingOrPanning = false
                        return@setOnTouchListener true
                    }
                    val dx = event.x - downX
                    val dy = event.y - downY
                    val heldMs = (System.currentTimeMillis() - downTime).coerceAtLeast(80L)
                    val start = screenToNormalizedRemote(downX, downY, w, h)
                    val end = screenToNormalizedRemote(event.x, event.y, w, h)
                    showTouchPulse(event.x, event.y)

                    if (abs(dx) < 20f && abs(dy) < 20f) {
                        if (heldMs >= 550L) sessionManager?.sendLongPress(end.first, end.second, heldMs)
                        else sessionManager?.sendTap(end.first, end.second)
                    } else {
                        sessionManager?.sendSwipe(start.first, start.second, end.first, end.second, heldMs.coerceIn(120L, 600L))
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

    private fun applyFps(fps: Int) {
        ensureSessionManager()?.sendFps(fps)
        updateFpsButtons(fps)
        Toast.makeText(this, "FPS set to $fps", Toast.LENGTH_SHORT).show()
    }

    private fun updateFpsButtons(activeFps: Int) {
        val activeColor = ContextCompat.getColor(this, R.color.rs_crimson)
        val idleColor = ContextCompat.getColor(this, R.color.rs_surface_elevated)
        btnFps6.setBackgroundColor(if (activeFps == 6) activeColor else idleColor)
        btnFps12.setBackgroundColor(if (activeFps == 12) activeColor else idleColor)
        btnFps24.setBackgroundColor(if (activeFps == 24) activeColor else idleColor)
        btnStageFps.text = "${activeFps}fps"
    }

    private fun syncGuardUi() {
        val activeColor = ContextCompat.getColor(this, R.color.rs_crimson)
        val idleColor = ContextCompat.getColor(this, R.color.rs_surface_elevated)
        btnMistouchGuard.text = if (mistouchGuardEnabled) "Overlay: ON" else "Overlay: OFF"
        btnMistouchGuard.setBackgroundColor(if (mistouchGuardEnabled) activeColor else idleColor)
        tvGuardBadge.text = if (mistouchGuardEnabled) "OVERLAY: ON" else "OVERLAY: OFF"
        tvGuardBadge.setBackgroundColor(if (mistouchGuardEnabled) activeColor else idleColor)
    }

    private fun setupZoomAndTapDetectors() {
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                currentZoom = (currentZoom * detector.scaleFactor).coerceIn(1f, 4f)
                remoteVideoView.scaleX = currentZoom
                remoteVideoView.scaleY = currentZoom
                if (currentZoom <= 1.02f) resetZoom()
                return true
            }
        })

        doubleTapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (currentZoom > 1.05f) {
                    resetZoom()
                } else {
                    currentZoom = 2.4f
                    remoteVideoView.scaleX = currentZoom
                    remoteVideoView.scaleY = currentZoom
                }
                isScalingOrPanning = true
                return true
            }
        })
    }

    private fun resetZoom() {
        currentZoom = 1f
        panX = 0f
        panY = 0f
        remoteVideoView.scaleX = 1f
        remoteVideoView.scaleY = 1f
        remoteVideoView.translationX = 0f
        remoteVideoView.translationY = 0f
    }

    private fun screenToNormalizedRemote(viewX: Float, viewY: Float, width: Float, height: Float): Pair<Float, Float> {
        val centerX = width / 2f
        val centerY = height / 2f
        val unshiftedX = (viewX - centerX - panX) / currentZoom + centerX
        val unshiftedY = (viewY - centerY - panY) / currentZoom + centerY
        return Pair((unshiftedX / width).coerceIn(0f, 1f), (unshiftedY / height).coerceIn(0f, 1f))
    }

    private fun requestStartupPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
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
                .setMessage("Allow RedStack in Accessibility settings so remote touch, Back, Home, Tabs, Volume, and Lock work.")
                .setPositiveButton("Open Settings") { _, _ -> openAccessibilitySettingsSafe() }
                .setNegativeButton("Later", null)
                .show()
        } catch (_: Exception) {}
    }

    private fun openAccessibilitySettingsSafe() {
        try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) {}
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

    private val hidePulseRunnable = Runnable { touchPulseView.visibility = View.GONE }

    private fun showStage(fullScreen: Boolean) {
        homePanel.visibility = if (fullScreen) View.GONE else View.VISIBLE
        stagePanel.visibility = if (fullScreen) View.VISIBLE else View.GONE
        if (fullScreen) sessionManager?.ensureRendererInitialized()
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
                onRemoteVideoReady = { ready -> runOnUiThread { if (ready) showStage(true) } }
            ).also {
                it.init(remoteVideoView)
                sessionManager = it
            }
        } catch (_: Exception) { null }
    }

    private fun requestScreenCapture() {
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (_: Exception) { updateStatus("Capture Unavailable") }
    }

    private fun startBackgroundKeepAliveService() {
        try { startForegroundService(Intent(this, ScreenCaptureService::class.java)) } catch (_: Exception) {}
    }

    private fun requestBatteryOptimizationExemptionIfNeeded() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    })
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
