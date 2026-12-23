package org.nktnet.middor.services

import android.graphics.Insets
import android.graphics.Point
import android.graphics.Rect
import android.view.MotionEvent
import android.view.Surface
import android.view.ViewConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.nktnet.middor.config.MenuLocation
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 36])
class MirrorMenuControlTest {
    private val saved = mutableListOf<MenuLocation>()
    private val slop = ViewConfiguration.get(RuntimeEnvironment.getApplication()).scaledTouchSlop
    private val control = MirrorMenuControl(true, slop, MenuLocation.DEFAULT, saved::add)
    private val area = MenuButtonArea(Rect(0, 0, 320, 470), Rect(40, 90, 160, 310), 120)

    @Test
    fun safeAreaIncludesPaddingInsetsAndEntireButton() {
        val layout = checkNotNull(MenuButtonArea.within(
            Rect(0, 0, 1000, 1600), Rect(0, 0, 1000, 1600),
            Insets.of(50, 80, 30, 100), Insets.of(0, 20, 60, 70),
            120, 40, 90
        ))
        assertEquals(120, layout.buttonSize)
        assertEquals(Rect(90, 120, 780, 1340), layout.travel)
        assertEquals(Point(780, 120), layout.position(MenuLocation.DEFAULT))
        assertEquals(Point(90, 1340), layout.position(MenuLocation(0f, 1f)))
        assertEquals(Point(435, 730), layout.position(MenuLocation(0.5f, 0.5f)))
        assertEquals(
            MenuLocation(0f, 1f),
            layout.move(MenuLocation.DEFAULT, -2000f, 2000f)
        )
    }

    @Test
    fun smallUsableAreaHasNoNegativeTravelAndRetainsPositionAlongCollapsedAxis() {
        val layout = checkNotNull(MenuButtonArea.within(
            Rect(0, 0, 180, 400), Rect(0, 0, 180, 400),
            Insets.of(40, 0, 40, 0), Insets.NONE, 120, 40, 90
        ))
        assertEquals(100, layout.buttonSize)
        assertEquals(0, layout.travel.width())
        val original = MenuLocation(0.75f, 0.5f)
        assertEquals(0.75f, layout.move(original, -1000f, 1000f).x, 0f)
        assertEquals(40, layout.position(original).x)
        assertNull(MenuButtonArea.within(
            Rect(0, 0, 80, 400), Rect(0, 0, 80, 400),
            Insets.of(40, 0, 40, 0), Insets.NONE, 120, 40, 90
        ))
    }

    @Test
    fun windowOriginAndDisplayEdgesAreAccountedForDuringLayoutChanges() {
        // The display can resize before the overlay receives its new layout, or the
        // overlay can already begin inside a reserved edge.
        val layout = checkNotNull(MenuButtonArea.within(
            Rect(70, -20, 600, 820), Rect(20, 10, 500, 710),
            Insets.of(40, 30, 25, 60), Insets.NONE, 120, 40, 90
        ))
        assertEquals(Rect(40, 100, 245, 510), layout.travel)
        assertEquals(Point(245, 100), layout.position(MenuLocation.DEFAULT))
    }

