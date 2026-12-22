package org.nktnet.middor.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.TouchInteractionController
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Color
import android.graphics.Insets
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.os.Looper
import android.util.Size
import android.view.Display
import android.view.Gravity
import android.view.KeyCharacterMap
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowMetrics
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.ImageButton
import java.time.Duration
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.nktnet.middor.R
import org.nktnet.middor.config.CloseButtonPosition
import org.nktnet.middor.config.TouchMode
import org.nktnet.middor.config.UserSettings
import org.nktnet.middor.utils.MirrorUtils
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityService.GestureDispatch
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], shadows = [
    MirrorInputServiceTest.TouchControllerShadow::class,
    MirrorInputServiceTest.InputServiceShadow::class,
    MirrorServiceTest.ProjectionManagerShadow::class,
    MirrorServiceTest.ProjectionShadow::class,
    MirrorCaptureSessionTest.BufferSizeShadow::class
])
class MirrorInputServiceTest {
    private val controller = Robolectric.buildService(MirrorInputService::class.java)
    private lateinit var service: MirrorInputService
    private lateinit var windows: ShadowWindowManagerImpl
    private lateinit var texture: TextureView
    private lateinit var overlay: MirrorOverlayView
    private lateinit var touch: TouchControllerShadow
    private var screenSize = Size(320, 470)
    private var displayInsets = WindowInsets.Builder().build()
    private var closeCount = 0
    private var previousKeepScreenOn = false
    private var previousTouchMode = TouchMode.REMAPPED

    @Before
    fun setUp() {
        previousKeepScreenOn = UserSettings.keepScreenOn.value
        previousTouchMode = UserSettings.touchMode.value
        UserSettings.keepScreenOn.value = false
        UserSettings.touchMode.value = TouchMode.REMAPPED
        ShadowSettings.setCanDrawOverlays(false)
        UserSettings.touchFeedback.value = false
        UserSettings.tapDuration.value = 40
        UserSettings.closeButtonPosition.value = CloseButtonPosition.TOP_RIGHT
        UserSettings.removeSystemBars.value = false
        service = controller.create().get()
        // Load the real manifest metadata. A hand-built fixture missed the zero-event mask
        // that makes Android refuse touch exploration even when the capability is declared.
        service.serviceInfo = manifestServiceInfo()
        setTouchExplorationEnabled(true)
        windows = Shadow.extract(service.getSystemService(WindowManager::class.java))
        shadowOf(service).setCanDispatchGestures(true)
        touch = Shadow.extract(service.getTouchInteractionController(0))
        setScreenSize(320, 470)
        showMirror()
    }

    @After
    fun tearDown() {
        controller.destroy()
        UserSettings.keepScreenOn.value = previousKeepScreenOn
        UserSettings.touchMode.value = previousTouchMode
        UserSettings.tapDuration.value = 40
        UserSettings.closeButtonPosition.value = CloseButtonPosition.TOP_RIGHT
        UserSettings.removeSystemBars.value = false
    }

    @Test
    fun oneOpaqueTrustedWindowStaysUntouchableThroughoutReplay() {
        val params = overlay.layoutParams as WindowManager.LayoutParams
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, params.type)
        assertEquals(PixelFormat.TRANSLUCENT, params.format)
        assertEquals(1f, params.alpha, 0f)
        assertEquals(0, params.fitInsetsTypes)
        assertEquals(Color.BLACK, (overlay.background as ColorDrawable).color)
        assertTrue(params.flags and WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED != 0)
        assertEquals(0, params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
        assertEquals(listOf(overlay), windows.views)
        tap()
        idle()
        assertEquals(listOf(overlay), windows.views)
        val replay = acknowledgeReplay()
        assertEquals(listOf(overlay), windows.views)
        finish(replay)
        assertEquals(listOf(overlay), windows.views)
        assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
    }

