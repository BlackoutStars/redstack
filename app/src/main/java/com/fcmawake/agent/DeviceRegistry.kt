package com.fcmawake.agent

import android.content.Context
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ServerValue
import java.security.SecureRandom

object DeviceRegistry {
    const val DB_URL =
        "https://fcm-awake-default-rtdb.asia-southeast1.firebasedatabase.app/"
    private const val PREFS_NAME = "redstack_prefs"
    private const val KEY_DEVICE_ID = "device_id"

    val database: FirebaseDatabase by lazy {
        FirebaseDatabase.getInstance(DB_URL)
    }

    fun getOrCreateDeviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_DEVICE_ID, null)
        if (!saved.isNullOrBlank() && saved.length == 9 && saved.all { it.isDigit() }) {
            return saved
        }
        val value = 100_000_000 + SecureRandom().nextInt(900_000_000)
        val generated = value.toString()
        prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    fun goOnline(deviceId: String, onDone: (Boolean) -> Unit = {}) {
        try {
            val ref = database.getReference("devices").child(deviceId)
            ref.child("status").onDisconnect().setValue("offline")
            ref.child("lastSeen").onDisconnect().setValue(ServerValue.TIMESTAMP)

            val payload = mapOf(
                "status" to "online",
                "permission" to "granted",
                "lastSeen" to ServerValue.TIMESTAMP
            )

            ref.setValue(payload)
                .addOnSuccessListener { onDone(true) }
                .addOnFailureListener { onDone(false) }
        } catch (_: Exception) {
            onDone(false)
        }
    }

    fun notifyConnectAttempt(hostDeviceId: String, controllerId: String) {
        try {
            val ref = database.getReference("devices").child(hostDeviceId)
            ref.child("lastController").setValue(controllerId)
            ref.child("lastPing").setValue(ServerValue.TIMESTAMP)
        } catch (_: Exception) {}
    }
}
