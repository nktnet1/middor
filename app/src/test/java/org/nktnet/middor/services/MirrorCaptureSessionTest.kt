package org.nktnet.middor.services

import android.graphics.Point
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.util.DisplayMetrics
import android.util.Size
import android.view.Surface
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSurface
import org.robolectric.shadows.ShadowSurfaceTexture

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@Config(sdk = [34], shadows = [MirrorCaptureSessionTest.BufferSizeShadow::class])
class MirrorCaptureSessionTest {
    private val manager = RuntimeEnvironment.getApplication()
        .getSystemService(DisplayManager::class.java)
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
        onFailure = { failures.add(it) }
    )

    @After
    fun tearDown() {
        session.close()
        textures.forEach { it.release() }
    }

    @Test
    fun captureResizeBeforeLayoutRestoresTheBufferAfterEveryRotation() {
        val st = texture()
        session.onSurfaceTextureAvailable(st, 400, 800)
        val display = displays.single()
        assertSize(st, 400, 800)
        val initial = display.surface

        session.onCapturedContentResize(800, 400)
        assertSize(st, 800, 400)
        assertNotSame(initial, display.surface)
        assertFalse(initial.isValid)
        val beforeLayout = display.surface
        // Android resets the buffer to the layout size, which may differ due to insets.
        layout(st, 780, 360)
        assertSize(st, 800, 400)
        assertNotSame(beforeLayout, display.surface)
        assertFalse(beforeLayout.isValid)

        session.onCapturedContentResize(400, 800)
        layout(st, 380, 760)
        assertSize(st, 400, 800)
        session.onCapturedContentResize(800, 400)
        layout(st, 780, 360)
        assertSize(st, 800, 400)
        assertSame(display, displays.single())
    }

    @Test
    fun layoutBeforeCaptureResizeAndContentOnlyResizeUseLatestCaptureDimensions() {
        val st = texture()
        session.onSurfaceTextureAvailable(st, 400, 800)
        session.onCapturedContentResize(400, 800)
        layout(st, 800, 400)
        assertSize(st, 400, 800)
        session.onCapturedContentResize(800, 400)
        assertSize(st, 800, 400)

        // A captured app can rotate while the overlay has not changed size.
        session.onCapturedContentResize(400, 800)
        assertSize(st, 400, 800)
        assertEquals(1, displays.size)
    }

    @Test
    fun earlyResizeAndSurfaceRecreationReuseTheSameDisplay() {
        val first = texture()
        session.onCapturedContentResize(800, 400)
        session.onSurfaceTextureAvailable(first, 400, 800)
        assertSize(first, 800, 400)
        val display = displays.single()
        val oldSurface = display.surface

        assertTrue(session.onSurfaceTextureDestroyed(first))
        assertNull(display.surface)
        assertFalse(oldSurface.isValid)
        session.onCapturedContentResize(400, 800)

        val replacement = texture()
        session.onSurfaceTextureAvailable(replacement, 800, 400)
        assertSize(replacement, 400, 800)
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
        val st = texture()
        session.onSurfaceTextureAvailable(st, 800, 400)
        assertSize(st, 800, 400)
        layout(st, 400, 800)
        assertSize(st, 400, 800)
        session.onCapturedContentResize(800, 400)
        assertSize(st, 800, 400)
        assertEquals(1, displays.size)
    }

    @Test
    fun zeroSizedInitialLayoutWaitsForUsableDimensions() {
        val st = texture()
        session.onSurfaceTextureAvailable(st, 0, 0)
        assertTrue(displays.isEmpty())
        session.onCapturedContentResize(800, 400)
        assertSize(st, 800, 400)
    }

    @Test
    @Suppress("DEPRECATION")
    fun layoutRefreshesDisplayDensityEvenWithoutACaptureSizeChange() {
        val st = texture()
        session.onSurfaceTextureAvailable(st, 400, 800)
        session.onCapturedContentResize(400, 800)
        density = 480
        layout(st, 380, 760)
        assertSize(st, 400, 800)
        val metrics = DisplayMetrics()
        displays.single().display.getRealMetrics(metrics)
        assertEquals(480, metrics.densityDpi)
    }

    @Test
    fun invalidAndDuplicateCaptureSizesDoNotReplaceTheSurface() {
        val st = texture()
        session.onSurfaceTextureAvailable(st, 400, 800)
        session.onCapturedContentResize(400, 800)
        val current = displays.single().surface
        session.onCapturedContentResize(0, 800)
        session.onCapturedContentResize(400, -1)
        session.onCapturedContentResize(400, 800)
        assertSame(current, displays.single().surface)
        assertTrue(current.isValid)
        assertSize(st, 400, 800)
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
            onFailure = { failures.add(it) }
        )
        val st = texture()
        failed.onSurfaceTextureAvailable(st, 400, 800)
        assertFalse(attempted.single().isValid)
        assertEquals(1, failures.size)
        failed.onCapturedContentResize(800, 400)
        failed.onSurfaceTextureAvailable(texture(), 800, 400)
        assertEquals(1, attempted.size)
        failed.close()
    }

    private fun texture() = SurfaceTexture(0).also { textures.add(it) }

    private fun layout(st: SurfaceTexture, width: Int, height: Int) {
        st.setDefaultBufferSize(width, height)
        session.onSurfaceTextureSizeChanged(st, width, height)
    }

    @Suppress("DEPRECATION")
    private fun assertSize(st: SurfaceTexture, width: Int, height: Int) {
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
        var size: Size? = null
            private set

        @Implementation
        protected fun setDefaultBufferSize(width: Int, height: Int) {
            size = Size(width, height)
        }
    }
}
