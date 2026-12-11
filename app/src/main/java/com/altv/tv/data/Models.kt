package com.altv.tv.data

enum class PlaylistKind(val storedValue: Int) {
    M3U(0),
    JSON(1),
    LOCAL(2);

    companion object {
        fun fromValue(value: Int): PlaylistKind = entries.firstOrNull { it.storedValue == value } ?: M3U
    }
}

data class Playlist(
    val id: Long = 0,
    val name: String,
    val url: String,
    val kind: PlaylistKind,
    val enabled: Boolean = true,
    val updatedAt: Long = 0L,
    val channelCount: Int = 0,
    val epgUrl: String? = null
)

data class Channel(
    val id: Long = 0,
    val playlistId: Long,
    val number: Int,
    val name: String,
    val logoUrl: String?,
    val groupTitle: String?,
    val streamUrl: String,
    val userAgent: String?,
    val referer: String?,
    val isFavorite: Boolean = false,
    val lastPositionMs: Long = 0L,
    val tvgId: String? = null,
    val failCount: Int = 0,
    /** Marcado por la comprobación previa: no respondió al sondear la URL. */
    val isUnavailable: Boolean = false
)

/** Programa de la guía electrónica (EPG / XMLTV). */
data class EpgProgram(
    val channelTvgId: String,
    val startMs: Long,
    val stopMs: Long,
    val title: String,
    val description: String?,
    val category: String?
)

data class CategoryItem(
    val key: String,
    val title: String,
    val count: Int,
    val selected: Boolean = false
)
