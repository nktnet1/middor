package org.nktnet.middor.config

import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TouchModeMigrationTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val legacyKey = booleanPreferencesKey("user_settings.touch_controls")
    private val modeKey = stringPreferencesKey("user_settings.touch_mode")
    private val keepScreenOnKey = booleanPreferencesKey("user_settings.keep_screen_on")

    @Test
    fun legacyValuesAreMigratedOnceAndPersistAcrossReopening() = runBlocking {
        withTimeout(20.seconds) {
            for ((legacy, mode) in listOf(true to TouchMode.REMAPPED, false to TouchMode.BLOCKED)) {
                val file = File(folder.root, "legacy-$legacy.preferences_pb")
                withStore(file) { store ->
                    store.edit {
                        it[legacyKey] = legacy
                        it[keepScreenOnKey] = true
                    }
                }
                withStore(file, listOf(TouchModeMigration)) { store ->
                    val prefs = store.data.first()
                    assertEquals(mode.name, prefs[modeKey])
                    assertNull(prefs[legacyKey])
                    assertEquals(true, prefs[keepScreenOnKey])
                    assertFalse(TouchModeMigration.shouldMigrate(prefs))
                }
                // Read without a migration to prove the change was persisted.
                withStore(file) { store ->
                    assertEquals(mode.name, store.data.first()[modeKey])
                    assertNull(store.data.first()[legacyKey])
                }
            }
        }
    }

    @Test
    fun anExistingNewModeWinsOverALegacyValue() = runBlocking {
        withTimeout(10.seconds) {
            val file = File(folder.root, "existing.preferences_pb")
            withStore(file) { store ->
                store.edit {
                    it[legacyKey] = false
                    it[modeKey] = TouchMode.PASSTHROUGH.name
                }
            }
            withStore(file, listOf(TouchModeMigration)) { store ->
                val prefs = store.data.first()
                assertEquals(TouchMode.PASSTHROUGH.name, prefs[modeKey])
                assertNull(prefs[legacyKey])
            }
        }
    }

    @Test
    fun touchModesRequireOnlyTheirOwnWindowPermission() {
        assertTrue(TouchMode.REMAPPED.requiresAccessibility)
        assertFalse(TouchMode.REMAPPED.requiresOverlayPermission)
        assertFalse(TouchMode.BLOCKED.requiresAccessibility)
        assertTrue(TouchMode.BLOCKED.requiresOverlayPermission)
        assertTrue(TouchMode.PASSTHROUGH.requiresAccessibility)
        assertFalse(TouchMode.PASSTHROUGH.requiresOverlayPermission)
    }

    private suspend fun withStore(
        file: File,
        migrations: List<DataMigration<Preferences>> = emptyList(),
        block: suspend (DataStore<Preferences>) -> Unit
    ) {
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(
            migrations = migrations,
            scope = CoroutineScope(Dispatchers.IO + job)
        ) { file }
        try {
            block(store)
        } finally {
            job.cancelAndJoin()
        }
    }
}
