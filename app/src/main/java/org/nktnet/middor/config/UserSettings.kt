package org.nktnet.middor.config

import android.content.Context
import android.util.Log
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.nktnet.middor.R
import org.nktnet.middor.managers.ToastManager

private val TOUCH_MODE_KEY = stringPreferencesKey("user_settings.touch_mode")
private val LEGACY_TOUCH_CONTROLS_KEY = booleanPreferencesKey("user_settings.touch_controls")

internal object TouchModeMigration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        currentData[LEGACY_TOUCH_CONTROLS_KEY] != null

    override suspend fun migrate(currentData: Preferences): Preferences =
        currentData.toMutablePreferences().apply {
            if (TouchMode.entries.none { it.name == get(TOUCH_MODE_KEY) }) {
                val mode = if (get(LEGACY_TOUCH_CONTROLS_KEY) == false) {
                    TouchMode.BLOCKED
                } else {
                    TouchMode.REMAPPED
                }
                this[TOUCH_MODE_KEY] = mode.name
            }
            remove(LEGACY_TOUCH_CONTROLS_KEY)
        }

    override suspend fun cleanUp() = Unit
}

internal val Context.dataStore by preferencesDataStore(
    name = "user_settings",
    produceMigrations = { listOf(TouchModeMigration) }
)

internal enum class SettingsLoadState {
    LOADING, READY, FAILED
}

object UserSettings {
    private object Keys {
        val THEME_KEY = stringPreferencesKey("user_settings.theme_option")
        val START_ON_LAUNCH_KEY = booleanPreferencesKey("user_settings.start_on_launch")
        val KEEP_SCREEN_ON_KEY = booleanPreferencesKey("user_settings.keep_screen_on")
        val FLIP_DISPLAY_KEY = booleanPreferencesKey("user_settings.flip_horizontally")
        val UPSIDE_DOWN_KEY = booleanPreferencesKey("user_settings.upside_down")
        val REMOVE_SYSTEM_BARS_KEY = booleanPreferencesKey("user_settings.remove_system_bars")
        val START_DELAY_SECONDS_KEY = intPreferencesKey("user_settings.start_delay_seconds")
        val TOUCH_FEEDBACK_KEY = booleanPreferencesKey("user_settings.touch_feedback")
        // Retain the old close-button preference keys for existing installations.
        val MENU_POSITION_KEY = stringPreferencesKey("user_settings.close_button_position")
        val MENU_X_KEY = floatPreferencesKey("user_settings.close_button_x")
        val MENU_Y_KEY = floatPreferencesKey("user_settings.close_button_y")
        val TAP_DURATION_KEY = intPreferencesKey("user_settings.tap_duration")
    }

    private object Defaults {
        val THEME = ThemeOption.SYSTEM
        const val START_ON_LAUNCH = false
        const val KEEP_SCREEN_ON = false
        const val FLIP_HORIZONTALLY = true
        const val ROTATE_180 = false
        const val REMOVE_SYSTEM_BARS = false
        const val START_DELAY_SECONDS = 0
        val TOUCH_MODE = TouchMode.REMAPPED
        const val TOUCH_FEEDBACK = false
        val MENU_POSITION = MenuPosition.DRAGGABLE
        const val TAP_DURATION = 40
    }

    val currentTheme: MutableState<ThemeOption> = mutableStateOf(Defaults.THEME)
    val startOnLaunch: MutableState<Boolean> = mutableStateOf(Defaults.START_ON_LAUNCH)
    val keepScreenOn: MutableState<Boolean> = mutableStateOf(Defaults.KEEP_SCREEN_ON)
    val flipHorizontally: MutableState<Boolean> = mutableStateOf(Defaults.FLIP_HORIZONTALLY)
    val rotate180: MutableState<Boolean> = mutableStateOf(Defaults.ROTATE_180)
    val removeSystemBars: MutableState<Boolean> = mutableStateOf(Defaults.REMOVE_SYSTEM_BARS)
    val startDelaySeconds: MutableState<Int> = mutableIntStateOf(Defaults.START_DELAY_SECONDS)
    val touchMode: MutableState<TouchMode> = mutableStateOf(Defaults.TOUCH_MODE)
    val touchFeedback: MutableState<Boolean> = mutableStateOf(Defaults.TOUCH_FEEDBACK)
    val menuPosition: MutableState<MenuPosition> =
        mutableStateOf(Defaults.MENU_POSITION)
    internal val menuLocation: MutableState<MenuLocation> =
        mutableStateOf(MenuLocation.DEFAULT)
    val tapDuration: MutableState<Int> = mutableIntStateOf(Defaults.TAP_DURATION)

