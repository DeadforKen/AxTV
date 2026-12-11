package com.altv.tv.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.altv.tv.parser.JsonCatalogParser
import com.altv.tv.parser.M3uStreamParser
import com.altv.tv.parser.XmltvParser
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Repositorio central: SQLite (WAL) + red con HttpURLConnection.
 * Todas las operaciones son suspend y se ejecutan en Dispatchers.IO.
 */
class ChannelRepository(private val context: Context, private val db: DatabaseHelper) {

    // ---------- Consultas ----------

    suspend fun getPlaylists(): List<Playlist> = withContext(Dispatchers.IO) {
        db.getAllPlaylists()
    }

    suspend fun getChannelsForEnabledPlaylists(): List<Channel> = withContext(Dispatchers.IO) {
        db.getChannelsForPlaylists(db.getEnabledPlaylistIds())
    }

    suspend fun getAllChannels(): List<Channel> = withContext(Dispatchers.IO) {
        db.getAllChannels()
    }

    suspend fun searchChannels(query: String): List<Channel> = withContext(Dispatchers.IO) {
        db.searchChannels(query.trim())
    }

    suspend fun getFavorites(): List<Channel> = withContext(Dispatchers.IO) {
        db.getFavorites()
    }

    suspend fun getCategories(): List<Pair<String, Int>> = withContext(Dispatchers.IO) {
        db.getCategories()
    }

    suspend fun setFavorite(channel: Channel, favorite: Boolean) = withContext(Dispatchers.IO) {
        db.setFavorite(channel.id, favorite)
    }

    suspend fun getChannel(id: Long): Channel? = withContext(Dispatchers.IO) {
        db.getChannel(id)
    }

    suspend fun setChannelPosition(channelId: Long, positionMs: Long) = withContext(Dispatchers.IO) {
        db.setChannelPosition(channelId, positionMs)
    }

    // ---------- Mutaciones de listas ----------

    suspend fun addRemotePlaylist(name: String, url: String): Long = withContext(Dispatchers.IO) {
        val trimmedUrl = url.trim()
        // Evitar duplicados por URL
        db.getPlaylistByUrl(trimmedUrl)?.let { return@withContext it.id }
        db.insertPlaylist(
            Playlist(
                name = name.ifBlank { nameFromUrl(trimmedUrl) },
                url = trimmedUrl,
                kind = guessKindFromUrl(trimmedUrl)
            )
        )
    }

    suspend fun updatePlaylist(playlist: Playlist) = withContext(Dispatchers.IO) {
        db.updatePlaylist(playlist)
    }

    suspend fun deletePlaylist(id: Long) = withContext(Dispatchers.IO) {
        db.deletePlaylist(id)
    }

    suspend fun setPlaylistEnabled(id: Long, enabled: Boolean) = withContext(Dispatchers.IO) {
        db.getPlaylist(id)?.let { db.updatePlaylist(it.copy(enabled = enabled)) }
    }

    // ---------- Importación local (SAF / content://) ----------

