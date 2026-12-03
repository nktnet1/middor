package org.nktnet.middor.services

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowMetrics
import android.widget.FrameLayout
import android.widget.ImageButton
import org.nktnet.middor.R
import org.nktnet.middor.config.UserSettings
import org.nktnet.middor.utils.MirrorUtils

/** Only the video is transformed. Controls and feedback keep their visible screen positions. */
@SuppressLint("ViewConstructor") // The services create this view with its close action.
internal class MirrorOverlayView(
    context: Context,
    private val onClose: () -> Unit,
    private val onPreviewChanged: () -> Unit = {},
    private val displayMetrics: () -> WindowMetrics = {
        context.getSystemService(WindowManager::class.java).maximumWindowMetrics
    }
) : FrameLayout(context) {
    val texture = TextureView(context)
    private val removeSystemBars = UserSettings.removeSystemBars.value
    private val flip = UserSettings.flipHorizontally.value
    private val rotate = UserSettings.rotate180.value
    private var displaySize = Size(0, 0)
    private var systemBars = Insets.NONE
    private var reserved = Insets.NONE
    private var viewSize = Size(0, 0)
    private var captureSize = Size(0, 0)
    private val feedback = TouchFeedbackView(context)
    private val close = ImageButton(context).apply {
        contentDescription = context.getString(R.string.mirror_close_description)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(MirrorService.CLOSE_BUTTON_COLOUR)
        }
        setImageResource(R.drawable.close_24px)
        setColorFilter(Color.WHITE)
    }

    init {
        setBackgroundColor(Color.BLACK)
        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(feedback, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        close.setOnClickListener { closeMirror() }
        val corner = UserSettings.closeButtonPosition.value.gravity
        addView(close, LayoutParams(120, 120, corner).apply {
            setMargins(CLOSE_MARGIN, minimumTopMargin, CLOSE_MARGIN, CLOSE_MARGIN)
        })
        // View-only mode must consume touches instead of sending them to the hidden app.
        setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
            true
        }
    }

    private val minimumTopMargin: Int
        get() = if (removeSystemBars) CLOSE_MARGIN else 90

    fun closeMirror() = onClose()

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        refreshInsets()
        return insets
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        refreshInsets()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshInsets()
    }

    fun updateCaptureGeometry(view: Size, capture: Size) {
        viewSize = view
        captureSize = capture
        updatePreview()
    }

    private fun refreshInsets() {
        // Display metrics also include bars below accessibility overlays in the window stack.
        val metrics = displayMetrics()
        val size = Size(metrics.bounds.width(), metrics.bounds.height())
        val insets = metrics.windowInsets
        val bars = insets.getInsets(WindowInsets.Type.systemBars())
        val nextReserved = if (removeSystemBars) bars else navigationSpace(insets)
        val geometryChanged = size != displaySize || bars != systemBars || nextReserved != reserved
        displaySize = size
        systemBars = bars
        reserved = nextReserved
        setPadding(reserved.left, reserved.top, reserved.right, reserved.bottom)
        // Let the system controls show through the reserved part of the full window.
        clipBounds = if (reserved == Insets.NONE) null else Rect(
            reserved.left, reserved.top, width - reserved.right, height - reserved.bottom
        )
        positionClose(insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()))
        if (geometryChanged) updatePreview()
    }

    private fun navigationSpace(insets: WindowInsets): Insets {
        val navigation = insets.getInsets(WindowInsets.Type.navigationBars())
        val buttons = insets.getInsets(WindowInsets.Type.tappableElement())
        // Keep side navigation and button bars visible while drawing through gesture insets.
        return Insets.max(Insets.of(
            navigation.left,
            if (buttons.top > 0) navigation.top else 0,
            navigation.right,
            if (buttons.bottom > 0) navigation.bottom else 0
        ), insets.getInsets(WindowInsets.Type.captionBar() or WindowInsets.Type.systemOverlays()))
    }

    private fun positionClose(safe: Insets) {
        val params = close.layoutParams as LayoutParams
        val left = CLOSE_MARGIN + (safe.left - reserved.left).coerceAtLeast(0)
        val top = maxOf(minimumTopMargin, CLOSE_MARGIN + safe.top - reserved.top)
        val right = CLOSE_MARGIN + (safe.right - reserved.right).coerceAtLeast(0)
        val bottom = CLOSE_MARGIN + (safe.bottom - reserved.bottom).coerceAtLeast(0)
        if (params.leftMargin != left || params.topMargin != top ||
            params.rightMargin != right || params.bottomMargin != bottom
        ) {
            params.setMargins(left, top, right, bottom)
            close.layoutParams = params
        }
    }

    private fun updatePreview() {
        if (viewSize.width > 0 && viewSize.height > 0) {
            // Only full-display captures share the origin and size of the display insets.
            val crop = systemBars.takeIf {
                removeSystemBars && captureSize == displaySize &&
                    captureSize.width > it.left + it.right && captureSize.height > it.top + it.bottom
            } ?: Insets.NONE
            MirrorUtils.updatePreview(texture, viewSize, captureSize, crop, flip, rotate)
        }
        onPreviewChanged()
    }

    fun containsClose(rawX: Float, rawY: Float): Boolean {
        val location = IntArray(2)
        close.getLocationOnScreen(location)
        return rawX >= location[0] && rawX < location[0] + close.width &&
            rawY >= location[1] && rawY < location[1] + close.height
    }

    fun containsInput(rawX: Float, rawY: Float): Boolean {
        val location = IntArray(2)
        getLocationOnScreen(location)
        val x = rawX - location[0]
        val y = rawY - location[1]
        return x >= systemBars.left && x < width - systemBars.right &&
            y >= systemBars.top && y < height - systemBars.bottom
    }

    fun showTouch(event: MotionEvent) {
        if (UserSettings.touchFeedback.value) feedback.showTouch(event)
    }

    fun clearTouch() = feedback.clearTouch()

    companion object {
        private const val CLOSE_MARGIN = 40

        fun layoutParams(type: Int, touchable: Boolean) = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = 1f
            gravity = Gravity.TOP
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }
    }
}

internal class TouchFeedbackView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f * resources.displayMetrics.density
    }
    private var points = floatArrayOf()

    fun showTouch(event: MotionEvent) {
        val location = IntArray(2)
        getLocationOnScreen(location)
        points = FloatArray(event.pointerCount * 2) { index ->
            if (index % 2 == 0) {
                event.getRawX(index / 2) - location[0]
            } else {
                event.getRawY(index / 2) - location[1]
            }
        }
        invalidate()
    }

    fun clearTouch() {
        points = floatArrayOf()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (index in points.indices step 2) {
            canvas.drawCircle(
                points[index], points[index + 1], 16f * resources.displayMetrics.density, paint
            )
        }
    }
}
