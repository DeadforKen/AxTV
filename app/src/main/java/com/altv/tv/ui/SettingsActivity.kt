package com.altv.tv.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.altv.tv.AltvApp
import com.altv.tv.BuildConfig
import com.altv.tv.R
import com.altv.tv.data.ChannelPreCheck
import com.altv.tv.data.ChannelRepository
import com.altv.tv.databinding.ActivitySettingsBinding
import com.altv.tv.util.ImageLoader
import com.altv.tv.util.TelemetryReporter
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var repo: ChannelRepository
    private lateinit var sidebarPanel: SidebarPanel
    private var checkChannelsJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = AltvApp.instance.repository
        sidebarPanel = SidebarPanel(binding.sidebar)
        sidebarPanel.setOnBeforeHide {
            if (binding.sidebar.root.hasFocus()) binding.rowLists.requestFocus()
        }
        sidebarPanel.setup()
        binding.sidebar.navSettings.isSelected = true
        binding.sidebar.navHome.setOnClickListener { finish() }
        // Igual que en Inicio: ATRÁS abre el panel Inicio/Ajustes y, con el
        // panel abierto, otra pulsación sale de esta pantalla.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (sidebarPanel.isVisible) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                } else {
                    sidebarPanel.show(binding.sidebar.navHome)
                    Toast.makeText(
                        this@SettingsActivity,
                        R.string.exit_back_hint,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })

        lifecycleScope.launch {
            binding.cbAutoplay.isChecked = repo.isAutoplayLastEnabled()
            binding.cbSyncOnStart.isChecked = repo.isSyncOnStartEnabled()
            binding.cbHideFailed.isChecked = repo.isHideFailedEnabled()
            when (repo.getDefaultAspect()) {
                "FILL" -> binding.rbAspectFill.isChecked = true
                "ZOOM" -> binding.rbAspectZoom.isChecked = true
                else -> binding.rbAspectFit.isChecked = true
            }
            binding.etTelemetry.setText(TelemetryReporter.endpoint(this@SettingsActivity) ?: "")
            // Se enganchan los listeners después de pintar los valores reales:
            // así el arranque no reescribe ajustes ni pisa un cambio del usuario.
            attachPreferenceListeners()
        }

        binding.rowLists.setOnClickListener {
            startActivity(Intent(this, ListsManagerActivity::class.java))
        }
        binding.rowCheckChannels.setOnClickListener { checkChannelsNow() }
        binding.rowShowHidden.setOnClickListener { showAllChannels() }
        binding.btnRefreshEpg.setOnClickListener {
            lifecycleScope.launch {
                val playlists = repo.getPlaylists()
                if (playlists.none { it.enabled && !it.epgUrl.isNullOrBlank() }) {
                    binding.tvEpgStatus.text = getString(R.string.settings_epg_none)
                    return@launch
                }
                binding.btnRefreshEpg.isEnabled = false
                binding.tvEpgStatus.text = getString(R.string.settings_epg_syncing)
                val programs = runCatching { repo.syncEpgAllEnabled() }.getOrDefault(0)
                binding.tvEpgStatus.text = getString(
                    R.string.settings_epg_done,
                    resources.getQuantityString(
                        R.plurals.programs_count_q, programs, programs
                    )
                )
                binding.btnRefreshEpg.isEnabled = true
            }
        }
        binding.btnSaveTelemetry.setOnClickListener {
            val endpoint = binding.etTelemetry.text.toString().trim()
            TelemetryReporter.setEndpoint(this, endpoint.ifEmpty { null })
            Toast.makeText(this, R.string.save, Toast.LENGTH_SHORT).show()
        }
        binding.btnClearCache.setOnClickListener {
            ImageLoader.clear()
            Toast.makeText(this, R.string.settings_cache_cleared, Toast.LENGTH_SHORT).show()
        }
        binding.tvVersion.text =
            getString(R.string.settings_version) + " " + BuildConfig.VERSION_NAME
    }

    private fun attachPreferenceListeners() {
        // Escrituras lanzadas en el scope de la app: si el usuario toca un
        // ajuste y sale de inmediato, el cambio no se pierde al destruir la UI.
        val scope = AltvApp.instance.appScope
        val repository = repo
        binding.cbAutoplay.setOnCheckedChangeListener { _, checked ->
            scope.launch { repository.setAutoplayLastEnabled(checked) }
        }
        binding.cbSyncOnStart.setOnCheckedChangeListener { _, checked ->
            scope.launch { repository.setSyncOnStartEnabled(checked) }
        }
        binding.cbHideFailed.setOnCheckedChangeListener { _, checked ->
            scope.launch { repository.setHideFailedEnabled(checked) }
        }
        binding.rgAspect.setOnCheckedChangeListener { _, checkedId ->
            val aspect = when (checkedId) {
                R.id.rbAspectFill -> "FILL"
                R.id.rbAspectZoom -> "ZOOM"
                else -> "FIT"
            }
            scope.launch { repository.setDefaultAspect(aspect) }
        }
    }

    override fun onStart() {
        super.onStart()
        sidebarPanel.hide()
        refreshSummary()
    }

    override fun onDestroy() {
        sidebarPanel.release()
        super.onDestroy()
    }

    private fun refreshSummary() {
        lifecycleScope.launch {
            val playlists = repo.getPlaylists()
            val lists = playlists.size
            val channels = playlists.sumOf { it.channelCount }
            binding.tvListsSummary.text = getString(
                R.string.settings_lists_summary,
                resources.getQuantityString(R.plurals.lists_count_q, lists, lists),
                resources.getQuantityString(R.plurals.channels_count_q, channels, channels)
            )
            refreshHiddenSummary()
        }
    }

    // ===================== Canales =====================

    /** Sondea todas las listas activas y oculta los canales que no responden. */
    private fun checkChannelsNow() {
        if (checkChannelsJob?.isActive == true) return
        checkChannelsJob = lifecycleScope.launch {
            val channels = repo.getChannelsForEnabledPlaylists()
            if (channels.isEmpty()) {
                binding.tvCheckStatus.setText(R.string.settings_check_empty)
                return@launch
            }
            binding.tvCheckStatus.setText(R.string.settings_check_running)
            var checked = 0
            var dead = 0
            val summary = try {
                ChannelPreCheck().run(channels) { _, alive ->
                    checked++
                    if (!alive) dead++
                    if (checked == channels.size || checked % PRE_CHECK_PROGRESS_STEP == 0) {
                        binding.tvCheckStatus.text = getString(
                            R.string.precheck_progress, checked, channels.size, dead
                        )
                    }
                }
            } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            if (summary == null) {
                binding.tvCheckStatus.setText(R.string.settings_check_empty)
                return@launch
            }
            val hidden = summary.deadIds.size
            if (hidden > 0 && !summary.suspicious) {
                repo.setChannelsAvailability(summary.deadIds, true)
                repo.setChannelsAvailability(summary.aliveIds, false)
            }
            binding.tvCheckStatus.text = getString(R.string.settings_check_done, hidden)
            refreshHiddenSummary()
        }
    }

    /** Escape manual: vuelve a mostrar los canales ocultos. */
    private fun showAllChannels() {
        lifecycleScope.launch {
            repo.showAllChannels()
            Toast.makeText(
                this@SettingsActivity,
                R.string.settings_hidden_restored,
                Toast.LENGTH_SHORT
            ).show()
            refreshHiddenSummary()
        }
    }

    private fun refreshHiddenSummary() {
        lifecycleScope.launch {
            val hidden = repo.countUnavailableChannels()
            binding.tvHiddenSummary.text = if (hidden == 0) {
                getString(R.string.settings_hidden_none)
            } else {
                getString(R.string.settings_hidden_count, hidden)
            }
        }
    }

    private companion object {
        private const val PRE_CHECK_PROGRESS_STEP = 25
    }
}
