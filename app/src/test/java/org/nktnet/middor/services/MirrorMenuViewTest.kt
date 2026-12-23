package org.nktnet.middor.services

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.CheckedTextView
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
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
    fun closeIconAlignsWithCheckMarksInBothLayoutDirections() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Middor)
        val menu = MirrorMenuView(context, {}, {})
        val close = menu.getChildAt(2) as TextView
        val closeIcon = checkNotNull(close.compoundDrawablesRelative[2])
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
                assertSame(closeIcon, close.compoundDrawables[if (rtl) 0 else 2])
                val closeBounds = Rect(closeIcon.bounds).apply {
                    offset(
                        if (rtl) close.paddingLeft else close.width - close.paddingRight - width(),
                        (close.height - height()) / 2
                    )
                }
                for (index in 0..1) {
                    val row = menu.getChildAt(index) as CheckedTextView
                    assertEquals(closeBounds, checkNotNull(row.checkMarkDrawable).bounds)
                }
            } finally {
                bitmap.recycle()
            }
        }
    }
}
