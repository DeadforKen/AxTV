package com.altv.tv.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class DatabaseHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE playlists (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                url TEXT NOT NULL,
                kind INTEGER NOT NULL DEFAULT 0,
                enabled INTEGER NOT NULL DEFAULT 1,
                updated_at INTEGER NOT NULL DEFAULT 0,
                epg_url TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE channels (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                playlist_id INTEGER NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
                number INTEGER NOT NULL DEFAULT 0,
                name TEXT NOT NULL,
                logo_url TEXT,
                group_title TEXT,
                stream_url TEXT NOT NULL,
                user_agent TEXT,
                referer TEXT,
                is_favorite INTEGER NOT NULL DEFAULT 0,
                last_position_ms INTEGER NOT NULL DEFAULT 0,
                tvg_id TEXT,
                fail_count INTEGER NOT NULL DEFAULT 0,
                unavailable INTEGER NOT NULL DEFAULT 0,
                sort_index INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_channels_playlist ON channels(playlist_id)")
        db.execSQL("CREATE INDEX idx_channels_name ON channels(name COLLATE NOCASE)")
        db.execSQL("CREATE INDEX idx_channels_group ON channels(group_title COLLATE NOCASE)")
        db.execSQL("CREATE INDEX idx_channels_fav ON channels(is_favorite)")
        db.execSQL("CREATE INDEX idx_channels_tvg ON channels(tvg_id)")
        db.execSQL(
            """
            CREATE TABLE epg (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                playlist_id INTEGER NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
                channel_tvg_id TEXT NOT NULL,
                start_ms INTEGER NOT NULL,
                stop_ms INTEGER NOT NULL,
                title TEXT,
                description TEXT,
                category TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_epg_chan ON epg(channel_tvg_id, start_ms)")
        db.execSQL(
            """
            CREATE TABLE meta (
                key TEXT PRIMARY KEY,
                value TEXT
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE channels ADD COLUMN last_position_ms INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE channels ADD COLUMN tvg_id TEXT")
            db.execSQL("ALTER TABLE playlists ADD COLUMN epg_url TEXT")
            db.execSQL(
                """
                CREATE TABLE epg (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    playlist_id INTEGER NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
                    channel_tvg_id TEXT NOT NULL,
                    start_ms INTEGER NOT NULL,
                    stop_ms INTEGER NOT NULL,
                    title TEXT,
                    description TEXT,
                    category TEXT
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX idx_epg_chan ON epg(channel_tvg_id, start_ms)")
            db.execSQL("CREATE INDEX idx_channels_tvg ON channels(tvg_id)")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE channels ADD COLUMN fail_count INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE channels ADD COLUMN unavailable INTEGER NOT NULL DEFAULT 0")
        }
    }

    // ---------- Playlists ----------

    fun insertPlaylist(p: Playlist): Long {
        val values = ContentValues().apply {
            put("name", p.name)
            put("url", p.url)
            put("kind", p.kind.storedValue)
            put("enabled", if (p.enabled) 1 else 0)
            put("updated_at", p.updatedAt)
            put("epg_url", p.epgUrl)
        }
        return writableDatabase.insertOrThrow("playlists", null, values)
    }

    fun updatePlaylist(p: Playlist) {
        val values = ContentValues().apply {
            put("name", p.name)
            put("url", p.url)
            put("kind", p.kind.storedValue)
            put("enabled", if (p.enabled) 1 else 0)
            put("updated_at", p.updatedAt)
            put("epg_url", p.epgUrl)
        }
        writableDatabase.update("playlists", values, "id = ?", arrayOf(p.id.toString()))
    }

    fun deletePlaylist(id: Long) {
        writableDatabase.delete("epg", "playlist_id = ?", arrayOf(id.toString()))
        writableDatabase.delete("channels", "playlist_id = ?", arrayOf(id.toString()))
        writableDatabase.delete("playlists", "id = ?", arrayOf(id.toString()))
    }

    fun getPlaylist(id: Long): Playlist? {
        readableDatabase.query(
            "playlists", null, "id = ?", arrayOf(id.toString()), null, null, null
        ).use { c -> return if (c.moveToFirst()) cursorToPlaylist(c) else null }
    }

    fun getAllPlaylists(): List<Playlist> {
        val out = ArrayList<Playlist>()
        readableDatabase.rawQuery(
            """
            SELECT p.id, p.name, p.url, p.kind, p.enabled, p.updated_at, p.epg_url,
                   (SELECT COUNT(*) FROM channels c WHERE c.playlist_id = p.id) AS channel_count
            FROM playlists p
            ORDER BY p.name COLLATE NOCASE ASC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    cursorToPlaylist(c).copy(
                        channelCount = c.getInt(c.getColumnIndexOrThrow("channel_count"))
                    )
                )
            }
        }
        return out
    }

    fun getPlaylistByUrl(url: String): Playlist? {
        readableDatabase.query(
            "playlists", null, "url = ?", arrayOf(url), null, null, null
        ).use { c -> return if (c.moveToFirst()) cursorToPlaylist(c) else null }
    }

    fun getEnabledPlaylistIds(): List<Long> {
        val out = ArrayList<Long>()
        readableDatabase.query(
            "playlists", arrayOf("id"), "enabled = 1", null, null, null, null
        ).use { c ->
            while (c.moveToNext()) out.add(c.getLong(0))
        }
        return out
    }

    // ---------- Channels ----------

    /**
     * Sincroniza los canales de una lista conservando los IDs existentes.
     * Se hace upsert por stream_url para que favoritos, posiciones y
     * "último canal" sigan siendo válidos después de cada sincronización.
     */
    fun replaceChannelsForPlaylist(playlistId: Long, channels: List<Channel>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existingByUrl = HashMap<String, Long>()
            db.query(
                "channels",
                arrayOf("id", "stream_url"),
                "playlist_id = ?",
                arrayOf(playlistId.toString()),
                null, null, null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val url = cursor.getString(1) ?: continue
                    existingByUrl[url] = cursor.getLong(0)
                }
            }

            val keptIds = HashSet<Long>()
            val values = ContentValues()
            channels.forEachIndexed { index, ch ->
                values.clear()
                values.put("number", ch.number)
                values.put("name", ch.name)
                values.put("logo_url", ch.logoUrl)
                values.put("group_title", ch.groupTitle)
                values.put("stream_url", ch.streamUrl)
                values.put("user_agent", ch.userAgent)
                values.put("referer", ch.referer)
                values.put("is_favorite", if (ch.isFavorite) 1 else 0)
                values.put("last_position_ms", ch.lastPositionMs)
                values.put("tvg_id", ch.tvgId)
                values.put("fail_count", ch.failCount)
                values.put("sort_index", index)

                val existingId = existingByUrl[ch.streamUrl]
                if (existingId != null) {
                    db.update("channels", values, "id = ?", arrayOf(existingId.toString()))
                    keptIds.add(existingId)
                } else {
                    values.put("playlist_id", playlistId)
                    keptIds.add(db.insertOrThrow("channels", null, values))
                }
            }

            // Eliminar solo los canales que ya no están en la lista
            existingByUrl.values
                .filter { it !in keptIds }
                .chunked(400)
                .forEach { chunk ->
                    val args = chunk.map { it.toString() }.toTypedArray()
                    val placeholders = chunk.joinToString(",") { "?" }
                    db.delete("channels", "id IN ($placeholders)", args)
                }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getChannelsForPlaylists(playlistIds: List<Long>): List<Channel> {
        if (playlistIds.isEmpty()) return emptyList()
        val placeholders = playlistIds.joinToString(",") { "?" }
        val args = playlistIds.map { it.toString() }.toTypedArray()
        val out = ArrayList<Channel>()
        readableDatabase.query(
            "channels",
            null,
            "playlist_id IN ($placeholders)",
            args,
            null, null,
            "playlist_id ASC, sort_index ASC, number ASC"
        ).use { c ->
            while (c.moveToNext()) out.add(cursorToChannel(c))
        }
        return out
    }

    fun getAllChannels(): List<Channel> {
        val out = ArrayList<Channel>()
        readableDatabase.query(
            "channels",
            null, null, null, null, null,
            "playlist_id ASC, sort_index ASC, number ASC"
        ).use { c ->
            while (c.moveToNext()) out.add(cursorToChannel(c))
        }
        return out
    }

    fun searchChannels(query: String): List<Channel> {
        val out = ArrayList<Channel>()
        // Escapar comodines LIKE para búsqueda literal
        val escaped = query
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        val like = "%$escaped%"
        readableDatabase.query(
            "channels",
            null,
            "name COLLATE NOCASE LIKE ? ESCAPE '\\' OR group_title COLLATE NOCASE LIKE ? ESCAPE '\\'",
            arrayOf(like, like),
            null, null,
            "playlist_id ASC, sort_index ASC LIMIT 500"
        ).use { c ->
            while (c.moveToNext()) out.add(cursorToChannel(c))
        }
        return out
    }

    fun getFavorites(): List<Channel> {
        val out = ArrayList<Channel>()
        readableDatabase.query(
            "channels",
            null,
            "is_favorite = 1",
            null, null, null,
            "playlist_id ASC, sort_index ASC"
        ).use { c ->
            while (c.moveToNext()) out.add(cursorToChannel(c))
        }
        return out
    }

    fun getCategories(): List<Pair<String, Int>> {
        val out = ArrayList<Pair<String, Int>>()
        readableDatabase.rawQuery(
            """
            SELECT c.group_title, COUNT(*) AS total
            FROM channels c
            INNER JOIN playlists p ON p.id = c.playlist_id
            WHERE p.enabled = 1 AND c.unavailable = 0
              AND c.group_title IS NOT NULL AND c.group_title != ''
            GROUP BY c.group_title COLLATE NOCASE
            ORDER BY c.group_title COLLATE NOCASE ASC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(c.getString(0) to c.getInt(1))
            }
        }
        return out
    }

    fun setFavorite(channelId: Long, favorite: Boolean) {
        val values = ContentValues().apply { put("is_favorite", if (favorite) 1 else 0) }
        writableDatabase.update("channels", values, "id = ?", arrayOf(channelId.toString()))
    }

    fun setChannelPosition(channelId: Long, positionMs: Long) {
        val values = ContentValues().apply { put("last_position_ms", positionMs.coerceAtLeast(0L)) }
        writableDatabase.update("channels", values, "id = ?", arrayOf(channelId.toString()))
    }

    fun incrementChannelFailures(channelId: Long) {
        writableDatabase.execSQL(
            "UPDATE channels SET fail_count = fail_count + 1 WHERE id = ?",
            arrayOf(channelId)
        )
    }

    fun resetChannelFailures(channelId: Long) {
        writableDatabase.execSQL(
            "UPDATE channels SET fail_count = 0 WHERE id = ? AND fail_count > 0",
            arrayOf(channelId)
        )
    }

    /** Canales ocultos por la comprobación previa en listas activas. */
    fun countUnavailableChannels(): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM channels c INNER JOIN playlists p ON p.id = c.playlist_id " +
                "WHERE p.enabled = 1 AND c.unavailable = 1",
            null
        ).use { c -> return if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /** Vuelve a mostrar todos los canales ocultos. */
    fun clearChannelUnavailability() {
        writableDatabase.execSQL("UPDATE channels SET unavailable = 0 WHERE unavailable = 1")
    }

    /** Marca o limpia en bloque los canales ocultos por la comprobación previa. */
    fun setChannelsAvailability(channelIds: Collection<Long>, unavailable: Boolean) {
        if (channelIds.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            channelIds.chunked(400).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                val args = arrayOfNulls<Any?>(chunk.size + 1)
                args[0] = if (unavailable) 1 else 0
                chunk.forEachIndexed { index, id -> args[index + 1] = id }
                db.execSQL(
                    "UPDATE channels SET unavailable = ? WHERE id IN ($placeholders)",
                    args
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getChannel(id: Long): Channel? {
        readableDatabase.query(
            "channels", null, "id = ?", arrayOf(id.toString()), null, null, null
        ).use { c -> return if (c.moveToFirst()) cursorToChannel(c) else null }
    }

    fun countChannels(playlistId: Long): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM channels WHERE playlist_id = ?",
            arrayOf(playlistId.toString())
        ).use { c -> return if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    fun clearAllChannels() {
        writableDatabase.delete("channels", null, null)
    }

    // ---------- EPG ----------

    /** Reemplaza toda la guía de una lista en una sola transacción. */
    fun replaceEpgForPlaylist(playlistId: Long, programs: List<EpgProgram>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("epg", "playlist_id = ?", arrayOf(playlistId.toString()))
            val values = ContentValues()
            programs.forEach { p ->
                values.clear()
                values.put("playlist_id", playlistId)
                values.put("channel_tvg_id", p.channelTvgId)
                values.put("start_ms", p.startMs)
                values.put("stop_ms", p.stopMs)
                values.put("title", p.title)
                values.put("description", p.description)
                values.put("category", p.category)
                db.insertOrThrow("epg", null, values)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Programa en emisión y el siguiente para un canal (por tvg-id). */
    fun getEpgNowNext(tvgId: String, nowMs: Long): Pair<EpgProgram?, EpgProgram?> {
        val current = queryEpg(
            "channel_tvg_id = ? AND start_ms <= ? AND stop_ms > ?",
            arrayOf(tvgId, nowMs.toString(), nowMs.toString()),
            "start_ms DESC",
            1
        ).firstOrNull()
        val next = queryEpg(
            "channel_tvg_id = ? AND start_ms > ?",
            arrayOf(tvgId, nowMs.toString()),
            "start_ms ASC",
            1
        ).firstOrNull()
        return current to next
    }

    /** Programas EPG de varios canales en una ventana (para la mini-guía). */
    fun getEpgBulk(
        tvgIds: List<String>,
        fromMs: Long,
        toMs: Long
    ): Map<String, List<EpgProgram>> {
        val result = LinkedHashMap<String, MutableList<EpgProgram>>()
        if (tvgIds.isEmpty()) return result
        tvgIds.distinct().chunked(400).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val args = (chunk + listOf(fromMs.toString(), toMs.toString())).toTypedArray()
            readableDatabase.query(
                "epg", null,
                "channel_tvg_id IN ($placeholders) AND stop_ms > ? AND start_ms < ?",
                args, null, null,
                "channel_tvg_id ASC, start_ms ASC"
            ).use { c ->
                while (c.moveToNext()) {
                    val prog = EpgProgram(
                        channelTvgId = c.getString(c.getColumnIndexOrThrow("channel_tvg_id")),
                        startMs = c.getLong(c.getColumnIndexOrThrow("start_ms")),
                        stopMs = c.getLong(c.getColumnIndexOrThrow("stop_ms")),
                        title = c.getString(c.getColumnIndexOrThrow("title")) ?: "",
                        description = c.getString(c.getColumnIndexOrThrow("description")),
                        category = c.getString(c.getColumnIndexOrThrow("category"))
                    )
                    result.getOrPut(prog.channelTvgId) { ArrayList() }.add(prog)
                }
            }
        }
        return result
    }

    /** Programas de un canal dentro de una ventana (para el diálogo de guía). */
    fun getEpgRange(tvgId: String, fromMs: Long, toMs: Long, limit: Int = 24): List<EpgProgram> {
        return queryEpg(
            "channel_tvg_id = ? AND stop_ms > ? AND start_ms < ?",
            arrayOf(tvgId, fromMs.toString(), toMs.toString()),
            "start_ms ASC",
            limit
        )
    }

    /** Elimina programas EPG antiguos de cualquier lista (housekeeping). */
    fun purgeOldEpg(olderThanMs: Long) {
        writableDatabase.delete("epg", "stop_ms < ?", arrayOf(olderThanMs.toString()))
    }

    fun getEpgProgramCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM epg", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    private fun queryEpg(
        where: String,
        args: Array<String>,
        orderBy: String,
        limit: Int
    ): List<EpgProgram> {
        val out = ArrayList<EpgProgram>(limit)
        readableDatabase.query(
            "epg", null, where, args, null, null,
            "$orderBy LIMIT $limit"
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    EpgProgram(
                        channelTvgId = c.getString(c.getColumnIndexOrThrow("channel_tvg_id")),
                        startMs = c.getLong(c.getColumnIndexOrThrow("start_ms")),
                        stopMs = c.getLong(c.getColumnIndexOrThrow("stop_ms")),
                        title = c.getString(c.getColumnIndexOrThrow("title")) ?: "",
                        description = c.getString(c.getColumnIndexOrThrow("description")),
                        category = c.getString(c.getColumnIndexOrThrow("category"))
                    )
                )
            }
        }
        return out
    }

    // ---------- Meta (último canal, ajustes) ----------

    fun getMeta(key: String): String? {
        readableDatabase.query(
            "meta", arrayOf("value"), "key = ?", arrayOf(key), null, null, null
        ).use { c -> return if (c.moveToFirst()) c.getString(0) else null }
    }

    /**
     * Upsert atómico. Antes era UPDATE + INSERT: dos escrituras simultáneas
     * (zap rápido) podían chocar y lanzar SQLiteConstraintException.
     */
    fun setMeta(key: String, value: String?) {
        val values = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        writableDatabase.insertWithOnConflict(
            "meta", null, values, SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    // ---------- Mappers ----------

    private fun cursorToPlaylist(c: Cursor): Playlist = Playlist(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        name = c.getString(c.getColumnIndexOrThrow("name")),
        url = c.getString(c.getColumnIndexOrThrow("url")),
        kind = PlaylistKind.fromValue(c.getInt(c.getColumnIndexOrThrow("kind"))),
        enabled = c.getInt(c.getColumnIndexOrThrow("enabled")) == 1,
        updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
        channelCount = 0,
        epgUrl = c.getString(c.getColumnIndexOrThrow("epg_url"))
    )

    private fun cursorToChannel(c: Cursor): Channel = Channel(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        playlistId = c.getLong(c.getColumnIndexOrThrow("playlist_id")),
        number = c.getInt(c.getColumnIndexOrThrow("number")),
        name = c.getString(c.getColumnIndexOrThrow("name")),
        logoUrl = c.getString(c.getColumnIndexOrThrow("logo_url")),
        groupTitle = c.getString(c.getColumnIndexOrThrow("group_title")),
        streamUrl = c.getString(c.getColumnIndexOrThrow("stream_url")),
        userAgent = c.getString(c.getColumnIndexOrThrow("user_agent")),
        referer = c.getString(c.getColumnIndexOrThrow("referer")),
        isFavorite = c.getInt(c.getColumnIndexOrThrow("is_favorite")) == 1,
        lastPositionMs = c.getLong(c.getColumnIndexOrThrow("last_position_ms")),
        tvgId = c.getString(c.getColumnIndexOrThrow("tvg_id")),
        failCount = c.getInt(c.getColumnIndexOrThrow("fail_count")),
        isUnavailable = c.getInt(c.getColumnIndexOrThrow("unavailable")) == 1
    )

    companion object {
        private const val DB_NAME = "altv.db"
        private const val DB_VERSION = 5
    }
}
