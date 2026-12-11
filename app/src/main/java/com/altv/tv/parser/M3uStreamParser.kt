package com.altv.tv.parser

import com.altv.tv.data.Channel
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import org.json.JSONObject

/**
 * Parser M3U/M3U8 en streaming: nunca carga el archivo completo en memoria.
 * Procesa línea a línea con un buffer amplio y emite canales a medida que
 * encuentra URLs, por lo que soporta listas de miles de entradas en CPUs
 * de gama de entrada.
 */
object M3uStreamParser {

    private val ATTR_REGEX = Regex("""([A-Za-z0-9_\-]+)\s*=\s*"([^"]*)"""")
    /** Atributos sin comillas (tvg-id=abc group-title=Noticias). */
    private val ATTR_LOOSE_REGEX = Regex("""([A-Za-z0-9_\-]+)\s*=\s*([^"\s,]+)""")
    private val UA_HEADER_REGEX = Regex(""""User-Agent"\s*:\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
    private val REFERER_HEADER_REGEX = Regex(""""Referer"\s*:\s*"([^"]*)"""", RegexOption.IGNORE_CASE)

    /** Resultado del parseo: canales + URL opcional de guía EPG (url-tvg). */
    data class ParseResult(
        val channels: List<Channel>,
        val epgUrl: String?
    )

    fun parse(input: InputStream, playlistId: Long): ParseResult {
        val channels = ArrayList<Channel>(2048)
        var epgUrl: String? = null
        val reader = BufferedReader(
            InputStreamReader(input, StandardCharsets.UTF_8),
            64 * 1024
        )

        var tvgId: String? = null
        var tvgName: String? = null
        var tvgLogo: String? = null
        var groupTitle: String? = null
        var chno = 0
        var pendingName: String? = null
        var pendingUserAgent: String? = null
        var pendingReferer: String? = null

        var line: String?
        while (reader.readLine().also { line = it } != null) {
            val trimmed = line!!.trim().removePrefix("\uFEFF")
            when {
                trimmed.isEmpty() -> Unit

                // #EXTM3U url-tvg="http://.../epg.xml"
                trimmed.startsWith("#EXTM3U") ->
                    epgUrl = parseAttributes(trimmed)["url-tvg"]?.ifEmpty { null } ?: epgUrl

                trimmed.startsWith("#EXTINF") -> {
                    val parsed = parseExtInf(trimmed)
                    tvgId = parsed.tvgId
                    tvgName = parsed.tvgName
                    tvgLogo = parsed.tvgLogo
                    groupTitle = parsed.groupTitle
                    chno = parsed.chno
                    pendingName = parsed.displayName
                    // Los headers VLC/EXTHTTP se reinician por canal
                    pendingUserAgent = null
                    pendingReferer = null
                }

                trimmed.startsWith("#EXTVLCOPT:http-user-agent:", ignoreCase = true) -> {
                    pendingUserAgent = exvlcValueAfterKey(trimmed).ifEmpty { null }
                }

                trimmed.startsWith("#EXTVLCOPT:http-referrer:", ignoreCase = true) -> {
                    pendingReferer = exvlcValueAfterKey(trimmed).ifEmpty { null }
                }

                trimmed.startsWith("#EXTVLCOPT", ignoreCase = true) -> Unit

                trimmed.startsWith("#EXTHTTP", ignoreCase = true) -> {
                    // #EXTHTTP:{"User-Agent":"...","Referer":"..."}
                    val jsonPart = trimmed.substringAfter('{', "")
                    if (jsonPart.isNotEmpty()) {
                        try {
                            val json = JSONObject("{$jsonPart")
                            pendingUserAgent = json.optString("User-Agent", pendingUserAgent ?: "")
                                .ifEmpty { pendingUserAgent }
                            pendingReferer = json.optString("Referer", pendingReferer ?: "")
                                .ifEmpty { pendingReferer }
                        } catch (_: Exception) {
                            val uaMatch = UA_HEADER_REGEX.find(trimmed)
                            val refMatch = REFERER_HEADER_REGEX.find(trimmed)
                            if (uaMatch != null) pendingUserAgent = uaMatch.groupValues[1]
                            if (refMatch != null) pendingReferer = refMatch.groupValues[1]
                        }
                    }
                }

                trimmed.startsWith("#EXTGRP:", ignoreCase = true) -> {
                    if (groupTitle.isNullOrBlank()) {
                        groupTitle = trimmed.substringAfter(':').trim().ifEmpty { null }
                    }
                }

                trimmed.startsWith("#") -> Unit

                else -> {
                    val urlInfo = splitPipeParams(trimmed)
                    val finalUa = urlInfo.userAgent ?: pendingUserAgent
                    val finalRef = urlInfo.referer ?: pendingReferer

                    val displayName = pendingName
                        ?: tvgName?.takeIf { it.isNotBlank() }
                        ?: urlInfo.url.substringBefore('/').ifEmpty { urlInfo.url }

                    channels.add(
                        Channel(
                            playlistId = playlistId,
                            number = if (chno > 0) chno else channels.size + 1,
                            name = displayName.ifBlank { urlInfo.url },
                            logoUrl = tvgLogo?.takeIf { it.isNotBlank() },
                            groupTitle = groupTitle?.takeIf { it.isNotBlank() },
                            streamUrl = urlInfo.url,
                            userAgent = finalUa?.takeIf { it.isNotBlank() },
                            referer = finalRef?.takeIf { it.isNotBlank() },
                            tvgId = tvgId?.takeIf { it.isNotBlank() }
                        )
                    )

                    pendingName = null
                    pendingUserAgent = null
                    pendingReferer = null
                    tvgId = null
                    tvgName = null
                    tvgLogo = null
                    groupTitle = null
                    chno = 0
                }
            }
        }
        reader.close()
        return ParseResult(channels, epgUrl)
    }

    private data class ExtInfResult(
        val tvgId: String?,
        val tvgName: String?,
        val tvgLogo: String?,
        val groupTitle: String?,
        val chno: Int,
        val displayName: String?
    )

    private fun parseExtInf(line: String): ExtInfResult {
        // Separar atributos del nombre: primera coma FUERA de comillas
        val commaIndex = indexOfFirstUnquotedComma(line)
        val attrsPart = if (commaIndex >= 0) line.substring(0, commaIndex) else line
        val namePart = if (commaIndex >= 0) line.substring(commaIndex + 1).trim() else ""

        val attrs = parseAttributes(attrsPart)

        val chno = attrs["tvg-chno"]?.toIntOrNull() ?: 0

        return ExtInfResult(
            tvgId = attrs["tvg-id"]?.ifBlank { null },
            tvgName = attrs["tvg-name"]?.ifBlank { null },
            tvgLogo = attrs["tvg-logo"]?.ifBlank { null },
            groupTitle = attrs["group-title"]?.ifBlank { null },
            chno = chno,
            displayName = namePart.ifBlank { null }
        )
    }

    /**
     * Atributos con o sin comillas. Sin el segundo paso muchas listas perdían
     * tvg-id, logo, categoría, numeración y la URL de EPG.
     */
    private fun parseAttributes(source: String): Map<String, String> {
        val attrs = HashMap<String, String>()
        for (match in ATTR_REGEX.findAll(source)) {
            attrs[match.groupValues[1].lowercase()] = match.groupValues[2]
        }
        for (match in ATTR_LOOSE_REGEX.findAll(source)) {
            attrs.getOrPut(match.groupValues[1].lowercase()) { match.groupValues[2] }
        }
        return attrs
    }

    /** Valor tras el segundo ':' de "#EXTVLCOPT:<clave>:<valor>". */
    private fun exvlcValueAfterKey(line: String): String {
        val first = line.indexOf(':')
        val second = line.indexOf(':', first + 1)
        return if (second >= 0) line.substring(second + 1).trim() else ""
    }

    private fun indexOfFirstUnquotedComma(s: String): Int {
        var inQuotes = false
        for (i in s.indices) {
            when (s[i]) {
                '"' -> inQuotes = !inQuotes
                ',' -> if (!inQuotes) return i
            }
        }
        return -1
    }

    private data class UrlInfo(
        val url: String,
        val userAgent: String?,
        val referer: String?
    )

    /**
     * Soporta enlaces con parámetros pipe:
     * http://host/stream.ts|User-Agent=XXX&Referer=YYY
     */
    private fun splitPipeParams(raw: String): UrlInfo {
        val pipeIndex = raw.indexOf('|')
        if (pipeIndex < 0) return UrlInfo(raw.trim(), null, null)

        val url = raw.substring(0, pipeIndex).trim()
        val params = raw.substring(pipeIndex + 1)

        var ua: String? = null
        var ref: String? = null
        for (pair in params.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = pair.substring(0, eq).trim().lowercase()
            val value = try {
                URLDecoder.decode(pair.substring(eq + 1).trim(), StandardCharsets.UTF_8.name())
            } catch (_: Exception) {
                pair.substring(eq + 1).trim()
            }
            when (key) {
                "user-agent", "ua", "http-user-agent" -> ua = value.ifEmpty { null }
                "referer", "referrer", "http-referrer" -> ref = value.ifEmpty { null }
            }
        }
        return UrlInfo(url, ua, ref)
    }
}
