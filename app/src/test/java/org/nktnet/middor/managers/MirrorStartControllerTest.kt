package org.nktnet.middor.managers

import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 36])
class MirrorStartControllerTest {
    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)

        fun resume() {
            lifecycle.currentState = Lifecycle.State.RESUMED
        }

        fun pause() {
            lifecycle.currentState = Lifecycle.State.STARTED
        }
    }

    private val owner = Owner()
    private var requests = 0
    private var remainingWhenRequested: Int? = null
    private val controller = MirrorStartController(automaticStartPending = true) {
        requests++
    }

    @After
    fun tearDown() {
        controller.close()
    }

    @Test
    fun automaticStartWaitsForPreferencesAndResumedLandingThenRunsOnlyOnce() {
        controller.attach(owner)
        controller.attemptAutomaticStart(settingsReady = true, enabled = true) { controller.start(0) }
        assertTrue(controller.automaticStartPending)
        owner.resume()
        controller.attemptAutomaticStart(settingsReady = false, enabled = false) { controller.start(0) }
        idle(0)
        assertTrue(controller.automaticStartPending)
        assertEquals(0, requests)

        // The saved preference becomes visible after initialization or migration.
        controller.attemptAutomaticStart(settingsReady = true, enabled = true) { controller.start(0) }
        assertFalse(controller.automaticStartPending)
        idle(0)
        assertEquals(1, requests)
        owner.pause()
        owner.resume()
        controller.attemptAutomaticStart(settingsReady = true, enabled = true) { controller.start(0) }
        idle(1000)
        assertEquals(1, requests)
    }

    @Test
    fun disabledAutomaticStartIsConsumedWithoutLaunchingWhenSettingChangesLater() {
        owner.resume()
        controller.attach(owner)
        controller.attemptAutomaticStart(settingsReady = true, enabled = false) { controller.start(0) }
        assertFalse(controller.automaticStartPending)
        controller.attemptAutomaticStart(settingsReady = true, enabled = true) { controller.start(0) }
        idle(1000)
        assertEquals(0, requests)
    }

    @Test
    fun countdownDisablesTheStartButtonBeforeDispatchAndDoesNotAcceptDuplicates() {
        lateinit var start: MirrorStartController
        start = MirrorStartController(automaticStartPending = false) {
            remainingWhenRequested = start.delaySeconds
            requests++
        }
        try {
            owner.resume()
            start.attach(owner)
            start.start(3)
            start.start(0)
            assertEquals(3, start.delaySeconds)
            idle(1000)
            assertEquals(2, start.delaySeconds)
            idle(1000)
            assertEquals(1, start.delaySeconds)
            idle(999)
            assertEquals(0, requests)
            idle(1)
            assertEquals(1, requests)
            assertEquals(0, remainingWhenRequested)
            assertEquals(0, start.delaySeconds)
            start.start(1)
            idle(500)
            assertEquals(-1, start.delaySeconds)
            assertEquals(1, requests)
        } finally {
            start.close()
        }
    }

    @Test
    fun leavingTheForegroundCancelsBothDelayedAndImmediatelyPostedRequests() {
        owner.resume()
        controller.attach(owner)
        controller.start(5)
        idle(2000)
        assertEquals(3, controller.delaySeconds)
        owner.pause()
        idle(10000)
        assertEquals(0, requests)
        assertEquals(-1, controller.delaySeconds)
        controller.start(0)
        idle(1000)
        assertEquals(0, requests)

        owner.resume()
        controller.start(0)
        owner.pause()
        idle(1000)
        assertEquals(0, requests)
        owner.resume()
        controller.start(0)
        idle(0)
        assertEquals(1, requests)
    }

    @Test
    fun navigatingAwayAndReplacingTheLandingOwnerCannotLeaveOldCallbacks() {
        owner.resume()
        controller.attach(owner)
        controller.start(4)
        controller.detach(owner)
        idle(5000)
        assertEquals(0, requests)

        val next = Owner().apply { resume() }
        controller.attach(next)
        controller.start(2)
        // Disposal of an outgoing navigation destination cannot cancel a new one.
        controller.detach(owner)
        owner.pause()
        assertTrue(controller.isResumed)
        idle(2000)
        assertEquals(1, requests)
    }

    @Test
    fun manualCancelAndNotificationStopDoNotLeaveAnAutomaticRestart() {
        owner.resume()
        controller.attach(owner)
        controller.stop()
        controller.attemptAutomaticStart(settingsReady = true, enabled = true) { controller.start(0) }
        idle(1000)
        assertEquals(0, requests)
        controller.start(1)
        controller.cancel()
        controller.start(4)
        idle(1500)
        assertEquals(3, controller.delaySeconds)
        controller.stop()
        idle(10000)
        assertEquals(-1, controller.delaySeconds)
        assertEquals(0, requests)
    }

    @Test
    fun recreationPreservesWhetherTheLaunchWasAlreadyHandled() {
        owner.resume()
        controller.attach(owner)
        controller.attemptAutomaticStart(settingsReady = false, enabled = false) { controller.start(0) }
        // Rotation before the first preferences read must retain the pending attempt.
        val recreated = MirrorStartController(controller.automaticStartPending) { requests++ }
        val next = Owner().apply { resume() }
        try {
            recreated.attach(next)
            recreated.attemptAutomaticStart(settingsReady = true, enabled = true) { recreated.start(0) }
            idle(0)
            assertEquals(1, requests)
            val restored = MirrorStartController(recreated.automaticStartPending) { requests++ }
            try {
                restored.attach(next)
                restored.attemptAutomaticStart(settingsReady = true, enabled = true) { restored.start(0) }
                idle(0)
                assertEquals(1, requests)
            } finally {
                restored.close()
            }
        } finally {
            recreated.close()
        }
    }

    private fun idle(milliseconds: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(milliseconds))
    }
}
