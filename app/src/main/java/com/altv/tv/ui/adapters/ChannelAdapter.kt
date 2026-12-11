package com.altv.tv.ui.adapters

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.altv.tv.data.Channel
import com.altv.tv.databinding.ItemChannelBinding
import com.altv.tv.util.ImageLoader

class ChannelAdapter(
    private val onChannelClick: (Channel) -> Unit,
    private val onChannelFocused: (Channel) -> Unit
) : ListAdapter<Channel, ChannelAdapter.ChannelViewHolder>(ChannelDiff) {

    /** Canal que está sonando; se marca con la etiqueta "EN EMISIÓN". */
    var playingChannelId: Long = -1L
        set(value) {
            if (field == value) return
            val old = field
            field = value
            notifyById(old)
            notifyById(value)
        }

    private fun notifyById(id: Long) {
        if (id <= 0) return
        val pos = currentList.indexOfFirst { it.id == id }
        if (pos >= 0) notifyItemChanged(pos)
    }

    class ChannelViewHolder(val binding: ItemChannelBinding) :
        RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelViewHolder {
        val binding = ItemChannelBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ChannelViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ChannelViewHolder, position: Int) {
        val channel = getItem(position)
        val b = holder.binding
        val ctx = holder.itemView.context

        b.root.tag = channel.id
        b.tvNumber.text = "%02d".format(channel.number)
        b.tvName.text = channel.name
        b.tvGroup.text = channel.groupTitle ?: ""
        b.ivFavorite.visibility = if (channel.isFavorite) View.VISIBLE else View.GONE
        b.tvNowPlaying.visibility =
            if (channel.id == playingChannelId) View.VISIBLE else View.GONE
        b.tvName.setTextColor(
            if (channel.id == playingChannelId) ctx.getColor(com.altv.tv.R.color.text_accent)
            else ctx.getColor(com.altv.tv.R.color.text_primary)
        )

        ImageLoader.load(
            b.ivLogo,
            channel.logoUrl,
            userAgent = channel.userAgent,
            referer = channel.referer
        )

        b.root.setOnClickListener { onChannelClick(channel) }
        b.root.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) onChannelFocused(channel)
        }
    }

    override fun onViewRecycled(holder: ChannelViewHolder) {
        super.onViewRecycled(holder)
        // Evita que una descarga en curso pinte sobre una fila reciclada.
        holder.binding.ivLogo.tag = null
        holder.binding.root.setOnFocusChangeListener(null)
        holder.binding.root.setOnClickListener(null)
        holder.binding.root.tag = null
    }

    private object ChannelDiff : DiffUtil.ItemCallback<Channel>() {
        override fun areItemsTheSame(oldItem: Channel, newItem: Channel): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: Channel, newItem: Channel): Boolean =
            oldItem == newItem
    }
}
