package com.altv.tv.util

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.Executors

/**
 * Cargador de imágenes ligero para logos de canales.
 * - LruCache limitado a 6 MB y recortable bajo presión de memoria.
 * - Una sola descarga por logo (antes se abrían dos conexiones).
 * - Varias vistas que piden la misma URL se actualizan al terminar.
 * - Respeta User-Agent/Referer del canal.
 * - Recuerda los fallos para no reintentar en cada scroll.
 */
object ImageLoader {

    private const val MAX_CACHE_BYTES = 6 * 1024 * 1024
    private const val TARGET_PX = 160
    private const val MAX_LOGO_BYTES = 3 * 1024 * 1024
    private const val MAX_FAILED_KEYS = 512
    private const val FAIL_RETRY_MS = 60_000L
    private const val DEFAULT_USER_AGENT = "ALTV/1.0 (Android TV)"

    private var cache: LruCache<String, Bitmap>? = null
    private val executor = Executors.newFixedThreadPool(2)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pending = HashMap<String, MutableList<WeakReference<ImageView>>>()
    private val failed = Collections.synchronizedMap(HashMap<String, Long>())

    fun init(context: Context) {
        if (cache != null) return
        // En equipos de 1 GB la caché se reduce a la mitad para no competir
        // con el vídeo.
        val activityManager =
            context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val maxBytes = if (activityManager?.isLowRamDevice == true) {
            MAX_CACHE_BYTES / 2
        } else {
            MAX_CACHE_BYTES
        }
        cache = object : LruCache<String, Bitmap>(maxBytes) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }
    }

    /**
     * Carga un logo y lo comparte entre todas las vistas que pidan la misma URL.
     * Si la URL falla, se recuerda para no reintentarla en cada scroll.
     */
    fun load(
        imageView: ImageView,
        url: String?,
        placeholderRes: Int = com.altv.tv.R.drawable.ic_placeholder,
        userAgent: String? = null,
        referer: String? = null
    ) {
        val target = url?.trim()
        if (target.isNullOrEmpty()) {
            imageView.tag = null
            imageView.setImageResource(placeholderRes)
            return
        }
        val key = buildKey(target, userAgent, referer)
        imageView.tag = key

        cache?.get(key)?.let { bitmap ->
            imageView.setImageBitmap(bitmap)
            return
        }
        imageView.setImageResource(placeholderRes)
        val failedAt = failed[key]
        if (failedAt != null && System.currentTimeMillis() - failedAt < FAIL_RETRY_MS) {
            return
        }
        if (failedAt != null) failed.remove(key)

        val startLoad = synchronized(pending) {
            val views = pending.getOrPut(key) { ArrayList() }
            views.removeAll { it.get() == null }
            if (views.none { it.get() === imageView }) {
                views.add(WeakReference(imageView))
            }
            views.size == 1
        }
        if (!startLoad) return

        executor.execute {
            val bitmap = decode(target, userAgent, referer)
            mainHandler.post {
                val views = synchronized(pending) { pending.remove(key) } ?: emptyList()
                if (bitmap != null) {
                    cache?.put(key, bitmap)
                    views.forEach { ref ->
                        val view = ref.get() ?: return@forEach
                        if (view.tag == key) view.setImageBitmap(bitmap)
                    }
                } else {
                    rememberFailure(key)
                    views.forEach { ref ->
                        val view = ref.get() ?: return@forEach
                        if (view.tag == key) view.setImageResource(placeholderRes)
                    }
                }
            }
        }
    }

    /** Libera memoria bajo presión (por ejemplo desde onTrimMemory). */
    fun trim() {
        cache?.let { it.trimToSize(it.maxSize() / 2) }
    }

    fun clear() {
        cache?.evictAll()
        failed.clear()
        synchronized(pending) { pending.clear() }
    }

    private fun rememberFailure(key: String) {
        if (failed.size >= MAX_FAILED_KEYS) failed.clear()
        failed[key] = System.currentTimeMillis()
    }

    private fun buildKey(url: String, userAgent: String?, referer: String?): String =
        if (userAgent == null && referer == null) url
        else "$url|${userAgent.orEmpty()}|${referer.orEmpty()}"

    private fun decode(url: String, userAgent: String?, referer: String?): Bitmap? {
        return try {
            val bytes = readBytes(url, userAgent, referer) ?: return null
            if (bytes.isEmpty()) return null

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / (sample * 2) >= TARGET_PX ||
                bounds.outHeight / (sample * 2) >= TARGET_PX
            ) {
                sample *= 2
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    /**
     * Descarga el logo una sola vez (antes se abrían dos conexiones: una para
     * medir y otra para decodificar), respetando UA/Referer del canal.
     */
    private fun readBytes(url: String, userAgent: String?, referer: String?): ByteArray? {
        val connection = URL(url).openConnection()
        try {
            if (connection is HttpURLConnection) {
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.instanceFollowRedirects = true
                connection.setRequestProperty(
                    "User-Agent",
                    userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT
                )
                referer?.takeIf { it.isNotBlank() }?.let {
                    connection.setRequestProperty("Referer", it)
                }
                if (connection.responseCode !in 200..299) return null
            }
            return connection.getInputStream().use { readLimited(it) }
        } catch (_: Exception) {
            return null
        } finally {
            (connection as? HttpURLConnection)?.disconnect()
        }
    }

    private fun readLimited(input: InputStream): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_LOGO_BYTES) return null
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }
}
