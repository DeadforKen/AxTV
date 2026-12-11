package com.altv.tv.data

import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** Resultado de la comprobación previa de canales. */
data class PreCheckResult(
    val total: Int,
    val aliveIds: List<Long>,
    val deadIds: List<Long>,
    /** Casi todo falló: probablemente sea la red, no los canales. */
    val suspicious: Boolean
)

/**
 * Comprobación previa ("pre-check") de canales.
 *
 * Sondea cada URL de la lista con una petición corta y en paralelo: los
 * canales que responden quedan visibles y los que no responden se ocultan.
 * No toca la base de datos; devuelve el resultado para que el llamador decida.
 */
class ChannelPreCheck(
    private val parallelism: Int = DEFAULT_PARALLELISM,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS
) {

    suspend fun run(
        channels: List<Channel>,
        onProgress: suspend (channel: Channel, alive: Boolean) -> Unit = { _, _ -> }
    ): PreCheckResult = coroutineScope {
        val alive = Collections.synchronizedList(ArrayList<Long>(channels.size))
        val dead = Collections.synchronizedList(ArrayList<Long>())
        val next = AtomicInteger(0)
        val workers = minOf(parallelism, channels.size).coerceAtLeast(1)

        List(workers) {
            async(Dispatchers.IO) {
                while (true) {
                    val index = next.getAndIncrement()
                    if (index >= channels.size) break
                    val channel = channels[index]
                    val ok = probe(channel)
                    if (ok) alive.add(channel.id) else dead.add(channel.id)
                    withContext(Dispatchers.Main) { onProgress(channel, ok) }
                }
            }
        }.awaitAll()

        PreCheckResult(
            total = channels.size,
            aliveIds = alive.toList(),
            deadIds = dead.toList(),
            // Si no respondió ninguno, lo que falla es la red, no los canales.
            suspicious = channels.isNotEmpty() && dead.size == channels.size
        )
    }

    /** Una petición corta basta: 2xx/3xx responde, 4xx/5xx o timeout = caído. */
    private suspend fun probe(channel: Channel): Boolean = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            val url = channel.streamUrl
            // rtsp/rtmp/udp no se pueden sondear por HTTP: se dejan visibles en
            // vez de ocultar un canal que quizá funcione.
            if (!url.startsWith("http", ignoreCase = true)) return@withContext true
            val active = URL(url).openConnection() as? HttpURLConnection
                ?: return@withContext false
            connection = active
            active.requestMethod = "GET"
            active.connectTimeout = connectTimeoutMs
            active.readTimeout = readTimeoutMs
            active.instanceFollowRedirects = true
            active.useCaches = false
            // Sin cabecera Range: muchos servidores IPTV la rechazan (400/405)
            // y el canal acabaría oculto siendo válido. Solo se leen cabeceras.
            active.setRequestProperty("Accept-Encoding", "identity")
            active.setRequestProperty(
                "User-Agent",
                channel.userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT
            )
            channel.referer?.takeIf { it.isNotBlank() }?.let {
                active.setRequestProperty("Referer", it)
            }
            active.responseCode in 200..399
        } catch (_: Exception) {
            false
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    companion object {
        // Sondeos solo de cabeceras (IO puro): 16 a la vez acortan a la mitad
        // el tiempo de comprobación en listas grandes sin apenas memoria.
        private const val DEFAULT_PARALLELISM = 16
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 4_000
        private const val DEFAULT_READ_TIMEOUT_MS = 5_000
        private const val DEFAULT_USER_AGENT = "ALTV/1.0 (Android TV; ExoPlayer)"
    }
}
