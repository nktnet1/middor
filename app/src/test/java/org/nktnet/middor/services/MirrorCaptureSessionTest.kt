package org.nktnet.middor.services

import android.graphics.Point
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSurface
import org.robolectric.shadows.ShadowSurfaceTexture

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@Config(sdk = [34, 36], shadows = [MirrorCaptureSessionTest.BufferSizeShadow::class])
class MirrorCaptureSessionTest {
    private val context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(DisplayManager::class.java)
    private var preview = TextureView(context)
    private var replacements = 0
    private val textures = mutableListOf<SurfaceTexture>()
    private val displays = mutableListOf<VirtualDisplay>()
    private val failures = mutableListOf<RuntimeException>()
    private var density = 320
    private val session = MirrorCaptureSession(
        densityDpi = { density },
        createDisplay = { w, h, dpi, surface ->
            manager.createVirtualDisplay("mirror", w, h, dpi, surface, 0)
                .also { displays.add(it) }
        },
        onGeometryChanged = { _, _ -> },
        replacePreview = {
            preview.surfaceTexture?.release()
            preview = TextureView(context)
            replacements++
        },
        onFailure = { failures.add(it) }
    )

    @After
    fun tearDown() {
        session.close()
        preview.surfaceTexture?.release()
        textures.forEach { it.release() }
    }

    @Test
    fun captureResizeBeforeLayoutAttachesAFreshSurfaceAfterEveryRotation() {
        val original = available(400, 800)
        val display = displays.single()
        assertSize(400, 800)
        val initial = display.surface

        session.onCapturedContentResize(400, 760)
        assertSize(400, 760)
        assertSame(initial, display.surface)
        assertSame(original, preview.surfaceTexture)

        session.onCapturedContentResize(800, 400)
        completeReplacement(400, 800)
        assertSize(800, 400)
        assertNotSame(original, preview.surfaceTexture)
        assertFalse(initial.isValid)
        val landscape = display.surface
        layout(780, 360)
        assertSize(800, 400)
        assertSame(landscape, display.surface)

        session.onCapturedContentResize(400, 800)
        completeReplacement(380, 760)
        assertSize(400, 800)
        session.onCapturedContentResize(800, 400)
        completeReplacement(780, 360)
        assertSize(800, 400)
        assertEquals(3, replacements)
        assertSame(display, displays.single())
    }

    @Test
    fun layoutBeforeCaptureResizeAndContentOnlyResizeUseLatestCaptureDimensions() {
        available(400, 800)
        session.onCapturedContentResize(400, 800)
        layout(800, 400)
        session.onCapturedContentResize(800, 400)
        completeReplacement(800, 400)
        assertSize(800, 400)

        // A captured app can rotate while the overlay has not changed size.
        session.onCapturedContentResize(400, 800)
        completeReplacement(800, 400)
        assertSize(400, 800)
        assertEquals(2, replacements)
        assertEquals(1, displays.size)
    }

    @Test
    fun earlyResizeAndSurfaceRecreationReuseTheSameDisplay() {
        session.onCapturedContentResize(800, 400)
        val first = available(400, 800)
        assertSize(800, 400)
        val display = displays.single()
        val oldSurface = display.surface

        assertTrue(session.onSurfaceTextureDestroyed(first))
        assertNull(display.surface)
        assertFalse(oldSurface.isValid)
        session.onCapturedContentResize(400, 800)

        available(800, 400)
        assertSize(400, 800)
        assertSame(display, displays.single())
        val current = display.surface
        // A late event from a destroyed texture must not detach or resize the new one.
        session.onSurfaceTextureSizeChanged(first, 800, 400)
        assertTrue(session.onSurfaceTextureDestroyed(first))
        assertSame(current, display.surface)
        assertTrue(current.isValid)
    }

    @Test
    fun initialLandscapeLayoutCanResizeBeforeTheFirstCaptureCallback() {
        available(800, 400)
        assertSize(800, 400)
        layout(400, 800)
        assertSize(400, 800)
        session.onCapturedContentResize(800, 400)
        completeReplacement(400, 800)
        assertSize(800, 400)
        assertEquals(1, displays.size)
    }

    @Test
    fun zeroSizedInitialLayoutWaitsForUsableDimensions() {
        val output = available(0, 0)
        assertTrue(displays.isEmpty())
        session.onCapturedContentResize(800, 400)
        assertSize(800, 400)
        val buffer: BufferSizeShadow = Shadow.extract(output)
        buffer.frameTimestamp = 1L
        advance(Duration.ofMillis(50))
        assertNull(session.activeCaptureSize)
        layout(800, 400)
        advance(Duration.ofMillis(50))
        assertEquals(Size(800, 400), session.activeCaptureSize)
    }

    @Test
    @Suppress("DEPRECATION")
    fun layoutRefreshesDisplayDensityEvenWithoutACaptureSizeChange() {
        available(400, 800)
        session.onCapturedContentResize(400, 800)
        density = 480
        layout(380, 760)
        assertSize(400, 800)
        val metrics = DisplayMetrics()
        displays.single().display.getRealMetrics(metrics)
        assertEquals(480, metrics.densityDpi)
    }

    @Test
    fun invalidAndDuplicateCaptureSizesDoNotReplaceTheSurface() {
        available(400, 800)
        session.onCapturedContentResize(400, 800)
        val current = displays.single().surface
        session.onCapturedContentResize(0, 800)
        session.onCapturedContentResize(400, -1)
        session.onCapturedContentResize(400, 800)
        assertSame(current, displays.single().surface)
        assertTrue(current.isValid)
        assertSize(400, 800)
    }

