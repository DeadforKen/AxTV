package com.altv.tv.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.altv.tv.AltvApp
import com.altv.tv.R
import com.altv.tv.data.CategoryItem
import com.altv.tv.data.Channel
import com.altv.tv.data.ChannelPreCheck
import com.altv.tv.data.ChannelRepository
import com.altv.tv.data.EpgProgram
import com.altv.tv.databinding.ActivityMainBinding
import com.altv.tv.player.TvPlayerManager
import com.altv.tv.ui.adapters.CategoryAdapter
import com.altv.tv.ui.adapters.ChannelAdapter
import com.altv.tv.ui.adapters.GuideAdapter
import com.altv.tv.ui.adapters.GuideRow
import com.altv.tv.util.ImageLoader
import com.altv.tv.util.TelemetryReporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity(), TvPlayerManager.Callbacks {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: ChannelRepository
    private lateinit var playerManager: TvPlayerManager
    private lateinit var sidebarPanel: SidebarPanel

    private lateinit var channelAdapter: ChannelAdapter
    private lateinit var drawerAdapter: ChannelAdapter
    private lateinit var searchAdapter: ChannelAdapter
    private lateinit var categoryAdapter: CategoryAdapter
    private lateinit var guideAdapter: GuideAdapter

    private var allChannels = listOf<Channel>()
    private var qualityIndex: Map<String, List<Channel>> = emptyMap()
    private var displayedChannels = listOf<Channel>()
    private var currentChannel: Channel? = null

    private var favoritesOnly = false
    private var selectedCategory: String? = null
    private var searchQuery = ""
    private var hideFailedChannels = false

    private var isFullscreen = false
    private var drawerOpen = false
    private var searchOpen = false
    private var osdVisible = false
    private var guideOpen = false
    private var guideChannels = listOf<Channel>()
    private var guideWindowStart = 0L
    private var guideJob: Job? = null
    private var categoriesJob: Job? = null
    private var previewEpgJob: Job? = null
    private var osdEpgJob: Job? = null

    private var startedOnce = false
    private var restoredChannelId = -1L
    private var restoredFullscreen = false
    private var restoredSearchQuery = ""

    private val handler = Handler(Looper.getMainLooper())
    private val osdHideRunnable: Runnable = Runnable { hideOsd() }
    private val drawerAutoCloseRunnable: Runnable = Runnable {
        if (drawerOpen) closeDrawer()
    }
    private val osdTickRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!osdVisible || epgNow == null) return
            updateOsdProgress()
            handler.postDelayed(this, 1_000)
        }
    }
    private var previewRunnable: Runnable? = null
    private var pendingPreviewChannel: Channel? = null

    private val searchRunnable: Runnable = Runnable { applyFilters() }

    private val digits = StringBuilder()
    private val digitsRunnable: Runnable = Runnable {
        commitDigits()
        digits.clear()
        binding.tvDigits.visibility = View.GONE
    }

    private var epgNow: EpgProgram? = null
    private var epgNext: EpgProgram? = null
    private var osdChannelId = -1L
    private var streamInfoText = ""
    private var videoResolution = ""
    private var osdEpgText = ""

    // Vistas del OSD
    private lateinit var tvOsdChannel: TextView
    private lateinit var tvOsdStream: TextView
    private lateinit var btnOsdPlayPause: ImageButton
    private lateinit var btnOsdFavorite: ImageButton
    private lateinit var btnOsdAudio: ImageButton
    private lateinit var btnOsdSubtitles: ImageButton
    private lateinit var btnOsdAspect: ImageButton
    private lateinit var pbOsdProgress: android.widget.ProgressBar
    private lateinit var flOsdLogo: android.widget.FrameLayout
    private lateinit var ivOsdLogo: android.widget.ImageView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ImageLoader.init(applicationContext)
        repo = AltvApp.instance.repository
        playerManager = TvPlayerManager(applicationContext)
        playerManager.setCallbacks(this)
        // Sin esto la vista previa de Inicio no tenía superficie de vídeo.
        playerManager.attachTo(binding.pvPreview)
        binding.sidebar.navHome.isSelected = true

        restoreState(savedInstanceState)
        sidebarPanel = SidebarPanel(binding.sidebar)
        sidebarPanel.setOnBeforeHide { onSidebarHidden() }
        sidebarPanel.setup()
        setupSidebar()
        setupOsdViews()
        setupRecyclerViews()
        setupButtons()
        setupSearch()
        setupBackHandler()
        restoreSearchPanel()
        loadData()
    }

    // ===================== Estado =====================

    private fun restoreState(state: Bundle?) {
        if (state == null) return
        restoredChannelId = state.getLong(KEY_STATE_CHANNEL, -1L)
        restoredFullscreen = state.getBoolean(KEY_STATE_FULLSCREEN, false)
        favoritesOnly = state.getBoolean(KEY_STATE_FAVORITES, false)
        selectedCategory = state.getString(KEY_STATE_CATEGORY)
        restoredSearchQuery = state.getString(KEY_STATE_SEARCH, "").orEmpty()
    }

    private fun restoreSearchPanel() {
        if (restoredSearchQuery.isBlank()) return
        openSearch()
        binding.etSearch.setText(restoredSearchQuery)
        binding.etSearch.setSelection(binding.etSearch.text.length)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_STATE_CHANNEL, currentChannel?.id ?: -1L)
        outState.putBoolean(KEY_STATE_FULLSCREEN, isFullscreen)
        outState.putBoolean(KEY_STATE_FAVORITES, favoritesOnly)
        outState.putString(KEY_STATE_CATEGORY, selectedCategory)
        outState.putString(KEY_STATE_SEARCH, searchQuery)
    }

    // ===================== Setup =====================

    private fun setupSidebar() {
        binding.sidebar.navHome.setOnClickListener {
            sidebarPanel.hide()
            if (drawerOpen) closeDrawer()
            if (searchOpen) closeSearch()
            if (isFullscreen) exitFullscreen() else focusChannelContent()
        }
        binding.sidebar.navSettings.setOnClickListener {
            sidebarPanel.hide()
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    // ===================== Panel lateral de navegación =====================

    /**
     * El panel de Inicio/Ajustes está oculto: ATRÁS es lo único que lo muestra
     * y se auto-oculta al perder el foco o tras unos segundos sin uso.
     */
    private fun revealSidebarPanel() {
        if (isFullscreen) return
        sidebarPanel.show(binding.sidebar.navHome)
    }

    private fun onSidebarHidden() {
        if (binding.sidebar.root.hasFocus()) focusChannelContent()
    }

    /** Devuelve el foco a la lista de canales (o al vídeo en pantalla completa). */
    private fun focusChannelContent() {
        if (isFullscreen) {
            focusFullscreen()
            return
        }
        binding.rvChannels.post {
            if (isFullscreen || searchOpen) return@post
            if (binding.rvChannels.getChildAt(0)?.requestFocus() != true) {
                if (!binding.rvChannels.requestFocus()) binding.btnSearch.requestFocus()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Al volver de Ajustes el panel ya no puede tener foco: si la ventana
        // se quedó sin vista enfocada, el mando no respondería.
        if (!isFullscreen && window.decorView.findFocus() == null) focusChannelContent()
    }

    private fun setupOsdViews() {
        val osd = binding.osdBar
        tvOsdChannel = osd.tvOsdChannel
        tvOsdStream = osd.tvOsdStream
        btnOsdPlayPause = osd.btnOsdPlayPause
        btnOsdFavorite = osd.btnOsdFavorite
        btnOsdAudio = osd.btnOsdAudio
        btnOsdSubtitles = osd.btnOsdSubtitles
        btnOsdAspect = osd.btnOsdAspect
        pbOsdProgress = osd.pbOsdProgress
        flOsdLogo = osd.flOsdLogo
        ivOsdLogo = osd.ivOsdLogo

        btnOsdPlayPause.setOnClickListener {
            playerManager.togglePlayPause()
            refreshPlayPauseIcon()
            keepOsd()
        }
        btnOsdFavorite.setOnClickListener {
            currentChannel?.let { toggleFavorite(it) }
            refreshFavoriteIcon()
            keepOsd()
        }
        btnOsdAudio.setOnClickListener {
            TvDialogs.showTrackPicker(
                this,
                getString(R.string.dialog_audio_title),
                playerManager.currentTracks(),
                C.TRACK_TYPE_AUDIO,
                onSelect = { group, index -> playerManager.selectTrackOverride(group, index) },
                onAuto = { playerManager.clearTrackOverrides() }
            )
            keepOsd()
        }
        btnOsdSubtitles.setOnClickListener {
            TvDialogs.showTrackPicker(
                this,
                getString(R.string.dialog_subtitles_title),
                playerManager.currentTracks(),
                C.TRACK_TYPE_TEXT,
                onSelect = { group, index -> playerManager.selectTrackOverride(group, index) },
                onDisable = {
                    playerManager.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                },
                onAuto = {
                    playerManager.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    playerManager.clearTrackOverrides()
                }
            )
            keepOsd()
        }
        btnOsdAspect.setOnClickListener {
            val next = when (playerManager.getAspectMode()) {
                TvPlayerManager.AspectMode.FIT -> TvPlayerManager.AspectMode.FILL
                TvPlayerManager.AspectMode.FILL -> TvPlayerManager.AspectMode.ZOOM
                TvPlayerManager.AspectMode.ZOOM -> TvPlayerManager.AspectMode.FIT
            }
            playerManager.setAspectMode(next)
            lifecycleScope.launch { repo.setDefaultAspect(next.name) }
            keepOsd()
        }
    }

    private fun setupRecyclerViews() {
        val channelClick: (Channel) -> Unit = { channel ->
            if (isFullscreen) {
                playUiChannel(channel)
                closeDrawer()
            } else {
                enterFullscreen(channel)
            }
        }
        val channelFocus: (Channel) -> Unit = { channel -> schedulePreview(channel) }

        channelAdapter = ChannelAdapter(channelClick, channelFocus)
        drawerAdapter = ChannelAdapter(channelClick, channelFocus)
        searchAdapter = ChannelAdapter(
            onChannelClick = { channel ->
                closeSearch()
                enterFullscreen(channel)
            },
            onChannelFocused = { }
        )

        // Un pool compartido evita reinflar filas al alternar lista/cajón/búsqueda.
        val channelPool = RecyclerView.RecycledViewPool().apply {
            setMaxRecycledViews(0, 24)
        }
        binding.rvChannels.layoutManager = LinearLayoutManager(this)
        binding.rvChannels.setHasFixedSize(true)
        binding.rvChannels.setItemViewCacheSize(24)
        binding.rvChannels.itemAnimator = null
        binding.rvChannels.setRecycledViewPool(channelPool)
        binding.rvChannels.adapter = channelAdapter

        binding.rvChannelDrawer.layoutManager = LinearLayoutManager(this)
        binding.rvChannelDrawer.setHasFixedSize(true)
        binding.rvChannelDrawer.setItemViewCacheSize(16)
        binding.rvChannelDrawer.itemAnimator = null
        binding.rvChannelDrawer.setRecycledViewPool(channelPool)
        binding.rvChannelDrawer.adapter = drawerAdapter

        binding.rvSearchResults.layoutManager = LinearLayoutManager(this)
        binding.rvSearchResults.setHasFixedSize(true)
        binding.rvSearchResults.setItemViewCacheSize(16)
        binding.rvSearchResults.itemAnimator = null
        binding.rvSearchResults.setRecycledViewPool(channelPool)
        binding.rvSearchResults.adapter = searchAdapter

        guideAdapter = GuideAdapter { channel ->
            closeGuide()
            playUiChannel(channel)
        }
        binding.rvGuide.layoutManager = LinearLayoutManager(this)
        binding.rvGuide.setHasFixedSize(true)
        binding.rvGuide.setItemViewCacheSize(12)
        binding.rvGuide.itemAnimator = null
        binding.rvGuide.adapter = guideAdapter

        categoryAdapter = CategoryAdapter { item ->
            when (item.key) {
                KEY_ALL -> {
                    selectedCategory = null
                    favoritesOnly = false
                }
                KEY_FAVORITES -> {
                    favoritesOnly = true
                    selectedCategory = null
                }
                else -> {
                    selectedCategory = item.key
                    favoritesOnly = false
                }
            }
            applyFilters()
            rebuildCategories()
        }
        binding.rvCategories.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvCategories.setHasFixedSize(true)
        binding.rvCategories.setItemViewCacheSize(12)
        binding.rvCategories.itemAnimator = null
        binding.rvCategories.adapter = categoryAdapter
    }

    private fun setupButtons() {
        binding.btnSearch.setOnClickListener { toggleSearch() }
        binding.btnCloseSearch.setOnClickListener { closeSearch() }
        binding.btnEmptyAdd.setOnClickListener {
            startActivity(Intent(this, ListsManagerActivity::class.java))
        }
    }

    private fun setupSearch() {
        binding.etSearch.doAfterTextChanged { editable ->
            searchQuery = editable?.toString()?.trim() ?: ""
            // Evita filtrar toda la lista en cada pulsación con listas grandes.
            handler.removeCallbacks(searchRunnable)
            handler.postDelayed(searchRunnable, SEARCH_DEBOUNCE_MS)
        }
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    searchOpen -> closeSearch()
                    guideOpen -> closeGuide()
                    drawerOpen -> closeDrawer()
                    isFullscreen && osdVisible -> hideOsd()
                    isFullscreen -> exitFullscreen()
                    // ATRÁS muestra el panel Inicio/Ajustes; con el panel ya
                    // abierto, otra pulsación sale de la app.
                    sidebarPanel.isVisible -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                    else -> {
                        revealSidebarPanel()
                        Toast.makeText(this@MainActivity, R.string.exit_back_hint, Toast.LENGTH_SHORT)
                            .show()
                    }
                }
            }
        })
    }

    // ===================== Datos =====================

    private fun loadData() {
        lifecycleScope.launch {
            showLoading(true)
            allChannels = repo.getChannelsForEnabledPlaylists()
            rebuildQualityIndex()
            showLoading(false)
            if (currentChannel == null) clearPreviewInfo()
            applyFilters()
            rebuildCategories()
            restoreOrAutoplay()
            focusHomeEntry()
            startChannelPreCheck()
        }
        // Sincronización en segundo plano solo si está activada en ajustes
        lifecycleScope.launch {
            if (!repo.isSyncOnStartEnabled()) return@launch
            val before = allChannels
            repo.syncAllEnabled()
            val refreshed = repo.getChannelsForEnabledPlaylists()
            if (refreshed != before) {
                allChannels = refreshed
                rebuildQualityIndex()
                rebindCurrentChannel()
                applyFilters()
                rebuildCategories()
            }
        }
        // Ajustes que pueden haberse cambiado en otra pantalla
        lifecycleScope.launch {
            hideFailedChannels = repo.isHideFailedEnabled()
            playerManager.setAspectMode(TvPlayerManager.AspectMode.valueOf(repo.getDefaultAspect()))
            applyFilters()
        }
    }

    private fun showLoading(show: Boolean) {
        binding.loadingState.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun restoreOrAutoplay() {
        val restored = allChannels.firstOrNull { it.id == restoredChannelId }
        if (restored != null) {
            if (restoredFullscreen) enterFullscreen(restored) else {
                currentChannel = restored
                videoResolution = ""
                playerManager.playChannel(restored, restored.lastPositionMs)
                updateOsdInfo(restored)
                updatePreviewInfo(restored)
                setPlayingChannel(restored.id)
            }
            return
        }
        maybeAutoplayLast()
    }

    private fun maybeAutoplayLast() {
        lifecycleScope.launch {
            val enabled = repo.isAutoplayLastEnabled()
            if (!enabled) return@launch
            // Si el usuario ya eligió o enfocó un canal, no lo sobreescribas.
            if (currentChannel != null) return@launch
            val lastId = repo.getLastChannelId()
            val lastUrl = repo.getLastChannelUrl()
            // Los canales ocultos por la comprobación previa no se reanudan solos.
            val playable = allChannels.filter { !it.isUnavailable }
            val channel = playable.firstOrNull { it.id == lastId }
                ?: lastUrl?.let { url -> playable.firstOrNull { it.streamUrl == url } }
                ?: return@launch
            enterFullscreen(channel)
        }
    }

    private fun onStartShown() {
        lifecycleScope.launch {
            hideFailedChannels = repo.isHideFailedEnabled()
            applyFilters()
        }
        refreshChannelsFromDb()
    }

    /** Vuelve a leer canales de la BD (listas añadidas, editadas o borradas). */
    private fun refreshChannelsFromDb() {
        lifecycleScope.launch {
            val channels = repo.getChannelsForEnabledPlaylists()
            if (channels == allChannels) return@launch
            allChannels = channels
            rebuildQualityIndex()
            rebindCurrentChannel()
            applyFilters()
            rebuildCategories()
            currentChannel?.let { updatePreviewInfo(it) }
        }
    }

    private fun rebindCurrentChannel() {
        val old = currentChannel ?: return
        currentChannel = allChannels.firstOrNull { it.id == old.id }
            ?: allChannels.firstOrNull { it.streamUrl == old.streamUrl }
        setPlayingChannel(currentChannel?.id ?: -1L)
        currentChannel?.let { updateOsdInfo(it) }
    }

    private fun updateChannelCount() {
        // Cuenta lo que el usuario ve (los caídos quedan fuera de la lista).
        val count = displayedChannels.size
        binding.tvChannelCount.text =
            resources.getQuantityString(R.plurals.channels_count_q, count, count)
    }

    // ===================== Comprobación previa (pre-check) =====================

    /**
     * Al iniciar la app se sondean todos los canales de las listas activas.
     * Los que responden se muestran; los que no responden quedan ocultos y se
     * vuelven a mostrar solos en cuanto consiguen reproducirse.
     *
     * Se ejecuta una sola vez por proceso y solo guarda el resultado si es
     * creíble: si casi todo falla se asume un corte de red y no se oculta nada.
     */
    private fun startChannelPreCheck() {
        val app = AltvApp.instance
        if (app.channelPreCheckRunning || app.channelPreCheckDone) return
        val channels = allChannels
        if (channels.isEmpty()) return
        app.channelPreCheckRunning = true
        lifecycleScope.launch {
            val total = channels.size
            var checked = 0
            var dead = 0
            var completed = false
            val summary = try {
                val result = ChannelPreCheck().run(channels) { _, alive ->
                    checked++
                    if (!alive) dead++
                    if (checked == total || checked % PRE_CHECK_PROGRESS_STEP == 0) {
                        binding.tvChannelCount.text = getString(
                            R.string.precheck_progress, checked, total, dead
                        )
                    }
                }
                completed = true
                result
            } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            } finally {
                app.channelPreCheckRunning = false
                // Si se canceló (p. ej. al girar la pantalla) la comprobación se
                // repite en la siguiente pantalla en vez de darse por hecha.
                if (completed) app.channelPreCheckDone = true
            }
            if (summary != null && summary.deadIds.isNotEmpty()) {
                if (summary.suspicious) {
                    // Red caída o servidor general: no se oculta nada.
                    repo.setChannelsAvailability(summary.deadIds, false)
                } else {
                    // El canal en reproducción nunca se oculta aunque el sondeo falle.
                    val deadIds = summary.deadIds - (currentChannel?.id ?: -1L)
                    repo.setChannelsAvailability(deadIds, true)
                    repo.setChannelsAvailability(summary.aliveIds, false)
                }
                allChannels = repo.getChannelsForEnabledPlaylists()
                rebuildQualityIndex()
                rebindCurrentChannel()
                applyFilters()
                rebuildCategories()
                // Si no quedó ningún canal visible, el sondeo fue demasiado
                // agresivo: se vuelven a mostrar todos.
                if (displayedChannels.isEmpty() && !favoritesOnly &&
                    selectedCategory == null && searchQuery.isBlank()
                ) {
                    repo.setChannelsAvailability(allChannels.map { it.id }, false)
                    allChannels = repo.getChannelsForEnabledPlaylists()
                    rebuildQualityIndex()
                    rebindCurrentChannel()
                    applyFilters()
                    rebuildCategories()
                }
            }
            updateChannelCount()
        }
    }

    private fun clearPreviewInfo() {
        binding.tvPreviewChannel.text = getString(R.string.preview_select_channel)
        binding.tvPreviewGroup.text = getString(
            if (allChannels.isEmpty()) R.string.preview_no_channels
            else R.string.preview_no_group
        )
        binding.tvPreviewEpg.text = ""
    }

    private fun focusHomeEntry() {
        if (searchOpen || isFullscreen) return
        binding.rvChannels.post {
            if (searchOpen || isFullscreen) return@post
            if (allChannels.isEmpty()) {
                binding.btnEmptyAdd.requestFocus()
                return@post
            }
            // Mantiene el foco en el canal restaurado; si no, en el primero.
            val playingId = currentChannel?.id
            val pos = if (playingId != null) {
                displayedChannels.indexOfFirst { it.id == playingId }
            } else {
                -1
            }
            if (pos >= 0) {
                binding.rvChannels.scrollToPosition(pos)
                binding.rvChannels.post {
                    val holder = binding.rvChannels.findViewHolderForAdapterPosition(pos)
                    if (holder != null) holder.itemView.requestFocus()
                    else binding.rvChannels.getChildAt(0)?.requestFocus()
                }
            } else {
                binding.rvChannels.getChildAt(0)?.requestFocus()
            }
        }
    }

    /** Canales mostrables: excluye los ocultos salvo que no quede ninguno. */
    private fun availableChannels(): List<Channel> =
        if (allChannels.any { !it.isUnavailable }) allChannels.filter { !it.isUnavailable }
        else allChannels

    private fun applyFilters() {
        var list = availableChannels()
        if (hideFailedChannels) list = list.filter { it.failCount < FAIL_HIDE_THRESHOLD }
        if (favoritesOnly) list = list.filter { it.isFavorite }
        selectedCategory?.let { cat ->
            list = list.filter { it.groupTitle.equals(cat, ignoreCase = true) }
        }
        if (searchQuery.isNotBlank()) {
            list = list.filter {
                it.name.contains(searchQuery, ignoreCase = true) ||
                    it.groupTitle?.contains(searchQuery, ignoreCase = true) == true
            }
        }
        displayedChannels = list

        val noChannels = allChannels.isEmpty()
        binding.emptyState.visibility = if (noChannels) View.VISIBLE else View.GONE
        binding.tvEmpty.visibility =
            if (!noChannels && list.isEmpty()) View.VISIBLE else View.GONE
        binding.tvEmpty.text =
            getString(if (favoritesOnly) R.string.empty_favorites else R.string.empty_filtered)

        setPlayingChannel(currentChannel?.id ?: -1L)
        submitChannelsPreservingFocus(list)
        // No diffs del cajón oculto mientras se escribe en el buscador.
        if (!searchOpen) drawerAdapter.submitList(list)
        if (searchOpen) {
            searchAdapter.submitList(list)
            updateSearchState(list.size)
        }
        updateChannelCount()
    }

    private fun setPlayingChannel(channelId: Long) {
        channelAdapter.playingChannelId = channelId
        drawerAdapter.playingChannelId = channelId
        searchAdapter.playingChannelId = channelId
    }

    private fun submitChannelsPreservingFocus(list: List<Channel>) {
        val focusedId = (binding.rvChannels.findFocus()?.tag as? Long)
        channelAdapter.submitList(list) {
            if (focusedId != null && focusedId > 0) {
                val pos = list.indexOfFirst { it.id == focusedId }
                if (pos >= 0) {
                    binding.rvChannels.scrollToPosition(pos)
                    binding.rvChannels.post {
                        binding.rvChannels.findViewHolderForAdapterPosition(pos)
                            ?.itemView?.requestFocus()
                    }
                } else {
                    binding.rvChannels.post {
                        binding.rvChannels.getChildAt(0)?.requestFocus()
                    }
                }
            }
        }
    }

    private fun rebuildCategories() {
        // Cancela la anterior: si dos filtros se suceden rápido, la lista vieja
        // no debe pisar los contadores de la nueva.
        categoriesJob?.cancel()
        categoriesJob = lifecycleScope.launch {
            val dbCategories = repo.getCategories()
            val available = availableChannels()
            val items = ArrayList<CategoryItem>()
            items.add(
                CategoryItem(
                    key = KEY_ALL,
                    title = getString(R.string.all_categories),
                    count = available.size,
                    selected = selectedCategory == null && !favoritesOnly
                )
            )
            items.add(
                CategoryItem(
                    key = KEY_FAVORITES,
                    title = getString(R.string.btn_favorites),
                    count = available.count { it.isFavorite },
                    selected = favoritesOnly
                )
            )
            dbCategories.forEach { (name, count) ->
                items.add(
                    CategoryItem(
                        key = name,
                        title = name,
                        count = count,
                        selected = selectedCategory.equals(name, ignoreCase = true) && !favoritesOnly
                    )
                )
            }
            categoryAdapter.submitList(items)
        }
    }

    private fun updateSearchState(count: Int) {
        binding.tvSearchCount.text =
            resources.getQuantityString(R.plurals.results_count_q, count, count)
        binding.tvSearchEmpty.visibility = if (count == 0) View.VISIBLE else View.GONE
    }

    // ===================== Reproducción =====================

    private fun schedulePreview(channel: Channel) {
        if (isFullscreen) return
        pendingPreviewChannel = channel
        previewRunnable?.let { handler.removeCallbacks(it) }
        val runnable = Runnable {
            if (isFullscreen) return@Runnable
            pendingPreviewChannel?.let { ch ->
                if (currentChannel?.id == ch.id &&
                    playerManager.player.playbackState !=
                    androidx.media3.common.Player.STATE_IDLE
                ) {
                    updateOsdInfo(ch)
                    updatePreviewInfo(ch)
                    return@Runnable
                }
                videoResolution = ""
                playerManager.playChannel(ch, ch.lastPositionMs)
                currentChannel = ch
                setPlayingChannel(ch.id)
                updateOsdInfo(ch)
                updatePreviewInfo(ch)
            }
        }
        previewRunnable = runnable
        handler.postDelayed(runnable, 300)
    }

    // Cola de variantes de calidad del canal actual (FHD > HD > SD...)
    private var playbackQueue: List<Channel> = emptyList()
    private var playbackIndex = 0

    private fun playUiChannel(channel: Channel) {
        // Un cambio de canal explícito invalida cualquier vista previa pendiente.
        cancelPendingPreview()
        val previous = currentChannel
        if (previous != null && previous.id != channel.id) {
            savePosition(previous)
        }

        playbackQueue = qualityVariants(channel)
        playbackIndex = 0
        val target = playbackQueue.firstOrNull() ?: channel
        val startPos = if (previous != null && target.id == previous.id) {
            playerManager.player.currentPosition
        } else {
            target.lastPositionMs
        }
        playCandidate(target, startPos)
    }

    /** Guarda la posición solo en contenido VOD (nunca en directos). */
    private fun savePosition(channel: Channel) {
        val player = playerManager.player
        if (player.mediaItemCount == 0 || player.currentMediaItem == null) return
        val isVod = !player.isCurrentMediaItemLive &&
            player.duration != C.TIME_UNSET &&
            player.duration > 0
        if (!isVod) return
        val pos = player.currentPosition
        if (pos > 5_000) {
            // appScope: la escritura debe sobrevivir a la pantalla que la lanza
            // (onStop seguido de onDestroy al girar o cerrar la app).
            AltvApp.instance.appScope.launch { repo.setChannelPosition(channel.id, pos) }
        }
    }

    /** Reproduce un candidato sin recalcular la cola (usado por el fallback). */
    private fun playCandidate(channel: Channel, startPositionMs: Long = channel.lastPositionMs) {
        cancelPendingPreview()
        currentChannel = channel
        val alreadyLoaded =
            playerManager.player.currentMediaItem?.mediaId == "channel_${channel.id}" &&
                playerManager.player.playbackState != androidx.media3.common.Player.STATE_IDLE
        if (!alreadyLoaded) {
            videoResolution = ""
            playerManager.playChannel(channel, startPositionMs)
        }
        updateOsdInfo(channel)
        updatePreviewInfo(channel)
        setPlayingChannel(channel.id)
        lifecycleScope.launch {
            repo.setLastChannelId(channel.id)
            repo.setLastChannelUrl(channel.streamUrl)
        }
        TelemetryReporter.track(this, "play_channel", "name" to channel.name)
        if (isFullscreen) showOsd(false)
    }

    // ---------- Calidad / variantes ----------

    private fun qualityRank(channel: Channel): Int {
        val text = "${channel.name} ${channel.streamUrl}".lowercase()
        return when {
            "4k" in text || "uhd" in text || "2160" in text -> 4
            "fhd" in text || "1080" in text -> 3
            "hd" in text || "720" in text -> 2
            "sd" in text || "480" in text || "360" in text -> 1
            else -> 2
        }
    }

    private fun normalizedName(channel: Channel): String = channel.name.lowercase()
        .replace(QUALITY_TOKEN_REGEX, " ")
        .replace(NON_ALNUM_REGEX, " ")
        .trim()
        .replace(MULTI_SPACE_REGEX, " ")

    private fun qualityGroupKey(channel: Channel): String {
        channel.tvgId?.takeIf { it.isNotBlank() }?.let { return "id:$it" }
        return "name:${channel.playlistId}:${normalizedName(channel)}"
    }

    /**
     * Enlaces de respaldo: primero otras calidades del mismo canal y, si no
     * hay, el mismo canal publicado en otra lista activa.
     */
    private fun qualityVariants(channel: Channel): List<Channel> {
        return qualityIndex[qualityGroupKey(channel)] ?: listOf(channel)
    }

    /**
     * Último recurso del failover: el mismo canal publicado en otra lista
     * activa. Se calcula solo cuando el canal agota sus variantes de calidad,
     * nunca en el zap normal.
     */
    private fun crossPlaylistVariants(channel: Channel): List<Channel> {
        val key = normalizedName(channel)
        if (key.isBlank()) return emptyList()
        return allChannels.asSequence()
            .filter {
                it.id != channel.id &&
                    it.playlistId != channel.playlistId &&
                    it.streamUrl != channel.streamUrl &&
                    (
                        (!channel.tvgId.isNullOrBlank() && it.tvgId == channel.tvgId) ||
                            normalizedName(it) == key
                        )
            }
            .take(4)
            .toList()
    }

    private fun cancelPendingPreview() {
        previewRunnable?.let { handler.removeCallbacks(it) }
        previewRunnable = null
        pendingPreviewChannel = null
    }

    /**
     * Indexa las variantes de calidad una vez por cambio de lista.
     * Antes cada zap recorría y ordenaba todos los canales (O(n)); ahora es O(1).
     */
    private suspend fun rebuildQualityIndex() {
        val channels = allChannels
        qualityIndex = withContext(Dispatchers.Default) {
            channels
                .groupBy { qualityGroupKey(it) }
                .mapValues { (_, variants) ->
                    variants.distinctBy { it.streamUrl }.sortedByDescending { qualityRank(it) }
                }
        }
    }

    /** Actualiza un solo canal sin reindexar toda la lista (favoritos/fallos). */
    private fun updateQualityChannel(channel: Channel) {
        val key = qualityGroupKey(channel)
        val variants = qualityIndex[key] ?: return
        qualityIndex = qualityIndex + (key to variants.map {
            if (it.id == channel.id) channel else it
        })
    }

    private var wasPlayingBeforeStop = false

    override fun onStop() {
        // Evita que una vista previa retardada arranque audio en segundo plano.
        cancelPendingPreview()
        currentChannel?.let { savePosition(it) }
        wasPlayingBeforeStop = playerManager.player.playWhenReady
        if (wasPlayingBeforeStop) playerManager.player.playWhenReady = false
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        if (wasPlayingBeforeStop) {
            wasPlayingBeforeStop = false
            playerManager.player.playWhenReady = true
        }
        if (isFullscreen) applyImmersiveMode(true)
        if (!isFullscreen) sidebarPanel.hide()
        if (startedOnce) onStartShown()
        startedOnce = true
    }

    private fun enterFullscreen(channel: Channel? = null) {
        if (channel == null && currentChannel == null) return
        // Si ya es el canal en curso (p. ej. el que se ve en la vista previa)
        // no se reinicia el flujo: solo se agranda la imagen.
        if (channel != null && channel.id != currentChannel?.id) {
            playUiChannel(channel)
        }

        isFullscreen = true
        sidebarPanel.hide()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveMode(true)

        binding.browserLayout.visibility = View.GONE
        binding.fullscreenLayout.visibility = View.VISIBLE

        playerManager.detach(binding.pvPreview)
        playerManager.attachTo(binding.pvFullscreen)
        applySurfaceFrameRate()

        showOsd(false)
        focusFullscreen()
    }

    private fun exitFullscreen() {
        isFullscreen = false
        closeDrawer()
        hideOsd()
        binding.tvDigits.visibility = View.GONE
        digits.clear()

        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveMode(false)

        playerManager.detach(binding.pvFullscreen)
        playerManager.attachTo(binding.pvPreview)

        binding.fullscreenLayout.visibility = View.GONE
        binding.browserLayout.visibility = View.VISIBLE

        binding.rvChannels.post {
            val pos = displayedChannels.indexOfFirst { it.id == currentChannel?.id }
            if (pos >= 0) {
                binding.rvChannels.scrollToPosition(pos)
                binding.rvChannels.post {
                    binding.rvChannels.findViewHolderForAdapterPosition(pos)
                        ?.itemView?.requestFocus()
                }
            } else {
                binding.rvChannels.getChildAt(0)?.requestFocus()
            }
        }
    }

    private fun applyImmersiveMode(enabled: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (enabled) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun focusFullscreen() {
        binding.pvFullscreen.post {
            binding.pvFullscreen.requestFocus()
        }
    }

    private fun applySurfaceFrameRate() {
        binding.pvFullscreen.postDelayed({
            runCatching {
                val surfaceView = binding.pvFullscreen.videoSurfaceView
                if (surfaceView is android.view.SurfaceView) {
                    val rate = display?.refreshRate
                        ?.takeIf { it in 23f..121f } ?: 60f
                    surfaceView.holder.surface?.setFrameRate(
                        rate,
                        Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
                    )
                }
            }
        }, 400)
    }

    // ===================== Zapping =====================

    private fun zap(delta: Int) {
        if (displayedChannels.isEmpty()) return
        val current = currentChannel
        var currentIndex = if (current == null) -1 else displayedChannels.indexOfFirst {
            it.id == current.id
        }
        // Tras un failover el canal activo puede ser un enlace de respaldo de
        // otra lista; se ancla por tvg-id para no saltar al primer canal.
        if (currentIndex < 0 && !current?.tvgId.isNullOrBlank()) {
            currentIndex = displayedChannels.indexOfFirst { it.tvgId == current!!.tvgId }
        }
        val base = if (currentIndex >= 0) currentIndex else 0
        val next = (base + delta + displayedChannels.size) % displayedChannels.size
        playUiChannel(displayedChannels[next])
        focusDrawerChannel(currentChannel ?: displayedChannels[next])
    }

    /** Enfoca el canal actual (o la primera fila) dentro del panel lateral. */
    private fun focusDrawerChannel(channel: Channel?) {
        if (!drawerOpen) return
        val pos = if (channel == null) -1 else displayedChannels.indexOfFirst { it.id == channel.id }
        binding.rvChannelDrawer.post {
            if (!drawerOpen) return@post
            if (pos >= 0) binding.rvChannelDrawer.scrollToPosition(pos)
            val holder =
                if (pos >= 0) binding.rvChannelDrawer.findViewHolderForAdapterPosition(pos) else null
            (holder?.itemView ?: binding.rvChannelDrawer.getChildAt(0))?.requestFocus()
        }
    }

    private fun appendDigit(digit: Char) {
        if (digits.length >= 4) digits.clear()
        digits.append(digit)
        binding.tvDigits.text = digits.toString()
        binding.tvDigits.visibility = View.VISIBLE
        handler.removeCallbacks(digitsRunnable)
        handler.postDelayed(digitsRunnable, 1_500)
    }

    private fun commitDigits() {
        val n = digits.toString().toIntOrNull() ?: return
        if (displayedChannels.isEmpty()) return
        val match = displayedChannels.firstOrNull { it.number == n }
            ?: displayedChannels.getOrNull(n - 1)
        match?.let { playUiChannel(it) }
    }

    // ===================== OSD =====================

    private fun osdHasFocus(): Boolean = binding.osdBar.root.hasFocus()

    private fun showOsd(focusControls: Boolean = false) {
        osdVisible = true
        val osd = binding.osdBar.root
        osd.animate().cancel()
        osd.visibility = View.VISIBLE
        osd.alpha = 0f
        osd.translationY = dp(18).toFloat()
        osd.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(160L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        updateOsdInfo(currentChannel)
        refreshPlayPauseIcon()
        refreshFavoriteIcon()
        if (focusControls) btnOsdPlayPause.requestFocus()
        refreshOsdEpg()
        updateOsdProgress()
        startOsdTicker()
        restartOsdTimer()
    }

    /** Solo mantiene el tick del progreso cuando hay programa EPG visible. */
    private fun startOsdTicker() {
        handler.removeCallbacks(osdTickRunnable)
        if (epgNow != null) handler.postDelayed(osdTickRunnable, 1_000)
    }

    private fun keepOsd() {
        refreshPlayPauseIcon()
        refreshFavoriteIcon()
        restartOsdTimer()
    }

    private fun restartOsdTimer() {
        handler.removeCallbacks(osdHideRunnable)
        handler.postDelayed(osdHideRunnable, OSD_AUTO_HIDE_MS)
    }

    private fun hideOsd() {
        val hadFocus = osdHasFocus()
        osdVisible = false
        val osd = binding.osdBar.root
        osd.animate().cancel()
        osd.animate()
            .alpha(0f)
            .translationY(dp(12).toFloat())
            .setDuration(130L)
            .withEndAction {
                if (!osdVisible) {
                    osd.visibility = View.GONE
                    osd.alpha = 1f
                    osd.translationY = 0f
                }
            }
            .start()
        handler.removeCallbacks(osdHideRunnable)
        handler.removeCallbacks(osdTickRunnable)
        pbOsdProgress.visibility = View.GONE
        if (hadFocus) focusFullscreen()
    }

    private fun moveOsdFocus(delta: Int) {
        val buttons = listOf(
            btnOsdPlayPause, btnOsdFavorite, btnOsdAudio, btnOsdSubtitles, btnOsdAspect
        )
        val idx = buttons.indexOfFirst { it.isFocused }
        val next = if (idx < 0) 0 else (idx + delta + buttons.size) % buttons.size
        buttons[next].requestFocus()
        keepOsd()
    }

    private fun updateOsdStreamText() {
        tvOsdStream.text = listOf(streamInfoText, osdEpgText)
            .filter { it.isNotBlank() }
            .joinToString("  •  ")
    }

    /** Une grupo + resolución real; los mensajes de reintento/error la sustituyen. */
    private fun refreshStreamInfo(groupTitle: String?) {
        streamInfoText = listOfNotNull(
            groupTitle?.takeIf { it.isNotBlank() },
            videoResolution.takeIf { it.isNotBlank() }
        ).joinToString("  •  ")
    }

    /** Consulta la guía EPG y muestra "Ahora / Sigue" en el OSD. */
    private fun refreshOsdEpg() {
        val channel = currentChannel ?: return
        epgNow = null
        epgNext = null
        osdEpgText = ""
        updateOsdStreamText()
        updateOsdProgress()
        if (channel.tvgId.isNullOrBlank()) return
        osdEpgJob?.cancel()
        osdEpgJob = lifecycleScope.launch {
            val (now, next) = repo.getEpgNowNext(channel.tvgId)
            if (currentChannel?.id != channel.id) return@launch
            epgNow = now
            epgNext = next
            osdEpgText = buildString {
                now?.let {
                    append(
                        getString(
                            R.string.osd_now, it.title,
                            formatEpgTime(it.startMs), formatEpgTime(it.stopMs)
                        )
                    )
                }
                next?.let {
                    if (isNotEmpty()) append("  •  ")
                    append(getString(R.string.osd_next, it.title, formatEpgTime(it.startMs)))
                }
            }
            if (osdVisible) {
                updateOsdStreamText()
                updateOsdProgress()
                startOsdTicker()
            }
        }
    }

    private fun updateOsdProgress() {
        val now = epgNow
        if (now == null || now.stopMs <= now.startMs) {
            pbOsdProgress.visibility = View.GONE
            return
        }
        pbOsdProgress.visibility = View.VISIBLE
        val span = now.stopMs - now.startMs
        val elapsed = (System.currentTimeMillis() - now.startMs).coerceIn(0L, span)
        pbOsdProgress.progress = (elapsed * 1000 / span).toInt()
    }

    private fun formatEpgTime(ms: Long): String =
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(ms))

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).toInt()

    /** Diálogo con la programación del día del canal actual. */
    private fun showEpgDialog() {
        val channel = currentChannel ?: return
        if (channel.tvgId.isNullOrBlank()) {
            Toast.makeText(this, R.string.epg_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val programs = repo.getEpgToday(channel.tvgId)
            if (programs.isEmpty()) {
                Toast.makeText(this@MainActivity, R.string.epg_no_data, Toast.LENGTH_LONG).show()
                return@launch
            }
            TvDialogs.showEpgDialog(this@MainActivity, channel.name, programs)
        }
    }

    private fun updatePreviewInfo(channel: Channel?) {
        if (channel == null) {
            clearPreviewInfo()
            return
        }
        binding.tvPreviewChannel.text = "${channel.number}. ${channel.name}"
        binding.tvPreviewGroup.text =
            channel.groupTitle?.takeIf { it.isNotBlank() } ?: getString(R.string.preview_no_group)
        binding.tvPreviewEpg.text = ""
        val tvgId = channel.tvgId
        if (tvgId.isNullOrBlank()) {
            binding.tvPreviewEpg.text = getString(R.string.preview_no_epg)
            return
        }
        val channelId = channel.id
        previewEpgJob?.cancel()
        previewEpgJob = lifecycleScope.launch {
            val (now, next) = repo.getEpgNowNext(tvgId)
            if (currentChannel?.id != channelId) return@launch
            binding.tvPreviewEpg.text = when {
                now != null -> getString(
                    R.string.osd_now, now.title,
                    formatEpgTime(now.startMs), formatEpgTime(now.stopMs)
                )
                next != null -> getString(R.string.osd_next, next.title, formatEpgTime(next.startMs))
                else -> getString(R.string.epg_no_data)
            }
        }
    }

    // ===================== Mini-guía EPG =====================

    private fun openGuide() {
        val channels = displayedChannels
            .filter { !it.tvgId.isNullOrBlank() }
            .take(GUIDE_MAX_CHANNELS)
        if (channels.isEmpty()) {
            Toast.makeText(this, R.string.epg_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        if (!isFullscreen) {
            enterFullscreen(currentChannel ?: displayedChannels.firstOrNull())
        }
        closeDrawer()
        hideOsd()
        guideChannels = channels
        guideOpen = true
        binding.guideOverlay.visibility = View.VISIBLE

        val now = System.currentTimeMillis()
        guideWindowStart = now - (now % GUIDE_SLOT_MS)
        reloadGuide()
    }

    private fun closeGuide() {
        guideOpen = false
        binding.guideOverlay.visibility = View.GONE
        binding.llGuideHours.removeAllViews()
        focusFullscreen()
        showOsd(false)
    }

    private fun pageGuide(deltaWindows: Int) {
        guideWindowStart += deltaWindows * GUIDE_WINDOW_MS
        reloadGuide()
    }

    private fun reloadGuide() {
        val from = guideWindowStart
        val to = from + GUIDE_WINDOW_MS
        val tvgIds = guideChannels.mapNotNull { it.tvgId }
        val focusedId = (binding.rvGuide.findFocus()?.tag as? Long)
        guideJob?.cancel()
        guideJob = lifecycleScope.launch {
            val epgMap = repo.getEpgBulk(tvgIds, from, to)
            val nowSlot = ((System.currentTimeMillis() - from) / GUIDE_SLOT_MS)
                .toInt().coerceIn(0, GUIDE_CELLS - 1)
            val rows = guideChannels.map { ch ->
                val progs = epgMap[ch.tvgId.orEmpty()].orEmpty().sortedBy { it.startMs }
                GuideRow(ch, buildGuideCells(progs, from), nowSlot)
            }
            guideAdapter.setHighlights(currentChannel?.id ?: -1L, nowSlot)
            guideAdapter.submitList(rows)
            renderGuideHeader(from)

            val timeFormat = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            binding.tvGuideTitle.text = getString(
                R.string.guide_window,
                timeFormat.format(java.util.Date(from)),
                timeFormat.format(java.util.Date(to))
            )

            val focusId = focusedId ?: currentChannel?.id
            val pos = rows.indexOfFirst { it.channel.id == focusId }
            if (pos >= 0) {
                binding.rvGuide.scrollToPosition(pos)
                binding.rvGuide.post {
                    binding.rvGuide.findViewHolderForAdapterPosition(pos)
                        ?.itemView?.requestFocus()
                }
            } else {
                binding.rvGuide.post {
                    binding.rvGuide.getChildAt(0)?.requestFocus()
                }
            }
        }
    }

    private fun renderGuideHeader(fromMs: Long) {
        binding.llGuideHours.removeAllViews()
        val timeFormat = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        val spacer = View(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                resources.getDimensionPixelSize(R.dimen.guide_channel_width) + dp(16),
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        binding.llGuideHours.addView(spacer)
        for (i in 0 until GUIDE_CELLS) {
            val label = TextView(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, android.view.ViewGroup.LayoutParams.MATCH_PARENT, 1f
                )
                text = timeFormat.format(java.util.Date(fromMs + i * GUIDE_SLOT_MS))
                textSize = 11f
                setPadding(dp(8), 0, 0, 0)
                setTextColor(getColor(R.color.text_tertiary))
            }
            binding.llGuideHours.addView(label)
        }
    }

    /** Título del programa que cubre el punto medio de cada franja de 30 min. */
    private fun buildGuideCells(programs: List<EpgProgram>, fromMs: Long): List<String> {
        val result = ArrayList<String>(GUIDE_CELLS)
        for (i in 0 until GUIDE_CELLS) {
            val cellStart = fromMs + i * GUIDE_SLOT_MS
            val mid = cellStart + GUIDE_SLOT_MS / 2
            val prog = programs
                .filter { it.startMs <= mid && it.stopMs > mid }
                .maxByOrNull { it.startMs }
            result.add(prog?.title?.trim().orEmpty())
        }
        return result
    }

    private fun updateOsdInfo(channel: Channel?) {
        if (channel == null) {
            tvOsdChannel.text = getString(R.string.loading)
            tvOsdStream.text = ""
            streamInfoText = ""
            videoResolution = ""
            osdEpgText = ""
            osdChannelId = -1L
            flOsdLogo.visibility = View.GONE
            ivOsdLogo.tag = null
            return
        }
        val logo = channel.logoUrl?.takeIf { it.isNotBlank() }
        flOsdLogo.visibility = if (logo == null) View.GONE else View.VISIBLE
        if (logo != null) {
            ImageLoader.load(
                ivOsdLogo,
                logo,
                userAgent = channel.userAgent,
                referer = channel.referer
            )
        } else {
            ivOsdLogo.tag = null
        }
        if (channel.id != osdChannelId) {
            osdChannelId = channel.id
            refreshStreamInfo(channel.groupTitle)
            osdEpgText = ""
        }
        tvOsdChannel.text = "${channel.number}. ${channel.name}"
        updateOsdStreamText()
    }

    private fun refreshPlayPauseIcon() {
        btnOsdPlayPause.setImageResource(
            if (playerManager.player.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )
    }

    private fun refreshFavoriteIcon() {
        btnOsdFavorite.setImageResource(
            if (currentChannel?.isFavorite == true) R.drawable.ic_star else R.drawable.ic_star_border
        )
    }

    private fun toggleFavorite(channel: Channel) {
        val newState = !channel.isFavorite
        lifecycleScope.launch { repo.setFavorite(channel, newState) }
        val updated = channel.copy(isFavorite = newState)
        currentChannel = currentChannel?.let {
            if (it.id == channel.id) it.copy(isFavorite = newState) else it
        }
        allChannels = allChannels.map { if (it.id == channel.id) updated else it }
        updateQualityChannel(updated)
        applyFilters()
        rebuildCategories()
        refreshFavoriteIcon()
    }

    // ===================== Cajón lateral =====================

    private fun openDrawer() {
        if (displayedChannels.isEmpty()) return
        drawerOpen = true
        hideOsd()
        scheduleDrawerAutoClose()
        drawerAdapter.submitList(displayedChannels)
        val panel = binding.drawerPanel
        panel.animate().cancel()
        panel.visibility = View.VISIBLE
        panel.translationX = dp(360).toFloat()
        panel.animate()
            .translationX(0f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        val count = displayedChannels.size
        binding.tvDrawerTitle.text = getString(R.string.channels_title) + " · " +
            resources.getQuantityString(R.plurals.channels_count_q, count, count)
        focusDrawerChannel(currentChannel)
    }

    private fun scheduleDrawerAutoClose() {
        handler.removeCallbacks(drawerAutoCloseRunnable)
        handler.postDelayed(drawerAutoCloseRunnable, OSD_AUTO_HIDE_MS)
    }

    private fun closeDrawer() {
        drawerOpen = false
        handler.removeCallbacks(drawerAutoCloseRunnable)
        val panel = binding.drawerPanel
        panel.animate().cancel()
        panel.animate()
            .translationX(panel.width.toFloat().takeIf { it > 0 } ?: dp(360).toFloat())
            .setDuration(150L)
            .withEndAction {
                if (!drawerOpen) {
                    panel.visibility = View.GONE
                    panel.translationX = 0f
                }
            }
            .start()
        if (isFullscreen) focusFullscreen()
    }

    // ===================== Búsqueda =====================

    private fun toggleSearch() {
        if (searchOpen) closeSearch() else openSearch()
    }

    private fun openSearch() {
        searchOpen = true
        searchQuery = ""
        binding.searchPanel.alpha = 0f
        binding.searchPanel.visibility = View.VISIBLE
        binding.searchPanel.animate()
            .alpha(1f)
            .setDuration(140L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        binding.etSearch.setText("")
        searchAdapter.submitList(displayedChannels)
        updateSearchState(displayedChannels.size)
        binding.etSearch.requestFocus()
    }

    private fun closeSearch() {
        searchOpen = false
        binding.searchPanel.visibility = View.GONE
        binding.etSearch.setText("")
        handler.removeCallbacks(searchRunnable)
        searchQuery = ""
        applyFilters()
        binding.btnSearch.requestFocus()
    }

    // ===================== Teclado / D-Pad =====================

    /** Navegación del OSD antes de que el foco llegue a los botones. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            // Cualquier tecla mantiene el panel abierto mientras se navega.
            if (sidebarPanel.isVisible) sidebarPanel.keep()
            if (drawerOpen && event.keyCode != KeyEvent.KEYCODE_BACK) {
                scheduleDrawerAutoClose()
            }
        }
        if (isFullscreen && osdVisible && osdHasFocus()) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        moveOsdFocus(-1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        moveOsdFocus(1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                        hideOsd()
                        return true
                    }
                    KeyEvent.KEYCODE_BACK -> {
                        hideOsd()
                        return true
                    }
                }
            } else if (event.keyCode in OSD_NAV_KEYS) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (searchOpen) return super.onKeyDown(keyCode, event)
        if (guideOpen) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    pageGuide(-1); true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    pageGuide(1); true
                }
                KeyEvent.KEYCODE_GUIDE -> {
                    closeGuide(); true
                }
                else -> super.onKeyDown(keyCode, event)
            }
        }
        if (isFullscreen && osdVisible && osdHasFocus()) {
            return when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    playerManager.togglePlayPause()
                    refreshPlayPauseIcon()
                    keepOsd()
                    true
                }
                KeyEvent.KEYCODE_GUIDE -> {
                    openGuide(); true
                }
                // Los botones de canal deben funcionar también con el OSD abierto.
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    zap(-1); true
                }
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    zap(1); true
                }
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                    appendDigit(('0' + (keyCode - KeyEvent.KEYCODE_0)).toChar())
                    true
                }
                else -> super.onKeyDown(keyCode, event)
            }
        }
        when {
            isFullscreen && keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> {
                when {
                    drawerOpen -> closeDrawer()
                    osdVisible -> showOsd(focusControls = true)
                    else -> openDrawer()
                }
                return true
            }
            isFullscreen && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> {
                when {
                    drawerOpen -> closeDrawer()
                    osdVisible -> showOsd(focusControls = true)
                }
                return true
            }
            isFullscreen && (keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                keyCode == KeyEvent.KEYCODE_DPAD_DOWN) -> {
                if (!drawerOpen && !guideOpen) {
                    if (osdVisible) hideOsd() else showOsd(false)
                }
                return true
            }
            // Botones de canal del mando Bluetooth y multimedia.
            isFullscreen && (keyCode == KeyEvent.KEYCODE_CHANNEL_UP ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS) -> {
                if (!drawerOpen && !guideOpen) zap(-1)
                return true
            }
            isFullscreen && (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN ||
                keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) -> {
                if (!drawerOpen && !guideOpen) zap(1)
                return true
            }
            isFullscreen && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_INFO) -> {
                // La acción se decide en onKeyUp (corta = OSD, larga = favorito/EPG)
                return true
            }
            keyCode == KeyEvent.KEYCODE_GUIDE && currentChannel != null -> {
                if (guideOpen) closeGuide() else openGuide()
                return true
            }
            isFullscreen && keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                playerManager.togglePlayPause()
                refreshPlayPauseIcon()
                showOsd(false)
                return true
            }
            isFullscreen && keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                appendDigit(('0' + (keyCode - KeyEvent.KEYCODE_0)).toChar())
                return true
            }
            !isFullscreen && !searchOpen && (keyCode == KeyEvent.KEYCODE_CHANNEL_UP ||
                keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS ||
                keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) -> {
                val up = keyCode == KeyEvent.KEYCODE_CHANNEL_UP ||
                    keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS
                zap(if (up) -1 else 1)
                binding.rvChannels.post {
                    val pos = displayedChannels.indexOfFirst { it.id == currentChannel?.id }
                    if (pos >= 0) binding.rvChannels.scrollToPosition(pos)
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (!isFullscreen || drawerOpen || searchOpen || guideOpen) {
            return super.onKeyUp(keyCode, event)
        }
        if (osdVisible && osdHasFocus() && keyCode != KeyEvent.KEYCODE_INFO) {
            return super.onKeyUp(keyCode, event)
        }
        val longPress = event?.isLongPress == true
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (longPress) {
                    currentChannel?.let { toggleFavorite(it) }
                    showOsd(false)
                } else if (osdVisible) {
                    hideOsd()
                } else {
                    showOsd(focusControls = true)
                }
                return true
            }
            KeyEvent.KEYCODE_INFO -> {
                if (longPress) showEpgDialog() else if (osdVisible) hideOsd() else showOsd(true)
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    // ===================== Callbacks del player =====================

    override fun onChannelPrepared(channel: Channel) {
        if (channel.isUnavailable) {
            // Volvió a emitir: se destapa y se queda visible a partir de ahora.
            val available = channel.copy(isUnavailable = false)
            allChannels = allChannels.map { if (it.id == channel.id) available else it }
            updateQualityChannel(available)
            if (currentChannel?.id == channel.id) currentChannel = available
            lifecycleScope.launch { repo.setChannelAvailable(channel.id) }
            applyFilters()
        }
        if (channel.failCount > 0) {
            val cleared = channel.copy(failCount = 0, isUnavailable = false)
            allChannels = allChannels.map { if (it.id == channel.id) cleared else it }
            updateQualityChannel(cleared)
            if (currentChannel?.id == channel.id) currentChannel = cleared
            lifecycleScope.launch { repo.registerChannelSuccess(channel.id) }
            applyFilters()
        }
        if (currentChannel?.id != channel.id) return
        // Al volver a estar listo se limpia "Reintentando…" del OSD.
        refreshStreamInfo(channel.groupTitle)
        updateOsdInfo(channel)
        updatePreviewInfo(channel)
    }

    override fun onPlaybackError(channel: Channel, message: String) {
        val friendly = when {
            message.contains("IO_BAD_HTTP_STATUS") ||
                message.contains("IO_FILE_NOT_FOUND") -> getString(R.string.error_expired)
            message.contains("IO_NETWORK_CONNECTION_FAILED") ->
                getString(R.string.error_network)
            message.contains("IO_NETWORK_CONNECTION_TIMEOUT") || message.contains("TIMEOUT") ->
                getString(R.string.error_timeout)
            message.contains("PARSING") -> getString(R.string.error_stream)
            else -> message
        }
        handlePlaybackFailure(channel, friendly)
    }

    override fun onPlaybackStalled(channel: Channel) {
        handlePlaybackFailure(channel, getString(R.string.error_stalled))
    }

    /**
     * Marca el fallo y, si el canal tiene enlaces alternativos (otra calidad o
     * el mismo canal en otra lista), conmuta sin sacar al usuario del reproductor.
     */
    private fun handlePlaybackFailure(channel: Channel, friendly: String) {
        registerFailure(channel)

        val idx = playbackQueue.indexOfFirst { it.id == channel.id }
        if (idx >= 0 && idx + 1 < playbackQueue.size) {
            playbackIndex = idx + 1
            val next = playbackQueue[playbackIndex]
            playCandidate(next)
            streamInfoText = getString(R.string.quality_fallback, next.name)
            updateOsdStreamText()
            return
        }

        val alternatives = crossPlaylistVariants(channel)
        if (alternatives.isNotEmpty()) {
            playbackQueue = alternatives
            playbackIndex = 0
            val next = alternatives.first()
            playCandidate(next)
            streamInfoText = getString(R.string.quality_fallback, next.name)
            updateOsdStreamText()
            return
        }

        Toast.makeText(this, "${channel.name}: $friendly", Toast.LENGTH_LONG).show()
        if (isFullscreen) showOsd(false)
        streamInfoText = friendly
        updateOsdStreamText()
    }

    /** Incrementa el contador de fallos del canal (memoria + SQLite). */
    private fun registerFailure(channel: Channel) {
        val updated = channel.copy(failCount = channel.failCount + 1)
        allChannels = allChannels.map { if (it.id == channel.id) updated else it }
        updateQualityChannel(updated)
        if (currentChannel?.id == channel.id) currentChannel = updated
        lifecycleScope.launch { repo.registerChannelFailure(channel.id) }
        applyFilters()
    }

    override fun onRetrying(channel: Channel, attempt: Int) {
        if (isFullscreen) showOsd(false)
        streamInfoText = getString(R.string.retrying, attempt)
        updateOsdStreamText()
    }

    override fun onVideoSizeChanged(width: Int, height: Int) {
        // Conserva el grupo del canal y añade la resolución real del vídeo.
        videoResolution = "${width}x${height}"
        refreshStreamInfo(currentChannel?.groupTitle)
        updateOsdStreamText()
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (osdVisible) refreshPlayPauseIcon()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // TRIM_MEMORY_MODERATE está deprecado en API 34: con "memoria baja en
        // ejecución" se liberan las carátulas igual de pronto.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            ImageLoader.trim()
        }
    }

    override fun onDestroy() {
        sidebarPanel.release()
        handler.removeCallbacksAndMessages(null)
        playerManager.setCallbacks(null)
        playerManager.release()
        super.onDestroy()
    }

    companion object {
        private const val KEY_ALL = "__ALL__"
        private const val KEY_FAVORITES = "__FAVORITES__"
        private const val FAIL_HIDE_THRESHOLD = 2
        private const val PRE_CHECK_PROGRESS_STEP = 25
        private const val GUIDE_CELLS = 6
        private const val GUIDE_SLOT_MS = 30L * 60_000
        private const val GUIDE_WINDOW_MS = GUIDE_CELLS * GUIDE_SLOT_MS
        private const val GUIDE_MAX_CHANNELS = 120
        private const val OSD_AUTO_HIDE_MS = 3_000L
        private const val SEARCH_DEBOUNCE_MS = 200L
        private const val KEY_STATE_CHANNEL = "state_channel"
        private const val KEY_STATE_FULLSCREEN = "state_fullscreen"
        private const val KEY_STATE_FAVORITES = "state_favorites"
        private const val KEY_STATE_CATEGORY = "state_category"
        private const val KEY_STATE_SEARCH = "state_search"
        private val OSD_NAV_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_BACK
        )
        private val QUALITY_TOKEN_REGEX =
            Regex("""\b(4k|uhd|fhd|hd|sd|full\s?hd|hevc|h\.?265|h\.?264|plus|\+)\b""")
        private val NON_ALNUM_REGEX = Regex("""[^a-z0-9áéíóúñ ]""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")
    }
}
