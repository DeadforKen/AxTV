package com.altv.tv.player

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.altv.tv.data.Channel
import kotlin.math.max
import kotlin.math.min

/**
 * Envuelve un único ExoPlayer compartido entre la vista previa y la vista
 * de pantalla completa. Ajusta el consumo al hardware disponible:
 *  - En equipos low-RAM limita el vídeo a 1080p y el búfer a 4 MB.
 *  - En el resto dimensiona el búfer según el heap (6–16 MB).
 *  - TrackSelector limitado a la resolución física de la pantalla.
 *  - Preferencia de audio en español.
 *  - Reintentos con backoff exponencial corto ante errores de red.
 */
class TvPlayerManager(context: Context) {

    enum class AspectMode { FIT, FILL, ZOOM }

    interface Callbacks {
        fun onChannelPrepared(channel: Channel)
        fun onPlaybackError(channel: Channel, message: String)
        fun onPlaybackStalled(channel: Channel)
        fun onRetrying(channel: Channel, attempt: Int)
        fun onVideoSizeChanged(width: Int, height: Int)
        fun onIsPlayingChanged(isPlaying: Boolean)
    }

    val player: ExoPlayer
    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dataSourceFactory = DynamicHttpDataSourceFactory()

    private var callbacks: Callbacks? = null
    private var currentChannel: Channel? = null
    private var currentMediaItem: MediaItem? = null
    private var retryCount = 0
    private var retryRunnable: Runnable? = null
    private var stallRunnable: Runnable? = null
    private var aspectMode = AspectMode.FIT
    private var attachedView: PlayerView? = null
    private var released = false