    @Test
    @Config(sdk = [34, 36])
    fun passThroughUsesAnOpaqueUntouchableVideoAndOnlyATouchableCloseWindow() {
        service.hideMirror()
        setTouchExplorationEnabled(false)
        val originalFlags = service.serviceInfo.flags
        val originalEvents = service.serviceInfo.eventTypes
        val registrations = touch.registrations
        UserSettings.keepScreenOn.value = true
        UserSettings.touchFeedback.value = true
        showMirror(TouchMode.PASSTHROUGH, ready = false)
        val params = overlay.layoutParams as WindowManager.LayoutParams
        assertEquals(listOf(overlay), windows.views)
        assertEquals(0f, params.alpha, 0f)
        assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
        assertNull(touch.callback)

        service.setPreviewReady(true)
        overlay.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, params.type)
        assertEquals(1f, params.alpha, 0f)
        assertEquals(Color.BLACK, (overlay.background as ColorDrawable).color)
        assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
        assertTrue(params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
        assertEquals(originalFlags, service.serviceInfo.flags)
        assertEquals(originalEvents, service.serviceInfo.eventTypes)
        assertNull(touch.callback)
        assertEquals(registrations, touch.registrations)

        val close = assertCloseWindowAt(160, 90)
        close.measure(
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY)
        )
        close.layout(0, 0, 120, 120)
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(0, 50, action, 60f, 60f, 0)
            try {
                assertTrue(close.dispatchTouchEvent(event))
            } finally {
                event.recycle()
            }
        }
        idle()
        assertEquals(1, closeCount)
        assertTrue(shadowOf(service).gesturesDispatched.isEmpty())
        assertEquals(0, touch.delegations)
        service.hideMirror()
        assertTrue(windows.views.isEmpty())
        assertNull(touch.callback)
    }

    @Test
    @Config(sdk = [34, 36])
    fun passThroughCloseWindowFollowsFixedCornersInsetsAndPreviewRecovery() {
        setTouchExplorationEnabled(false)
        for (corner in CloseButtonPosition.entries) {
            UserSettings.closeButtonPosition.value = corner
            showMirror(TouchMode.PASSTHROUGH)
            val x = if (corner.gravity and Gravity.HORIZONTAL_GRAVITY_MASK == Gravity.RIGHT) {
                160
            } else {
                40
            }
            val y = if (corner.gravity and Gravity.VERTICAL_GRAVITY_MASK == Gravity.TOP) 90 else 310
            assertCloseWindowAt(x, y)
        }

        UserSettings.closeButtonPosition.value = CloseButtonPosition.BOTTOM_RIGHT
        showMirror(TouchMode.PASSTHROUGH)
        val close = assertCloseWindowAt(160, 310)
        setScreenSize(470, 320)
        val nav = WindowInsets.Type.navigationBars()
        val cutout = WindowInsets.Type.displayCutout()
        val systemOverlays = WindowInsets.Type.systemOverlays()
        displayInsets = WindowInsets.Builder()
            .setInsets(nav, Insets.of(48, 0, 0, 0))
            .setInsets(cutout, Insets.of(0, 0, 36, 0))
            .setInsets(systemOverlays, Insets.of(0, 0, 0, 40))
            .setVisible(nav, true)
            .setVisible(cutout, true)
            .setVisible(systemOverlays, true)
            .build()
        overlay.dispatchApplyWindowInsets(WindowInsets.Builder().build())
        layoutOverlay(width = 470, height = 320)
        overlay.viewTreeObserver.dispatchOnPreDraw()
        assertSame(close, assertCloseWindowAt(274, 120))

        service.setPreviewReady(false)
        assertEquals(listOf(overlay), windows.views)
        assertEquals(0f, (overlay.layoutParams as WindowManager.LayoutParams).alpha, 0f)
        overlay.replacePreview()
        layoutOverlay(width = 470, height = 320)
        UserSettings.touchMode.value = TouchMode.REMAPPED
        service.setPreviewReady(true)
        overlay.viewTreeObserver.dispatchOnPreDraw()
        assertSame(close, assertCloseWindowAt(274, 120))
        assertNull(touch.callback)
        assertEquals(0, service.serviceInfo.flags and
            AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)
        assertTrue(shadowOf(service).gesturesDispatched.isEmpty())
        service.hideMirror()
        assertTrue(windows.views.isEmpty())
    }

    @Test
    @Config(sdk = [34, 36])
    fun passThroughCloseAndAndroidProjectionStopReleaseBothWindowsAndCapture() {
        UserSettings.touchMode.value = TouchMode.PASSTHROUGH
        UserSettings.keepScreenOn.value = true
        setTouchExplorationEnabled(false)
        for (closeByButton in listOf(true, false)) {
            withProjection { mirror, projection ->
                overlay.viewTreeObserver.dispatchOnPreDraw()
                val close = windows.views.filterIsInstance<ImageButton>().single()
                val display = projection.displays.single()
                val surface = display.surface
                assertEquals(2, windows.views.size)
                assertNull(touch.callback)
                if (closeByButton) {
                    assertTrue(close.performClick())
                } else {
                    projection.notifyStop()
                    idle()
                }
                assertTrue(shadowOf(mirror).isStoppedBySelf)
                assertTrue(windows.views.isEmpty())
                assertFalse(surface.isValid)
                assertEquals(1, projection.displays.size)
                assertEquals(1, projection.stopCount)
                assertEquals(0, service.serviceInfo.flags and
                    AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)
            }
        }
    }

    @Test
    @Config(sdk = [34, 36])
    fun passThroughCaptureFailureAfterRotationRemovesTheControlAndReleasesCapture() {
        UserSettings.touchMode.value = TouchMode.PASSTHROUGH
        UserSettings.keepScreenOn.value = true
        service.hideMirror()
        setTouchExplorationEnabled(false)
        withProjection { mirror, projection ->
            val surface = projection.displays.single().surface
            assertEquals(2, windows.views.size)
            projection.resize(screenSize.height, screenSize.width)
            idle()
            assertEquals(listOf(overlay), windows.views)
            assertEquals(0f, (overlay.layoutParams as WindowManager.LayoutParams).alpha, 0f)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
            assertTrue(shadowOf(mirror).isStoppedBySelf)
            assertTrue(windows.views.isEmpty())
            assertFalse(surface.isValid)
            assertEquals(1, projection.displays.size)
            assertNull(touch.callback)
        }
    }

    @Test
    fun passThroughAccessibilityDisconnectRemovesBothWindowsAndRequestsCaptureStop() {
        UserSettings.touchMode.value = TouchMode.PASSTHROUGH
        service.hideMirror()
        setTouchExplorationEnabled(false)
        withProjection { _, _ ->
            assertEquals(2, windows.views.size)
            service.onUnbind(Intent())
            assertTrue(windows.views.isEmpty())
            assertNull(MirrorInputService.connected)
            assertNull(touch.callback)
            assertEquals(
                ComponentName(service, MirrorService::class.java),
                shadowOf(service.application).nextStoppedService?.component
            )
        }
    }

    private fun assertCloseWindowAt(x: Int, y: Int): ImageButton {
        assertEquals(2, windows.views.size)
        val close = windows.views.filterIsInstance<ImageButton>().single()
        val params = close.layoutParams as WindowManager.LayoutParams
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, params.type)
        assertEquals(120, params.width)
        assertEquals(120, params.height)
        assertEquals(x, params.x)
        assertEquals(y, params.y)
        assertEquals(0, params.fitInsetsTypes)
        assertEquals(0, params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
        assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
        assertEquals(service.getString(R.string.mirror_close_description), close.contentDescription)
        return close
    }

    @Test
    @Config(sdk = [34, 36])
    fun sideNavigationStaysVisibleAndTheVideoExtendsAroundTheCutout() {
        UserSettings.closeButtonPosition.value = CloseButtonPosition.BOTTOM_RIGHT
        showMirror()
        val close = overlay.getChildAt(2) as ImageButton
        val navigationBars = WindowInsets.Type.navigationBars()
        val systemOverlays = WindowInsets.Type.systemOverlays()
        val cutout = WindowInsets.Type.displayCutout()

        displayInsets = WindowInsets.Builder()
            .setInsets(navigationBars, Insets.of(0, 0, 0, 100))
            .setVisible(navigationBars, true)
            .build()
        overlay.dispatchApplyWindowInsets(WindowInsets.Builder().build())
        layoutOverlay()
        assertEquals(470, texture.bottom)
        assertEquals(330, close.bottom)
        assertEquals(280, close.right)

        setScreenSize(470, 320)
        displayInsets = WindowInsets.Builder()
            .setInsets(navigationBars, Insets.of(48, 0, 0, 0))
            .setInsets(systemOverlays, Insets.of(0, 0, 0, 40))
            .setInsets(cutout, Insets.of(0, 0, 36, 0))
            .setVisible(navigationBars, true)
            .setVisible(systemOverlays, true)
            .setVisible(cutout, true)
            .build()
        overlay.dispatchApplyWindowInsets(WindowInsets.Builder().build())
        layoutOverlay(width = 470, height = 320)
        assertEquals(Rect(48, 0, 470, 280), overlay.clipBounds)
        assertEquals(48, texture.left)
        assertEquals(470, texture.right)
        assertEquals(280, texture.bottom)
        assertEquals(240, close.bottom)
        assertEquals(394, close.right)
        assertFalse(overlay.containsInput(20f, 120f))
        tap(340f, 180f)
        assertEquals(1, closeCount)
    }

    @Test
    @Config(sdk = [34, 36])
    fun aWindowAlreadyBesideNavigationDoesNotReserveTheSameEdgeTwice() {
        val nav = WindowInsets.Type.navigationBars()
        setScreenSize(470, 320)
        displayInsets = WindowInsets.Builder()
            .setInsets(nav, Insets.of(48, 0, 0, 0))
            .setVisible(nav, true)
            .build()
        overlay.dispatchApplyWindowInsets(WindowInsets.Builder().build())
        layoutOverlay(width = 422, height = 320)
        assertEquals(48, overlay.paddingLeft)

        layoutOverlay(width = 422, height = 320, left = 48)
        overlay.viewTreeObserver.dispatchOnPreDraw()
        layoutOverlay(width = 422, height = 320, left = 48)
        assertEquals(0, overlay.paddingLeft)
        assertEquals(422, texture.width)
        assertTrue(overlay.containsInput(56f, 160f))
    }

    @Test
    @Config(sdk = [34, 36])
    fun defaultPreviewCropsReservedNavigationOnlyWhenItIsInTheCapture() {
        val nav = WindowInsets.Type.navigationBars() or WindowInsets.Type.tappableElement()
        displayInsets = WindowInsets.Builder()
            .setInsets(nav, Insets.of(0, 0, 0, 60))
            .setVisible(nav, true)
            .build()
        showMirror()
        val viewport = Size(texture.width, texture.height)
        assertEquals(Size(320, 410), viewport)

        overlay.updateCaptureGeometry(viewport, Size(320, 470))
        val full = MirrorCoordinateMapper(texture, Rect(0, 0, 320, 470)).map(80f, 360f)
        assertEquals(240f, full.x, 0.01f)
        assertEquals(360f, full.y, 0.01f)

        overlay.updateCaptureGeometry(viewport, viewport)
        val inset = MirrorCoordinateMapper(texture, Rect(0, 0, 320, 410)).map(80f, 360f)
        assertEquals(240f, inset.x, 0.01f)
        assertEquals(360f, inset.y, 0.01f)
    }

    @Test
    @Config(sdk = [34, 36])
    fun landscapeCaptureExcludingTheCutoutStillCropsTheOtherSystemEdges() {
        UserSettings.removeSystemBars.value = true
        val status = WindowInsets.Type.statusBars()
        val nav = WindowInsets.Type.navigationBars()
        val cutout = WindowInsets.Type.displayCutout()
        setScreenSize(470, 320)
        displayInsets = WindowInsets.Builder()
            .setInsets(status, Insets.of(0, 20, 0, 0))
            .setInsets(nav, Insets.of(50, 0, 0, 0))
            .setInsets(cutout, Insets.of(0, 0, 30, 0))
            .setVisible(status or nav or cutout, true)
            .build()
        showMirror()
        layoutOverlay(width = 470, height = 320)
        val viewport = Size(texture.width, texture.height)
        assertEquals(Size(420, 300), viewport)

        overlay.updateCaptureGeometry(viewport, Size(440, 320))
        val cutoutInset = MirrorCoordinateMapper(texture, Rect(0, 0, 440, 320)).map(155f, 95f)
        assertEquals(342.5f, cutoutInset.x, 0.01f)
        assertEquals(95f, cutoutInset.y, 0.01f)

        overlay.updateCaptureGeometry(viewport, Size(420, 320))
        val navInset = MirrorCoordinateMapper(texture, Rect(0, 0, 420, 320)).map(155f, 95f)
        assertEquals(315f, navInset.x, 0.01f)
        assertEquals(95f, navInset.y, 0.01f)

        overlay.updateCaptureGeometry(viewport, Size(200, 180))
        val windowed = MirrorCoordinateMapper(texture, Rect(0, 0, 200, 180)).map(155f, 95f)
        assertEquals(150f, windowed.x, 0.01f)
        assertEquals(45f, windowed.y, 0.01f)
    }

    @Test
    fun topLeftTapUsesTheVisibleTransformWithoutActivatingClose() {
        texture.setTransform(MirrorUtils.imageTransform(
            320, 470, 0, 0, 0, 0, flip = true, rotate = false
        ))
        tap(80f, 130f)
        idle()
        val replay = acknowledgeReplay()
        val bounds = RectF()
        replay.description().getStroke(0).path.computeBounds(bounds, true)
        assertEquals(240f, bounds.left, 0.01f)
        assertEquals(130f, bounds.top, 0.01f)
        assertTrue(overlay.containsClose(bounds.left, bounds.top))
        assertEquals(0, closeCount)
        finish(replay)
        assertEquals(0, closeCount)
    }

    @Test
    fun defaultPreviewReplaysTapsAcrossTheFullOverlay() {
        setScreenSize(640, 320)
        MirrorUtils.updatePreview(
            texture, Size(320, 470), screenSize, Insets.NONE, flip = true, rotate = false
        )
        tap(80f, 94f)
        idle()
        assertEquals(1, shadowOf(service).gesturesDispatched.size)
        val replay = acknowledgeReplay()
        val bounds = RectF()
        replay.description().getStroke(0).path.computeBounds(bounds, true)
        assertEquals(480f, bounds.left, 0.01f)
        assertEquals(64f, bounds.top, 0.01f)
        finish(replay)
    }

    @Test
    @Config(sdk = [34, 36])
    fun removeSystemBarsCropsLiveEdgesAndFillsTheAvailableSpaceAfterRotation() {
        UserSettings.removeSystemBars.value = true
        val status = WindowInsets.Type.statusBars()
        val navigation = WindowInsets.Type.navigationBars()
        displayInsets = WindowInsets.Builder()
            .setInsets(status, Insets.of(0, 30, 0, 0))
            .setInsets(navigation, Insets.of(0, 0, 0, 60))
            .setVisible(status or navigation, true)
            .build()
        showMirror()
        overlay.updateCaptureGeometry(Size(texture.width, texture.height), screenSize)
        assertEquals(Rect(0, 30, 320, 410), overlay.clipBounds)
        assertEquals(Rect(0, 0, 320, 380), texture.clipBounds)

        tap(80f, 125f)
        idle()
        val portraitReplay = acknowledgeReplay()
        val bounds = RectF()
        portraitReplay.description().getStroke(0).path.computeBounds(bounds, true)
        assertEquals(240f, bounds.left, 0.01f)
        assertEquals(125f, bounds.top, 0.01f)
        finish(portraitReplay)

        setScreenSize(470, 320)
        displayInsets = WindowInsets.Builder()
            .setInsets(status, Insets.of(0, 20, 0, 0))
            .setInsets(navigation, Insets.of(50, 0, 0, 0))
            .setVisible(status or navigation, true)
            .build()
        overlay.dispatchApplyWindowInsets(WindowInsets.Builder().build())
        val params = overlay.layoutParams as WindowManager.LayoutParams
        params.width = 470
        params.height = 320
        service.getSystemService(WindowManager::class.java).updateViewLayout(overlay, params)
        idle()
        layoutOverlay(width = 470, height = 320)
        overlay.updateCaptureGeometry(Size(texture.width, texture.height), screenSize)
        assertEquals(Rect(50, 20, 470, 320), overlay.clipBounds)
        assertEquals(Rect(0, 0, 420, 300), texture.clipBounds)

        tap(135f, 100f)
        idle()
        assertEquals(3, shadowOf(service).gesturesDispatched.size)
        val landscapeReplay = acknowledgeReplay()
        landscapeReplay.description().getStroke(0).path.computeBounds(bounds, true)
        assertEquals(385f, bounds.left, 0.01f)
        assertEquals(100f, bounds.top, 0.01f)
        finish(landscapeReplay)

        // A capture that already matches the inset viewport should use all its pixels.
        layoutOverlay(width = 470, height = 320)
        val content = Size(texture.width, texture.height)
        assertEquals(Size(420, 300), content)
        overlay.updateCaptureGeometry(content, content)
        val point = MirrorCoordinateMapper(texture, Rect(0, 0, 420, 300)).map(135f, 100f)
        assertEquals(335f, point.x, 0.01f)
        assertEquals(80f, point.y, 0.01f)

        overlay.updateCaptureGeometry(content, screenSize)
        displayInsets = WindowInsets.Builder()
            .setInsets(status, Insets.of(0, 20, 0, 0))
            .setInsets(navigation, Insets.of(0, 0, 50, 0))
            .setVisible(status or navigation, true)
            .build()
        overlay.dispatchApplyWindowInsets(WindowInsets.Builder().build())
        layoutOverlay(width = 470, height = 320)
        assertEquals(Rect(0, 20, 420, 320), overlay.clipBounds)
        val moved = MirrorCoordinateMapper(texture, Rect(0, 0, 470, 320)).map(85f, 100f)
        assertEquals(335f, moved.x, 0.01f)
        assertEquals(100f, moved.y, 0.01f)
    }

    @Test
    @Config(sdk = [34, 36])
    fun replayTargetUsesMaximumWindowBoundsAndRejectsUnknownOrigins() {
        val bounds = Rect(0, 0, 300, 450)
        setMaximumBounds(bounds)
        assertEquals(bounds, replayTarget(Size(300, 450))?.bounds)
        assertEquals(texture.display.rotation, replayTarget(Size(300, 450))?.rotation)
        assertNull(replayTarget(screenSize))

        setMaximumBounds(Rect(20, 0, 320, 450))
        assertNull(replayTarget(Size(300, 450)))
    }

    @Test
    @Config(sdk = [34, 36])
    fun onlyVisibleFullScreenCaptureCanReplayAndCloseRemainsAvailable() = withProjection { mirror, projection ->
        val gestures = shadowOf(service).gesturesDispatched
        tap(80f, 170f)
        idle()
        assertTrue(gestures.isEmpty())

        projection.resize(320, 235)
        projection.setVisibility(true)
        tap(80f, 170f)
        idle()
        assertTrue(gestures.isEmpty())
        assertEquals(0, touch.delegations)

        projection.resize(320, 470)
        tap(80f, 170f)
        idle()
        assertEquals(1, gestures.size)
        finish(acknowledgeReplay())

        projection.resize(320, 235)
        tap(220f, 130f)
        assertTrue(shadowOf(mirror).isStoppedBySelf)
        assertEquals(2, gestures.size)
    }

    @Test
    @Config(sdk = [34, 36])
    fun hiddenCaptureDropsQueuedTapsAndLateSyntheticDown() = withProjection { _, projection ->
        projection.resize(320, 470)
        projection.setVisibility(true)
        tap(80f, 235f)
        tap(100f, 300f)
        idle()
        val start = shadowOf(service).gesturesDispatched.single()

        projection.setVisibility(false)
        projection.setVisibility(true)
        val bounds = RectF()
        start.description().getStroke(0).path.computeBounds(bounds, true)
        touchEvent(MotionEvent.ACTION_DOWN, bounds.left, bounds.top, 100, KeyCharacterMap.VIRTUAL_KEYBOARD)
        start.callback().onCompleted(start.description())
        assertEquals(0, touch.delegations)
        touch.state(TouchInteractionController.STATE_CLEAR)
        idle()
        assertEquals(1, shadowOf(service).gesturesDispatched.size)

        projection.setVisibility(false)
        tap(80f, 235f)
        idle()
        assertEquals(1, shadowOf(service).gesturesDispatched.size)
        assertEquals(listOf(overlay), windows.views)

        projection.setVisibility(true)
        tap(80f, 235f)
        idle()
        assertEquals(2, shadowOf(service).gesturesDispatched.size)
        finish(acknowledgeReplay())
    }

    @Test
    fun touchPassesThroughWhenTheOverlayWindowIsHidden() {
        overlay.visibility = View.INVISIBLE
        tap()
        idle()
        assertEquals(1, touch.delegations)
        assertTrue(shadowOf(service).gesturesDispatched.isEmpty())
    }

    @Test
    fun resizeDiscardsRecordedGestureAndSuppressesAnOldContinuation() = withProjection { _, projection ->
        projection.resize(320, 470)
        projection.setVisibility(true)

        touchEvent(MotionEvent.ACTION_DOWN, 80f, 235f, 0)
        projection.resize(320, 235)
        projection.resize(320, 470)
        touchEvent(MotionEvent.ACTION_UP, 80f, 235f, 50)
        idle()
        assertTrue(shadowOf(service).gesturesDispatched.isEmpty())

        tap(80f, 235f)
        idle()
        val start = shadowOf(service).gesturesDispatched.single()
        val bounds = RectF()
        start.description().getStroke(0).path.computeBounds(bounds, true)
        touchEvent(MotionEvent.ACTION_DOWN, bounds.left, bounds.top, 100, KeyCharacterMap.VIRTUAL_KEYBOARD)
        touch.state(TouchInteractionController.STATE_DELEGATING)
        assertEquals(1, touch.delegations)

        projection.resize(320, 235)
        start.callback().onCompleted(start.description())
        assertEquals(1, shadowOf(service).gesturesDispatched.size)
    }

    @Test
    @Config(sdk = [34, 36])
    fun touchReplayResumesOnlyAfterTheNewPreviewHasAFrame() = withProjection { _, projection ->
        projection.resize(320, 470)
        projection.setVisibility(true)
        val oldPreview = texture
        setScreenSize(470, 320)
        projection.resize(470, 320)
        assertNotSame(oldPreview, overlay.texture)
        layoutOverlay(width = 470, height = 320)
        texture = overlay.texture
        val output = SurfaceTexture(false)
        try {
            texture.setSurfaceTextureForTest(output)
            texture.surfaceTextureListener!!.onSurfaceTextureAvailable(output, texture.width, texture.height)
            tap(80f, 180f)
            idle()
            assertTrue(shadowOf(service).gesturesDispatched.isEmpty())

            markFrameReady(output)
            tap(80f, 180f)
            idle()
            val replay = acknowledgeReplay()
            val bounds = RectF()
            replay.description().getStroke(0).path.computeBounds(bounds, true)
            assertEquals(390f, bounds.left, 0.01f)
            assertEquals(180f, bounds.top, 0.01f)
            finish(replay)
        } finally {
            output.release()
        }
    }

    @Test
    fun displayRotationDropsGestureBeforeTheProjectionCallback() {
        tap()
        shadowOf(texture.display).setRotation(Surface.ROTATION_180)
        idle()
        assertTrue(shadowOf(service).gesturesDispatched.isEmpty())
    }

    @Test
    fun replayCannotEndUntilAndroidAcknowledgesDelegation() {
        tap()
        idle()
        val start = shadowOf(service).gesturesDispatched.single()
        assertTrue(start.description().getStroke(0).willContinue())
        start.callback().onCompleted(start.description())
        idle()
        assertEquals(1, shadowOf(service).gesturesDispatched.size)
        touchEvent(MotionEvent.ACTION_DOWN, 80f, 180f, 100, KeyCharacterMap.VIRTUAL_KEYBOARD)
        idle()
        assertEquals(1, touch.delegations)
        assertEquals(1, shadowOf(service).gesturesDispatched.size)
        touch.state(TouchInteractionController.STATE_DELEGATING)
        assertEquals(2, shadowOf(service).gesturesDispatched.size)
        assertFalse(shadowOf(service).gesturesDispatched.last().description()
            .getStroke(0).willContinue())
    }

    @Test
    fun delegationBeforeBootstrapCompletionAlsoWaitsForBothAcknowledgements() {
        tap()
        idle()
        val start = shadowOf(service).gesturesDispatched.single()
        touchEvent(MotionEvent.ACTION_DOWN, 80f, 180f, 100, KeyCharacterMap.VIRTUAL_KEYBOARD)
        touch.state(TouchInteractionController.STATE_DELEGATING)
        assertEquals(1, shadowOf(service).gesturesDispatched.size)
        start.callback().onCompleted(start.description())
        assertEquals(2, shadowOf(service).gesturesDispatched.size)
    }

    @Test
    fun onlyTheVisibleCloseButtonClosesForEveryCornerAndTransform() {
        for (corner in CloseButtonPosition.entries) {
            for (flip in listOf(false, true)) {
                for (rotate in listOf(false, true)) {
                    UserSettings.closeButtonPosition.value = corner
                    showMirror()
                    overlay.layoutDirection = View.LAYOUT_DIRECTION_RTL
                    layoutOverlay()
                    texture.setTransform(MirrorUtils.imageTransform(
                        320, 470, 0, 0, 0, 0, flip, rotate
                    ))
                    val close = (0 until overlay.childCount).map { overlay.getChildAt(it) }
                        .filterIsInstance<ImageButton>().single()
                    val location = IntArray(2)
                    close.getLocationOnScreen(location)
                    val horizontal = corner.gravity and Gravity.HORIZONTAL_GRAVITY_MASK
                    val vertical = corner.gravity and Gravity.VERTICAL_GRAVITY_MASK
                    assertEquals(if (horizontal == Gravity.RIGHT) 160 else 40, close.left)
                    assertEquals(if (vertical == Gravity.TOP) 90 else 310, close.top)
                    val before = closeCount
                    tap(location[0] + close.width / 2f, location[1] + close.height / 2f)
                    assertEquals(before + 1, closeCount)
                    assertTrue(shadowOf(service).gesturesDispatched.isEmpty())
                }
            }
        }
    }

    @Test
    fun virtualUserInputCanCloseTheVisibleButton() {
        tap(220f, 130f, deviceId = KeyCharacterMap.VIRTUAL_KEYBOARD)
        idle()
        assertEquals(1, closeCount)
        assertEquals(0, touch.delegations)
        assertTrue(shadowOf(service).gesturesDispatched.isEmpty())
    }

    @Test
    fun virtualUserInputFollowsEveryFlipAndRotationCombination() {
        for (flip in listOf(false, true)) {
            for (rotate in listOf(false, true)) {
                texture.setTransform(MirrorUtils.imageTransform(
                    320, 470, 0, 0, 0, 0, flip, rotate
                ))
                tap(80f, 250f, deviceId = KeyCharacterMap.VIRTUAL_KEYBOARD)
                idle()
                assertEquals(0, closeCount)
                val replay = acknowledgeReplay()
                val bounds = RectF()
                replay.description().getStroke(0).path.computeBounds(bounds, true)
                assertEquals(if (flip xor rotate) 240f else 80f, bounds.left, 0.01f)
                assertEquals(if (rotate) 220f else 250f, bounds.top, 0.01f)
                finish(replay)
            }
        }
    }

    @Test
    fun onlyTheExpectedInjectedDownBypassesMappingAndCloseHandling() {
        texture.setTransform(MirrorUtils.imageTransform(
            320, 470, 0, 0, 0, 0, flip = true, rotate = false
        ))
        tap(80f, 130f)
        idle()
        val start = shadowOf(service).gesturesDispatched.single()
        touchEvent(MotionEvent.ACTION_DOWN, 240f, 130f, 100, KeyCharacterMap.VIRTUAL_KEYBOARD)
        assertEquals(1, touch.delegations)
        assertEquals(0, closeCount)
        assertEquals(1, shadowOf(service).gesturesDispatched.size)
        start.callback().onCompleted(start.description())
        touch.state(TouchInteractionController.STATE_DELEGATING)
        assertEquals(2, shadowOf(service).gesturesDispatched.size)
    }

    @Test
    fun physicalTouchesDuringHandoffRemainInterceptedAndInvalidateOldCallbacks() {
        texture.setTransform(MirrorUtils.imageTransform(
            320, 470, 0, 0, 0, 0, flip = true, rotate = false
        ))
        tap(80f, 180f)
        idle()
        val first = shadowOf(service).gesturesDispatched.single()
        touch.state(TouchInteractionController.STATE_CLEAR)
        touchEvent(MotionEvent.ACTION_DOWN, 240f, 250f, 60)
        first.callback().onCompleted(first.description())
        touchEvent(MotionEvent.ACTION_UP, 240f, 250f, 120)
        idle()
        assertEquals(0, touch.delegations)
        assertEquals(2, shadowOf(service).gesturesDispatched.size)
        val second = shadowOf(service).gesturesDispatched.last()
        val bounds = RectF()
        second.description().getStroke(0).path.computeBounds(bounds, true)
        assertEquals(80f, bounds.left, 0.01f)
        assertEquals(250f, bounds.top, 0.01f)
        assertEquals(listOf(overlay), windows.views)
    }

    @Test
    fun rapidTapsAreQueuedAndEachReplayedOnceAtItsMappedPosition() {
        texture.setTransform(MirrorUtils.imageTransform(
            320, 470, 0, 0, 0, 0, flip = true, rotate = false
        ))
        tap(80f, 180f)
        touchEvent(MotionEvent.ACTION_DOWN, 240f, 250f, 60)
        idle()
        assertTrue(shadowOf(service).gesturesDispatched.isEmpty())
        touchEvent(MotionEvent.ACTION_UP, 240f, 250f, 110)
        idle()
        val first = acknowledgeReplay()
        val firstBounds = RectF()
        first.description().getStroke(0).path.computeBounds(firstBounds, true)
        assertEquals(240f, firstBounds.left, 0.01f)
        finish(first)
        val second = acknowledgeReplay()
        val secondBounds = RectF()
        second.description().getStroke(0).path.computeBounds(secondBounds, true)
        assertEquals(80f, secondBounds.left, 0.01f)
        finish(second)
        assertEquals(4, shadowOf(service).gesturesDispatched.size)
        assertEquals(listOf(overlay), windows.views)
    }

    @Test
    fun dragFromCloseDoesNotCloseOrReplay() {
        touchEvent(MotionEvent.ACTION_DOWN, 220f, 130f, 0)
        touchEvent(MotionEvent.ACTION_MOVE, 80f, 180f, 20)
        touchEvent(MotionEvent.ACTION_UP, 220f, 130f, 50)
        idle()
        assertEquals(0, closeCount)
        assertTrue(shadowOf(service).gesturesDispatched.isEmpty())
    }

    @Test
    fun changingTheTouchModePreferenceDoesNotChangeAnActiveRemappedSession() {
        UserSettings.touchMode.value = TouchMode.BLOCKED
        tap()
        idle()
        finish(acknowledgeReplay())
        assertEquals(2, shadowOf(service).gesturesDispatched.size)
        tap(220f, 130f)
        assertEquals(1, closeCount)
        assertEquals(2, shadowOf(service).gesturesDispatched.size)
    }

    @Test
    fun tapsLongPressesAndSwipesKeepTheirTimingAndPathsAfterHandoff() {
        UserSettings.tapDuration.value = 75
        tap()
        idle()
        val tap = acknowledgeReplay()
        assertEquals(75L, tap.description().getStroke(0).duration)
        finish(tap)
        touchEvent(MotionEvent.ACTION_DOWN, 80f, 180f, 100)
        touchEvent(MotionEvent.ACTION_UP, 80f, 180f, 900)
        idle()
        val longPress = acknowledgeReplay()
        assertEquals(800L, longPress.description().getStroke(0).duration)
        finish(longPress)
        touchEvent(MotionEvent.ACTION_DOWN, 40f, 200f, 1000)
        touchEvent(MotionEvent.ACTION_MOVE, 120f, 240f, 1100)
        touchEvent(MotionEvent.ACTION_UP, 200f, 280f, 1300)
        idle()
        val swipe = acknowledgeReplay().description().getStroke(0)
        val bounds = RectF()
        swipe.path.computeBounds(bounds, true)
        assertEquals(40f, bounds.left, 0.01f)
        assertEquals(200f, bounds.right, 0.01f)
        assertEquals(200f, bounds.top, 0.01f)
        assertEquals(280f, bounds.bottom, 0.01f)
        assertEquals(300L, swipe.duration)
    }

    @Test
    fun reusedPointerIdsPreserveAllMultitouchStrokes() {
        multiTouch(MotionEvent.ACTION_DOWN, 0, listOf(0 to 80f))
        multiTouch(MotionEvent.ACTION_POINTER_DOWN or (1 shl 8), 20,
            listOf(0 to 80f, 1 to 160f))
        multiTouch(MotionEvent.ACTION_POINTER_UP or (1 shl 8), 60,
            listOf(0 to 80f, 1 to 160f))
        multiTouch(MotionEvent.ACTION_POINTER_DOWN or (1 shl 8), 100,
            listOf(0 to 80f, 1 to 240f))
        multiTouch(MotionEvent.ACTION_POINTER_UP or (1 shl 8), 140,
            listOf(0 to 80f, 1 to 240f))
        multiTouch(MotionEvent.ACTION_UP, 200, listOf(0 to 80f))
        idle()
        val gesture = acknowledgeReplay().description()
        assertEquals(3, gesture.strokeCount)
        assertEquals(200L, gesture.getStroke(0).duration)
        assertEquals(20L, gesture.getStroke(1).startTime)
        assertEquals(40L, gesture.getStroke(1).duration)
        assertEquals(100L, gesture.getStroke(2).startTime)
        assertEquals(40L, gesture.getStroke(2).duration)
    }

    @Test
    fun handoffTimeoutStopsInsteadOfLeakingTouchesOrGuessingReadiness() {
        tap()
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1500))
        assertTrue(windows.views.isEmpty())
        assertEquals(0, service.serviceInfo.flags and
            AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)
        assertEquals(1, shadowOf(service).gesturesDispatched.size)
    }

    @Test
    fun rejectedReplayStopsInsteadOfFallingBackToUntransformedInput() {
        shadowOf(service).setCanDispatchGestures(false)
        tap()
        idle()
        assertTrue(windows.views.isEmpty())
        assertEquals(0, service.serviceInfo.flags and
            AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)
    }

    @Test
    fun stopDropsPendingReplayAndLateCallbacksWithoutReattachingWindows() {
        tap()
        idle()
        val start = shadowOf(service).gesturesDispatched.single()
        service.hideMirror()
        start.callback().onCompleted(start.description())
        idle()
        assertTrue(windows.views.isEmpty())
        assertEquals(1, shadowOf(service).gesturesDispatched.size)
        assertTrue(touch.callback == null)
    }

    @Test
    fun waitingForAFrameLeavesInputAloneAndHidingThePreviewDelegatesTouches() {
        service.hideMirror()
        val pending = MirrorOverlayView(service, TouchMode.REMAPPED, {})
        assertTrue(service.showMirror(pending) { screenSize })
        assertEquals(0f, (pending.layoutParams as WindowManager.LayoutParams).alpha, 0f)
        assertNull(touch.callback)
        assertEquals(0, service.serviceInfo.flags and
            AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)

        service.setPreviewReady(true)
        assertEquals(1f, (pending.layoutParams as WindowManager.LayoutParams).alpha, 0f)
        assertTrue(service.serviceInfo.flags and
            AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE != 0)
        layoutOverlay(pending)
        service.setPreviewReady(false)
        tap()
        assertEquals(0f, (pending.layoutParams as WindowManager.LayoutParams).alpha, 0f)
        assertEquals(1, touch.delegations)
        assertTrue(shadowOf(service).gesturesDispatched.isEmpty())
        service.hideMirror()
        assertEquals(0, service.serviceInfo.flags and
            AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)
        assertTrue(touch.callback == null)
    }

    @Test
    fun releasingInputCannotLeaveAnOpaqueMirrorWithUntransformedTouches() {
        service.hideMirror()
        assertTrue(windows.views.isEmpty())
        assertTrue(touch.callback == null)
        assertEquals(0, service.serviceInfo.flags and
            AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)
    }

    @Test
    fun manifestDeclaresEventsRequiredForAndroidToEnableTouchInterception() {
        val info = manifestServiceInfo()
        assertTrue(info.eventTypes and AccessibilityEvent.TYPE_TOUCH_INTERACTION_START != 0)
        assertTrue(info.eventTypes and AccessibilityEvent.TYPE_TOUCH_INTERACTION_END != 0)
        assertTrue(info.capabilities and
            AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_TOUCH_EXPLORATION != 0)
        assertEquals(0, info.capabilities and
            AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT)
    }

    @Test
    fun preparationRepairsAnOldEmptyEventMaskAndRestoresItAfterStopping() {
        service.hideMirror()
        val info = manifestServiceInfo().apply { eventTypes = 0 }
        service.serviceInfo = info
        showMirror()
        assertTrue(service.serviceInfo.eventTypes != 0)
        service.hideMirror()
        assertEquals(0, service.serviceInfo.eventTypes)
    }

    @Test
    fun previewStaysHiddenUntilAndroidEnablesTouchExploration() {
        service.hideMirror()
        setTouchExplorationEnabled(false)
        val pending = MirrorOverlayView(service, TouchMode.REMAPPED, {})
        assertTrue(service.showMirror(pending) { screenSize })
        service.setPreviewReady(true)
        val params = pending.layoutParams as WindowManager.LayoutParams
        assertEquals(0f, params.alpha, 0f)

        setTouchExplorationEnabled(true)
        explorationListener().onTouchExplorationStateChanged(true)
        assertEquals(1f, params.alpha, 0f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(listOf(pending), windows.views)
    }

    @Test
    fun missingTouchExplorationAcknowledgementRemovesThePendingOverlay() {
        service.hideMirror()
        UserSettings.keepScreenOn.value = true
        setTouchExplorationEnabled(false)
        val pending = MirrorOverlayView(service, TouchMode.REMAPPED, {})
        assertTrue(service.showMirror(pending) { screenSize })
        service.setPreviewReady(true)
        assertEquals(0f, (pending.layoutParams as WindowManager.LayoutParams).alpha, 0f)
        assertTrue((pending.layoutParams as WindowManager.LayoutParams).flags and
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1500))
        assertTrue(windows.views.isEmpty())
        assertTrue(touch.callback == null)
        assertEquals(0, service.serviceInfo.flags and
            AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)
    }

    @Test
    @Config(sdk = [34, 36])
    fun keepScreenOnFollowsAccessibilityOverlayLifetime() {
        service.hideMirror()
        UserSettings.keepScreenOn.value = true
        showMirror()
        val params = overlay.layoutParams as WindowManager.LayoutParams
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        assertTrue(params.flags and flag != 0)

        service.setPreviewReady(false)
        assertTrue(params.flags and flag != 0)
        overlay.replacePreview()
        service.setPreviewReady(true)
        assertTrue(params.flags and flag != 0)

        service.hideMirror()
        assertTrue(windows.views.isEmpty())
        assertNull(touch.callback)

        UserSettings.keepScreenOn.value = false
        showMirror()
        assertEquals(0, (overlay.layoutParams as WindowManager.LayoutParams).flags and flag)
    }

    @Test
    fun lossOfTouchInterceptionRemovesTheOpaqueMirror() {
        explorationListener().onTouchExplorationStateChanged(false)
        assertTrue(windows.views.isEmpty())
        assertTrue(touch.callback == null)
    }

    @Test
    fun oldServiceCapabilitiesCannotStartAnUntouchableMirror() {
        service.hideMirror()
        service.serviceInfo = AccessibilityServiceInfo()
        assertTrue(service.showMirror(MirrorOverlayView(service, TouchMode.REMAPPED, {})) { screenSize })
        service.setPreviewReady(true)
        assertTrue(windows.views.isEmpty())
    }

    @Test
    fun missingAccessibilityStopsBothAccessibilityHostedModesBeforeCapture() {
        service.hideMirror()
        assertTrue(MirrorInputService.connected == null)
        for (mode in listOf(TouchMode.REMAPPED, TouchMode.PASSTHROUGH)) {
            UserSettings.touchMode.value = mode
            val mirrorController = Robolectric.buildService(MirrorService::class.java).create()
            val mirrorService = mirrorController.get()
            try {
                mirrorService.onStartCommand(startIntent(mirrorService), 0, 1)
                assertTrue(shadowOf(mirrorService).isStoppedBySelf)
                assertTrue(projectionManager(mirrorService).projections.isEmpty())
                assertTrue(windows.views.isEmpty())
            } finally {
                mirrorController.destroy()
            }
        }
    }

    @Test
    fun rejectedProjectionNeverEnablesTouchInterception() {
        service.hideMirror()
        ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
        val mirrorController = Robolectric.buildService(MirrorService::class.java).create()
        val mirror = mirrorController.get()
        try {
            val intent = startIntent(mirror).putExtra(
                MirrorService.EXTRA_RESULT_CODE, Activity.RESULT_CANCELED
            )
            mirror.onStartCommand(intent, 0, 1)
            assertTrue(shadowOf(mirror).isStoppedBySelf)
            assertTrue(windows.views.isEmpty())
            assertNull(touch.callback)
            assertEquals(0, service.serviceInfo.flags and
                AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)
        } finally {
            mirrorController.destroy()
        }
    }

    @Test
    fun mirrorWithoutAPreviewStopsWithoutEnablingTouchInterception() {
        service.hideMirror()
        UserSettings.keepScreenOn.value = true
        ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
        val mirrorController = Robolectric.buildService(MirrorService::class.java).create()
        val mirror = mirrorController.get()
        try {
            mirror.onStartCommand(startIntent(mirror), 0, 1)
            val window = windows.views.filterIsInstance<MirrorOverlayView>().single()
            assertEquals(0f, (window.layoutParams as WindowManager.LayoutParams).alpha, 0f)
            assertTrue((window.layoutParams as WindowManager.LayoutParams).flags and
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
            assertNull(touch.callback)
            val startingPreview = window.texture
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
            assertFalse(shadowOf(mirror).isStoppedBySelf)
            assertNotSame(startingPreview, window.texture)
            assertNull(touch.callback)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
            assertTrue(shadowOf(mirror).isStoppedBySelf)
            assertTrue(windows.views.isEmpty())
        } finally {
            mirrorController.destroy()
        }
        assertTrue(windows.views.isEmpty())
        assertNull(touch.callback)
        assertEquals(0, service.serviceInfo.flags and
            AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)
    }

    @Test
    fun viewOnlyModeStaysOpaqueAndBlocksTheHiddenAppWithoutAccessibility() {
        service.hideMirror()
        assertTrue(MirrorInputService.connected == null)
        UserSettings.touchMode.value = TouchMode.BLOCKED
        ShadowSettings.setCanDrawOverlays(true)
        val mirrorController = Robolectric.buildService(MirrorService::class.java).create()
        val mirrorService = mirrorController.get()
        val mirrorWindows: ShadowWindowManagerImpl = Shadow.extract(
            mirrorService.getSystemService(WindowManager::class.java)
        )
        val manager = projectionManager(mirrorService)
        val output = SurfaceTexture(false)
        try {
            mirrorService.onStartCommand(startIntent(mirrorService), 0, 1)
            assertFalse(shadowOf(mirrorService).isStoppedBySelf)
            assertEquals(1, manager.projections.size)
            val viewOnly = mirrorWindows.views.filterIsInstance<MirrorOverlayView>().single()
            layoutOverlay(viewOnly)
            viewOnly.texture.setSurfaceTextureForTest(output)
            viewOnly.texture.surfaceTextureListener!!.onSurfaceTextureAvailable(
                output, viewOnly.texture.width, viewOnly.texture.height
            )
            markFrameReady(output)
            val params = viewOnly.layoutParams as WindowManager.LayoutParams
            assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, params.type)
            assertEquals(PixelFormat.TRANSLUCENT, params.format)
            assertEquals(1f, params.alpha, 0f)
            assertEquals(0, params.fitInsetsTypes)
            assertEquals(Color.BLACK, (viewOnly.background as ColorDrawable).color)
            assertEquals(0, params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 80f, 180f, 0)
            try {
                assertTrue(viewOnly.dispatchTouchEvent(event))
            } finally {
                event.recycle()
            }
            assertFalse(shadowOf(mirrorService).isStoppedBySelf)
            assertTrue(shadowOf(service).gesturesDispatched.isEmpty())
        } finally {
            mirrorController.destroy()
            output.release()
        }
        assertEquals(1, manager.projections.single().stopCount)
        assertTrue(mirrorWindows.views.isEmpty())
        assertTrue(windows.views.isEmpty())
    }

    private fun projectionManager(context: Context): MirrorServiceTest.ProjectionManagerShadow =
        Shadow.extract(context.getSystemService(MediaProjectionManager::class.java))

    // The Java setter is public, but the shadow's synthetic property has a protected getter.
    @Suppress("UsePropertyAccessSyntax")
    private fun setTouchExplorationEnabled(enabled: Boolean) {
        shadowOf(service.getSystemService(AccessibilityManager::class.java))
            .setTouchExplorationEnabled(enabled)
    }

    private fun explorationListener(): AccessibilityManager.TouchExplorationStateChangeListener =
        ReflectionHelpers.getField(service, "explorationListener")

    private fun startIntent(context: Context) = Intent().apply {
        action = MirrorService.ACTION_START_OVERLAY
        putExtra(MirrorService.EXTRA_RESULT_CODE, Activity.RESULT_OK)
        putExtra(MirrorService.EXTRA_RESULT_INTENT, Intent())
        setClass(context, MirrorService::class.java)
    }

    private fun manifestServiceInfo(): AccessibilityServiceInfo {
        val resolveInfo = ResolveInfo().apply {
            serviceInfo = service.packageManager.getServiceInfo(
                ComponentName(service, MirrorInputService::class.java),
                PackageManager.ComponentInfoFlags.of(PackageManager.GET_META_DATA.toLong())
            )
        }
        return ReflectionHelpers.callConstructor(
            AccessibilityServiceInfo::class.java,
            ClassParameter.from(ResolveInfo::class.java, resolveInfo),
            ClassParameter.from(Context::class.java, service)
        )
    }

    private fun showMirror(mode: TouchMode = TouchMode.REMAPPED, ready: Boolean = true) {
        val view = MirrorOverlayView(
            service,
            touchMode = mode,
            onClose = { closeCount++ },
            onPreviewChanged = { service.invalidateTouchTarget() },
            displayMetrics = {
                WindowMetrics(Rect(0, 0, screenSize.width, screenSize.height), displayInsets, 1f)
            }
        )
        assertTrue(service.showMirror(view) { screenSize })
        if (ready) service.setPreviewReady(true)
        idle()
        overlay = windows.views.filterIsInstance<MirrorOverlayView>().single()
        texture = overlay.texture
        layoutOverlay()
        if (mode == TouchMode.PASSTHROUGH) overlay.viewTreeObserver.dispatchOnPreDraw()
    }

    private fun setScreenSize(width: Int, height: Int) {
        screenSize = Size(width, height)
        val display = service.getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY)
        shadowOf(display).apply {
            setWidth(width)
            setHeight(height)
            setRealWidth(width)
            setRealHeight(height)
        }
        setMaximumBounds(Rect(0, 0, width, height))
    }

    private fun setMaximumBounds(bounds: Rect) {
        // Window metrics use the context's window configuration rather than ShadowDisplay.
        val configuration = ReflectionHelpers.getField<Any>(
            service.resources.configuration, "windowConfiguration"
        )
        ReflectionHelpers.callInstanceMethod<Unit>(
            configuration, "setMaxBounds", ClassParameter.from(Rect::class.java, bounds)
        )
        assertEquals(bounds, service.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds)
    }

    private fun replayTarget(capture: Size): MirrorTouchSession.Target? =
        ReflectionHelpers.callInstanceMethod(
            service, "fullScreenTarget",
            ClassParameter.from(TextureView::class.java, texture),
            ClassParameter.from(Size::class.java, capture)
        )

    private fun withProjection(run: (MirrorService, MirrorServiceTest.ProjectionShadow) -> Unit) {
        service.hideMirror()
        ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
        val mirrorController = Robolectric.buildService(MirrorService::class.java).create()
        val mirror = mirrorController.get()
        val manager = projectionManager(mirror)
        val previousProjections = manager.projections.size
        val output = SurfaceTexture(false)
        try {
            mirror.onStartCommand(startIntent(mirror), 0, 1)
            assertFalse(shadowOf(mirror).isStoppedBySelf)
            overlay = windows.views.filterIsInstance<MirrorOverlayView>().single()
            layoutOverlay()
            texture = overlay.getChildAt(0) as TextureView
            texture.setSurfaceTextureForTest(output)
            texture.surfaceTextureListener!!.onSurfaceTextureAvailable(output, texture.width, texture.height)
            markFrameReady(output)
            assertEquals(previousProjections + 1, manager.projections.size)
            val projection = manager.projections.last()
            assertEquals(1, projection.displays.size)
            run(mirror, projection)
        } finally {
            mirrorController.destroy()
            output.release()
        }
    }

    private fun markFrameReady(output: SurfaceTexture) {
        val buffer: MirrorCaptureSessionTest.BufferSizeShadow = Shadow.extract(output)
        buffer.frameTimestamp = 1L
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
    }

    private fun layoutOverlay(
        view: MirrorOverlayView = overlay,
        width: Int = 320,
        height: Int = 470,
        left: Int = 0
    ) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(left, 0, left + width, height)
    }

    private fun acknowledgeReplay(): GestureDispatch {
        val start = shadowOf(service).gesturesDispatched.last()
        val bounds = RectF()
        start.description().getStroke(0).path.computeBounds(bounds, true)
        touchEvent(MotionEvent.ACTION_DOWN, bounds.left, bounds.top, 100,
            KeyCharacterMap.VIRTUAL_KEYBOARD)
        start.callback().onCompleted(start.description())
        touch.state(TouchInteractionController.STATE_DELEGATING)
        return shadowOf(service).gesturesDispatched.last()
    }

    private fun finish(replay: GestureDispatch) {
        replay.callback().onCompleted(replay.description())
        touch.state(TouchInteractionController.STATE_CLEAR)
        idle()
    }

    private fun tap(x: Float = 80f, y: Float = 180f, deviceId: Int = 0) {
        touchEvent(MotionEvent.ACTION_DOWN, x, y, 0, deviceId)
        touchEvent(MotionEvent.ACTION_UP, x, y, 50, deviceId)
    }

    private fun touchEvent(action: Int, x: Float, y: Float, time: Long, deviceId: Int = 0) {
        if (action == MotionEvent.ACTION_DOWN) {
            touch.state(TouchInteractionController.STATE_TOUCH_INTERACTING)
        }
        val event = MotionEvent.obtain(
            0, time, action, x, y, 1f, 1f, 0, 1f, 1f, deviceId, 0
        )
        touch.callback?.onMotionEvent(event)
        event.recycle()
    }

    private fun multiTouch(action: Int, time: Long, pointers: List<Pair<Int, Float>>) {
        if (action == MotionEvent.ACTION_DOWN) {
            touch.state(TouchInteractionController.STATE_TOUCH_INTERACTING)
        }
        val properties = pointers.map { [id, _] ->
            MotionEvent.PointerProperties().apply {
                this.id = id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }.toTypedArray()
        val coordinates = pointers.map { [_, x] ->
            MotionEvent.PointerCoords().apply {
                this.x = x
                y = 250f
                pressure = 1f
                size = 1f
            }
        }.toTypedArray()
        val event = MotionEvent.obtain(
            0, time, action, pointers.size, properties, coordinates, 0, 0,
            1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        touch.callback?.onMotionEvent(event)
        event.recycle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Test the callback boundary. Android's real input pipeline still requires a device. */
    @Implements(TouchInteractionController::class)
    class TouchControllerShadow {
        var callback: TouchInteractionController.Callback? = null
        var delegations = 0
        var registrations = 0

        // Robolectric invokes these implementations through the matching Android APIs.
        @Suppress("unused")
        @Implementation
        fun registerCallback(
            executor: Executor?,
            callback: TouchInteractionController.Callback
        ) {
            registrations++
            this.callback = callback
        }

        @Suppress("unused")
        @Implementation
        fun unregisterCallback(callback: TouchInteractionController.Callback): Boolean {
            if (this.callback !== callback) return false
            this.callback = null
            return true
        }

        @Suppress("unused")
        @Implementation
        fun requestDelegating() {
            delegations++
        }

        fun state(state: Int) = callback?.onStateChanged(state)
    }

    @Implements(AccessibilityService::class)
    class InputServiceShadow : ShadowAccessibilityService() {
        private var info = AccessibilityServiceInfo()

        // Robolectric invokes these implementations through the matching Android APIs.
        @Suppress("unused")
        @Implementation
        fun getServiceInfo(): AccessibilityServiceInfo = info

        @Suppress("unused")
        @Implementation
        fun setServiceInfo(info: AccessibilityServiceInfo) {
            this.info = info
        }
    }
}
