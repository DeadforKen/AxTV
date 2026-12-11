package com.altv.tv.ui.adapters

import android.content.Context
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.altv.tv.R
import com.altv.tv.data.Channel
import com.altv.tv.databinding.ItemGuideRowBinding

/** Fila de la mini-guía: canal + títulos de programa por franja horaria. */
data class GuideRow(
    val channel: Channel,
    val cells: List<String>,
    val nowSlot: Int = -1
)

class GuideAdapter(
    private val onChannelClick: (Channel) -> Unit
) : ListAdapter<GuideRow, GuideAdapter.GuideViewHolder>(GuideDiff) {

    private var currentChannelId: Long = -1L
    private var nowSlot: Int = -1

    fun setHighlights(channelId: Long, slot: Int) {
        if (currentChannelId == channelId && nowSlot == slot) return
        currentChannelId = channelId
        nowSlot = slot
        notifyDataSetChanged()
    }

    class GuideViewHolder(val binding: ItemGuideRowBinding) :
        RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GuideViewHolder {
        val binding = ItemGuideRowBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return GuideViewHolder(binding)
    }

    override fun onBindViewHolder(holder: GuideViewHolder, position: Int) {
        val row = getItem(position)
        val b = holder.binding
        val ctx = holder.itemView.context
        val isCurrent = row.channel.id == currentChannelId

        b.root.tag = row.channel.id
        b.tvGuideChannel.text = "${row.channel.number}. ${row.channel.name}"
        b.tvGuideChannel.setTextColor(
            ctx.getColor(if (isCurrent) R.color.text_accent else R.color.text_primary)
        )

        ensureCells(b.llGuideCells, row.cells.size, ctx)
        row.cells.forEachIndexed { i, title ->
            val cell = b.llGuideCells.getChildAt(i * 2) as? TextView ?: return@forEachIndexed
            cell.text = title.ifBlank { "·" }
            cell.setTextColor(
                ctx.getColor(
                    when {
                        title.isBlank() -> R.color.text_tertiary
                        i == row.nowSlot -> R.color.text_primary
                        else -> R.color.text_secondary
                    }
                )
            )
            cell.setBackgroundResource(
                if (i == row.nowSlot) R.drawable.bg_guide_now else 0
            )
        }

        b.root.setOnClickListener { onChannelClick(row.channel) }
    }

    /**
     * Crea la estructura de celdas/divisores una sola vez por holder.
     * Al reciclarse, solo se actualizan textos y colores: menos asignaciones
     * y menos trabajo de layout al desplazar la guía.
     */
    private fun ensureCells(container: LinearLayout, count: Int, ctx: Context) {
        val expected = if (count <= 0) 0 else count * 2 - 1
        if (container.childCount == expected) return
        container.removeAllViews()
        for (i in 0 until count) {
            if (i > 0) container.addView(createDivider(ctx))
            container.addView(createCell(ctx))
        }
    }

    private fun createCell(ctx: Context): TextView = TextView(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
        )
        textSize = 12f
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        val hPad = dp(ctx, 8)
        val vPad = dp(ctx, 6)
        setPadding(hPad, vPad, hPad, vPad)
    }

    private fun createDivider(ctx: Context): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(
            1, ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(ctx.getColor(R.color.outline))
    }

    private fun dp(ctx: Context, value: Int): Int =
        (ctx.resources.displayMetrics.density * value).toInt()

    override fun onViewRecycled(holder: GuideViewHolder) {
        super.onViewRecycled(holder)
        holder.binding.root.setOnClickListener(null)
        holder.binding.root.tag = null
    }

    private object GuideDiff : DiffUtil.ItemCallback<GuideRow>() {
        override fun areItemsTheSame(oldItem: GuideRow, newItem: GuideRow): Boolean =
            oldItem.channel.id == newItem.channel.id

        override fun areContentsTheSame(oldItem: GuideRow, newItem: GuideRow): Boolean =
            oldItem == newItem
    }
}
