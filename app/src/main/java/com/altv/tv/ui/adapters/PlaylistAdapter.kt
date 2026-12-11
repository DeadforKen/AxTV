package com.altv.tv.ui.adapters

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.altv.tv.R
import com.altv.tv.data.Playlist
import com.altv.tv.data.PlaylistKind
import com.altv.tv.databinding.ItemPlaylistBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PlaylistAdapter(
    private val onToggleEnabled: (Playlist, Boolean) -> Unit,
    private val onSync: (Playlist) -> Unit,
    private val onEdit: (Playlist) -> Unit,
    private val onDelete: (Playlist) -> Unit
) : ListAdapter<Playlist, PlaylistAdapter.PlaylistViewHolder>(PlaylistDiff) {

    class PlaylistViewHolder(val binding: ItemPlaylistBinding) :
        RecyclerView.ViewHolder(binding.root)

    private val dateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PlaylistViewHolder {
        val binding = ItemPlaylistBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return PlaylistViewHolder(binding)
    }

    override fun onBindViewHolder(holder: PlaylistViewHolder, position: Int) {
        val playlist = getItem(position)
        val b = holder.binding
        val ctx = holder.itemView.context

        b.tvName.text = playlist.name
        b.tvState.text = ctx.getString(
            if (playlist.enabled) R.string.enabled else R.string.disabled
        )
        b.tvState.setTextColor(
            ctx.getColor(if (playlist.enabled) R.color.text_accent else R.color.text_tertiary)
        )

        val typeLabel = when {
            playlist.kind == PlaylistKind.JSON -> ctx.getString(R.string.type_json)
            playlist.url.startsWith("content://") -> ctx.getString(R.string.type_local)
            else -> ctx.getString(R.string.type_remote)
        }
        val syncLabel = if (playlist.updatedAt > 0) {
            ctx.getString(
                R.string.last_sync,
                dateFormat.format(Date(playlist.updatedAt))
            )
        } else {
            ctx.getString(R.string.never_synced)
        }
        b.tvMeta.text = "$typeLabel • " +
            ctx.resources.getQuantityString(
                R.plurals.channels_count_q, playlist.channelCount, playlist.channelCount
            ) +
            " • $syncLabel"

        b.swEnabled.setOnCheckedChangeListener(null)
        b.swEnabled.isChecked = playlist.enabled
        b.swEnabled.setOnCheckedChangeListener { _, checked ->
            onToggleEnabled(playlist, checked)
        }

        b.btnSync.setOnClickListener { onSync(playlist) }
        b.btnEdit.setOnClickListener { onEdit(playlist) }
        b.btnDelete.setOnClickListener { onDelete(playlist) }
    }

    override fun onViewRecycled(holder: PlaylistViewHolder) {
        super.onViewRecycled(holder)
        holder.binding.swEnabled.setOnCheckedChangeListener(null)
        holder.binding.btnSync.setOnClickListener(null)
        holder.binding.btnEdit.setOnClickListener(null)
        holder.binding.btnDelete.setOnClickListener(null)
    }

    private object PlaylistDiff : DiffUtil.ItemCallback<Playlist>() {
        override fun areItemsTheSame(oldItem: Playlist, newItem: Playlist): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: Playlist, newItem: Playlist): Boolean =
            oldItem == newItem
    }
}
