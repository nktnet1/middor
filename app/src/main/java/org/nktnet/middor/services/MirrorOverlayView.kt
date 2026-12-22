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
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowMetrics
import android.widget.FrameLayout
import android.widget.ImageButton
import org.nktnet.middor.R
import org.nktnet.middor.config.TouchMode
import org.nktnet.middor.config.UserSettings
import org.nktnet.middor.utils.MirrorUtils

/** Only the video is transformed. Controls and feedback keep their visible screen positions. */
@SuppressLint("ViewConstructor") // The services create this view with its close action.
internal class MirrorOverlayView(
    context: Context,
    val touchMode: TouchMode,
    private val onClose: () -> Unit,
    private val onPreviewChanged: () -> Unit = {},
    private val displayMetrics: () -> WindowMetrics = {
        context.getSystemService(WindowManager::class.java).maximumWindowMetrics
    }
) : FrameLayout(context) {
    private data class DisplayLayout(
        val bounds: Rect,
        val systemBars: Insets,
        val reserved: Insets,
        val safe: Insets,
        val captureExclusions: List<Insets>
    )

    var texture = createPreview()
        private set
    private val removeSystemBars = UserSettings.removeSystemBars.value
    private val flip = UserSettings.flipHorizontally.value
    private val rotate = UserSettings.rotate180.value
    private var displayLayout: DisplayLayout? = null
    private val windowBounds = Rect()
    private val windowLocation = IntArray(2)
    var onCloseLayoutChanged: (() -> Unit)? = null
    private val windowLayoutListener = ViewTreeObserver.OnPreDrawListener {
        val ready = fitWindowToDisplay()
        onCloseLayoutChanged?.invoke()
        ready
    }
    private var viewSize = Size(0, 0)
    private var captureSize = Size(0, 0)
    private val feedback = TouchFeedbackView(context)
    val closeButton = ImageButton(context).apply {
        contentDescription = context.getString(R.string.mirror_close_description)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(MirrorService.CLOSE_BUTTON_COLOUR)
        }
        setImageResource(R.drawable.close_24px)
        setColorFilter(Color.WHITE)
    }
    // Pass-through uses the same corner layout but hosts the button in its own small window.
    private val closeAnchor = if (touchMode == TouchMode.PASSTHROUGH) {
        View(context).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    } else {
        closeButton
    }

    init {
        setBackgroundColor(Color.BLACK)
        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(feedback, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        closeButton.setOnClickListener { closeMirror() }
        val corner = UserSettings.closeButtonPosition.value.gravity
        addView(closeAnchor, LayoutParams(120, 120, corner).apply {
            setMargins(CLOSE_MARGIN, minimumTopMargin, CLOSE_MARGIN, CLOSE_MARGIN)
        })
        // View-only mode must consume touches instead of sending them to the hidden app.
        if (touchMode == TouchMode.BLOCKED) {
            setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                true
            }
        }
    }

    private val minimumTopMargin: Int
        get() = if (removeSystemBars) CLOSE_MARGIN else 90

    fun closeMirror() = onClose()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(windowLayoutListener)
        refreshInsets()
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnPreDrawListener(windowLayoutListener)
        super.onDetachedFromWindow()
    }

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
        Log.d(TAG, "Overlay configuration orientation=${newConfig.orientation} rotation=${display?.rotation}")
        refreshInsets()
    }

    fun setPreviewVisible(windowManager: WindowManager, visible: Boolean) {
        val params = layoutParams as WindowManager.LayoutParams
        val alpha = if (visible) 1f else 0f
        if (params.alpha == alpha) return
        params.alpha = alpha
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        params.flags = if (visible && touchMode == TouchMode.BLOCKED) {
            params.flags and flag.inv()
        } else {
            params.flags or flag
        }
        windowManager.updateViewLayout(this, params)
        Log.d(TAG, "Preview visible=$visible type=${params.type}")
    }

    fun updateCaptureGeometry(view: Size, capture: Size) {
        viewSize = view
        captureSize = capture
        updatePreview()
    }

    fun replacePreview() {
        val previous = texture
        texture = createPreview().apply { surfaceTextureListener = previous.surfaceTextureListener }
        viewSize = Size(0, 0)
        removeView(previous)
        addView(texture, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        onPreviewChanged()
    }

    private fun createPreview() = TextureView(context).apply { isOpaque = false }

    private fun refreshInsets() {
        // Display metrics also include bars below accessibility overlays in the window stack.
        val metrics = displayMetrics()
        if (metrics.bounds.isEmpty) return
        val insets = metrics.windowInsets
        val bars = insets.getInsets(WindowInsets.Type.systemBars())
        val layout = DisplayLayout(
            Rect(metrics.bounds), bars, if (removeSystemBars) bars else navigationSpace(insets),
            insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()),
            listOf(
                bars,
                insets.getInsets(WindowInsets.Type.navigationBars()),
                insets.getInsets(WindowInsets.Type.statusBars()),
                insets.getInsets(WindowInsets.Type.displayCutout()),
                insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
            )
        )
        val changed = layout != displayLayout
        displayLayout = layout
        fitWindowToDisplay(changed)
    }

    private fun fitWindowToDisplay(displayChanged: Boolean = false): Boolean {
        val layout = displayLayout ?: return true
        if (width <= 0 || height <= 0) {
            setPadding(layout.reserved.left, layout.reserved.top, layout.reserved.right, layout.reserved.bottom)
            return true
        }
        // A window can move between display edges without resizing its view hierarchy.
        getLocationOnScreen(windowLocation)
        val left = windowLocation[0]
        val top = windowLocation[1]
        if (!displayChanged && windowBounds.left == left && windowBounds.top == top &&
            windowBounds.width() == width && windowBounds.height() == height
        ) return true
        windowBounds.set(left, top, left + width, top + height)
        val padding = MirrorUtils.insetsWithinWindow(layout.bounds, windowBounds, layout.reserved)
        val paddingChanged = paddingLeft != padding.left || paddingTop != padding.top ||
            paddingRight != padding.right || paddingBottom != padding.bottom
        if (paddingChanged) setPadding(padding.left, padding.top, padding.right, padding.bottom)
        // Let the system controls show through the reserved part of the full window.
        clipBounds = if (padding == Insets.NONE) null else Rect(
            padding.left, padding.top, width - padding.right, height - padding.bottom
        )
        positionClose(MirrorUtils.insetsWithinWindow(layout.bounds, windowBounds, layout.safe), padding)
        if (displayChanged) updatePreview() else onPreviewChanged()
        return !paddingChanged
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

    private fun positionClose(safe: Insets, padding: Insets) {
        val params = closeAnchor.layoutParams as LayoutParams
        val left = CLOSE_MARGIN + (safe.left - padding.left).coerceAtLeast(0)
        val top = maxOf(minimumTopMargin, CLOSE_MARGIN + safe.top - padding.top)
        val right = CLOSE_MARGIN + (safe.right - padding.right).coerceAtLeast(0)
        val bottom = CLOSE_MARGIN + (safe.bottom - padding.bottom).coerceAtLeast(0)
        if (params.leftMargin != left || params.topMargin != top ||
            params.rightMargin != right || params.bottomMargin != bottom
        ) {
            params.setMargins(left, top, right, bottom)
            closeAnchor.layoutParams = params
        }
    }

    private fun updatePreview() {
        if (viewSize.width > 0 && viewSize.height > 0) {
            val crop = displayLayout?.let {
                MirrorUtils.captureCrop(it.bounds, captureSize, it.reserved, it.captureExclusions)
            } ?: Insets.NONE
            MirrorUtils.updatePreview(texture, viewSize, captureSize, crop, flip, rotate)
        }
        onPreviewChanged()
    }

    fun containsClose(rawX: Float, rawY: Float): Boolean {
        val location = IntArray(2)
        closeAnchor.getLocationOnScreen(location)
        return rawX >= location[0] && rawX < location[0] + closeAnchor.width &&
            rawY >= location[1] && rawY < location[1] + closeAnchor.height
    }

    /** The separately touchable button follows the same inset-aware layout as the other modes. */
    fun closeWindowBounds(): Rect? {
        val layout = displayLayout ?: return null
        if (!isAttachedToWindow || closeAnchor.isLayoutRequested ||
            closeAnchor.width <= 0 || closeAnchor.height <= 0
        ) return null
        val location = IntArray(2)
        closeAnchor.getLocationOnScreen(location)
        val left = location[0] - layout.bounds.left
        val top = location[1] - layout.bounds.top
        return Rect(left, top, left + closeAnchor.width, top + closeAnchor.height)
    }

    fun containsInput(rawX: Float, rawY: Float): Boolean {
        if (!isShown || windowVisibility != VISIBLE) return false
        if ((layoutParams as? WindowManager.LayoutParams)?.alpha == 0f) return false
        val location = IntArray(2)
        getLocationOnScreen(location)
        val x = rawX - location[0]
        val y = rawY - location[1]
        val bounds = Rect(location[0], location[1], location[0] + width, location[1] + height)
        val bars = displayLayout?.let {
            MirrorUtils.insetsWithinWindow(it.bounds, bounds, it.systemBars)
        } ?: Insets.NONE
        return x >= bars.left && x < width - bars.right && y >= bars.top && y < height - bars.bottom
    }

    fun showTouch(event: MotionEvent) {
        if (UserSettings.touchFeedback.value) feedback.showTouch(event)
    }

    fun clearTouch() = feedback.clearTouch()

    companion object {
        private const val TAG = "MirrorOverlay"
        private const val CLOSE_MARGIN = 40

        fun layoutParams(type: Int) = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            // Scope the screen-on request to the attached mirror window, not the Activity.
            if (UserSettings.keepScreenOn.value) {
                flags = flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            }
            // Keep the TextureView attached and let touches pass while waiting for a frame.
            alpha = 0f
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
