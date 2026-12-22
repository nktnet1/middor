package org.nktnet.middor.services

import android.app.Activity
import android.content.Intent
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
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
import org.nktnet.middor.config.TouchMode
import org.nktnet.middor.config.UserSettings
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowSurface
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.time.Duration

/** Exercises the actual foreground service, overlay and projection callback wiring. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@Config(sdk = [34, 36], shadows = [
    MirrorServiceTest.ProjectionManagerShadow::class,
    MirrorServiceTest.ProjectionShadow::class,
    MirrorCaptureSessionTest.BufferSizeShadow::class
])
class MirrorServiceTest {
    private val controller = Robolectric.buildService(MirrorService::class.java)
    private lateinit var service: MirrorService
    private lateinit var windows: ShadowWindowManagerImpl
    private lateinit var manager: ProjectionManagerShadow
    private val textures = mutableSetOf<SurfaceTexture>()
    private var previousTouchMode = TouchMode.REMAPPED
    private var previousRemoveSystemBars = false
    private var previousKeepScreenOn = false

    @Before
    fun setUp() {
        previousTouchMode = UserSettings.touchMode.value
        previousRemoveSystemBars = UserSettings.removeSystemBars.value
        previousKeepScreenOn = UserSettings.keepScreenOn.value
        UserSettings.keepScreenOn.value = false
        UserSettings.touchMode.value = TouchMode.BLOCKED
        UserSettings.removeSystemBars.value = false
        ShadowSettings.setCanDrawOverlays(true)
        service = controller.create().get()
        windows = Shadow.extract(service.getSystemService(WindowManager::class.java))
        manager = Shadow.extract(service.getSystemService(MediaProjectionManager::class.java))
    }

    @After
    fun tearDown() {
        try {
            controller.destroy()
            textures.forEach { it.release() }
        } finally {
            UserSettings.touchMode.value = previousTouchMode
            UserSettings.removeSystemBars.value = previousRemoveSystemBars
            UserSettings.keepScreenOn.value = previousKeepScreenOn
        }
    }

    @Test
    fun initialCaptureSizeCorrectionKeepsTheStartingSurfaceAttached() {
        val projection = start()
        val texture = available(400, 800)
        val display = projection.displays.single()
        val surface = display.surface
        assertOutput(display, 400, 800)
        assertPreviewFills(400, 800)

        // Android reports the selected window's dimensions as capture begins.
        projection.resize(400, 760)
        assertOutput(display, 400, 760)
        assertSame(texture, textureView().surfaceTexture)
        assertSame(surface, display.surface)
        assertPreviewFills(400, 800)
        assertFalse(shadowOf(service).isStoppedBySelf)

        projection.resize(400, 800)
        assertOutput(display, 400, 800)
        assertSame(surface, display.surface)
        assertPreviewFills(400, 800)
    }

    @Test
    fun portraitLockedOverlayFollowsCapturedAppRotationWithoutAnotherProjection() {
        val projection = start()
        val original = available(400, 800)
        val display = projection.displays.single()
        val firstSurface = display.surface

        projection.resize(800, 400)
        assertNull(display.surface)
        val rotated = available(400, 800)
        assertOutput(display, 800, 400)
        assertNotSame(original, rotated)
        assertFalse(firstSurface.isValid)
        assertPreviewFills(400, 800)
        // A portrait-locked overlay does not have to rotate with the captured app.
        layout(400, 800)
        assertOutput(display, 800, 400)
        projection.resize(400, 800)
        available(400, 800)
        assertOutput(display, 400, 800)
        assertPreviewFills(400, 800)
        projection.resize(800, 400)
        available(400, 800)
        assertOutput(display, 800, 400)
        assertPreviewFills(400, 800)
        assertEquals(1, manager.projections.size)
        assertEquals(1, projection.displays.size)
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun rotationInEitherCallbackOrderAttachesTheNewSurfaceToTheSameDisplay() {
        val projection = start()
        projection.resize(800, 400)
        available(800, 400)
        val display = projection.displays.single()
        assertOutput(display, 800, 400)
        projection.resize(400, 800)
        available(380, 760)
        val beforeLayout = display.surface
        layout(380, 760)
        assertSame(beforeLayout, display.surface)
        assertOutput(display, 400, 800)
        assertPreviewFills(380, 760)
        layout(780, 360)
        projection.resize(800, 400)
        assertNull(display.surface)
        assertFalse(beforeLayout.isValid)
        available(780, 360)
        assertOutput(display, 800, 400)
        assertPreviewFills(780, 360)
        assertEquals(1, projection.displays.size)
    }

    @Test
    fun croppedOverlayReceivesInsetsForTheFullDisplay() {
        UserSettings.removeSystemBars.value = true
        start()
        val params = overlay().layoutParams as WindowManager.LayoutParams
        assertEquals(0, params.fitInsetsTypes)
        assertEquals(WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS, params.layoutInDisplayCutoutMode)
    }

    @Test
    fun destroyedTextureIsReplacedWithoutReusingTheCaptureToken() {
        val projection = start()
        val listener = listener()
        val original = available(400, 800)
        val display = projection.displays.single()
        val oldSurface = display.surface
        assertTrue(listener.onSurfaceTextureDestroyed(original))
        assertNull(display.surface)
        assertFalse(oldSurface.isValid)

        projection.resize(800, 400)
        available(400, 800)
        assertOutput(display, 800, 400)
        assertNotSame(oldSurface, display.surface)
        assertTrue(listener.onSurfaceTextureDestroyed(original))
        assertOutput(display, 800, 400)
        assertEquals(1, manager.projections.size)
        assertEquals(1, projection.displays.size)
    }

    @Test
    fun stopActionReleasesTheDisplayAndIgnoresLateCallbacks() {
        UserSettings.keepScreenOn.value = true
        val projection = start()
        assertKeepsScreenOn(true)
        val listener = listener()
        available(400, 800)
        val display = projection.displays.single()
        val displayId = display.display.displayId
        val surface = display.surface
        service.onStartCommand(Intent(MirrorService.ACTION_STOP_SERVICE), 0, 2)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(windows.views.isEmpty())
        assertFalse(surface.isValid)
        assertNull(service.getSystemService(DisplayManager::class.java).getDisplay(displayId))
        assertEquals(1, projection.stopCount)
        projection.resize(800, 400)
        listener.onSurfaceTextureAvailable(texture(), 800, 400)
        assertEquals(1, projection.displays.size)
    }

    @Test
    fun staleProjectionStopDoesNotStopAReplacementSession() {
        val first = start()
        available(400, 800)
        val previousSurface = first.displays.single().surface
        val second = start()
        assertEquals(1, first.stopCount)
        assertFalse(previousSurface.isValid)
        available(800, 400)
        // stop() posts its callback to the main handler. It must not stop the new session.
        idle()
        assertFalse(shadowOf(service).isStoppedBySelf)
        assertOutput(second.displays.single(), 800, 400)
        second.notifyStop()
        idle()
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun deniedCaptureDoesNotCreateAnOverlayOrDisplay() {
        UserSettings.keepScreenOn.value = true
        service.onStartCommand(startIntent(Activity.RESULT_CANCELED), 0, 1)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(windows.views.isEmpty())
        assertTrue(manager.projections.isEmpty())
    }

    @Test
    fun blockedModeRequiresOverlayPermissionBeforeObtainingProjection() {
        ShadowSettings.setCanDrawOverlays(false)
        service.onStartCommand(startIntent(Activity.RESULT_OK), 0, 1)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(windows.views.isEmpty())
        assertTrue(manager.projections.isEmpty())
    }

    @Test
    fun viewOnlyOverlayLetsTouchesPassUntilEachOutputHasAFrame() {
        val projection = start()
        assertKeepsScreenOn(false)
        val initial = available(400, 800)
        val params = overlay().layoutParams as WindowManager.LayoutParams
        val notTouchable = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        assertEquals(0f, params.alpha, 0f)
        assertTrue(params.flags and notTouchable != 0)

        markFrameReady(initial)
        assertEquals(1f, params.alpha, 0f)
        assertEquals(0, params.flags and notTouchable)

        UserSettings.touchMode.value = TouchMode.REMAPPED
        projection.resize(800, 400)
        val replacement = available(800, 400)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        assertEquals(0f, params.alpha, 0f)
        assertTrue(params.flags and notTouchable != 0)

        markFrameReady(replacement)
        assertEquals(1f, params.alpha, 0f)
        assertEquals(0, params.flags and notTouchable)
        assertEquals(1, projection.displays.size)
        assertKeepsScreenOn(false)
    }

    @Test
    fun keepScreenOnSurvivesPreviewReplacementUntilAndroidStopsProjection() {
        UserSettings.keepScreenOn.value = true
        val projection = start()
        assertKeepsScreenOn(true)
        markFrameReady(available(400, 800))
        assertKeepsScreenOn(true)

        // Settings apply at the start of a session, not partway through recovery.
        UserSettings.keepScreenOn.value = false
        projection.resize(800, 400)
        val replacement = available(800, 400)
        assertKeepsScreenOn(true)
        markFrameReady(replacement)
        assertKeepsScreenOn(true)
        assertEquals(1, projection.displays.size)

        projection.notifyStop()
        idle()
        assertTrue(windows.views.isEmpty())
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun keepScreenOnWindowIsRemovedWhenPreviewFails() {
        UserSettings.keepScreenOn.value = true
        start()
        assertKeepsScreenOn(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertTrue(windows.views.isEmpty())
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun closeButtonStillStopsTheServiceAfterRotation() {
        val projection = start()
        available(400, 800)
        val window = overlay()
        val button = (0 until window.childCount).map(window::getChildAt)
            .filterIsInstance<ImageButton>().single()
        projection.resize(800, 400)
        markFrameReady(available(800, 400))
        assertOutput(projection.displays.single(), 800, 400)
        assertSame(window, overlay())
        assertSame(window, button.parent)
        assertTrue(button.performClick())
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(windows.views.isEmpty())
    }

    private fun assertKeepsScreenOn(expected: Boolean) {
        val params = overlay().layoutParams as WindowManager.LayoutParams
        assertEquals(expected, params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
    }

    private fun markFrameReady(texture: SurfaceTexture) {
        val buffer: MirrorCaptureSessionTest.BufferSizeShadow = Shadow.extract(texture)
        buffer.frameTimestamp = 1L
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
    }

    private fun start(): ProjectionShadow {
        val before = manager.projections.size
        assertEquals(android.app.Service.START_NOT_STICKY,
            service.onStartCommand(startIntent(Activity.RESULT_OK), 0, before + 1))
        assertEquals(before + 1, manager.projections.size)
        assertEquals(Looper.getMainLooper(), manager.projections.last().handler.looper)
        return manager.projections.last()
    }

    private fun startIntent(result: Int) = Intent(service, MirrorService::class.java).apply {
        action = MirrorService.ACTION_START_OVERLAY
        putExtra(MirrorService.EXTRA_RESULT_CODE, result)
        putExtra(MirrorService.EXTRA_RESULT_INTENT, Intent())
    }

    private fun listener() = textureView().surfaceTextureListener!!

    private fun overlay() = windows.views.filterIsInstance<MirrorOverlayView>().single()

    private fun textureView() = overlay().getChildAt(0) as TextureView

    private fun texture() = SurfaceTexture(false).also { textures.add(it) }

    private fun available(w: Int, h: Int) = texture().also {
        layout(w, h)
        textureView().setSurfaceTextureForTest(it)
        listener().onSurfaceTextureAvailable(it, w, h)
    }

    private fun layout(width: Int, height: Int) {
        val overlay = overlay()
        val params = overlay.layoutParams as WindowManager.LayoutParams
        params.width = width
        params.height = height
        service.getSystemService(WindowManager::class.java).updateViewLayout(overlay, params)
        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        overlay.layout(0, 0, width, height)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun assertPreviewFills(width: Int, height: Int) {
        val texture = textureView()
        val bounds = Rect(0, 0, width, height)
        val image = RectF(bounds)
        texture.getTransform(Matrix()).mapRect(image)
        assertEquals(RectF(bounds), image)
        assertEquals(bounds, texture.clipBounds)
        assertFalse(texture.isOpaque)
    }

    @Suppress("DEPRECATION")
    private fun assertOutput(display: VirtualDisplay, w: Int, h: Int) {
        val texture = textureView().surfaceTexture!!
        textures.add(texture)
        val buffer: MirrorCaptureSessionTest.BufferSizeShadow = Shadow.extract(texture)
        assertEquals(Size(w, h), buffer.size)
        val size = Point()
        display.display.getRealSize(size)
        assertEquals(Point(w, h), size)
        assertTrue(display.surface.isValid)
        val output: ShadowSurface = Shadow.extract(display.surface)
        assertSame(texture, output.surfaceTexture)
    }

    // MediaProjection permission and compositor IPC are not implemented by Robolectric.
    // Shadow only that boundary and let its real DisplayManager shadow manage the display.
    @Implements(MediaProjectionManager::class)
    class ProjectionManagerShadow {
        val projections = mutableListOf<ProjectionShadow>()

        // Robolectric invokes this protected method through the matching Android API.
        @Suppress("unused", "ProtectedInFinal")
        @Implementation
        protected fun getMediaProjection(resultCode: Int, data: Intent): MediaProjection? {
            if (resultCode != Activity.RESULT_OK) return null
            return Shadow.newInstanceOf(MediaProjection::class.java).also {
                projections.add(Shadow.extract(it))
            }
        }
    }

    @Implements(MediaProjection::class)
    class ProjectionShadow {
        val displays = mutableListOf<VirtualDisplay>()
        lateinit var handler: Handler
            private set
        private lateinit var callback: MediaProjection.Callback
        var stopCount = 0
            private set

        // Robolectric invokes these protected methods through the matching Android APIs.
        @Suppress("unused", "ProtectedInFinal")
        @Implementation
        protected fun registerCallback(callback: MediaProjection.Callback, handler: Handler) {
            this.callback = callback
            this.handler = handler
        }

        @Suppress("unused", "ProtectedInFinal")
        @Implementation
        protected fun createVirtualDisplay(name: String, width: Int, height: Int, density: Int,
                                           flags: Int, surface: Surface,
                                           callback: VirtualDisplay.Callback?,
                                           handler: Handler?): VirtualDisplay {
            check(displays.isEmpty()) { "A projection token may create only one virtual display" }
            check(flags == DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR)
            val manager = RuntimeEnvironment.getApplication().getSystemService(DisplayManager::class.java)
            return manager.createVirtualDisplay(name, width, height, density, surface, 0)
                .also { displays.add(it) }
        }

        @Suppress("unused", "ProtectedInFinal")
        @Implementation
        protected fun stop() {
            stopCount++
            notifyStop()
        }

        fun resize(w: Int, h: Int) {
            handler.post { callback.onCapturedContentResize(w, h) }
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun setVisibility(visible: Boolean) {
            handler.post { callback.onCapturedContentVisibilityChanged(visible) }
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun notifyStop() {
            handler.post { callback.onStop() }
        }
    }
}
