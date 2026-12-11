package com.altv.tv.util

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import java.security.MessageDigest

/** Identificador estable y anónimo del dispositivo para telemetría local. */
object DeviceIdProvider {

    @Volatile
    private var cached: String? = null

    @SuppressLint("HardwareIds")
    fun get(context: Context): String {
        cached?.let { return it }
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        ) ?: "unknown"
        val raw = "$androidId|${Build.MODEL}|${Build.MANUFACTURER}"
        val id = sha256(raw).take(16)
        cached = id
        return id
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