    suspend fun importLocalPlaylist(uri: Uri, displayName: String?): Playlist = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        val name = displayName?.ifBlank { null }
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "Lista local"
        val uriString = uri.toString()
        // Si ya existe una lista con esa URI, re-sincronizarla en lugar de duplicar
        db.getPlaylistByUrl(uriString)?.let { existing ->
            try {
                syncPlaylist(existing)
            } catch (_: Exception) {
            }
            val refreshed = db.getPlaylist(existing.id) ?: existing
            return@withContext refreshed.copy(channelCount = db.countChannels(existing.id))
        }
        val playlist = Playlist(
            name = name,
            url = uriString,
            kind = detectKindFromUri(uri),
            updatedAt = System.currentTimeMillis()
        )
        val id = db.insertPlaylist(playlist)
        val saved = playlist.copy(id = id)
        try {
            syncPlaylist(saved)
        } catch (_: Exception) {
            // La lista queda creada aunque el primer parseo falle
        }
        db.getPlaylist(id)?.let { saved ->
            return@withContext saved.copy(channelCount = db.countChannels(id))
        }
        saved.copy(channelCount = 0)
    }

    // ---------- Sincronización ----------

    /**
     * Descarga (o lee) la lista y reemplaza sus canales en una transacción.
     * Devuelve el número de canales importados.
     */
    suspend fun syncPlaylist(playlist: Playlist): Int = withContext(Dispatchers.IO) {
        val raw = openPlaylistStream(playlist)
            ?: throw IllegalStateException("No se pudo abrir la fuente de la lista")

        raw.use { input ->
            // Espiar los primeros bytes sin consumirlos para detectar el formato real
            val probe = PushbackInputStream(input, 16)
            val buf = ByteArray(16)
            val read = probe.read(buf)
            if (read > 0) probe.unread(buf, 0, read)
            val head = String(buf, 0, read.coerceAtLeast(0), Charsets.UTF_8)
                .trimStart()
                .removePrefix("\uFEFF")
            if (head.isEmpty()) {
                throw IllegalStateException("La lista está vacía o no se pudo leer")
            }
            if (head.startsWith("<")) {
                throw IllegalStateException("Formato XML/EPG no soportado (usa .m3u o .json)")
            }

            val kind = when {
                head.startsWith("[") || head.startsWith("{") -> PlaylistKind.JSON
                playlist.kind == PlaylistKind.JSON && !head.startsWith("#") -> PlaylistKind.JSON
                else -> PlaylistKind.M3U
            }

            var parsedEpgUrl: String? = null
            val parsed = when (kind) {
                PlaylistKind.JSON -> JsonCatalogParser.parse(probe, playlist.id)
                else -> {
                    val result = M3uStreamParser.parse(probe, playlist.id)
                    parsedEpgUrl = result.epgUrl
                    result.channels
                }
            }

            // Dedup por URL de stream dentro de la lista (evita canales repetidos)
            val deduped = parsed.distinctBy { it.streamUrl }
            // Evita borrar los canales guardados si la descarga vino vacía o rota.
            if (deduped.isEmpty()) {
                throw IllegalStateException("La lista no contiene canales válidos")
            }

            // Preservar favoritos, posición, tvg-id y fallos de entradas existentes por URL
            val previousByUrl = db.getChannelsForPlaylists(listOf(playlist.id))
                .associateBy { it.streamUrl }
            val merged = deduped.map { ch ->
                val old = previousByUrl[ch.streamUrl] ?: return@map ch
                ch.copy(
                    isFavorite = old.isFavorite,
                    lastPositionMs = old.lastPositionMs,
                    tvgId = ch.tvgId ?: old.tvgId,
                    failCount = old.failCount
                )
            }

            db.replaceChannelsForPlaylist(playlist.id, merged)
            val updated = playlist.copy(
                kind = kind,
                updatedAt = System.currentTimeMillis(),
                epgUrl = parsedEpgUrl ?: playlist.epgUrl
            )
            db.updatePlaylist(updated)

            // Sincronizar la guía EPG en segundo plano si la lista la declara
            val epg = updated.epgUrl?.takeIf { it.isNotBlank() }
            if (epg != null) {
                epgScope.launch { runCatching { syncEpgPlaylist(updated) } }
            }
            merged.size
        }
    }

    // ---------- EPG (guía de programación) ----------

    // Máximo 2 descargas EPG simultáneas (los XMLTV pueden ser muy pesados)
    private val epgScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(2)
    )

    /** Descarga y almacena el XMLTV declarado por la lista (url-tvg). */
    suspend fun syncEpgPlaylist(playlist: Playlist): Int = withContext(Dispatchers.IO) {
        val epgUrl = playlist.epgUrl?.takeIf { it.isNotBlank() }
            ?: return@withContext 0
        val raw = openPlaylistStream(playlist.copy(url = epgUrl, kind = PlaylistKind.M3U))
            ?: throw IllegalStateException("No se pudo abrir la guía EPG")

        val now = System.currentTimeMillis()
        // Solo conservar lo que está en emisión y lo próximo (~3 días)
        val minStart = now - 12L * 3_600_000
        val maxStart = now + 72L * 3_600_000

        raw.use { input ->
            val programs = XmltvParser.parse(input, minStart, maxStart)
            db.replaceEpgForPlaylist(playlist.id, programs)
            // Housekeeping: purgar EPG de más de 7 días para no crecer sin límite
            db.purgeOldEpg(now - 7L * 86_400_000)
            programs.size
        }
    }

    /** Programa en emisión + siguiente para un canal (por tvg-id). */
    suspend fun getEpgNowNext(tvgId: String?): Pair<EpgProgram?, EpgProgram?> =
        withContext(Dispatchers.IO) {
            if (tvgId.isNullOrBlank()) return@withContext null to null
            db.getEpgNowNext(tvgId, System.currentTimeMillis())
        }

    /** Programas de hoy/mañana para el diálogo de guía. */
    suspend fun getEpgToday(tvgId: String?): List<EpgProgram> = withContext(Dispatchers.IO) {
        if (tvgId.isNullOrBlank()) return@withContext emptyList()
        val now = System.currentTimeMillis()
        val cal = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val dayStart = cal.timeInMillis
        db.getEpgRange(tvgId, dayStart, dayStart + 2 * 86_400_000L, limit = 24)
    }

    /** Programas EPG de varios canales en una ventana (mini-guía). */
    suspend fun getEpgBulk(
        tvgIds: List<String>,
        fromMs: Long,
        toMs: Long
    ): Map<String, List<EpgProgram>> = withContext(Dispatchers.IO) {
        db.getEpgBulk(tvgIds, fromMs, toMs)
    }

    // ---------- Canales con fallos ----------

    suspend fun registerChannelFailure(channelId: Long) = withContext(Dispatchers.IO) {
        db.incrementChannelFailures(channelId)
    }

    suspend fun registerChannelSuccess(channelId: Long) = withContext(Dispatchers.IO) {
        db.resetChannelFailures(channelId)
    }

    /** Oculta/muestra en bloque los canales caídos según la comprobación previa. */
    suspend fun setChannelsAvailability(channelIds: Collection<Long>, unavailable: Boolean) =
        withContext(Dispatchers.IO) {
            if (channelIds.isEmpty()) return@withContext
            db.setChannelsAvailability(channelIds, unavailable)
        }

    /** Un canal volvió a reproducirse: deja de estar oculto. */
    suspend fun setChannelAvailable(channelId: Long) = withContext(Dispatchers.IO) {
        db.setChannelsAvailability(listOf(channelId), false)
    }

    suspend fun countUnavailableChannels(): Int = withContext(Dispatchers.IO) {
        db.countUnavailableChannels()
    }

    /** Escape manual: vuelve a mostrar todos los canales ocultos. */
    suspend fun showAllChannels() = withContext(Dispatchers.IO) {
        db.clearChannelUnavailability()
    }

    suspend fun isHideFailedEnabled(): Boolean = withContext(Dispatchers.IO) {
        db.getMeta(KEY_HIDE_FAILED)?.toBooleanStrictOrNull() ?: false
    }

    suspend fun setHideFailedEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        db.setMeta(KEY_HIDE_FAILED, enabled.toString())
    }

    suspend fun syncAllEnabled(): Int = withContext(Dispatchers.IO) {
        var total = 0
        db.getAllPlaylists().filter { it.enabled }.forEach { playlist ->
            try {
                total += syncPlaylist(playlist)
            } catch (_: Exception) {
                // Una lista rota no debe impedir sincronizar las demás
            }
        }
        total
    }

    /** Actualiza la guía XMLTV de todas las listas activas que la declaren. */
    suspend fun syncEpgAllEnabled(): Int = withContext(Dispatchers.IO) {
        var total = 0
        db.getAllPlaylists()
            .filter { it.enabled && !it.epgUrl.isNullOrBlank() }
            .forEach { playlist ->
                total += runCatching { syncEpgPlaylist(playlist) }.getOrDefault(0)
            }
        total
    }

    // ---------- Último canal ----------

    suspend fun getLastChannelId(): Long = withContext(Dispatchers.IO) {
        db.getMeta(KEY_LAST_CHANNEL)?.toLongOrNull() ?: -1L
    }

    suspend fun setLastChannelId(channelId: Long) = withContext(Dispatchers.IO) {
        db.setMeta(KEY_LAST_CHANNEL, channelId.toString())
    }

    /** Respaldo del último canal por URL (sobrevive a recargas de la lista). */
    suspend fun getLastChannelUrl(): String? = withContext(Dispatchers.IO) {
        db.getMeta(KEY_LAST_CHANNEL_URL)
    }

    suspend fun setLastChannelUrl(url: String) = withContext(Dispatchers.IO) {
        db.setMeta(KEY_LAST_CHANNEL_URL, url)
    }

    suspend fun isAutoplayLastEnabled(): Boolean = withContext(Dispatchers.IO) {
        db.getMeta(KEY_AUTOPLAY_LAST)?.toBooleanStrictOrNull() ?: true
    }

    suspend fun setAutoplayLastEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        db.setMeta(KEY_AUTOPLAY_LAST, enabled.toString())
    }

    // ---------- Ajustes de la app ----------

    suspend fun isSyncOnStartEnabled(): Boolean = withContext(Dispatchers.IO) {
        db.getMeta(KEY_SYNC_ON_START)?.toBooleanStrictOrNull() ?: true
    }

    suspend fun setSyncOnStartEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        db.setMeta(KEY_SYNC_ON_START, enabled.toString())
    }

    suspend fun getDefaultAspect(): String = withContext(Dispatchers.IO) {
        db.getMeta(KEY_DEFAULT_ASPECT)?.takeIf { it in ASPECT_VALUES } ?: "FIT"
    }

    suspend fun setDefaultAspect(aspect: String) = withContext(Dispatchers.IO) {
        if (aspect in ASPECT_VALUES) db.setMeta(KEY_DEFAULT_ASPECT, aspect)
    }

    // ---------- Internos ----------

    private fun openPlaylistStream(playlist: Playlist): InputStream? {
        return if (playlist.kind == PlaylistKind.LOCAL || playlist.url.startsWith("content://")) {
            runCatching {
                context.contentResolver.openInputStream(Uri.parse(playlist.url))
            }.getOrNull()
        } else {
            openHttpStream(playlist.url)
        }
    }

    private fun openHttpStream(url: String): InputStream? {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 ALTV/1.0"
            )
            // Pedir identidad para no recibir gzip (el parser no descomprime)
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.connect()
            if (conn.responseCode in 200..299) {
                conn.inputStream
            } else {
                conn.disconnect()
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun detectKindFromUri(uri: Uri): PlaylistKind {
        val last = uri.lastPathSegment?.lowercase() ?: ""
        val mime = runCatching {
            context.contentResolver.getType(uri)
        }.getOrNull()?.lowercase() ?: ""
        return if (last.endsWith(".json") || mime.contains("json")) {
            PlaylistKind.JSON
        } else {
            PlaylistKind.M3U
        }
    }

    companion object {
        private const val KEY_LAST_CHANNEL = "last_channel_id"
        private const val KEY_LAST_CHANNEL_URL = "last_channel_url"
        private const val KEY_AUTOPLAY_LAST = "autoplay_last_channel"
        private const val KEY_SYNC_ON_START = "sync_on_start"
        private const val KEY_DEFAULT_ASPECT = "default_aspect"
        private const val KEY_HIDE_FAILED = "hide_failed_channels"
        private val ASPECT_VALUES = setOf("FIT", "FILL", "ZOOM")
        private val DATE_FORMAT = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())

        fun formatSyncTime(timestamp: Long): String =
            if (timestamp <= 0) "" else DATE_FORMAT.format(Date(timestamp))

        fun guessKindFromUrl(url: String): PlaylistKind {
            val lower = url.substringBefore('?').lowercase()
            return if (lower.endsWith(".json")) PlaylistKind.JSON else PlaylistKind.M3U
        }

        fun nameFromUrl(url: String): String {
            val last = url.substringBefore('?').substringAfterLast('/')
            return last.ifBlank { url }.take(60)
        }
    }
}
