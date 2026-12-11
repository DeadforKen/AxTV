package com.altv.tv.ui

import android.os.Handler
import android.os.Looper
import android.view.View
import com.altv.tv.R
import com.altv.tv.databinding.ViewSidebarBinding

/**
 * Panel lateral de navegación (Inicio / Ajustes) compartido por Inicio y Ajustes.
 *
 * El panel permanece oculto: solo aparece cuando el usuario pulsa ATRÁS (para
 * salir o para entrar en Ajustes) y se vuelve a ocultar solo tras unos segundos
 * sin interacción o al perder el foco.
 */
class SidebarPanel(
    private val sidebar: ViewSidebarBinding,
    private val idleMs: Long = DEFAULT_IDLE_MS
) {

    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { hide() }

    private var visible = false
    private var onBeforeHide: (() -> Unit)? = null

    val isVisible: Boolean get() = visible

    /** Deja el panel oculto y engancha el auto-ocultado al perder el foco. */
    fun setup() {
        val focusListener = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus) keep() else schedule(LEAVE_DELAY_MS)
        }
        sidebar.navHome.onFocusChangeListener = focusListener
        sidebar.navSettings.onFocusChangeListener = focusListener
        applyVisible(false)
    }

    /** Se invoca antes de ocultar para que la pantalla devuelva el foco al contenido. */
    fun setOnBeforeHide(action: (() -> Unit)?) {
        onBeforeHide = action
    }

    fun show(focus: View? = sidebar.navHome) {
        handler.removeCallbacks(hideRunnable)
        visible = true
        applyVisible(true)
        focus?.requestFocus()
        keep()
    }

    fun hide() {
        handler.removeCallbacks(hideRunnable)
        if (!visible) return
        onBeforeHide?.invoke()
        visible = false
        applyVisible(false)
    }

    /** Reinicia el auto-ocultado mientras el panel está abierto. */
    fun keep() {
        schedule(idleMs)
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
    }

    private fun schedule(delayMs: Long) {
        handler.removeCallbacks(hideRunnable)
        if (!visible) return
        handler.postDelayed(hideRunnable, delayMs)
    }

    private fun applyVisible(show: Boolean) {
        val labels = listOf(
            sidebar.tvBrand,
            sidebar.tvBrandSub,
            sidebar.tvHomeLabel,
            sidebar.tvSettingsLabel,
            sidebar.tvSidebarHint
        )
        labels.forEach { it.visibility = if (show) View.VISIBLE else View.GONE }
        sidebar.navHome.isFocusable = show
        sidebar.navSettings.isFocusable = show
        sidebar.root.visibility = if (show) View.VISIBLE else View.GONE
        val newWidth = if (show) {
            sidebar.root.resources.getDimensionPixelSize(R.dimen.sidebar_width)
        } else {
            0
        }
        sidebar.root.layoutParams = sidebar.root.layoutParams.apply { width = newWidth }
    }

    companion object {
        private const val DEFAULT_IDLE_MS = 3_000L
        private const val LEAVE_DELAY_MS = 220L
    }
}
