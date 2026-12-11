package com.altv.tv.parser

import android.util.JsonReader
import android.util.JsonToken
import com.altv.tv.data.Channel
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PushbackReader
import java.nio.charset.StandardCharsets

/**
 * Parser de catálogos JSON en **streaming**: recorre el documento token a token
 * con [JsonReader] y materializa un solo objeto a la vez, así que una lista de
 * decenas de miles de canales no se carga nunca completa en memoria (antes se
 * hacía `readText()` y el JSON entero ocupaba el heap, con riesgo de OOM en
 * TVs de 1 GB).
 *
 * Acepta:
 *  - un array raíz: [ { ... }, ... ]
 *  - un objeto con clave "channels" / "items" / "streams" / "channels_list" / "epg"
 *
 * Campos reconocidos por canal (alias):
 *   name|title|channel_name|tvg_name
 *   url|stream_url|link|src|m3u8|stream
 *   logo|logo_url|tvg_logo|image|icon
 *   group|group_title|group-title|category
 *   user_agent|userAgent|http_user_agent|User-Agent
 *   referer|referrer|http_referer|Referer
 *   number|chno|tvg-chno|channel_number
 *   tvg_id|tvg-id|tvgId|epg_id|channel_id
 */
object JsonCatalogParser {

    private val ARRAY_KEYS = arrayOf("channels", "items", "streams", "channels_list", "epg")
    private val URL_KEYS = arrayOf("url", "stream_url", "link", "src", "m3u8", "stream")
    private val NAME_KEYS = arrayOf("name", "title", "channel_name", "tvg_name")
    private val LOGO_KEYS = arrayOf("logo", "logo_url", "tvg_logo", "image", "icon")
    private val GROUP_KEYS = arrayOf("group", "group_title", "group-title", "category")
    private val UA_KEYS = arrayOf("user_agent", "userAgent", "http_user_agent", "User-Agent")
    private val REFERER_KEYS = arrayOf("referer", "referrer", "http_referer", "Referer")
    private val NUMBER_KEYS = arrayOf("number", "chno", "tvg-chno", "channel_number")
    private val TVG_KEYS = arrayOf("tvg_id", "tvg-id", "tvgId", "epg_id", "channel_id")

    fun parse(input: InputStream, playlistId: Long): List<Channel> {
        val channels = ArrayList<Channel>(1024)
        val reader = PushbackReader(
            BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8), 64 * 1024),
            1
        )
        // Un BOM UTF-8 al inicio rompería la primera lectura del token.
        val first = reader.read()
        if (first != -1 && first != 0xFEFF) reader.unread(first)

        JsonReader(reader).use { json ->
            json.setLenient(true)
            when (json.peek()) {
                JsonToken.BEGIN_ARRAY -> readChannelArray(json, playlistId, channels)
                JsonToken.BEGIN_OBJECT -> readRootObject(json, playlistId, channels)
                else -> Unit
            }
        }
        return channels
    }

    private fun readChannelArray(
        json: JsonReader,
        playlistId: Long,
        out: MutableList<Channel>
    ) {
        json.beginArray()
        var index = 0
        while (json.hasNext()) {
            if (json.peek() == JsonToken.BEGIN_OBJECT) {
                parseChannel(json, playlistId, index)?.let(out::add)
            } else {
                json.skipValue()
            }
            index++
        }
        json.endArray()
    }

    private fun readRootObject(
        json: JsonReader,
        playlistId: Long,
        out: MutableList<Channel>
    ) {
        json.beginObject()
        while (json.hasNext()) {
            val name = json.nextName()
            if (name in ARRAY_KEYS && json.peek() == JsonToken.BEGIN_ARRAY) {
                val before = out.size
                readChannelArray(json, playlistId, out)
                // Se detiene en cuanto aparece un array de canales con datos.
                if (out.size > before) return
            } else {
                json.skipValue()
            }
        }
        runCatching { json.endObject() }
    }

    private fun parseChannel(json: JsonReader, playlistId: Long, index: Int): Channel? {
        var streamUrl: String? = null
        var name: String? = null
        var logo: String? = null
        var group: String? = null
        var userAgent: String? = null
        var referer: String? = null
        var number: Int? = null
        var tvgId: String? = null

        json.beginObject()
        while (json.hasNext()) {
            when (json.nextName()) {
                in URL_KEYS -> readString(json).let { if (streamUrl == null) streamUrl = it }
                in NAME_KEYS -> readString(json).let { if (name == null) name = it }
                in LOGO_KEYS -> readString(json).let { if (logo == null) logo = it }
                in GROUP_KEYS -> readString(json).let { if (group == null) group = it }
                in UA_KEYS -> readString(json).let { if (userAgent == null) userAgent = it }
                in REFERER_KEYS -> readString(json).let { if (referer == null) referer = it }
                in NUMBER_KEYS -> readString(json)?.let { raw ->
                    if (number == null) number = raw.toDoubleOrNull()?.toInt() ?: raw.toIntOrNull()
                }
                in TVG_KEYS -> readString(json).let { if (tvgId == null) tvgId = it }
                else -> json.skipValue()
            }
        }
        json.endObject()

        val url = streamUrl?.takeIf { it.isNotBlank() } ?: return null
        return Channel(
            playlistId = playlistId,
            number = number ?: (index + 1),
            name = name?.takeIf { it.isNotBlank() } ?: url,
            logoUrl = logo?.takeIf { it.isNotBlank() },
            groupTitle = group?.takeIf { it.isNotBlank() },
            streamUrl = url,
            userAgent = userAgent?.takeIf { it.isNotBlank() },
            referer = referer?.takeIf { it.isNotBlank() },
            tvgId = tvgId?.takeIf { it.isNotBlank() }
        )
    }

    /** Lee un valor escalar; objetos/arrays se descartan sin romper el cursor. */
    private fun readString(json: JsonReader): String? = when (json.peek()) {
        JsonToken.STRING, JsonToken.NUMBER -> json.nextString().trim()
        JsonToken.BOOLEAN -> json.nextBoolean().toString()
        JsonToken.NULL -> {
            json.nextNull()
            null
        }
        else -> {
            json.skipValue()
            null
        }
    }
}