    init {
        val displayMetrics = appContext.resources.displayMetrics
        val activityManager =
            appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val lowRam = activityManager?.isLowRamDevice == true

        // En TVs de 1 GB no tiene sentido decodificar 4K: se limita a 1080p.
        val maxVideoWidth = if (lowRam) min(displayMetrics.widthPixels, 1920)
        else displayMetrics.widthPixels
        val maxVideoHeight = if (lowRam) min(displayMetrics.heightPixels, 1080)
        else displayMetrics.heightPixels

        val trackSelector = DefaultTrackSelector(appContext).apply {
            parameters = buildUponParameters()
                .setMaxVideoSize(
                    max(1, maxVideoWidth),
                    max(1, maxVideoHeight)
                )
                .setPreferredAudioLanguages("es", "spa", "eng")
                .build()
        }

        // Búfer proporcional al heap real del dispositivo (no un valor fijo).
        val heapMb = (Runtime.getRuntime().maxMemory() / (1024L * 1024L)).toInt()
        val bufferMb = when {
            lowRam -> 4
            heapMb >= 256 -> 16
            heapMb >= 128 -> 8
            else -> 6
        }
        // Directo estable: colchón de 3–12 s (arranque en medio segundo y
        // recuperación rápida tras un corte) y sin búfer hacia atrás, que en
        // emisión en vivo solo ocupa memoria.
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(3_000, 12_000, 500, 1_500)
            .setTargetBufferBytes(bufferMb * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(true)
            .setBackBuffer(0, false)
            .build()

        val mediaSourceFactory = AltvMediaSourceFactory(appContext, dataSourceFactory)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        // Decodificación por hardware con retroceso automático a software:
        // mantiene la aceleración cuando existe y evita canales en negro.
        val renderersFactory = DefaultRenderersFactory(appContext)
            .setEnableDecoderFallback(true)

        player = ExoPlayer.Builder(appContext, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(audioAttributes, true)
            .build()
        player.setVideoScalingMode(C.VIDEO_SCALING_MODE_SCALE_TO_FIT)
        player.setHandleAudioBecomingNoisy(true)

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> {
                        retryCount = 0
                        cancelRetry()
                        cancelStallWatchdog()
                        currentChannel?.let { callbacks?.onChannelPrepared(it) }
                    }
                    Player.STATE_BUFFERING -> startStallWatchdog()
                    else -> cancelStallWatchdog()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) startStallWatchdog() else cancelStallWatchdog()
            }

            override fun onPlayerError(error: PlaybackException) {
                val channel = currentChannel ?: return
                if (isRetryable(error) && retryCount < MAX_RETRIES) {
                    retryCount++
                    callbacks?.onRetrying(channel, retryCount)
                    scheduleRetry()
                } else {
                    callbacks?.onPlaybackError(channel, error.errorCodeName)
                }
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    callbacks?.onVideoSizeChanged(videoSize.width, videoSize.height)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                callbacks?.onIsPlayingChanged(isPlaying)
            }
        })
    }

    fun setCallbacks(callbacks: Callbacks?) {
        this.callbacks = callbacks
    }

    /** Prepara y reproduce un canal. Inyecta sus cabeceras HTTP antes del prepare. */
    fun playChannel(channel: Channel, startPositionMs: Long = 0L) {
        cancelRetry()
        cancelStallWatchdog()
        retryCount = 0
        currentChannel = channel
        dataSourceFactory.setChannelHeaders(channel.userAgent, channel.referer)

        val item = MediaItem.Builder()
            .setUri(channel.streamUrl)
            .setMediaId("channel_${channel.id}")
            .apply {
                // Muchas listas usan URLs sin extensión (/live/123/m3u8): se
                // detecta HLS/DASH también dentro de la ruta para no tratarlas
                // como un flujo progresivo y fallar.
                val path = channel.streamUrl.substringBefore('?').lowercase()
                val ext = path.substringAfterLast('.', "")
                when {
                    ext == "m3u8" || path.contains("m3u8") ->
                        setMimeType("application/x-mpegURL")
                    ext == "mpd" || path.endsWith("/dash") ->
                        setMimeType("application/dash+xml")
                }
            }
            // Se reproduce ~5 s por detrás del directo: suficiente para
            // absorber cortes y sin acumular retraso ni memoria.
            .setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(LIVE_TARGET_OFFSET_MS)
                    .build()
            )
            .build()
        currentMediaItem = item

        player.setMediaItem(item, startPositionMs.coerceAtLeast(0L))
        player.prepare()
        player.play()
    }

    fun togglePlayPause() {
        if (player.isPlaying) player.pause() else player.play()
    }

    fun seekTo(positionMs: Long) {
        player.seekTo(positionMs.coerceAtLeast(0L))
    }

    fun attachTo(view: PlayerView) {
        if (attachedView === view) return
        attachedView?.player = null
        attachedView = view
        view.player = player
        applyResizeMode(view)
    }

    fun detach(view: PlayerView) {
        if (attachedView === view) {
            view.player = null
            attachedView = null
        }
    }

    fun setAspectMode(mode: AspectMode) {
        aspectMode = mode
        attachedView?.let { applyResizeMode(it) }
    }

    fun getAspectMode(): AspectMode = aspectMode

    private fun applyResizeMode(view: PlayerView) {
        view.resizeMode = when (aspectMode) {
            AspectMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            AspectMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            AspectMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        }
    }

    fun currentTracks(): Tracks = player.currentTracks

    fun selectTrackOverride(group: Tracks.Group, trackIndex: Int) {
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(group.type, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
            .build()
    }

    fun setTrackTypeDisabled(trackType: Int, disabled: Boolean) {
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(trackType, disabled)
            .build()
    }

    fun clearTrackOverrides() {
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .clearOverrides()
            .build()
    }

    private fun isRetryable(error: PlaybackException): Boolean {
        return error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT
    }

    private fun scheduleRetry() {
        cancelRetry()
        val attempt = retryCount
        val delay = (400L * (1L shl (attempt - 1).coerceAtMost(3))).coerceAtMost(3_200L)
        val wasLive = player.isCurrentMediaItemLive
        val resumePosition = player.currentPosition.coerceAtLeast(0L)
        retryRunnable = Runnable {
            val item = currentMediaItem ?: return@Runnable
            runCatching {
                player.stop()
                // En directo se vuelve al borde en emisión: reanudar en la
                // posición anterior dejaría el canal atrasado o fuera de la
                // ventana DVR del servidor y encadenaría reintentos.
                if (wasLive) {
                    player.setMediaItem(item)
                    player.seekToDefaultPosition()
                } else {
                    player.setMediaItem(item, resumePosition)
                }
                player.prepare()
                player.play()
            }
        }
        mainHandler.postDelayed(retryRunnable!!, delay)
    }

    private fun cancelRetry() {
        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        retryRunnable = null
    }

    /**
     * Si el player queda en buffering más de [STALL_TIMEOUT_MS] sin avanzar,
     * la emisión se considera caída y se avisa para conmutar al respaldo.
     */
    private fun startStallWatchdog() {
        if (stallRunnable != null) return
        val channel = currentChannel ?: return
        stallRunnable = Runnable {
            stallRunnable = null
            if (player.playbackState == Player.STATE_BUFFERING) {
                callbacks?.onPlaybackStalled(channel)
            }
        }
        mainHandler.postDelayed(stallRunnable!!, STALL_TIMEOUT_MS)
    }

    private fun cancelStallWatchdog() {
        stallRunnable?.let { mainHandler.removeCallbacks(it) }
        stallRunnable = null
    }

    fun release() {
        // Idempotente: la actividad puede liberar en onDestroy y otro callback
        // diferido volver a llamar. Un player liberado dos veces revienta.
        if (released) return
        released = true
        cancelRetry()
        cancelStallWatchdog()
        // Suelta la vista y los avisos antes de liberar: la pantalla puede
        // desaparecer y ninguna vista debe quedar apuntando al player muerto.
        callbacks = null
        attachedView?.player = null
        attachedView = null
        currentChannel = null
        currentMediaItem = null
        player.release()
    }

    companion object {
        private const val MAX_RETRIES = 3
        private const val STALL_TIMEOUT_MS = 15_000L
        // Retraso respecto al directo: 5 s es el punto dulce entre estabilidad
        // y cercanía a la emisión.
        private const val LIVE_TARGET_OFFSET_MS = 5_000L
    }
}