    @Test
    fun tapWithinTouchSlopClicksWithoutSaving() {
        control.updateArea(area)
        assertFalse(touch(MotionEvent.ACTION_DOWN, 220f, 150f))
        assertFalse(touch(MotionEvent.ACTION_MOVE, 220f - slop, 150f))
        assertTrue(touch(MotionEvent.ACTION_UP, 220f - slop, 150f))
        assertEquals(MenuLocation.DEFAULT, control.location)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun dragUsesRawDisplayCoordinatesAndSavesOnlyOnRelease() {
        control.updateArea(area)
        assertFalse(touch(MotionEvent.ACTION_DOWN, 220f, 150f, offsetX = -160f, offsetY = -90f))
        assertFalse(touch(MotionEvent.ACTION_MOVE, 130f, 260f, offsetX = -160f, offsetY = -90f))
        assertEquals(MenuLocation(0.25f, 0.5f), control.location)
        assertTrue(saved.isEmpty())
        // The window moved with the finger. Local coordinates are now back at the button centre.
        assertFalse(touch(MotionEvent.ACTION_UP, 130f, 260f, offsetX = -70f, offsetY = -200f))
        assertEquals(listOf(MenuLocation(0.25f, 0.5f)), saved)
        assertEquals(Point(70, 200), area.position(control.location))
    }

    @Test
    fun movingAwayAndReturningIsNotATapAndUpAloneCanCompleteADrag() {
        control.updateArea(area)
        touch(MotionEvent.ACTION_DOWN, 220f, 150f)
        touch(MotionEvent.ACTION_MOVE, 100f, 370f)
        assertFalse(touch(MotionEvent.ACTION_UP, 220f, 150f))
        assertEquals(MenuLocation.DEFAULT, control.location)
        assertTrue(saved.isEmpty())
        touch(MotionEvent.ACTION_DOWN, 220f, 150f)
        assertFalse(touch(MotionEvent.ACTION_UP, 100f, 370f))
        assertEquals(listOf(MenuLocation(0f, 1f)), saved)
    }

    @Test
    fun movementBeyondTouchSlopInsideABatchCannotTurnIntoATap() {
        control.updateArea(area)
        touch(MotionEvent.ACTION_DOWN, 220f, 150f)
        val move = MotionEvent.obtain(0, 20, MotionEvent.ACTION_MOVE, 100f, 370f, 0)
        try {
            move.addBatch(40, 220f, 150f, 1f, 1f, 0)
            assertNull(control.onTouch(move, Surface.ROTATION_0) { _, _ -> MenuTarget.BUTTON })
        } finally {
            move.recycle()
        }
        assertFalse(touch(MotionEvent.ACTION_UP, 220f, 150f))
        assertEquals(MenuLocation.DEFAULT, control.location)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun rotationAndCancellationRestoreOnlyTheLastCompletedDrag() {
        control.updateArea(area)
        touch(MotionEvent.ACTION_DOWN, 220f, 150f)
        touch(MotionEvent.ACTION_MOVE, 130f, 260f)
        touch(MotionEvent.ACTION_UP, 130f, 260f)
        val settled = MenuLocation(0.25f, 0.5f)
        touch(MotionEvent.ACTION_DOWN, 130f, 260f)
        touch(MotionEvent.ACTION_MOVE, 220f, 370f)
        assertFalse(touch(MotionEvent.ACTION_CANCEL, 220f, 370f))
        assertEquals(settled, control.location)
        assertFalse(touch(MotionEvent.ACTION_UP, 130f, 260f))
        touch(MotionEvent.ACTION_DOWN, 130f, 260f)
        touch(MotionEvent.ACTION_MOVE, 100f, 150f)
        assertFalse(touch(MotionEvent.ACTION_UP, 100f, 150f, rotation = Surface.ROTATION_180))
        assertEquals(settled, control.location)
        assertEquals(listOf(settled), saved)
    }

    @Test
    fun changeOfSafeAreaCancelsDragWithoutChangingNormalisedPosition() {
        control.updateArea(area)
        touch(MotionEvent.ACTION_DOWN, 220f, 150f)
        touch(MotionEvent.ACTION_MOVE, 100f, 370f)
        val rotated = MenuButtonArea(Rect(0, 0, 470, 320), Rect(40, 90, 310, 160), 120)
        control.updateArea(rotated)
        assertEquals(MenuLocation.DEFAULT, control.location)
        assertEquals(Point(310, 90), rotated.position(control.location))
        assertFalse(touch(MotionEvent.ACTION_UP, 100f, 370f))
        assertTrue(saved.isEmpty())
    }

    @Test
    fun menuFitsTheSafeAreaInEachCornerAndShortLandscape() {
        val layout = checkNotNull(MenuButtonArea.within(
            Rect(0, 0, 320, 470), Rect(0, 0, 320, 470),
            Insets.of(10, 20, 30, 40), Insets.NONE, 120, 40, 90
        ))
        for (x in listOf(0f, 1f)) {
            for (y in listOf(0f, 1f)) {
                val point = layout.position(MenuLocation(x, y))
                val button = Rect(point.x, point.y, point.x + 120, point.y + 120)
                val panel = layout.panelBounds(button, 200, 48, 3)
                assertTrue(layout.usable.contains(panel))
                assertFalse(Rect.intersects(button, panel))
                assertEquals(200, panel.width())
                assertEquals(144, panel.height())
            }
        }
        val landscape = MenuButtonArea(Rect(48, 0, 434, 280), Rect(88, 90, 274, 120), 120)
        val button = Rect(274, 90, 394, 210)
        val panel = landscape.panelBounds(button, 216, 48, 3)
        assertTrue(landscape.usable.contains(panel))
        assertFalse(Rect.intersects(button, panel))
        assertEquals(Rect(58, 90, 274, 234), panel)
    }

    @Test
    fun aSmallDisplayKeepsEveryMenuRowWithinUsableBounds() {
        val tiny = MenuButtonArea(Rect(20, 30, 100, 150), Rect(20, 30, 20, 70), 80)
        val button = Rect(20, 30, 100, 110)
        val panel = tiny.panelBounds(button, 216, 48, 3)
        assertTrue(tiny.usable.contains(panel))
        assertFalse(Rect.intersects(button, panel))
        assertEquals(0, panel.height() % 3)
        assertTrue(panel.height() > 0)
    }

    @Test
    fun panelStaysInsideTheSafeAreaEvenWhenTheAnchorHasNotCaughtUpWithResize() {
        val landscape = MenuButtonArea(Rect(48, 0, 434, 280), Rect(88, 90, 274, 120), 120)
        val panel = landscape.panelBounds(Rect(600, 500, 720, 620), 216, 48, 3)
        assertTrue(landscape.usable.contains(panel))
        assertEquals(216, panel.width())
        assertEquals(144, panel.height())
    }

    @Test
    fun onlyATapOnTheOriginalMenuRowSelectsItAndRowsCannotDragTheButton() {
        control.updateArea(area)
        fun rowTouch(action: Int, y: Float): MenuTarget? {
            val event = MotionEvent.obtain(0, 50, action, 100f, y, 0)
            return try {
                control.onTouch(event, Surface.ROTATION_0) { _, rawY ->
                    if (rawY < 250f) MenuTarget.FLIP else MenuTarget.ROTATE
                }
            } finally {
                event.recycle()
            }
        }
        rowTouch(MotionEvent.ACTION_DOWN, 249f)
        assertNull(rowTouch(MotionEvent.ACTION_UP, 250f))
        rowTouch(MotionEvent.ACTION_DOWN, 230f)
        assertNull(rowTouch(MotionEvent.ACTION_MOVE, 350f))
        assertNull(rowTouch(MotionEvent.ACTION_UP, 230f))
        rowTouch(MotionEvent.ACTION_DOWN, 260f)
        assertNull(rowTouch(MotionEvent.ACTION_CANCEL, 260f))
        assertNull(rowTouch(MotionEvent.ACTION_UP, 260f))
        rowTouch(MotionEvent.ACTION_DOWN, 260f)
        assertEquals(MenuTarget.ROTATE, rowTouch(MotionEvent.ACTION_UP, 260f))
        assertEquals(MenuLocation.DEFAULT, control.location)
        assertTrue(saved.isEmpty())
    }

    private fun touch(
        action: Int,
        x: Float,
        y: Float,
        offsetX: Float = 0f,
        offsetY: Float = 0f,
        rotation: Int = Surface.ROTATION_0
    ): Boolean {
        val event = MotionEvent.obtain(0, 50, action, x, y, 0)
        event.offsetLocation(offsetX, offsetY)
        return try {
            control.onTouch(event, rotation) { rawX, rawY ->
                val currentArea = checkNotNull(control.area)
                val position = currentArea.position(control.location)
                if (rawX >= position.x && rawX < position.x + currentArea.buttonSize &&
                    rawY >= position.y && rawY < position.y + currentArea.buttonSize
                ) MenuTarget.BUTTON else null
            } == MenuTarget.BUTTON
        } finally {
            event.recycle()
        }
    }
}
