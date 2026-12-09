package com.fcmawake.agent

import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ServerValue
import java.security.SecureRandom

object DeviceRegistry {
    const val DB_URL =
        "https://fcm-awake-default-rtdb.asia-southeast1.firebasedatabase.app/"

    val database: FirebaseDatabase by lazy {
        FirebaseDatabase.getInstance(DB_URL)
    }

    fun generateNineDigitId(): String {
        val value = 100_000_000 + SecureRandom().nextInt(900_000_000)
        return value.toString()
    }

    fun goOnline(deviceId: String, onDone: (Boolean) -> Unit = {}) {
        val ref = database.getReference("devices").child(deviceId)
        ref.child("status").onDisconnect().setValue("offline")
        ref.child("lastSeen").onDisconnect().setValue(ServerValue.timestamp())

        val payload = mapOf(
            "status" to "online",
            "requestFrom" to "",
            "permission" to "pending",
            "lastSeen" to ServerValue.timestamp()
        )

        ref.setValue(payload)
            .addOnSuccessListener { onDone(true) }
            .addOnFailureListener { onDone(false) }
    }

    fun sendConnectionRequest(hostDeviceId: String, controllerId: String) {
        val ref = database.getReference("devices").child(hostDeviceId)
        ref.child("requestFrom").setValue(controllerId)
        ref.child("permission").setValue("pending")
    }
}