    private val mutableLoadState = mutableStateOf(SettingsLoadState.LOADING)
    internal val loadState: State<SettingsLoadState> = mutableLoadState

    private const val TAG = "UserSettings"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var loadJob: Job? = null
    private var requestedRevision = 0L
    private var completedRevision = 0L

    private data class Write(
        val context: Context,
        val revision: Long,
        val transform: (MutablePreferences) -> Unit
    )

    private val writes = Channel<Write>(Channel.UNLIMITED)

    init {
        // One writer preserves the order of user actions, including Reset immediately
        // after edits. Only the application context lives beyond an Activity recreation.
        scope.launch {
            for (write in writes) {
                val store = write.context.dataStore
                val committed = try {
                    store.edit { write.transform(it) }
                } catch (e: IOException) {
                    Log.e(TAG, "Unable to save preferences", e)
                    ToastManager.show(write.context, write.context.getString(R.string.settings_save_error))
                    try {
                        store.data.first()
                    } catch (readError: IOException) {
                        Log.e(TAG, "Unable to restore saved preferences", readError)
                        null
                    }
                }
                synchronized(lock) {
                    completedRevision = write.revision
                    // An older disk update must not undo a newer optimistic UI edit.
                    if (completedRevision == requestedRevision && loadJob?.isActive == true &&
                        committed != null
                    ) {
                        publish(committed)
                    }
                }
            }
        }
    }

    private fun write(
        context: Context,
        updateState: () -> Unit,
        transform: (MutablePreferences) -> Unit
    ) {
        synchronized(lock) {
            Snapshot.withMutableSnapshot(updateState)
            check(writes.trySend(Write(context.applicationContext, ++requestedRevision, transform)).isSuccess)
        }
    }

    fun setTheme(context: Context, theme: ThemeOption) = write(
        context, { currentTheme.value = theme }
    ) { it[Keys.THEME_KEY] = theme.name }

    private fun <T> setPreference(
        context: Context,
        key: Preferences.Key<T>,
        state: MutableState<T>,
        value: T
    ) = write(context, { state.value = value }) { it[key] = value }

    fun setStartOnLaunch(context: Context, value: Boolean) =
        setPreference(context, Keys.START_ON_LAUNCH_KEY, startOnLaunch, value)

    fun setKeepScreenOn(context: Context, value: Boolean) =
        setPreference(context, Keys.KEEP_SCREEN_ON_KEY, keepScreenOn, value)

    fun setFlipHorizontally(context: Context, value: Boolean) =
        setPreference(context, Keys.FLIP_DISPLAY_KEY, flipHorizontally, value)

    fun setRotate180(context: Context, value: Boolean) =
        setPreference(context, Keys.UPSIDE_DOWN_KEY, rotate180, value)

    fun setRemoveSystemBars(context: Context, value: Boolean) =
        setPreference(context, Keys.REMOVE_SYSTEM_BARS_KEY, removeSystemBars, value)

    fun setStartDelay(context: Context, seconds: Int) =
        setPreference(
            context,
            Keys.START_DELAY_SECONDS_KEY,
            startDelaySeconds,
            seconds.coerceIn(0, 60)
        )

    fun setTouchMode(context: Context, mode: TouchMode) = write(
        context, { touchMode.value = mode }
    ) { prefs ->
        prefs[TOUCH_MODE_KEY] = mode.name
        prefs.remove(LEGACY_TOUCH_CONTROLS_KEY)
    }

    fun setTouchFeedback(context: Context, value: Boolean) =
        setPreference(context, Keys.TOUCH_FEEDBACK_KEY, touchFeedback, value)

    fun setMenuPosition(context: Context, value: MenuPosition) = write(
        context, { menuPosition.value = value }
    ) { it[Keys.MENU_POSITION_KEY] = value.name }

    internal fun setMenuLocation(context: Context, value: MenuLocation) {
        val location = value.clamped()
        write(context, { menuLocation.value = location }) { prefs ->
            prefs[Keys.MENU_X_KEY] = location.x
            prefs[Keys.MENU_Y_KEY] = location.y
        }
    }

    fun setTapDuration(context: Context, value: Int) =
        setPreference(context, Keys.TAP_DURATION_KEY, tapDuration, value.coerceIn(16, 200))

