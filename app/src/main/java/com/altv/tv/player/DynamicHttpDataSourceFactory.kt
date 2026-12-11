package com.altv.tv.player

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import java.util.concurrent.ConcurrentHashMap

/**
 * DataSource.Factory dinámico que inyecta User-Agent y Referer por canal.
 *
 * - El User-Agent se aplica en la capa HttpDataSource (DefaultHttpDataSource),
 *   ya que DataSpec.httpRequestHeaders no debe usarse para esa cabecera.
 * - El Referer (y cabeceras extra futuras) se inyecta just-in-time mediante
 *   ResolvingDataSource sobre el DataSpec de cada petición (playlist, segmentos,
 *   manifiestos DASH), por lo que funciona también con redirecciones internas.
 */
class DynamicHttpDataSourceFactory : DataSource.Factory {

    @Volatile
    var userAgent: String? = null

    @Volatile
    var referer: String? = null

    private val extraHeaders = ConcurrentHashMap<String, String>()

    fun setChannelHeaders(userAgent: String?, referer: String?) {
        this.userAgent = userAgent?.takeIf { it.isNotBlank() }
        this.referer = referer?.takeIf { it.isNotBlank() }
        extraHeaders.clear()
    }

    fun setExtraHeader(name: String, value: String?) {
        if (value.isNullOrBlank()) extraHeaders.remove(name) else extraHeaders[name] = value
    }

    override fun createDataSource(): DataSource {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(userAgent ?: DEFAULT_USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            // Conectar rápido y esperar con paciencia: un servidor caído falla
            // en 8 s (y se pasa al respaldo) sin cortar un directo lento.
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(15_000)

        return ResolvingDataSource.Factory(httpFactory) { dataSpec: DataSpec ->
            val headers = HashMap<String, String>(extraHeaders)
            referer?.let { headers["Referer"] = it }
            if (headers.isEmpty()) dataSpec else dataSpec.withAdditionalHeaders(headers)
        }.createDataSource()
    }

    companion object {
        const val DEFAULT_USER_AGENT = "ALTV/1.0 (Android TV; ExoPlayer)"
    }
}
