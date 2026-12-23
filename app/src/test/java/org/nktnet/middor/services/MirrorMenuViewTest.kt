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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.nktnet.middor.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34, 36])
class MirrorMenuViewTest {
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
