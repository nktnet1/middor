package org.nktnet.middor.services

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.InsetDrawable
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.CheckedTextView
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.nktnet.middor.R
import org.nktnet.middor.config.TouchMode
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34, 36])
class MirrorMenuViewTest {
    @Test
    fun floatingButtonRendersTheOriginalLogoPalette() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Middor)
        val button = MirrorOverlayView(context, TouchMode.BLOCKED, {}).menuButton
        val size = button.layoutParams.width
        val teal = Color.rgb(42, 150, 176)
        val charcoal = Color.rgb(23, 23, 23)
        val spec = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        button.measure(spec, spec)
        button.layout(0, 0, size, size)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        try {
            button.draw(Canvas(bitmap))
            val pixels = IntArray(size * size)
            bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
            assertTrue(charcoal in pixels)
            assertFalse(Color.WHITE in pixels)
            // The teal outline and the logo must both remain visible.
            assertTrue((0 until size / 16).any { y ->
                (size / 3 until size * 2 / 3).any { x -> bitmap.getPixel(x, y) == teal }
            })
            assertTrue((size / 4 until size * 3 / 4).any { y ->
                (size / 4 until size * 3 / 4).any { x -> bitmap.getPixel(x, y) == teal }
            })
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun smallerCloseIconAlignsWithCheckMarksInBothLayoutDirections() = assertMenuAppearance()

    @Test
    @Config(qualifiers = "420dpi")
    fun compactMenuAppearanceScalesWithDensity() = assertMenuAppearance()

    private fun assertMenuAppearance() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Middor)
        val menu = MirrorMenuView(context, {}, {})
        val close = menu.getChildAt(2) as TextView
        val closeSlot = close.compoundDrawablesRelative[2] as InsetDrawable
        val closeIcon = checkNotNull(closeSlot.drawable)
        val red = Color.rgb(255, 107, 107)
        val endPadding = (8 * context.resources.displayMetrics.density + 0.5f).toInt()
        assertEquals("Close", close.text.toString())
        assertEquals(context.getString(R.string.mirror_close_description), close.contentDescription)
        assertEquals(red, close.compoundDrawableTintList?.defaultColor)
        assertEquals(closeIcon.intrinsicWidth, closeIcon.bounds.width())
        assertEquals(closeIcon.intrinsicHeight, closeIcon.bounds.height())
        assertTrue(closeIcon.bounds.width() < closeSlot.bounds.width())
        assertEquals(closeSlot.bounds.exactCenterX(), closeIcon.bounds.exactCenterX(), 0.5f)
        assertEquals(closeSlot.bounds.exactCenterY(), closeIcon.bounds.exactCenterY(), 0.5f)
        val width = menu.desiredWidth
        val height = menu.rowHeight * MirrorMenuView.targets.size
        menu.visibility = View.VISIBLE

        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            menu.layoutDirection = direction
            menu.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            menu.layout(0, 0, width, height)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                menu.draw(Canvas(bitmap))
                val rtl = direction == View.LAYOUT_DIRECTION_RTL
                assertSame(closeSlot, close.compoundDrawables[if (rtl) 0 else 2])
                assertEquals(endPadding, close.paddingEnd)
                val closeBounds = Rect(closeSlot.bounds).apply {
                    offset(
                        if (rtl) close.paddingLeft else close.width - close.paddingRight - width(),
                        (close.height - height()) / 2
                    )
                }
                for (index in 0..1) {
                    val row = menu.getChildAt(index) as CheckedTextView
                    assertEquals(closeBounds, checkNotNull(row.checkMarkDrawable).bounds)
                }
                assertEquals(red, bitmap.getPixel(
                    close.left + closeBounds.centerX(), close.top + closeBounds.centerY()
                ))
            } finally {
                bitmap.recycle()
            }
        }
    }
}
