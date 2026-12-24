package org.nktnet.middor

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.nktnet.middor.managers.MirrorStartController
import org.nktnet.middor.services.MirrorService
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
// Use a distinct instrumentation configuration so the Activity's process-wide
// preferences collector cannot survive into the settings or mirror service tests.
@Config(sdk = [34], instrumentedPackages = ["org.nktnet.middor.managers"])
class MainActivityLaunchTest {
    private val application = RuntimeEnvironment.getApplication()
    private val component = ComponentName(application, MirrorService::class.java)

    @Test
    fun openingTheStopNotificationOnAColdActivityDoesNotAutoStartOrStopAgainOnRecreation() {
        val intent = Intent(application, MainActivity::class.java).setAction(MirrorService.ACTION_STOP_SERVICE)
        val saved = Bundle()
        val first = Robolectric.buildActivity(MainActivity::class.java, intent).create()
        try {
            assertFalse(startController(first.get()).automaticStartPending)
            assertEquals(component, shadowOf(application).nextStoppedService?.component)
            first.saveInstanceState(saved)
        } finally {
            first.destroy()
        }
        while (shadowOf(application).nextStoppedService != null) {
            // Ignore the original Activity's normal destruction cleanup.
        }

        val restored = Robolectric.buildActivity(MainActivity::class.java, intent).create(saved)
        try {
            assertFalse(startController(restored.get()).automaticStartPending)
            assertNull(shadowOf(application).nextStoppedService)
        } finally {
            restored.destroy()
        }
    }

    @Test
    fun aNewStopIntentConsumesAnUnattemptedLaunch() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            assertTrue(startController(activity.get()).automaticStartPending)
            activity.newIntent(Intent(application, MainActivity::class.java).setAction(MirrorService.ACTION_STOP_SERVICE))
            assertFalse(startController(activity.get()).automaticStartPending)
            assertEquals(component, shadowOf(application).nextStoppedService?.component)
        } finally {
            activity.destroy()
        }
    }

    private fun startController(activity: MainActivity): MirrorStartController =
        ReflectionHelpers.getField(activity, "startController")
}
