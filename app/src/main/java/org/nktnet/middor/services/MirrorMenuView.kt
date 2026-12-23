package org.nktnet.middor.services

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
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
        setText(R.string.mirror_close_description)
        setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.close_24px, 0)
        compoundDrawableTintList = ColorStateList.valueOf(Color.WHITE)
    }
    private val rows = listOf(flip, rotate, close)

    val desiredWidth: Int
        get() = maxOf(dp(216), rows.maxOf {
            ceil(it.paint.measureText(it.text.toString())).toInt() + dp(64)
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
        // Match the theme's check mark slot instead of the close icon's intrinsic size.
        val checkMark = flip.checkMarkDrawable
        val closeIcon = close.compoundDrawablesRelative[2]
        if (checkMark != null && closeIcon != null &&
            checkMark.intrinsicWidth > 0 && checkMark.intrinsicHeight > 0
        ) {
            closeIcon.setBounds(0, 0, checkMark.intrinsicWidth, checkMark.intrinsicHeight)
            close.setCompoundDrawablesRelative(null, null, closeIcon, null)
        }

        val ripple = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
        for ((index, row) in rows.withIndex()) {
            row.setTextColor(Color.WHITE)
            row.textSize = 16f
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPaddingRelative(dp(16), 0, dp(16), 0)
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
