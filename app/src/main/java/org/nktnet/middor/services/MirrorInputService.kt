package org.nktnet.middor.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.TouchInteractionController
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import java.lang.ref.WeakReference
import org.nktnet.middor.R
import org.nktnet.middor.config.TouchMode
import org.nktnet.middor.managers.ToastManager

/** Hosts trusted mirror windows and replays explicit user gestures only in Remapped mode. */
// The policy inspection is advisory. No node access, autonomous actions, or settings changes.
@SuppressLint("AccessibilityPolicy")
class MirrorInputService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val windowManager by lazy { getSystemService(WINDOW_SERVICE) as WindowManager }
    private var mirror: MirrorOverlayView? = null
    private var menuWindows: MirrorMenuWindows? = null
    private var touchController: TouchInteractionController? = null
    private var session: MirrorTouchSession? = null
    private var previousFlags = 0
    private var previousEventTypes = 0
    private var previewReady = false
    private var receivedInput = false
    private val accessibilityManager by lazy {
        getSystemService(AccessibilityManager::class.java)
    }
    private val touchActivationTimeout = Runnable {
        stopForInputFailure("Timed out waiting for touch exploration")
    }
    private val explorationListener = AccessibilityManager.TouchExplorationStateChangeListener { enabled ->
        if (enabled) {
            touchExplorationReady()
        } else if (touchController != null && !handler.hasCallbacks(touchActivationTimeout)) {
            stopForInputFailure("Touch exploration stopped")
        }
    }
    private val touchCallback = object : TouchInteractionController.Callback {
        override fun onMotionEvent(event: MotionEvent) {
            val active = session ?: return
            if (!receivedInput) {
                receivedInput = true
                Log.d(TAG, "Received the first touch callback")
            }
            active.onMotionEvent(event)
        }

        override fun onStateChanged(state: Int) {
            session?.onStateChanged(state)
        }
    }

    companion object {
        private const val TAG = "MirrorInputService"
        private const val TOUCH_ACTIVATION_TIMEOUT_MS = 1_500L

        @Volatile
        private var connection = WeakReference<MirrorInputService>(null)

        val connected: MirrorInputService?
            get() = connection.get()

        fun isEnabled(context: Context): Boolean {
            val manager = context.getSystemService(AccessibilityManager::class.java)
            return manager.getEnabledAccessibilityServiceList(
                AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            ).any {
                it.resolveInfo.serviceInfo.packageName == context.packageName &&
                    it.resolveInfo.serviceInfo.name == MirrorInputService::class.java.name
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        accessibilityManager.addTouchExplorationStateChangeListener(explorationListener)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connection = WeakReference(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        accessibilityManager.removeTouchExplorationStateChangeListener(explorationListener)
        disconnect()
        super.onDestroy()
    }

    private fun prepareInput(): Boolean {
        if (touchController != null) return true
        val capability = AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_TOUCH_EXPLORATION
        val info = serviceInfo?.takeIf { it.capabilities and capability != 0 } ?: return false
        return try {
            previousFlags = info.flags
            previousEventTypes = info.eventTypes
            receivedInput = false
            val controller = getTouchInteractionController(Display.DEFAULT_DISPLAY)
            touchController = controller
            controller.registerCallback(null, touchCallback)
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
            // Android ignores touch exploration requests from a service with no event types.
            info.eventTypes = info.eventTypes or AccessibilityEvent.TYPE_TOUCH_INTERACTION_START or
                AccessibilityEvent.TYPE_TOUCH_INTERACTION_END
            serviceInfo = info
            Log.d(TAG, "Requested touch exploration")
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to prepare mirrored touch interception", e)
            false
        }
    }

    private fun releaseInput() {
        val controller = touchController ?: return
        touchController = null
        try {
            serviceInfo?.let {
                val flag = AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
                it.flags = (it.flags and flag.inv()) or (previousFlags and flag)
                it.eventTypes = previousEventTypes
                serviceInfo = it
            }
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to release mirrored touch interception", e)
        }
        try {
            controller.unregisterCallback(touchCallback)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to unregister mirrored touch callbacks", e)
        }
    }

    /** The video window stays untouchable in both accessibility-hosted modes. */
    internal fun showMirror(overlay: MirrorOverlayView, visibleCaptureSize: () -> Size?): Boolean {
        if (!overlay.touchMode.requiresAccessibility) return false
        hideMirror()
        return try {
            mirror = overlay
            if (overlay.touchMode == TouchMode.REMAPPED) {
                lateinit var active: MirrorTouchSession
                val recorder = MirrorTouchController(overlay) { active.enqueue(it) }
                active = MirrorTouchSession(
                    recorder,
                    overlay::containsInput,
                    overlay::dismissMenuOutside,
                    { fullScreenTarget(overlay.texture, visibleCaptureSize()) },
                    { checkNotNull(touchController).requestDelegating() },
                    { gesture, callback -> dispatchGesture(gesture, callback, handler) },
                    { stopForInputFailure("Unable to route mirror input") }
                )
                session = active
            } else {
                menuWindows = MirrorMenuWindows(overlay, windowManager) { error ->
                    Log.e(TAG, "Unable to position menu windows", error)
                    stopForInputFailure("Unable to show mirror controls")
                }
            }
            windowManager.addView(
                overlay,
                MirrorOverlayView.layoutParams(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
            )
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to attach accessibility overlay", e)
            hideMirror()
            false
        }
    }

    internal fun setPreviewReady(ready: Boolean) {
        val overlay = mirror ?: return
        previewReady = ready
        if (!ready) {
            invalidateTouchTarget()
            updatePreviewVisibility(false)
            return
        }
        if (overlay.touchMode == TouchMode.PASSTHROUGH) {
            updatePreviewVisibility(true)
            return
        }
        // Until a frame arrives, Android routes touch normally without our interception.
        if (!prepareInput()) {
            stopForInputFailure("Unable to start mirror input")
        } else if (accessibilityManager.isTouchExplorationEnabled) {
            touchExplorationReady()
        } else if (!handler.hasCallbacks(touchActivationTimeout)) {
            handler.postDelayed(touchActivationTimeout, TOUCH_ACTIVATION_TIMEOUT_MS)
        }
    }

    private fun touchExplorationReady() {
        handler.removeCallbacks(touchActivationTimeout)
        if (previewReady && touchController != null) {
            Log.d(TAG, "Touch exploration active")
            updatePreviewVisibility(true)
        }
    }

    private fun updatePreviewVisibility(visible: Boolean) {
        try {
            if (!visible) menuWindows?.setVisible(false)
            mirror?.setPreviewVisible(windowManager, visible)
            if (visible) menuWindows?.setVisible(true)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to update accessibility overlay", e)
            stopForInputFailure("Unable to show mirror controls")
        }
    }

    fun invalidateTouchTarget() = session?.invalidateTarget()

    private fun fullScreenTarget(texture: TextureView, capture: Size?): MirrorTouchSession.Target? {
        if (capture == null || texture.width <= 0 || texture.height <= 0) return null
        if (!texture.isShown || texture.windowVisibility != View.VISIBLE) return null
        val display = texture.display ?: return null
        if (display.displayId != Display.DEFAULT_DISPLAY) return null
        val screen = windowManager.maximumWindowMetrics.bounds
        // MediaProjection reports dimensions without the window's location. The source
        // bounds are only known when the captured window fills this display.
        if (screen.isEmpty || screen.left != 0 || screen.top != 0) return null
        if (capture.width != screen.width() || capture.height != screen.height()) return null
        return MirrorTouchSession.Target(Rect(screen), display.rotation)
    }

    fun hideMirror() {
        previewReady = false
        handler.removeCallbacks(touchActivationTimeout)
        session?.close()
        session = null
        val control = menuWindows
        menuWindows = null
        val overlay = mirror
        mirror = null
        try {
            control?.close()
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to remove menu windows", e)
        }
        overlay?.texture?.surfaceTextureListener = null
        try {
            if (overlay?.parent != null) windowManager.removeViewImmediate(overlay)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to remove accessibility overlay", e)
        } finally {
            overlay?.removeAllViews()
            releaseInput()
        }
    }

    private fun disconnect() {
        val wasMirroring = mirror != null
        hideMirror()
        if (connected === this) connection.clear()
        if (wasMirroring) stopService(Intent(this, MirrorService::class.java))
    }

    private fun stopForInputFailure(reason: String) {
        Log.e(TAG, reason)
        hideMirror()
        ToastManager.show(this, getString(R.string.settings_touch_routing_error))
        stopService(Intent(this, MirrorService::class.java))
    }
}
