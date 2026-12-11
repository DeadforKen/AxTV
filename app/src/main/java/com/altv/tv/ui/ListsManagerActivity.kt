package com.altv.tv.ui

import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.altv.tv.AltvApp
import com.altv.tv.R
import com.altv.tv.data.ChannelRepository
import com.altv.tv.data.Playlist
import com.altv.tv.databinding.ActivityListsBinding
import com.altv.tv.ui.adapters.PlaylistAdapter
import com.altv.tv.util.TelemetryReporter
import kotlinx.coroutines.launch

class ListsManagerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityListsBinding
    private lateinit var repo: ChannelRepository
    private lateinit var adapter: PlaylistAdapter

    private val openDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let { importPlaylist(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityListsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = AltvApp.instance.repository
        binding.btnBack.setOnClickListener { finish() }

        adapter = PlaylistAdapter(
            onToggleEnabled = { playlist, enabled ->
                lifecycleScope.launch {
                    repo.setPlaylistEnabled(playlist.id, enabled)
                    reload()
                }
            },
            onSync = { playlist -> syncPlaylist(playlist) },
            onEdit = { playlist -> showEditDialog(playlist) },
            onDelete = { playlist -> confirmDelete(playlist) }
        )

        binding.rvPlaylists.layoutManager = LinearLayoutManager(this)
        binding.rvPlaylists.setHasFixedSize(false)
        binding.rvPlaylists.itemAnimator = null
        binding.rvPlaylists.adapter = adapter

        binding.btnAddUrl.setOnClickListener { showAddDialog() }
        binding.btnEmptyAdd.setOnClickListener { showAddDialog() }
        binding.btnImportFile.setOnClickListener {
            openDocument.launch(
                arrayOf(
                    "audio/x-mpegurl",
                    "application/vnd.apple.mpegurl",
                    "application/json",
                    "text/plain",
                    "*/*"
                )
            )
        }
        binding.btnSyncAll.setOnClickListener { syncAll() }

        reload()
    }

    private fun reload() {
        lifecycleScope.launch {
            val playlists = repo.getPlaylists()
            adapter.submitList(playlists)
            binding.listsEmpty.visibility =
                if (playlists.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
            val lists = playlists.size
            val channels = playlists.sumOf { it.channelCount }
            binding.tvListsSubtitle.text = getString(
                R.string.lists_subtitle,
                resources.getQuantityString(R.plurals.lists_count_q, lists, lists),
                resources.getQuantityString(R.plurals.channels_count_q, channels, channels)
            )
        }
    }

    private fun setWorking(working: Boolean, message: Int = R.string.lists_working) {
        binding.listsLoading.visibility =
            if (working) android.view.View.VISIBLE else android.view.View.GONE
        binding.tvListsWorking.setText(message)
        binding.btnAddUrl.isEnabled = !working
        binding.btnImportFile.isEnabled = !working
        binding.btnSyncAll.isEnabled = !working
        binding.rvPlaylists.visibility =
            if (working) android.view.View.INVISIBLE else android.view.View.VISIBLE
    }

    private fun importPlaylist(uri: Uri) {
        lifecycleScope.launch {
            setWorking(true, R.string.lists_importing)
            try {
                val playlist = repo.importLocalPlaylist(uri, null)
                Toast.makeText(
                    this@ListsManagerActivity,
                    resources.getQuantityString(
                        R.plurals.channels_count_q, playlist.channelCount, playlist.channelCount
                    ),
                    Toast.LENGTH_SHORT
                ).show()
                TelemetryReporter.track(
                    this@ListsManagerActivity, "import_local", "playlist" to playlist.name
                )
            } catch (e: Exception) {
                Toast.makeText(
                    this@ListsManagerActivity,
                    e.message ?: getString(R.string.error_stream),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                setWorking(false)
                reload()
            }
        }
    }

    private fun syncPlaylist(playlist: Playlist) {
        lifecycleScope.launch {
            setWorking(true, R.string.lists_syncing)
            try {
                val count = repo.syncPlaylist(playlist)
                Toast.makeText(
                    this@ListsManagerActivity,
                    resources.getQuantityString(R.plurals.channels_count_q, count, count),
                    Toast.LENGTH_SHORT
                ).show()
                TelemetryReporter.track(
                    this@ListsManagerActivity, "sync_playlist", "name" to playlist.name
                )
            } catch (e: Exception) {
                Toast.makeText(
                    this@ListsManagerActivity,
                    e.message ?: getString(R.string.error_stream),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                setWorking(false)
                reload()
            }
        }
    }

    private fun syncAll() {
        lifecycleScope.launch {
            setWorking(true, R.string.lists_syncing_all)
            try {
                val total = repo.syncAllEnabled()
                Toast.makeText(
                    this@ListsManagerActivity,
                    resources.getQuantityString(R.plurals.channels_count_q, total, total),
                    Toast.LENGTH_SHORT
                ).show()
                TelemetryReporter.track(
                    this@ListsManagerActivity, "sync_all", "channels" to total.toString()
                )
            } catch (e: Exception) {
                Toast.makeText(
                    this@ListsManagerActivity,
                    e.message ?: getString(R.string.error_stream),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                setWorking(false)
                reload()
            }
        }
    }

    private fun showAddDialog() {
        TvDialogs.showPlaylistEditDialog(
            context = this,
            title = getString(R.string.dialog_add_list_title),
            initialName = "",
            initialUrl = ""
        ) { name, url ->
            if (url.isBlank()) return@showPlaylistEditDialog
            lifecycleScope.launch {
                setWorking(true, R.string.lists_syncing)
                try {
                    val id = repo.addRemotePlaylist(name, url)
                    repo.getPlaylists().firstOrNull { it.id == id }?.let { repo.syncPlaylist(it) }
                } catch (e: Exception) {
                    Toast.makeText(
                        this@ListsManagerActivity,
                        e.message ?: getString(R.string.error_stream),
                        Toast.LENGTH_LONG
                    ).show()
                } finally {
                    setWorking(false)
                    reload()
                }
            }
        }
    }

    private fun showEditDialog(playlist: Playlist) {
        TvDialogs.showPlaylistEditDialog(
            context = this,
            title = getString(R.string.dialog_edit_list_title),
            initialName = playlist.name,
            initialUrl = playlist.url
        ) { name, url ->
            if (url.isBlank()) return@showPlaylistEditDialog
            lifecycleScope.launch {
                setWorking(true, R.string.lists_syncing)
                try {
                    val updated = playlist.copy(
                        name = name.ifBlank { playlist.name },
                        url = url,
                        kind = ChannelRepository.guessKindFromUrl(url),
                        updatedAt = playlist.updatedAt
                    )
                    repo.updatePlaylist(updated)
                    runCatching { repo.syncPlaylist(updated) }
                } catch (e: Exception) {
                    Toast.makeText(
                        this@ListsManagerActivity,
                        e.message ?: getString(R.string.error_stream),
                        Toast.LENGTH_LONG
                    ).show()
                } finally {
                    setWorking(false)
                    reload()
                }
            }
        }
    }

    private fun confirmDelete(playlist: Playlist) {
        TvDialogs.showConfirmDialog(this, getString(R.string.confirm_delete_list)) {
            lifecycleScope.launch {
                setWorking(true, R.string.lists_working)
                try {
                    repo.deletePlaylist(playlist.id)
                } catch (e: Exception) {
                    Toast.makeText(
                        this@ListsManagerActivity,
                        e.message ?: getString(R.string.error_stream),
                        Toast.LENGTH_LONG
                    ).show()
                } finally {
                    setWorking(false)
                    reload()
                }
            }
        }
    }
}
