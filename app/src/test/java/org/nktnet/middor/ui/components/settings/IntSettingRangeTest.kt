package org.nktnet.middor.ui.components.settings

import androidx.compose.material3.SliderState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IntSettingRangeTest {
    @Test
    fun startDelayHasAnExactSliderStopForEverySecond() {
        val range = IntSettingRange(0, 60)
        assertEquals(59, range.integerSteps)
        val state = SliderState(steps = range.integerSteps, trackRange = 0f..60f)
        for (second in 0..60) {
            state.value = second.toFloat()
            assertEquals(second.toFloat(), state.value, 0.0001f)
            assertEquals(second, range.sliderValue(state.value))
        }
    }

    @Test
    fun invalidOrEmptyTextCannotSaveThePreviousOrAnUnexpectedClampedValue() {
        val delay = IntSettingRange(0, 60)
        val tap = IntSettingRange(16, 200)
        listOf("", "-1", "61", "2147483648", "wrong").forEach { assertNull(delay.parse(it)) }
        listOf("", "0", "15", "201", "999999999999999999").forEach { assertNull(tap.parse(it)) }
        assertEquals(0, delay.parse("0"))
        assertEquals(60, delay.parse("60"))
        assertEquals(16, tap.parse("16"))
        assertEquals(200, tap.parse("200"))
    }

    @Test
    fun continuousTapDurationRoundsRatherThanTruncating() {
        val range = IntSettingRange(16, 200)
        assertEquals(40, range.sliderValue(39.9f))
        assertEquals(16, range.sliderValue(15.9f))
        assertEquals(200, range.sliderValue(200.1f))
    }
}
