package org.nktnet.middor.services

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.widget.CheckedTextView
import android.widget.LinearLayout
import android.widget.TextView
import org.nktnet.middor.R
import kotlin.math.ceil

/** A compact menu whose physical touches use the same controller as Remapped mode. */
@SuppressLint("ViewConstructor") // The service supplies the menu actions.
internal class MirrorMenuView(
    context: Context,
    private val onTouch: (MotionEvent) -> Unit,
    onAction: (MenuTarget) -> Unit
) : LinearLayout(context) {
    private val flip = CheckedTextView(context).apply {
        setText(R.string.settings_flip_horizontally_label)
    }
    private val rotate = CheckedTextView(context).apply {
        setText(R.string.settings_rotate_180_label)
    }
    private val close = TextView(context).apply {
        setText(R.string.mirror_close_label)
        contentDescription = context.getString(R.string.mirror_close_description)
    }
    private val rows = listOf(flip, rotate, close)
    private val contentStartPadding = dp(16)
    private val contentEndPadding = dp(8)
    private val indicatorWidth: Int

    val desiredWidth: Int
        get() = maxOf(dp(208), rows.maxOf {
            ceil(it.paint.measureText(it.text.toString())).toInt() +
                contentStartPadding + dp(8) + indicatorWidth + contentEndPadding
        })

    val rowHeight: Int
        get() = maxOf(dp(48), rows.maxOf { it.lineHeight } + dp(16))

    init {
        orientation = VERTICAL
        isMotionEventSplittingEnabled = false
        visibility = GONE
        background = GradientDrawable().apply {
            setColor(Color.rgb(37, 37, 37))
            cornerRadius = dp(8).toFloat()
        }

        val indicator = TypedValue()
        if (context.theme.resolveAttribute(android.R.attr.listChoiceIndicatorMultiple, indicator, true) &&
            indicator.resourceId != 0
        ) {
            for (row in listOf(flip, rotate)) {
                row.setCheckMarkDrawable(indicator.resourceId)
                row.checkMarkTintList = ColorStateList.valueOf(Color.WHITE)
            }
        }
        // Keep the smaller close icon centred in the same slot as the check marks.
        val checkMark = flip.checkMarkDrawable
        val closeIcon = checkNotNull(context.getDrawable(R.drawable.close_24px))
        indicatorWidth = checkMark?.intrinsicWidth?.takeIf { it > 0 } ?: closeIcon.intrinsicWidth
        val indicatorHeight = checkMark?.intrinsicHeight?.takeIf { it > 0 } ?: closeIcon.intrinsicHeight
        val extraWidth = maxOf(0, indicatorWidth - closeIcon.intrinsicWidth)
        val extraHeight = maxOf(0, indicatorHeight - closeIcon.intrinsicHeight)
        val closeSlot = InsetDrawable(
            closeIcon, extraWidth / 2, extraHeight / 2,
            extraWidth - extraWidth / 2, extraHeight - extraHeight / 2
        ).apply {
            setBounds(0, 0, indicatorWidth, indicatorHeight)
        }
        close.setCompoundDrawablesRelative(null, null, closeSlot, null)
        close.compoundDrawableTintList = ColorStateList.valueOf(Color.rgb(255, 107, 107))

        val ripple = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
        for ([index, row] in rows.withIndex()) {
            row.setTextColor(Color.WHITE)
            row.textSize = 16f
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPaddingRelative(contentStartPadding, 0, contentEndPadding, 0)
            row.maxLines = 1
            row.ellipsize = TextUtils.TruncateAt.END
            if (ripple.resourceId != 0) row.setBackgroundResource(ripple.resourceId)
            row.isFocusable = true
            row.setOnClickListener { onAction(targets[index]) }
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    fun updateChecks(flipped: Boolean, rotated: Boolean) {
        flip.isChecked = flipped
        rotate.isChecked = rotated
    }

    fun performAction(target: MenuTarget) {
        rows.getOrNull(targets.indexOf(target))?.performClick()
    }

    // Keep the original DOWN's ownership even if a finger crosses into another row.
    // Row clicks remain available independently to accessibility.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        onTouch(event)
        return true
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        val targets = listOf(MenuTarget.FLIP, MenuTarget.ROTATE, MenuTarget.CLOSE)
    }
}