    @Test
    fun aWindowChangingOnlyHeightKeepsItsSurfaceEvenWhenItBecomesWiderThanTall() {
        available(400, 800)
        session.onCapturedContentResize(400, 800)
        val output = displays.single().surface
        session.onCapturedContentResize(400, 350)
        shadowOf(Looper.getMainLooper()).idle()
        assertSize(400, 350)
        assertSame(output, displays.single().surface)
        assertEquals(0, replacements)
    }

    @Test
    fun rotationWithUnchangedCaptureDimensionsStillRefreshesAnInPlacePreview() {
        available(400, 800)
        session.onCapturedContentResize(400, 800)
        layout(800, 400)
        completeReplacement(800, 400)
        assertSize(400, 800)
        assertEquals(1, replacements)
    }

    @Test
    fun startupRestoresCaptureWithASecondSurfaceAndWaitsForItsFirstFrame() {
        available(400, 800)
        session.onCapturedContentResize(400, 800)
        assertNull(session.activeCaptureSize)
        val display = displays.single()
        val initial = display.surface

        advance(Duration.ofSeconds(3))
        assertEquals(1, replacements)
        assertNull(display.surface)
        assertFalse(initial.isValid)
        val replacement = available(400, 800)
        val buffer: BufferSizeShadow = Shadow.extract(replacement)
        buffer.frameTimestamp = 1L
        advance(Duration.ofMillis(50))
        assertEquals(Size(400, 800), session.activeCaptureSize)

        advance(Duration.ofSeconds(7))
        assertEquals(1, replacements)
        assertSame(display, displays.single())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun aSecondStartupWithoutAFrameReleasesTheDisplay() {
        available(400, 800)
        val display = displays.single()
        val id = display.display.displayId
        advance(Duration.ofSeconds(3))
        available(400, 800)
        val replacement = display.surface

        advance(Duration.ofSeconds(3))
        assertEquals(1, replacements)
        assertFalse(replacement.isValid)
        assertNull(manager.getDisplay(id))
        assertEquals(1, failures.size)
    }

    @Test
    fun closeReleasesResourcesAndIgnoresLateCallbacks() {
        val st = texture()
        session.onSurfaceTextureAvailable(st, 400, 800)
        val display = displays.single()
        val id = display.display.displayId
        val current = display.surface
        session.close()
        session.close()
        assertFalse(current.isValid)
        assertNull(manager.getDisplay(id))

        session.onCapturedContentResize(800, 400)
        session.onSurfaceTextureAvailable(texture(), 800, 400)
        session.onSurfaceTextureSizeChanged(st, 800, 400)
        assertTrue(session.onSurfaceTextureDestroyed(st))
        assertEquals(1, displays.size)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun failedCreationReleasesTheSurfaceAndDoesNotTryTheProjectionAgain() {
        val attempted = mutableListOf<Surface>()
        val failed = MirrorCaptureSession(
            densityDpi = { density },
            createDisplay = { _, _, _, surface ->
                attempted.add(surface)
                null
            },
            onGeometryChanged = { _, _ -> },
            replacePreview = {},
            onFailure = { failures.add(it) }
        )
        val st = texture()
        failed.onSurfaceTextureAvailable(st, 400, 800)
        assertFalse(attempted.single().isValid)
        assertEquals(1, failures.size)
        assertTrue(failures.single() is IllegalStateException)
        assertEquals("Could not create virtual display", failures.single().message)
        failed.onCapturedContentResize(800, 400)
        failed.onSurfaceTextureAvailable(texture(), 800, 400)
        assertEquals(1, attempted.size)
        assertEquals(1, failures.size)
        failed.close()
    }

    private fun texture() = SurfaceTexture(false).also { textures.add(it) }

    private fun available(width: Int, height: Int) = texture().also {
        preview.setSurfaceTextureForTest(it)
        session.onSurfaceTextureAvailable(it, width, height)
    }

    private fun layout(width: Int, height: Int) {
        val st = preview.surfaceTexture!!
        st.setDefaultBufferSize(width, height)
        session.onSurfaceTextureSizeChanged(st, width, height)
    }

    private fun completeReplacement(width: Int, height: Int) {
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(displays.single().surface)
        available(width, height)
    }

    private fun advance(duration: Duration) = shadowOf(Looper.getMainLooper()).idleFor(duration)

    @Suppress("DEPRECATION")
    private fun assertSize(width: Int, height: Int) {
        val st = preview.surfaceTexture!!
        val shadow: BufferSizeShadow = Shadow.extract(st)
        assertEquals(Size(width, height), shadow.size)
        val display = displays.single()
        val point = Point()
        display.display.getRealSize(point)
        assertEquals(Point(width, height), point)
        assertTrue(display.surface.isValid)
        val output: ShadowSurface = Shadow.extract(display.surface)
        assertSame(st, output.surfaceTexture)
        assertTrue(failures.isEmpty())
    }

    @Implements(SurfaceTexture::class)
    class BufferSizeShadow : ShadowSurfaceTexture() {
        var frameTimestamp = 0L
        var size: Size? = null
            private set

        // Robolectric invokes these protected methods through the matching Android APIs.
        @Suppress("unused", "ProtectedInFinal")
        @Implementation
        protected fun setDefaultBufferSize(width: Int, height: Int) {
            size = Size(width, height)
        }

        @Suppress("unused", "ProtectedInFinal")
        @Implementation
        protected fun getTimestamp(): Long = frameTimestamp
    }
}
