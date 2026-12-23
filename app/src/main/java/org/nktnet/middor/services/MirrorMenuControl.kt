package org.nktnet.middor.services

import android.graphics.Insets
import android.graphics.Point
import android.graphics.Rect
import android.view.MotionEvent
import org.nktnet.middor.config.MenuLocation
import kotlin.math.roundToInt

/** The inclusive range of top-left button positions, within the overlay's usable area. */
internal data class MenuButtonArea(val usable: Rect, val travel: Rect, val buttonSize: Int) {
    fun position(location: MenuLocation) = Point(
        travel.left + (travel.width() * location.x).roundToInt(),
        travel.top + (travel.height() * location.y).roundToInt()
    )

    fun move(location: MenuLocation, dx: Float, dy: Float) = MenuLocation(
        if (travel.width() > 0) location.x + dx / travel.width() else location.x,
        if (travel.height() > 0) location.y + dy / travel.height() else location.y
    ).clamped()

    /** Prefer opening below or above the button, then beside it on shorter displays. */
    fun panelBounds(button: Rect, desiredWidth: Int, rowHeight: Int, rowCount: Int): Rect {
        val desiredHeight = rowHeight * rowCount
        val left = button.left.coerceIn(usable.left, usable.right)
        val top = button.top.coerceIn(usable.top, usable.bottom)
        val right = button.right.coerceIn(usable.left, usable.right)
        val bottom = button.bottom.coerceIn(usable.top, usable.bottom)
        val regions = listOf(
            Rect(usable.left, bottom, usable.right, usable.bottom),
            Rect(usable.left, usable.top, usable.right, top),
            Rect(right, usable.top, usable.right, usable.bottom),
            Rect(usable.left, usable.top, left, usable.bottom)
        )
        // Fit the whole menu without covering its button if possible. On a very small
        // display, choose the largest available region or use the usable area itself.
        val index = regions.indexOfFirst {
            it.width() >= desiredWidth && it.height() >= desiredHeight
        }.takeIf { it >= 0 } ?: regions.indices.filter {
            regions[it].width() > 0 && regions[it].height() >= rowCount
        }.maxByOrNull {
            minOf(regions[it].width(), desiredWidth).toLong() *
                minOf(regions[it].height(), desiredHeight)
        } ?: -1
        val region = regions.getOrNull(index) ?: usable
        val w = minOf(desiredWidth, region.width())
        val h = minOf(desiredHeight, region.height()).let { height ->
            // Equal row heights keep hit testing identical to the view layout.
            height - height % rowCount
        }
        val x = when (index) {
            2 -> region.left
            3 -> region.right - w
            else -> (button.right - w).coerceIn(region.left, region.right - w)
        }
        val y = when (index) {
            0 -> region.top
            1 -> region.bottom - h
            else -> button.top.coerceIn(region.top, region.bottom - h)
        }
        return Rect(x, y, x + w, y + h)
    }

    companion object {
        fun within(
            window: Rect,
            display: Rect,
            safe: Insets,
            padding: Insets,
            buttonSize: Int,
            margin: Int,
            topMargin: Int
        ): MenuButtonArea? {
            val usable = Rect(
                maxOf(display.left + safe.left - window.left, padding.left),
                maxOf(display.top + safe.top - window.top, padding.top),
                minOf(display.right - safe.right - window.left, window.width() - padding.right),
                minOf(display.bottom - safe.bottom - window.top, window.height() - padding.bottom)
            )
            if (usable.isEmpty) return null
            val size = minOf(buttonSize, usable.width(), usable.height())
            val range = Rect(usable.left, usable.top, usable.right - size, usable.bottom - size)
            // Retain the existing margins where possible, but keep the control reachable
            // even when insets or a small display leave no room for those margins.
            if (range.width() >= 2 * margin) {
                range.left += margin
                range.right -= margin
            }
            val top = maxOf(range.top + margin, padding.top + topMargin)
            if (top <= range.bottom - margin) {
                range.top = top
                range.bottom -= margin
            }
            return MenuButtonArea(usable, range, size)
        }
    }
}

internal enum class MenuTarget {
    BUTTON, FLIP, ROTATE, CLOSE
}

/** One control gesture, shared by intercepted touches and normal Android view dispatch. */
internal class MirrorMenuControl(
    val draggable: Boolean,
    touchSlop: Int,
    initialLocation: MenuLocation,
    private val saveLocation: (MenuLocation) -> Unit
) {
    private val slopSquared = touchSlop.toFloat() * touchSlop
    private var savedLocation = initialLocation.clamped()
    var location = savedLocation
        private set
    var area: MenuButtonArea? = null
        private set
    private var target: MenuTarget? = null
    private var pointerId: Int? = null
    private var downX = 0f
    private var downY = 0f
    private var downRotation: Int? = null
    private var moved = false
    val dragging: Boolean
        get() = target == MenuTarget.BUTTON && draggable && moved

    fun updateArea(area: MenuButtonArea?) {
        cancel()
        this.area = area
    }

    /** Returns the original target only for a completed tap within that same target. */
    fun onTouch(
        event: MotionEvent,
        rotation: Int?,
        hitTest: (Float, Float) -> MenuTarget?
    ): MenuTarget? {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            cancel()
            val hit = hitTest(event.rawX, event.rawY)
            if (event.pointerCount == 1 && hit != null && area != null) {
                target = hit
                pointerId = event.getPointerId(0)
                downX = event.rawX
                downY = event.rawY
                downRotation = rotation
            }
            return null
        }
        val pointer = pointerId ?: return null
        if (event.actionMasked == MotionEvent.ACTION_CANCEL ||
            event.actionMasked == MotionEvent.ACTION_POINTER_DOWN ||
            event.actionMasked == MotionEvent.ACTION_POINTER_UP ||
            event.flags and MotionEvent.FLAG_CANCELED != 0 ||
            event.pointerCount != 1 || event.getPointerId(0) != pointer || rotation != downRotation
        ) {
            // Do not turn the remaining finger of a cancelled gesture into a new tap or drag.
            cancel()
            return null
        }
        if (event.actionMasked != MotionEvent.ACTION_MOVE &&
            event.actionMasked != MotionEvent.ACTION_UP
        ) return null

        // Raw coordinates stay in display space even when the control's window moves.
        val dx = event.rawX - downX
        val dy = event.rawY - downY
        if (!dx.isFinite() || !dy.isFinite()) {
            cancel()
            return null
        }
        if (!moved) {
            // A batched MOVE can contain a drag that has already returned to its origin.
            // All samples share the current event's window-to-display translation.
            moved = exceedsSlop(dx, dy) || (0 until event.historySize).any { index ->
                exceedsSlop(
                    dx + event.getHistoricalX(index) - event.x,
                    dy + event.getHistoricalY(index) - event.y
                )
            }
        }
        if (dragging) location = area?.move(savedLocation, dx, dy) ?: savedLocation

        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val click = target.takeIf { !moved && hitTest(event.rawX, event.rawY) == it }
            pointerId = null
            target = null
            moved = false
            if (location != savedLocation) {
                savedLocation = location
                saveLocation(location)
            }
            return click
        }
        return null
    }

    fun cancel() {
        pointerId = null
        target = null
        moved = false
        location = savedLocation
    }

    private fun exceedsSlop(dx: Float, dy: Float) = dx * dx + dy * dy > slopSquared
}
