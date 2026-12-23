package org.nktnet.middor.config

import android.annotation.SuppressLint
import android.view.Gravity
import org.nktnet.middor.R

// These settings name physical screen corners, independent of the language's reading direction.
@SuppressLint("RtlHardcoded")
enum class MenuPosition(val labelResId: Int, val gravity: Int) {
    TOP_RIGHT(R.string.settings_corner_top_right, Gravity.TOP or Gravity.RIGHT),
    TOP_LEFT(R.string.settings_corner_top_left, Gravity.TOP or Gravity.LEFT),
    BOTTOM_RIGHT(R.string.settings_corner_bottom_right, Gravity.BOTTOM or Gravity.RIGHT),
    BOTTOM_LEFT(R.string.settings_corner_bottom_left, Gravity.BOTTOM or Gravity.LEFT),
    DRAGGABLE(R.string.settings_menu_position_draggable, Gravity.TOP or Gravity.LEFT)
}

/** Fraction of the available horizontal and vertical travel, not screen pixels. */
internal data class MenuLocation(val x: Float, val y: Float) {
    fun clamped() = MenuLocation(
        x.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: DEFAULT.x,
        y.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: DEFAULT.y
    )

    companion object {
        val DEFAULT = MenuLocation(1f, 0f)
    }
}