    fun resetSettings(context: Context) = write(context, { applyValues(emptyPreferences()) }) { prefs ->
        prefs[Keys.THEME_KEY] = Defaults.THEME.name
        prefs[Keys.START_ON_LAUNCH_KEY] = Defaults.START_ON_LAUNCH
        prefs[Keys.KEEP_SCREEN_ON_KEY] = Defaults.KEEP_SCREEN_ON
        prefs[Keys.FLIP_DISPLAY_KEY] = Defaults.FLIP_HORIZONTALLY
        prefs[Keys.UPSIDE_DOWN_KEY] = Defaults.ROTATE_180
        prefs[Keys.REMOVE_SYSTEM_BARS_KEY] = Defaults.REMOVE_SYSTEM_BARS
        prefs[Keys.START_DELAY_SECONDS_KEY] = Defaults.START_DELAY_SECONDS
        prefs[TOUCH_MODE_KEY] = Defaults.TOUCH_MODE.name
        prefs.remove(LEGACY_TOUCH_CONTROLS_KEY)
        prefs[Keys.TOUCH_FEEDBACK_KEY] = Defaults.TOUCH_FEEDBACK
        prefs[Keys.MENU_POSITION_KEY] = Defaults.MENU_POSITION.name
        prefs[Keys.MENU_X_KEY] = MenuLocation.DEFAULT.x
        prefs[Keys.MENU_Y_KEY] = MenuLocation.DEFAULT.y
        prefs[Keys.TAP_DURATION_KEY] = Defaults.TAP_DURATION
    }

    fun init(context: Context) {
        val appContext = context.applicationContext
        synchronized(lock) {
            if (loadJob?.isActive == true) return
            mutableLoadState.value = SettingsLoadState.LOADING
            loadJob = scope.launch {
                val store = appContext.dataStore
                try {
                    store.data.collectLatest {
                        val revision = synchronized(lock) {
                            if (requestedRevision != completedRevision) return@collectLatest
                            requestedRevision
                        }
                        // A queued emission can describe an older write. Read the current
                        // snapshot and discard it if another user action has intervened.
                        val latest = store.data.first()
                        synchronized(lock) {
                            if (requestedRevision == revision && completedRevision == revision) {
                                publish(latest)
                            }
                        }
                    }
                } catch (e: IOException) {
                    Log.e(TAG, "Unable to load preferences", e)
                    synchronized(lock) {
                        loadJob = null
                        mutableLoadState.value = SettingsLoadState.FAILED
                    }
                }
            }
        }
    }

    private fun publish(prefs: Preferences) = Snapshot.withMutableSnapshot {
        applyValues(prefs)
        // The launch flow may proceed only after the migrated preferences are visible.
        mutableLoadState.value = SettingsLoadState.READY
    }

    private fun applyValues(prefs: Preferences) {
        currentTheme.value = ThemeOption.entries.find {
            it.name == prefs[Keys.THEME_KEY]
        } ?: Defaults.THEME
        startOnLaunch.value = prefs[Keys.START_ON_LAUNCH_KEY] ?: Defaults.START_ON_LAUNCH
        keepScreenOn.value = prefs[Keys.KEEP_SCREEN_ON_KEY] ?: Defaults.KEEP_SCREEN_ON
        flipHorizontally.value = prefs[Keys.FLIP_DISPLAY_KEY] ?: Defaults.FLIP_HORIZONTALLY
        rotate180.value = prefs[Keys.UPSIDE_DOWN_KEY] ?: Defaults.ROTATE_180
        removeSystemBars.value = prefs[Keys.REMOVE_SYSTEM_BARS_KEY] ?: Defaults.REMOVE_SYSTEM_BARS
        startDelaySeconds.value = (prefs[Keys.START_DELAY_SECONDS_KEY] ?: Defaults.START_DELAY_SECONDS)
            .coerceIn(0, 60)
        touchMode.value = TouchMode.entries.find {
            it.name == prefs[TOUCH_MODE_KEY]
        } ?: Defaults.TOUCH_MODE
        touchFeedback.value = prefs[Keys.TOUCH_FEEDBACK_KEY] ?: Defaults.TOUCH_FEEDBACK
        menuPosition.value = MenuPosition.entries.find {
            it.name == prefs[Keys.MENU_POSITION_KEY]
        } ?: Defaults.MENU_POSITION
        menuLocation.value = MenuLocation(
            prefs[Keys.MENU_X_KEY] ?: MenuLocation.DEFAULT.x,
            prefs[Keys.MENU_Y_KEY] ?: MenuLocation.DEFAULT.y
        ).clamped()
        tapDuration.value = (prefs[Keys.TAP_DURATION_KEY] ?: Defaults.TAP_DURATION).coerceIn(16, 200)
    }
}
