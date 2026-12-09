package com.fcmawake.agent

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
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
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L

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
            tvStatus.text = "Status: Request sent to $targetId"
        }

        btnOpenAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        // Normalized touch/swipe capture on remote view (ready to send via WebRTC DataChannel)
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
                    val dt = System.currentTimeMillis() - downTime
                    val sx = (downX / w).coerceIn(0f, 1f)
                    val sy = (downY / h).coerceIn(0f, 1f)
                    val ex = (event.x / w).coerceIn(0f, 1f)
                    val ey = (event.y / h).coerceIn(0f, 1f)

                    if (abs(dx) < 18f && abs(dy) < 18f) {
                        // Local test hook when AccessibilityService is enabled on same device
                        RemoteInputAccessibilityService.getInstance()?.handleTap(ex, ey)
                    } else {
                        RemoteInputAccessibilityService.getInstance()
                            ?.handleSwipe(sx, sy, ex, ey, dt.coerceAtLeast(100L))
                    }
                    true
                }
                else -> false
            }
        }
    }
}


cat << 'EOF' > codemagic.yaml
workflows:
  android-native-debug:
    name: RedStack Native Android APK
    max_build_duration: 60
    scripts:
      - name: Grant execute permission on gradlew
        chmod +x gradlew
      - name: Build Debug APK
        script: ./gradlew assembleDebug
    artifacts:
      - app/build/outputs/**/*.apk
