package com.altv.tv.parser

import android.util.Xml
import com.altv.tv.data.EpgProgram
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import org.xmlpull.v1.XmlPullParser

/**
 * Parser XMLTV (formato estándar de guías EPG, p. ej. xmltv.php de XMLTV).
 *
 * Lee en streaming con XmlPullParser (sin cargar el documento en memoria)
 * y extrae únicamente los elementos <programme>: canal (tvg-id), inicio,
 * fin, título, descripción y categoría.
 *
 * Formato de fecha XMLTV: yyyyMMddHHmmss +ZZZZ (o -ZZZZ).
 */
object XmltvParser {

    /**
     * SimpleDateFormat no es thread-safe. Cada parseo crea sus formateadores:
     * la sincronización EPG puede ejecutar dos guías en paralelo.
     */
    private fun newDateFormats(): List<SimpleDateFormat> = listOf(
        SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        },
        SimpleDateFormat("yyyyMMddHHmmssZ", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        },
        SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    )

    /**
     * @param minStartMs descarta programas que terminen antes de este instante
     * @param maxStartMs descarta programas que empiecen después de este instante
     *        (acota la memoria en TVs de 1 GB con guías enormes)
     */
    fun parse(
        input: InputStream,
        minStartMs: Long,
        maxStartMs: Long
    ): List<EpgProgram> {
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            setInput(input, null)
        }

        val dateFormats = newDateFormats()
        val programs = ArrayList<EpgProgram>(8192)
        var channelId: String? = null
        var startMs = 0L
        var stopMs = 0L
        var inProgramme = false
        var title = StringBuilder()
        var desc = StringBuilder()
        var category = StringBuilder()
        var currentTag: String? = null
        // Solo el primer título/descripción/categoría por programa
        // (los XMLTV repiten etiquetas por idioma).
        var titleDone = false
        var descDone = false
        var categoryDone = false

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name?.lowercase()) {
                        "programme" -> {
                            inProgramme = true
                            channelId = parser.getAttributeValue(null, "channel")
                            startMs = parseXmltvTime(
                                parser.getAttributeValue(null, "start"), dateFormats
                            )
                            stopMs = parseXmltvTime(
                                parser.getAttributeValue(null, "stop"), dateFormats
                            )
                            title = StringBuilder()
                            desc = StringBuilder()
                            category = StringBuilder()
                            titleDone = false
                            descDone = false
                            categoryDone = false
                        }
                        "title" -> if (inProgramme && !titleDone) currentTag = "title"
                        "desc" -> if (inProgramme && !descDone) currentTag = "desc"
                        "category" -> if (inProgramme && !categoryDone) currentTag = "category"
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inProgramme && currentTag != null) {
                        val text = parser.text ?: ""
                        val sb = when (currentTag) {
                            "title" -> title
                            "desc" -> desc
                            else -> category
                        }
                        sb.append(text)
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name?.lowercase()) {
                        "programme" -> {
                            if (inProgramme && channelId != null &&
                                startMs in minStartMs..maxStartMs &&
                                stopMs > startMs
                            ) {
                                programs.add(
                                    EpgProgram(
                                        channelTvgId = channelId,
                                        startMs = startMs,
                                        stopMs = stopMs,
                                        title = title.toString().trim(),
                                        description = desc.toString().trim()
                                            .ifEmpty { null },
                                        category = category.toString().trim()
                                            .ifEmpty { null }
                                    )
                                )
                            }
                            inProgramme = false
                            currentTag = null
                        }
                        "title" -> {
                            if (currentTag == "title") titleDone = true
                            currentTag = null
                        }
                        "desc" -> {
                            if (currentTag == "desc") descDone = true
                            currentTag = null
                        }
                        "category" -> {
                            if (currentTag == "category") categoryDone = true
                            currentTag = null
                        }
                    }
                }
            }
            event = parser.next()
        }
        return programs
    }

    private fun parseXmltvTime(raw: String?, formats: List<SimpleDateFormat>): Long {
        if (raw.isNullOrBlank()) return 0L
        val value = raw.trim()
        for (fmt in formats) {
            try {
                return fmt.parse(value)?.time ?: continue
            } catch (_: Exception) {
                // probar siguiente formato
            }
        }
        return 0L
    }
}
