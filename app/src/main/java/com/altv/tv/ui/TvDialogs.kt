package com.altv.tv.ui

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import com.altv.tv.R

/** Diálogos aptos para D-Pad y para el tema oscuro de la app. */
object TvDialogs {

    fun showPlaylistEditDialog(
        context: Context,
        title: String,
        initialName: String,
        initialUrl: String,
        onSave: (name: String, url: String) -> Unit
    ) {
        val padding = dp(context, 20)
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
        }
        val nameInput = EditText(context).apply {
            hint = context.getString(R.string.hint_list_name)
            setText(initialName)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            styleDialogInput(context)
        }
        val urlInput = EditText(context).apply {
            hint = context.getString(R.string.hint_list_url)
            setText(initialUrl)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            styleDialogInput(context)
        }
        layout.addView(nameInput)
        layout.addView(
            urlInput,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(context, 10) }
        )

        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(layout)
            .setPositiveButton(R.string.save) { _, _ ->
                onSave(nameInput.text.toString().trim(), urlInput.text.toString().trim())
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.show()
        val width = minOf(
            dp(context, 560),
            (context.resources.displayMetrics.widthPixels * 0.82f).toInt()
        )
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    fun showConfirmDialog(
        context: Context,
        message: String,
        onConfirm: () -> Unit
    ) {
        AlertDialog.Builder(context)
            .setMessage(message)
            .setPositiveButton(R.string.delete) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Selector de pista de audio o subtítulos a partir de player.currentTracks. */
    fun showTrackPicker(
        context: Context,
        title: String,
        tracks: Tracks,
        trackType: Int,
        onSelect: (Tracks.Group, Int) -> Unit,
        onDisable: (() -> Unit)? = null,
        onAuto: (() -> Unit)? = null
    ) {
        val labels = ArrayList<String>()
        val groups = ArrayList<Tracks.Group?>()
        val indexes = ArrayList<Int>()
        var checked = -1
        var trackCount = 0

        if (onAuto != null) {
            labels.add(context.getString(R.string.track_auto))
            groups.add(null)
            indexes.add(-2)
        }
        if (onDisable != null) {
            labels.add(context.getString(R.string.track_off))
            groups.add(null)
            indexes.add(-1)
        }

        for (group in tracks.groups) {
            if (group.type != trackType || group.length <= 0) continue
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                if (group.isTrackSelected(i)) checked = labels.size
                labels.add(formatLabel(format, i))
                groups.add(group)
                indexes.add(i)
                trackCount++
            }
        }

        if (trackCount == 0 && labels.isEmpty()) {
            showMessage(context, title, context.getString(R.string.dialog_no_tracks))
            return
        }

        val builder = AlertDialog.Builder(context)
            .setTitle(title)
            .setNegativeButton(R.string.cancel, null)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                val idx = indexes.getOrNull(which) ?: return@setSingleChoiceItems
                val group = groups.getOrNull(which)
                when {
                    idx == -2 -> onAuto?.invoke()
                    idx < 0 || group == null -> onDisable?.invoke()
                    else -> onSelect(group, idx)
                }
                dialog.dismiss()
            }
        builder.show()
    }

    private fun formatLabel(format: Format, index: Int): String {
        val parts = ArrayList<String>()
        format.label?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        format.language?.takeIf { it.isNotBlank() }?.let { parts.add(it.uppercase()) }
        if (parts.isEmpty()) parts.add("#${index + 1}")
        return parts.joinToString(" • ")
    }

    /** Diálogo de guía electrónica: programación del día del canal. */
    fun showEpgDialog(
        context: Context,
        channelName: String,
        programs: List<com.altv.tv.data.EpgProgram>
    ) {
        val padding = dp(context, 16)
        val scroll = android.widget.ScrollView(context)
        val text = android.widget.TextView(context).apply {
            setPadding(padding, padding / 2, padding, padding)
            textSize = 14f
            setTextColor(context.getColor(R.color.text_primary))
            setTextIsSelectable(false)
        }
        val timeFormat = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        val dayFormat = java.text.SimpleDateFormat("EEE d MMM", java.util.Locale("es"))

        val sb = StringBuilder()
        sb.append(channelName).append('\n')
        var lastDay: String? = null
        programs.forEach { p ->
            val day = dayFormat.format(java.util.Date(p.startMs))
            if (day != lastDay) {
                sb.append('\n').append(day.uppercase()).append('\n')
                lastDay = day
            }
            sb.append(timeFormat.format(java.util.Date(p.startMs)))
                .append(" – ")
                .append(timeFormat.format(java.util.Date(p.stopMs)))
                .append("   ")
                .append(p.title.ifBlank { "—" })
                .append('\n')
            p.description?.takeIf { it.isNotBlank() }?.let {
                sb.append("     ").append(it.take(160)).append('\n')
            }
        }
        text.text = sb.toString().trimEnd()
        scroll.addView(text)

        val dialog = AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.epg_dialog_title))
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.show()
        val width = minOf(
            dp(context, 640),
            (context.resources.displayMetrics.widthPixels * 0.86f).toInt()
        )
        val height = minOf(
            dp(context, 520),
            (context.resources.displayMetrics.heightPixels * 0.72f).toInt()
        )
        dialog.window?.setLayout(width, height)
    }

    /** Diálogo informativo simple (errores de reproducción). */
    fun showMessage(context: Context, title: String, message: String) {
        AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun EditText.styleDialogInput(context: Context) {
        setTextColor(context.getColor(R.color.text_primary))
        setHintTextColor(context.getColor(R.color.text_tertiary))
        backgroundTintList = android.content.res.ColorStateList.valueOf(
            context.getColor(R.color.accent)
        )
        setPadding(dp(context, 8), dp(context, 10), dp(context, 8), dp(context, 10))
    }

    private fun dp(context: Context, value: Int): Int =
        (context.resources.displayMetrics.density * value).toInt()
}
