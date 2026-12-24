package org.nktnet.middor

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowInsetsControllerCompat
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import org.nktnet.middor.config.Screen
import org.nktnet.middor.config.SettingsLoadState
import org.nktnet.middor.config.ThemeOption
import org.nktnet.middor.config.UserSettings
import org.nktnet.middor.managers.MirrorStartController
import org.nktnet.middor.managers.ScreenCaptureManager
import org.nktnet.middor.services.MirrorService
import org.nktnet.middor.ui.screens.HelpScreen
import org.nktnet.middor.ui.screens.InfoScreen
import org.nktnet.middor.ui.screens.LandingScreen
import org.nktnet.middor.ui.screens.SettingsScreen
import org.nktnet.middor.ui.theme.MiddorTheme

class MainActivity : ComponentActivity() {
    private lateinit var screenCaptureManager: ScreenCaptureManager
    private lateinit var startController: MirrorStartController
    private var stopIntentHandled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        UserSettings.init(applicationContext)

        screenCaptureManager = ScreenCaptureManager(this) { resultCode, data ->
            val serviceIntent = Intent(this, MirrorService::class.java)
                .apply {
                    action = MirrorService.ACTION_START_OVERLAY
                    putExtra(MirrorService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(MirrorService.EXTRA_RESULT_INTENT, data)
                }
            startForegroundService(serviceIntent)
        }

        stopIntentHandled = savedInstanceState?.getBoolean(STOP_INTENT_HANDLED) ?: false
        val stoppingFromNotification = !stopIntentHandled &&
            intent.action == MirrorService.ACTION_STOP_SERVICE
        startController = MirrorStartController(
            automaticStartPending = !stoppingFromNotification &&
                (savedInstanceState?.getBoolean(AUTOMATIC_START_PENDING) ?: true),
            requestCapture = screenCaptureManager::requestCapture
        )
        if (stoppingFromNotification) stopFromNotification()

        setContent {
            val themeOption by UserSettings.currentTheme
            val settingsLoadState by UserSettings.loadState
            val isDarkTheme = resolveTheme(themeOption)
            val navController = rememberNavController()

            val insetsController = remember(window) {
                window?.let { WindowInsetsControllerCompat(it, it.decorView) }
            }

            LaunchedEffect(isDarkTheme) {
                insetsController?.isAppearanceLightStatusBars = !isDarkTheme
                insetsController?.isAppearanceLightNavigationBars = !isDarkTheme
            }

            MiddorTheme(darkTheme = isDarkTheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    if (settingsLoadState == SettingsLoadState.READY) {
                        NavHost(
                            navController = navController,
                            startDestination = Screen.Landing.route
                        ) {
                            composable(Screen.Landing.route) {
                                LandingScreen(navController, startController)
                            }
                            composable(Screen.Settings.route) {
                                SettingsScreen(navController)
                            }
                            composable(Screen.Info.route) {
                                InfoScreen(navController)
                            }
                            composable(Screen.Help.route) {
                                HelpScreen(navController)
                            }
                        }
                    } else {
                        PreferencesLoading(settingsLoadState)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        when (intent.action) {
            MirrorService.ACTION_STOP_SERVICE -> {
                stopFromNotification()
            }
            else -> Unit
        }
    }

    private fun stopFromNotification() {
        stopIntentHandled = true
        startController.stop()
        stopService(Intent(this, MirrorService::class.java))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(AUTOMATIC_START_PENDING, startController.automaticStartPending)
        outState.putBoolean(STOP_INTENT_HANDLED, stopIntentHandled)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        startController.close()
        if (!isChangingConfigurations) {
            stopService(Intent(this, MirrorService::class.java))
        }
        super.onDestroy()
    }

    @Composable
    private fun PreferencesLoading(state: SettingsLoadState) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)
        ) {
            if (state == SettingsLoadState.FAILED) {
                Text(stringResource(R.string.settings_load_error))
                Button(onClick = { UserSettings.init(applicationContext) }) {
                    Text(stringResource(R.string.settings_load_retry))
                }
            } else {
                CircularProgressIndicator()
            }
        }
    }

    @Composable
    private fun resolveTheme(theme: ThemeOption): Boolean {
        return when (theme) {
            ThemeOption.SYSTEM -> isSystemInDarkTheme()
            ThemeOption.DARK -> true
            ThemeOption.LIGHT -> false
        }
    }

    private companion object {
        const val AUTOMATIC_START_PENDING = "automatic_start_pending"
        const val STOP_INTENT_HANDLED = "stop_intent_handled"
    }
}
