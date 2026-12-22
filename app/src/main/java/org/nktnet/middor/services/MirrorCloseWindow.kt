package org.nktnet.middor.services

import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/** A Pass-through control window whose touchable area is just the close button. */
internal class MirrorCloseWindow(
    private val overlay: MirrorOverlayView,
    private val windowManager: WindowManager,
    private val onFailure: (RuntimeException) -> Unit
) {
    private val button = overlay.closeButton
    private var visible = false
    private var attachedBounds: Rect? = null
    init {
        overlay.onCloseLayoutChanged = {
            if (visible) {
                try {
                    updatePosition()
                } catch (e: RuntimeException) {
                    onFailure(e)
                }
            }
        }
    }

    fun setVisible(visible: Boolean) {
        this.visible = visible
        if (visible) updatePosition() else detach()
    }

    @SuppressLint("RtlHardcoded") // The anchor uses physical display coordinates.
    private fun updatePosition() {
        val bounds = overlay.closeWindowBounds()
        if (bounds == null) {
            detach()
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
            gravity = Gravity.TOP or Gravity.LEFT
            x = bounds.left
            y = bounds.top
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        if (attachedBounds == null) {
            button.visibility = View.VISIBLE
            windowManager.addView(button, params)
        } else {
            windowManager.updateViewLayout(button, params)
        }
        attachedBounds = bounds
    }

    private fun detach() {
        button.visibility = View.GONE
        try {
            if (attachedBounds != null || button.parent != null) {
                windowManager.removeViewImmediate(button)
            }
        } finally {
            attachedBounds = null
        }
    }

    fun close() {
        visible = false
        overlay.onCloseLayoutChanged = null
        detach()
    }
}
