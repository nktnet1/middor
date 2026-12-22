package org.nktnet.middor.config

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.milliseconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UserSettingsTest {
    @Test
    fun keepScreenOnDefaultsToOffPersistsAndResets() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val key = booleanPreferencesKey("user_settings.keep_screen_on")
        assertFalse(UserSettings.keepScreenOn.value)
        assertNull(context.dataStore.data.first()[key])

        UserSettings.setKeepScreenOn(context, true)
        withTimeout(10_000L.milliseconds) { context.dataStore.data.first { it[key] == true } }

        // Simulate loading preferences into the initial in-memory state.
        UserSettings.keepScreenOn.value = false
        UserSettings.init(context)
        awaitKeepScreenOn(true)

        // Existing installations have no value for the new preference.
        context.dataStore.edit { it.remove(key) }
        awaitKeepScreenOn(false)

        UserSettings.setKeepScreenOn(context, true)
        withTimeout(10_000L.milliseconds) { context.dataStore.data.first { it[key] == true } }
        awaitKeepScreenOn(true)
        UserSettings.resetSettings(context)
        withTimeout(10_000L.milliseconds) { context.dataStore.data.first { it[key] == false } }
        awaitKeepScreenOn(false)
    }

    private suspend fun awaitKeepScreenOn(expected: Boolean) {
        withTimeout(10_000L.milliseconds) {
            while (UserSettings.keepScreenOn.value != expected) delay(10L.milliseconds)
        }
    }
}
