package org.nktnet.middor.services

import android.app.Activity
import android.graphics.Insets
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.util.Size
import android.view.Display
import android.view.TextureView
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.nktnet.middor.utils.MirrorUtils
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MirrorCoordinateMapperTest {
    private val controller = Robolectric.buildActivity(Activity::class.java)
    private lateinit var texture: TextureView
    private lateinit var sourceBounds: Rect
    private var originX = 0f
    private var originY = 0f

    @Before
    fun setUp() {
        val activity = controller.setup().get()
        val display = activity.getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY)
        shadowOf(display).apply {
            setWidth(1000)
            setRealWidth(1000)
            setHeight(2000)
            setRealHeight(2000)
        }
        val root = FrameLayout(activity)
        texture = TextureView(activity)
        root.addView(texture, FrameLayout.LayoutParams(400, 800))
        activity.setContentView(root)
        root.layout(0, 0, 1000, 2000)
        texture.layout(60, 120, 460, 920)
        val origin = IntArray(2)
        root.getLocationOnScreen(origin)
        originX = origin[0] + 60f
        originY = origin[1] + 120f
        sourceBounds = Rect(origin[0] + 60, origin[1] + 120, origin[0] + 460, origin[1] + 920)
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
    }

    @Test
    fun mapsUntransformedImageInsideAnOffsetWindow() {
        assertMaps(80f, 180f, 80f, 180f)
    }

    @Test
    fun mapsAnOffsetPreviewToTheSourceScreenBounds() {
        assertMaps(80f, 180f, 160f, 360f, Rect(0, 0, 800, 1600))
    }

    @Test
    fun horizontalFlipDoesNotClampEveryTapToTheRightEdge() {
        texture.scaleX = -1f
        assertMaps(320f, 180f, 80f, 180f)
        assertMaps(80f, 620f, 320f, 620f)
    }

    @Test
    fun rotationInvertsBothAxes() {
        texture.rotation = 180f
        assertMaps(320f, 620f, 80f, 180f)
    }

    @Test
    fun combinedFlipAndRotationInvertOnlyTheVerticalAxis() {
        texture.scaleX = -1f
        texture.rotation = 180f
        assertMaps(80f, 620f, 80f, 180f)
    }

    @Test
    fun cropAndZoomAreInvertedBeforeReturningToTheSourceScreen() {
        texture.setTransform(Matrix().apply {
            setScale(1.25f, 1.25f)
            postTranslate(-25f, -50f)
        })
        for (flip in listOf(false, true)) {
            for (rotate in listOf(false, true)) {
                texture.scaleX = if (flip) -1f else 1f
                texture.rotation = if (rotate) 180f else 0f
                // Source (100, 200) appears at (100, 200) after the crop and zoom.
                val x = if (flip xor rotate) 300f else 100f
                val y = if (rotate) 600f else 200f
                assertMaps(x, y, 100f, 200f)
                // A second point prevents a transform around one fixed point from passing.
                val secondX = if (flip xor rotate) 125f else 275f
                val secondY = if (rotate) 100f else 700f
                assertMaps(secondX, secondY, 240f, 600f)
            }
        }
    }

    @Test
    fun usesTheActualImageTransformForEveryFlipRotationAndCropCombination() {
        for (flip in listOf(false, true)) {
            for (rotate in listOf(false, true)) {
                for (cropped in listOf(false, true)) {
                    val matrix = MirrorUtils.imageTransform(
                        400, 800, if (cropped) 40 else 0, if (cropped) 80 else 0,
                        if (cropped) 20 else 0, 0, flip, rotate
                    )
                    texture.setTransform(matrix)
                    for ([x, y] in listOf(80f to 180f, 320f to 620f)) {
                        val displayed = floatArrayOf(x, y)
                        matrix.mapPoints(displayed)
                        assertMaps(displayed[0], displayed[1], x, y)
                    }
                }
            }
        }
    }

    @Test
    fun changingTransformInvalidatesThePreviewWithoutANewCaptureFrame() {
        val size = Size(400, 800)
        MirrorUtils.updatePreview(texture, size, size, Insets.NONE, flip = false, rotate = false)
        val view = shadowOf(texture)
        for ([flip, rotate] in listOf(true to false, true to true, false to true, false to false)) {
            // Keep the viewport and captured content unchanged. Applying a different matrix
            // must invalidate the TextureView itself, not just its parent.
            view.clearWasInvalidated()
            MirrorUtils.updatePreview(texture, size, size, Insets.NONE, flip, rotate)
            assertTrue("Preview was not invalidated for flip=$flip rotate=$rotate", view.wasInvalidated())
            val point = floatArrayOf(80f, 180f)
            texture.getTransform(Matrix()).mapPoints(point)
            assertEquals(if (flip xor rotate) 320f else 80f, point[0], 0.01f)
            assertEquals(if (rotate) 620f else 180f, point[1], 0.01f)
        }
    }

    @Test
    fun croppedLandscapeImageInvertsFlipAndClampsToItsVisibleBounds() {
        MirrorUtils.updatePreview(
            texture, Size(400, 800), Size(800, 400), Insets.of(0, 40, 0, 40),
            flip = true, rotate = false
        )
        val landscapeBounds = Rect(120, 500, 920, 900)
        val mapper = MirrorCoordinateMapper(texture, landscapeBounds)
        assertFalse(mapper.containsImage(originX + 300f, originY - 1f))
        assertTrue(mapper.containsImage(originX + 300f, originY + 1f))
        assertTrue(mapper.containsImage(originX + 300f, originY + 350f))
        assertMaps(300f, 350f, 200f, 180f, landscapeBounds)
        assertMaps(300f, -50f, 200f, 40f, landscapeBounds)
    }

    @Test
    fun ambiguousCaptureEdgesKeepTheirPixels() {
        val bars = Insets.of(50, 20, 0, 0)
        val cutout = Insets.of(0, 0, 50, 0)
        val crop = MirrorUtils.captureCrop(Rect(0, 0, 470, 320), Size(420, 320), bars, listOf(bars, cutout))
        assertEquals(Insets.of(0, 20, 0, 0), crop)
    }

    @Test
    fun clampsDragsToTheUntransformedSourceBounds() {
        texture.scaleX = -1f
        assertMaps(-50f, -30f, 399f, 0f)
        assertMaps(450f, 850f, 0f, 799f)
    }

    @Test
    fun rejectsUnlaidOutOrNonInvertibleImages() {
        texture.layout(0, 0, 0, 0)
        assertFalse(MirrorCoordinateMapper(texture, sourceBounds).isReady)
        texture.layout(60, 120, 460, 920)
        texture.scaleX = 0f
        assertFalse(MirrorCoordinateMapper(texture, sourceBounds).isReady)
    }

    private fun assertMaps(rawX: Float, rawY: Float, sourceX: Float, sourceY: Float, bounds: Rect = sourceBounds) {
        val mapper = MirrorCoordinateMapper(texture, bounds)
        assertTrue(mapper.isReady)
        val actual = mapper.map(originX + rawX, originY + rawY)
        assertEquals(bounds.left + sourceX, actual.x, 0.01f)
        assertEquals(bounds.top + sourceY, actual.y, 0.01f)
    }
}
