package org.nktnet.middor.services

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowMetrics
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import androidx.core.view.isVisible
import org.nktnet.middor.R
import org.nktnet.middor.config.MenuPosition
import org.nktnet.middor.config.TouchMode
import org.nktnet.middor.config.UserSettings
import org.nktnet.middor.utils.MirrorUtils

/** Only the video is transformed. Controls and feedback keep their visible screen positions. */
@SuppressLint("ViewConstructor", "RtlHardcoded") // Service-hosted controls use physical display positions.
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
        val captureExclusions: List<Insets>,
        val menuButtonSize: Int
    )

    var texture = createPreview()
        private set
    private val removeSystemBars = UserSettings.removeSystemBars.value
    private var flip = UserSettings.flipHorizontally.value
    private var rotate = UserSettings.rotate180.value
    private val menuPosition = UserSettings.menuPosition.value
    private var displayLayout: DisplayLayout? = null
    private val windowBounds = Rect()
    private val windowLocation = IntArray(2)
    var onMenuLayoutChanged: (() -> Unit)? = null
    private val windowLayoutListener = ViewTreeObserver.OnPreDrawListener {
        val ready = fitWindowToDisplay()
        onMenuLayoutChanged?.invoke()
        ready
    }
    private var viewSize = Size(0, 0)
    private var captureSize = Size(0, 0)
    private val feedback = TouchFeedbackView(context)
    private var panelBounds: Rect? = null
    val menuButton: ImageButton = object : ImageButton(context) {
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                // The separate Pass-through window receives this notification without
                // intercepting the gesture. Android may redact its coordinates.
                dismissMenu()
                return true
            }
            if (handleMenuTouch(event) == MenuTarget.BUTTON) performClick()
            return true
        }

        override fun performClick(): Boolean {
            if (!super.performClick()) playSoundEffect(SoundEffectConstants.CLICK)
            toggleMenu()
            return true
        }
    }.apply {
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.mirror_menu_description)
        setBackgroundResource(R.drawable.mirror_menu_button_background)
        setImageResource(R.drawable.monochrome_icon)
        scaleType = ImageView.ScaleType.FIT_CENTER
        imageTintList = ColorStateList.valueOf(context.getColor(R.color.middor_teal))
    }
    val menuPanel = MirrorMenuView(context, ::onMenuTouch, ::selectMenuAction)
    // Pass-through hosts the icon and the expanded menu in their own small windows.
    private val menuAnchor = if (touchMode == TouchMode.PASSTHROUGH) {
        View(context).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    } else {
        menuButton
    }
    private val menuControl = MirrorMenuControl(
        menuPosition == MenuPosition.DRAGGABLE,
        ViewConfiguration.get(context).scaledTouchSlop,
        UserSettings.menuLocation.value
    ) { UserSettings.setMenuLocation(context, it) }

    init {
        setBackgroundColor(Color.BLACK)
        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(feedback, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(menuAnchor, LayoutParams(menuButtonSize, menuButtonSize, menuPosition.gravity).apply {
            if (!menuControl.draggable) {
                setMargins(MENU_MARGIN, minimumTopMargin, MENU_MARGIN, MENU_MARGIN)
            }
        })
        if (touchMode != TouchMode.PASSTHROUGH) {
            addView(menuPanel, LayoutParams(0, 0, Gravity.TOP or Gravity.LEFT))
        }
        // View-only mode must consume touches instead of sending them to the hidden app.
        if (touchMode == TouchMode.BLOCKED) {
            // All pointers of a control gesture belong to the child that received DOWN.
            isMotionEventSplittingEnabled = false
            setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    dismissMenuOutside(event.rawX, event.rawY)
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                true
            }
        }
    }

    private val minimumTopMargin: Int
        get() = if (removeSystemBars) MENU_MARGIN else 90

    // Keep the previous visual size unless it would make the only floating control
    // smaller than a 48dp touch target on a high-density display.
    private val menuButtonSize: Int
        get() = maxOf(MENU_SIZE, (MIN_MENU_SIZE_DP * resources.displayMetrics.density + 0.5f).toInt())

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(windowLayoutListener)
        refreshInsets()
    }

    override fun onDetachedFromWindow() {
        resetMenu()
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
        resetMenu()
        Log.d(TAG, "Overlay configuration orientation=${newConfig.orientation} rotation=${display?.rotation}")
        refreshInsets()
    }

    fun setPreviewVisible(windowManager: WindowManager, visible: Boolean) {
        if (!visible) resetMenu()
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
        if (view != viewSize || capture != captureSize) resetMenu()
        viewSize = view
        captureSize = capture
        updatePreview()
    }

    fun replacePreview() {
        resetMenu()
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
            ),
            menuButtonSize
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
        resetMenu()
        windowBounds.set(left, top, left + width, top + height)
        val padding = MirrorUtils.insetsWithinWindow(layout.bounds, windowBounds, layout.reserved)
        val paddingChanged = paddingLeft != padding.left || paddingTop != padding.top ||
            paddingRight != padding.right || paddingBottom != padding.bottom
        if (paddingChanged) setPadding(padding.left, padding.top, padding.right, padding.bottom)
        // Let the system controls show through the reserved part of the full window.
        clipBounds = if (padding == Insets.NONE) null else Rect(
            padding.left, padding.top, width - padding.right, height - padding.bottom
        )
        positionMenu(layout, padding)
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

    private fun positionMenu(layout: DisplayLayout, padding: Insets) {
        val area = MenuButtonArea.within(
            windowBounds, layout.bounds, layout.safe, padding,
            layout.menuButtonSize, MENU_MARGIN, minimumTopMargin
        )
        menuControl.updateArea(area)
        menuAnchor.visibility = if (area == null) INVISIBLE else VISIBLE
        if (area == null) return
        val params = menuAnchor.layoutParams as LayoutParams
        val oldWidth = params.width
        val oldHeight = params.height
        params.width = area.buttonSize
        params.height = area.buttonSize
        if (menuControl.draggable) {
            if (params.width != oldWidth || params.height != oldHeight) {
                menuAnchor.layoutParams = params
            }
            placeDraggableMenu()
        } else {
            val left = area.travel.left - padding.left
            val top = area.travel.top - padding.top
            val right = width - padding.right - area.travel.right - area.buttonSize
            val bottom = height - padding.bottom - area.travel.bottom - area.buttonSize
            if (params.width != oldWidth || params.height != oldHeight ||
                params.leftMargin != left || params.topMargin != top ||
                params.rightMargin != right || params.bottomMargin != bottom
            ) {
                params.setMargins(left, top, right, bottom)
                menuAnchor.layoutParams = params
            }
        }
    }

    private fun placeDraggableMenu() {
        val position = menuControl.area?.position(menuControl.location) ?: return
        // Translate only the control, not the preview or capture.
        menuAnchor.translationX = (position.x - paddingLeft).toFloat()
        menuAnchor.translationY = (position.y - paddingTop).toFloat()
    }

    private fun handleMenuTouch(event: MotionEvent): MenuTarget? {
        val previous = menuControl.location
        if (event.actionMasked == MotionEvent.ACTION_DOWN) cancelMenuTouch()
        val action = menuControl.onTouch(event, display?.rotation, ::menuTargetAt)
        val positionChanged = menuControl.location != previous
        if (positionChanged) placeDraggableMenu()
        if (menuControl.dragging || positionChanged) dismissMenu()
        if (positionChanged) onMenuLayoutChanged?.invoke()
        return action
    }

    fun onMenuTouch(event: MotionEvent) {
        when (val action = handleMenuTouch(event)) {
            MenuTarget.BUTTON -> menuButton.performClick()
            null -> Unit
            else -> if (menuPanelReady()) menuPanel.performAction(action)
        }
    }

    fun cancelMenuTouch() {
        val previous = menuControl.location
        menuControl.cancel()
        if (menuControl.location != previous) placeDraggableMenu()
    }

    fun resetMenu() {
        cancelMenuTouch()
        dismissMenu()
    }

    private fun toggleMenu() {
        cancelMenuTouch()
        if (panelBounds != null) {
            dismissMenu()
            return
        }
        if (!controlsVisible() || menuAnchor.isLayoutRequested) return
        val area = menuControl.area ?: return
        val anchor = menuButtonScreenBounds() ?: return
        anchor.offset(-windowBounds.left, -windowBounds.top)
        if (!area.usable.contains(anchor)) return
        val bounds = area.panelBounds(
            anchor, menuPanel.desiredWidth, menuPanel.rowHeight, MirrorMenuView.targets.size
        )
        if (bounds.isEmpty) return
        panelBounds = bounds
        menuPanel.updateChecks(flip, rotate)
        if (touchMode != TouchMode.PASSTHROUGH) {
            menuPanel.layoutParams = LayoutParams(
                bounds.width(), bounds.height(), Gravity.TOP or Gravity.LEFT
            ).apply {
                leftMargin = bounds.left - paddingLeft
                topMargin = bounds.top - paddingTop
            }
        }
        menuPanel.visibility = VISIBLE
        menuButton.contentDescription = context.getString(R.string.mirror_menu_hide_description)
        onMenuLayoutChanged?.invoke()
    }

    private fun dismissMenu() {
        if (panelBounds == null) return
        panelBounds = null
        menuPanel.visibility = GONE
        menuButton.contentDescription = context.getString(R.string.mirror_menu_description)
        onMenuLayoutChanged?.invoke()
    }

    private fun menuPanelReady(): Boolean {
        val bounds = panelBounds ?: return false
        // The intended bounds own input immediately, but do not activate an entry
        // until the expanded panel has actually been laid out.
        return menuPanel.isVisible && !menuPanel.isLayoutRequested &&
            menuPanel.width == bounds.width() && menuPanel.height == bounds.height()
    }

    private fun selectMenuAction(action: MenuTarget) {
        if (!controlsVisible() || !menuPanelReady()) return
        when (action) {
            MenuTarget.FLIP -> flip = !flip
            MenuTarget.ROTATE -> rotate = !rotate
            MenuTarget.CLOSE -> {
                resetMenu()
                onClose()
                return
            }
            MenuTarget.BUTTON -> return
        }
        cancelMenuTouch()
        menuPanel.updateChecks(flip, rotate)
        updatePreview()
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

    // Native controls are reached through Android's window dispatch. Remapped input
    // checks window visibility upstream. Both share the frame-ready alpha guard.
    private fun controlsVisible() = isAttachedToWindow && isShown &&
        (layoutParams as? WindowManager.LayoutParams)?.alpha == 1f

    private fun Rect.containsPoint(x: Float, y: Float) =
        x >= left && x < right && y >= top && y < bottom

    private fun menuTargetAt(rawX: Float, rawY: Float): MenuTarget? {
        if (!controlsVisible()) return null
        val panel = panelBounds
        if (panel != null && panel.containsPoint(rawX - windowBounds.left, rawY - windowBounds.top)) {
            val rowHeight = panel.height() / MirrorMenuView.targets.size
            val index = (rawY - windowBounds.top - panel.top).toInt() / rowHeight
            return MirrorMenuView.targets[index.coerceIn(0, MirrorMenuView.targets.lastIndex)]
        }
        return if (menuButtonScreenBounds()?.containsPoint(rawX, rawY) == true) {
            MenuTarget.BUTTON
        } else {
            null
        }
    }

    fun containsControl(rawX: Float, rawY: Float) = menuTargetAt(rawX, rawY) != null

    fun dismissMenuOutside(rawX: Float, rawY: Float) {
        if (panelBounds != null && !containsControl(rawX, rawY)) dismissMenu()
    }

    private fun menuButtonScreenBounds(): Rect? {
        if (!isAttachedToWindow || menuAnchor.visibility != VISIBLE ||
            menuAnchor.width <= 0 || menuAnchor.height <= 0
        ) return null
        val location = IntArray(2)
        menuAnchor.getLocationOnScreen(location)
        return Rect(location[0], location[1], location[0] + menuAnchor.width, location[1] + menuAnchor.height)
    }

    /** The separate Pass-through control windows follow the same inset-aware layout. */
    fun menuButtonWindowBounds(): Rect? {
        val layout = displayLayout ?: return null
        if (menuAnchor.isLayoutRequested) return null
        return menuButtonScreenBounds()?.apply { offset(-layout.bounds.left, -layout.bounds.top) }
    }

    fun menuPanelWindowBounds(): Rect? {
        val layout = displayLayout ?: return null
        return panelBounds?.let {
            Rect(it).apply {
                offset(windowBounds.left - layout.bounds.left, windowBounds.top - layout.bounds.top)
            }
        }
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
        private const val MENU_SIZE = 120
        private const val MIN_MENU_SIZE_DP = 48
        private const val MENU_MARGIN = 40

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
