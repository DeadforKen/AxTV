package com.altv.tv.player

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.TsExtractor

/**
 * MediaSource.Factory que añade soporte para MPEG-TS progresivo (.ts en vivo,
 * muy común en IPTV) y cualquier otro formato progresivo que el
 * DefaultExtractorsFactory no cubra, manteniendo HLS y DASH intactos.
 *
 * - HLS (.m3u8) y DASH (.mpd) → DefaultMediaSourceFactory (manifiestos).
 * - Todo lo demás (TS, MP4, MKV, FLV, MP3...) → ProgressiveMediaSource con
 *   un ExtractorsFactory que antepone TsExtractor al set por defecto.
 */
@UnstableApi
class AltvMediaSourceFactory(
    context: Context,
    dataSourceFactory: DataSource.Factory
) : MediaSource.Factory {

    private val defaultFactory = DefaultMediaSourceFactory(context)
        .setDataSourceFactory(dataSourceFactory)

    private val progressiveFactory = ProgressiveMediaSource.Factory(
        dataSourceFactory,
        TsAwareExtractorsFactory()
    )

    override fun getSupportedTypes(): IntArray = defaultFactory.supportedTypes

    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: DrmSessionManagerProvider
    ): MediaSource.Factory {
        defaultFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        progressiveFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        return this
    }

    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: LoadErrorHandlingPolicy
    ): MediaSource.Factory {
        defaultFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        progressiveFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        return this
    }

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val config = mediaItem.localConfiguration
        val uri = config?.uri?.toString()?.substringBefore('?').orEmpty()
        val mime = config?.mimeType.orEmpty()

        val isHls = "mpegurl" in mime.lowercase() || uri.endsWith(".m3u8", true)
        val isDash = "dash" in mime.lowercase() || uri.endsWith(".mpd", true)

        return if (isHls || isDash) {
            defaultFactory.createMediaSource(mediaItem)
        } else {
            progressiveFactory.createMediaSource(mediaItem)
        }
    }

    /** Extractors por defecto + TsExtractor para streams .ts progresivos. */
    private class TsAwareExtractorsFactory : ExtractorsFactory {
        private val defaultFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)

        override fun createExtractors(): Array<Extractor> {
            // Instancia nueva por reproducción: un Extractor se libera al
            // terminar y no debe reutilizarse en el siguiente canal TS.
            // En Media3 1.4 los ExtractorsFactory.FACTORY están deprecados: se
            // instancia el extractor en cada reproducción, con subtítulos en
            // crudo igual que antes.
            return arrayOf<Extractor>(
                TsExtractor(
                    TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                    SubtitleParser.Factory.UNSUPPORTED
                )
            ) + defaultFactory.createExtractors()
        }
    }
}
