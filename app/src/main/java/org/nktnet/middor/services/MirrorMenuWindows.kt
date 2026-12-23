package org.nktnet.middor.services

import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/** Only the visible icon and expanded menu receive touch input in Pass-through mode. */
internal class MirrorMenuWindows(
    private val overlay: MirrorOverlayView,
    private val windowManager: WindowManager,
    private val onFailure: (RuntimeException) -> Unit
) {
    private val button = ControlWindow(overlay.menuButton)
    private val panel = ControlWindow(overlay.menuPanel)
    private var visible = false

    init {
        overlay.onMenuLayoutChanged = {
            if (visible) {
                try {
                    updatePositions()
                } catch (e: RuntimeException) {
                    onFailure(e)
                }
            }
        }
    }

    fun setVisible(visible: Boolean) {
        this.visible = visible
        if (visible) {
            updatePositions()
        } else {
            overlay.resetMenu()
            detach()
        }
    }

    private fun updatePositions() {
        val bounds = overlay.menuButtonWindowBounds()
        if (bounds == null) {
            detach()
            return
        }
        button.update(bounds)
        panel.update(overlay.menuPanelWindowBounds())
    }

    private fun detach() {
        overlay.cancelMenuTouch()
        try {
            panel.update(null)
        } finally {
            button.update(null)
        }
    }

    fun close() {
        visible = false
        overlay.onMenuLayoutChanged = null
        overlay.resetMenu()
        detach()
    }

    private inner class ControlWindow(private val view: View) {
        private var attachedBounds: Rect? = null

        @SuppressLint("RtlHardcoded") // Both windows use physical display coordinates.
        fun update(bounds: Rect?) {
            if (bounds == null) {
                view.visibility = View.GONE
                try {
                    if (attachedBounds != null || view.parent != null) {
                        windowManager.removeViewImmediate(view)
                    }
                } finally {
                    attachedBounds = null
                }
                return
            }
            if (bounds == attachedBounds) return
            val params = WindowManager.LayoutParams(
                bounds.width(),
                bounds.height(),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                // Do not enable split touch. All fingers in a gesture that starts on
                // a control must stay with that control, not the underlying app.
                gravity = Gravity.TOP or Gravity.LEFT
                x = bounds.left
                y = bounds.top
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            view.visibility = View.VISIBLE
            if (attachedBounds == null) {
                windowManager.addView(view, params)
            } else {
                windowManager.updateViewLayout(view, params)
            }
            attachedBounds = Rect(bounds)
        }
    }
}
