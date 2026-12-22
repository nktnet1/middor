package org.nktnet.middor.config

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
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
    fun keepScreenOnAndTouchModeUseDefaultsPersistAndReset() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val key = booleanPreferencesKey("user_settings.keep_screen_on")
        val modeKey = stringPreferencesKey("user_settings.touch_mode")
        val legacyKey = booleanPreferencesKey("user_settings.touch_controls")
        assertFalse(UserSettings.keepScreenOn.value)
        assertNull(context.dataStore.data.first()[key])
        assertEquals(TouchMode.REMAPPED, UserSettings.touchMode.value)
        assertNull(context.dataStore.data.first()[modeKey])

        UserSettings.setKeepScreenOn(context, true)
        withTimeout(10_000L.milliseconds) { context.dataStore.data.first { it[key] == true } }
        UserSettings.setTouchMode(context, TouchMode.PASSTHROUGH)
        withTimeout(10_000L.milliseconds) {
            context.dataStore.data.first { it[modeKey] == TouchMode.PASSTHROUGH.name }
        }

        // Simulate loading preferences into the initial in-memory state.
        UserSettings.keepScreenOn.value = false
        UserSettings.touchMode.value = TouchMode.REMAPPED
        UserSettings.init(context)
        awaitKeepScreenOn(true)
        awaitTouchMode(TouchMode.PASSTHROUGH)

        // Existing installations have no value for the new preference.
        context.dataStore.edit {
            it.remove(key)
            it.remove(modeKey)
        }
        awaitKeepScreenOn(false)
        awaitTouchMode(TouchMode.REMAPPED)

        UserSettings.setKeepScreenOn(context, true)
        withTimeout(10_000L.milliseconds) { context.dataStore.data.first { it[key] == true } }
        awaitKeepScreenOn(true)
        UserSettings.setTouchMode(context, TouchMode.BLOCKED)
        withTimeout(10_000L.milliseconds) {
            context.dataStore.data.first { it[modeKey] == TouchMode.BLOCKED.name }
        }
        awaitTouchMode(TouchMode.BLOCKED)
        // Reset must not allow a leftover legacy preference to revive Blocked mode.
        context.dataStore.edit { it[legacyKey] = false }
        UserSettings.resetSettings(context)
        withTimeout(10_000L.milliseconds) {
            context.dataStore.data.first {
                it[key] == false && it[modeKey] == TouchMode.REMAPPED.name
            }
        }
        awaitKeepScreenOn(false)
        awaitTouchMode(TouchMode.REMAPPED)
        assertNull(context.dataStore.data.first()[legacyKey])
    }

    private suspend fun awaitKeepScreenOn(expected: Boolean) {
        withTimeout(10_000L.milliseconds) {
            while (UserSettings.keepScreenOn.value != expected) delay(10L.milliseconds)
        }
    }

    private suspend fun awaitTouchMode(expected: TouchMode) {
        withTimeout(10_000L.milliseconds) {
            while (UserSettings.touchMode.value != expected) delay(10L.milliseconds)
        }
    }
}
