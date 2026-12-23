package org.nktnet.middor.config

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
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
    fun preferencesUseDefaultsPersistAndReset() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val key = booleanPreferencesKey("user_settings.keep_screen_on")
        val modeKey = stringPreferencesKey("user_settings.touch_mode")
        val legacyKey = booleanPreferencesKey("user_settings.touch_controls")
        val positionKey = stringPreferencesKey("user_settings.close_button_position")
        val xKey = floatPreferencesKey("user_settings.close_button_x")
        val yKey = floatPreferencesKey("user_settings.close_button_y")
        assertFalse(UserSettings.keepScreenOn.value)
        assertNull(context.dataStore.data.first()[key])
        assertEquals(TouchMode.REMAPPED, UserSettings.touchMode.value)
        assertNull(context.dataStore.data.first()[modeKey])
        assertEquals(MenuPosition.DRAGGABLE, UserSettings.menuPosition.value)
        assertEquals(MenuLocation(1f, 0f), UserSettings.menuLocation.value)
        assertNull(context.dataStore.data.first()[positionKey])
        assertNull(context.dataStore.data.first()[xKey])
        assertNull(context.dataStore.data.first()[yKey])

        UserSettings.setKeepScreenOn(context, true)
        withTimeout(10_000L.milliseconds) { context.dataStore.data.first { it[key] == true } }
        UserSettings.setTouchMode(context, TouchMode.PASSTHROUGH)
        withTimeout(10_000L.milliseconds) {
            context.dataStore.data.first { it[modeKey] == TouchMode.PASSTHROUGH.name }
        }
        val dragged = MenuLocation(0.25f, 0.75f)
        UserSettings.setMenuPosition(context, MenuPosition.DRAGGABLE)
        UserSettings.setMenuLocation(context, MenuLocation(0.8f, 0.2f))
        UserSettings.setMenuLocation(context, dragged)
        withTimeout(10_000L.milliseconds) {
            context.dataStore.data.first {
                it[positionKey] == MenuPosition.DRAGGABLE.name &&
                    it[xKey] == dragged.x && it[yKey] == dragged.y
            }
        }

        // Simulate loading preferences into the initial in-memory state.
        UserSettings.keepScreenOn.value = false
        UserSettings.touchMode.value = TouchMode.REMAPPED
        UserSettings.menuPosition.value = MenuPosition.TOP_RIGHT
        UserSettings.menuLocation.value = MenuLocation.DEFAULT
        UserSettings.init(context)
        awaitKeepScreenOn(true)
        awaitTouchMode(TouchMode.PASSTHROUGH)
        awaitMenuLocation(dragged, MenuPosition.DRAGGABLE)

        // Existing installations have no value for the new preference.
        context.dataStore.edit {
            it.remove(key)
            it.remove(modeKey)
            it.remove(positionKey)
            it.remove(xKey)
            it.remove(yKey)
        }
        awaitKeepScreenOn(false)
        awaitTouchMode(TouchMode.REMAPPED)
        awaitMenuLocation(MenuLocation.DEFAULT, MenuPosition.DRAGGABLE)

        // All previously saved fixed corners, including the old default, stay fixed.
        for (corner in MenuPosition.entries.filter { it != MenuPosition.DRAGGABLE }) {
            context.dataStore.edit { it[positionKey] = corner.name }
            awaitMenuLocation(MenuLocation.DEFAULT, corner)
        }
        context.dataStore.edit { it.remove(positionKey) }
        awaitMenuLocation(MenuLocation.DEFAULT, MenuPosition.DRAGGABLE)

        // Clamp corrupted coordinates when loading an existing preference.
        context.dataStore.edit {
            it[xKey] = Float.NaN
            it[yKey] = 2f
        }
        awaitMenuLocation(MenuLocation(1f, 1f), MenuPosition.DRAGGABLE)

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
        UserSettings.setMenuPosition(context, MenuPosition.TOP_LEFT)
        withTimeout(10_000L.milliseconds) {
            context.dataStore.data.first { it[positionKey] == MenuPosition.TOP_LEFT.name }
        }
        awaitMenuLocation(MenuLocation(1f, 1f), MenuPosition.TOP_LEFT)
        UserSettings.setMenuLocation(context, MenuLocation(0.5f, 0.5f))
        UserSettings.resetSettings(context)
        withTimeout(10_000L.milliseconds) {
            context.dataStore.data.first {
                it[key] == false && it[modeKey] == TouchMode.REMAPPED.name &&
                    it[positionKey] == MenuPosition.DRAGGABLE.name &&
                    it[xKey] == MenuLocation.DEFAULT.x && it[yKey] == MenuLocation.DEFAULT.y
            }
        }
        awaitKeepScreenOn(false)
        awaitTouchMode(TouchMode.REMAPPED)
        awaitMenuLocation(MenuLocation.DEFAULT, MenuPosition.DRAGGABLE)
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

    private suspend fun awaitMenuLocation(
        location: MenuLocation,
        position: MenuPosition
    ) {
        withTimeout(10_000L.milliseconds) {
            while (UserSettings.menuLocation.value != location ||
                UserSettings.menuPosition.value != position
            ) delay(10L.milliseconds)
        }
    }
}
