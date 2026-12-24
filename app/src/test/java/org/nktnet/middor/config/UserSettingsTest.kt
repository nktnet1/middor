package org.nktnet.middor.config

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.milliseconds

@RunWith(RobolectricTestRunner::class)
// This test also represents a fresh process and starts a long-lived collector.
// Isolate it from the Activity and service sandboxes, not just their test fixtures.
@Config(sdk = [34], instrumentedPackages = ["org.nktnet.middor.config"])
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
        val startKey = booleanPreferencesKey("user_settings.start_on_launch")
        val delayKey = intPreferencesKey("user_settings.start_delay_seconds")
        assertEquals(SettingsLoadState.LOADING, UserSettings.loadState.value)
        assertFalse(UserSettings.keepScreenOn.value)
        assertNull(context.dataStore.data.first()[key])
        assertEquals(TouchMode.REMAPPED, UserSettings.touchMode.value)
        assertNull(context.dataStore.data.first()[modeKey])
        assertEquals(MenuPosition.DRAGGABLE, UserSettings.menuPosition.value)
        assertEquals(MenuLocation(1f, 0f), UserSettings.menuLocation.value)
        assertNull(context.dataStore.data.first()[positionKey])
        assertNull(context.dataStore.data.first()[xKey])
        assertNull(context.dataStore.data.first()[yKey])

        // A fresh process must load a complete, already-persisted preference snapshot
        // before the launch flow can run.
        val restoredLocation = MenuLocation(0.1f, 0.3f)
        val dragged = MenuLocation(0.25f, 0.75f)
        context.dataStore.edit {
            it[key] = true
            it[modeKey] = TouchMode.PASSTHROUGH.name
            it[positionKey] = MenuPosition.DRAGGABLE.name
            it[xKey] = restoredLocation.x
            it[yKey] = restoredLocation.y
            it[startKey] = true
            it[delayKey] = 7
        }
        assertEquals(SettingsLoadState.LOADING, UserSettings.loadState.value)
        UserSettings.init(context)
        withTimeout(10_000L.milliseconds) {
            while (UserSettings.loadState.value != SettingsLoadState.READY) delay(10L.milliseconds)
        }
        assertTrue(UserSettings.startOnLaunch.value)
        assertEquals(7, UserSettings.startDelaySeconds.value)
        assertEquals(TouchMode.PASSTHROUGH, UserSettings.touchMode.value)
        awaitKeepScreenOn(true)
        awaitTouchMode(TouchMode.PASSTHROUGH)
        awaitMenuLocation(restoredLocation, MenuPosition.DRAGGABLE)

        UserSettings.setKeepScreenOn(context, false)
        withTimeout(10_000L.milliseconds) { context.dataStore.data.first { it[key] == false } }
        UserSettings.setKeepScreenOn(context, true)
        withTimeout(10_000L.milliseconds) { context.dataStore.data.first { it[key] == true } }
        UserSettings.setTouchMode(context, TouchMode.BLOCKED)
        withTimeout(10_000L.milliseconds) {
            context.dataStore.data.first { it[modeKey] == TouchMode.BLOCKED.name }
        }
        UserSettings.setTouchMode(context, TouchMode.PASSTHROUGH)
        withTimeout(10_000L.milliseconds) {
            context.dataStore.data.first { it[modeKey] == TouchMode.PASSTHROUGH.name }
        }
        UserSettings.setMenuPosition(context, MenuPosition.DRAGGABLE)
        UserSettings.setMenuLocation(context, MenuLocation(0.8f, 0.2f))
        UserSettings.setMenuLocation(context, dragged)
        withTimeout(10_000L.milliseconds) {
            context.dataStore.data.first {
                it[positionKey] == MenuPosition.DRAGGABLE.name &&
                    it[xKey] == dragged.x && it[yKey] == dragged.y
            }
        }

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

        // Slow storage must not let an earlier save overwrite a later mode selection
        // or reverse an immediately following Reset. Preserve unrelated preferences.
        val unrelatedKey = stringPreferencesKey("unknown.preference")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blocker = launch(Dispatchers.IO) {
            context.dataStore.edit {
                entered.complete(Unit)
                release.await()
                it[unrelatedKey] = "preserve"
            }
        }
        try {
            withTimeout(10_000L.milliseconds) { entered.await() }
            UserSettings.setTouchMode(context, TouchMode.PASSTHROUGH)
            UserSettings.setKeepScreenOn(context, true)
            UserSettings.setMenuPosition(context, MenuPosition.BOTTOM_LEFT)
            UserSettings.setMenuLocation(context, MenuLocation(0.1f, 0.8f))
            UserSettings.setStartOnLaunch(context, true)
            UserSettings.setStartDelay(context, 30)
            UserSettings.resetSettings(context)
            UserSettings.setTouchMode(context, TouchMode.BLOCKED)
            UserSettings.setMenuPosition(context, MenuPosition.TOP_LEFT)
            UserSettings.setStartDelay(context, 4)

            assertEquals(TouchMode.BLOCKED, UserSettings.touchMode.value)
            assertEquals(MenuPosition.TOP_LEFT, UserSettings.menuPosition.value)
            assertEquals(MenuLocation.DEFAULT, UserSettings.menuLocation.value)
            assertEquals(4, UserSettings.startDelaySeconds.value)
            assertFalse(UserSettings.keepScreenOn.value)
            assertFalse(UserSettings.startOnLaunch.value)
        } finally {
            release.complete(Unit)
        }
        blocker.join()
        val final = withTimeout(10_000L.milliseconds) {
            context.dataStore.data.first {
                it[modeKey] == TouchMode.BLOCKED.name && it[positionKey] == MenuPosition.TOP_LEFT.name &&
                    it[delayKey] == 4
            }
        }
        assertEquals(MenuLocation.DEFAULT.x, final[xKey])
        assertEquals(MenuLocation.DEFAULT.y, final[yKey])
        assertEquals(false, final[key])
        assertEquals(false, final[startKey])
        assertEquals("preserve", final[unrelatedKey])
        awaitTouchMode(TouchMode.BLOCKED)
        awaitKeepScreenOn(false)
        awaitMenuLocation(MenuLocation.DEFAULT, MenuPosition.TOP_LEFT)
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
