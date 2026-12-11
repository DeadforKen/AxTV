package com.altv.tv.util

import android.content.Context
import android.util.Log
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Telemetría ligera y no bloqueante.
 * - Siempre registra eventos en Logcat (tag ALTV-TEL).
 * - Si el usuario configura "telemetry_endpoint" en ajustes, envía un POST
 *   JSON por HttpURLConnection en un hilo único de baja prioridad.
 */
object TelemetryReporter {

    private const val TAG = "ALTV-TEL"
    private const val PREFS = "altv_settings"
    private const val KEY_ENDPOINT = "telemetry_endpoint"

    private val executor = ThreadPoolExecutor(
        0, 1, 30, TimeUnit.SECONDS,
        LinkedBlockingQueue(64),
        { r -> Thread(r, "altv-telemetry").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy()
    )

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date())

    fun setEndpoint(context: Context, endpoint: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENDPOINT, endpoint?.trim()?.ifEmpty { null })
            .apply()
    }

    fun endpoint(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ENDPOINT, null)

    fun track(context: Context, event: String, vararg params: Pair<String, String>) {
        Log.i(TAG, buildString {
            append(event)
            params.forEach { (k, v) -> append(" | ").append(k).append('=').append(v) }
        })

        val url = endpoint(context) ?: return
        val payload = JSONObject().apply {
            put("event", event)
            put("ts", timestamp())
            put("device", DeviceIdProvider.get(context))
            put("app", "ALTV")
            val extras = JSONObject()
            params.forEach { (k, v) -> extras.put(k, v) }
            put("params", extras)
        }.toString()

        executor.execute {
            runCatching {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 6_000
                conn.readTimeout = 6_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload) }
                conn.responseCode
                conn.disconnect()
            }
        }
    }
}
