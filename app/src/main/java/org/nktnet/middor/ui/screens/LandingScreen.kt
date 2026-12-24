package org.nktnet.middor.ui.screens

import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavController
import org.nktnet.middor.R
import org.nktnet.middor.config.Screen
import org.nktnet.middor.config.SettingsLoadState
import org.nktnet.middor.config.UserSettings
import org.nktnet.middor.managers.MirrorStartController
import org.nktnet.middor.managers.ToastManager
import org.nktnet.middor.services.MirrorInputService
import org.nktnet.middor.ui.ThemeDropdownIcon
import org.nktnet.middor.ui.components.Android14Qpr2Note
import org.nktnet.middor.ui.components.AppLogo

@Composable
internal fun LandingScreen(
    navController: NavController,
    startController: MirrorStartController,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val delaySeconds = startController.delaySeconds
    val settingsReady = UserSettings.loadState.value == SettingsLoadState.READY

    DisposableEffect(lifecycleOwner, startController) {
        startController.attach(lifecycleOwner)
        onDispose {
            startController.detach(lifecycleOwner)
        }
    }

    fun startMirrorOverlay() {
        if (!settingsReady || !startController.isResumed || startController.delaySeconds >= 0) return
        val mode = UserSettings.touchMode.value
        if (mode.requiresAccessibility && !MirrorInputService.isEnabled(context)) {
            ToastManager.show(
                context,
                resources.getString(R.string.settings_accessibility_permission_error)
            )
            navController.navigate(Screen.Settings.route)
            return
        }
        if (mode.requiresAccessibility && MirrorInputService.connected == null) {
            ToastManager.show(
                context,
                resources.getString(R.string.settings_accessibility_not_connected)
            )
            return
        }
        if (mode.requiresOverlayPermission && !Settings.canDrawOverlays(context)) {
            ToastManager.show(
                context,
                resources.getString(
                    R.string.settings_overlay_permission_error,
                    resources.getString(R.string.app_name)
                )
            )
            navController.navigate(Screen.Settings.route)
            return
        }

        startController.start(UserSettings.startDelaySeconds.value)
    }

    fun navigateWithCancel(route: String) {
        startController.stop()
        navController.navigate(route)
    }

    LaunchedEffect(settingsReady, startController.isResumed, startController.automaticStartPending) {
        startController.attemptAutomaticStart(settingsReady, UserSettings.startOnLaunch.value, ::startMirrorOverlay)
    }

    Box(
        modifier = Modifier
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(top = 8.dp, start = 4.dp, end = 4.dp)
            .fillMaxSize()
    ) {
        Column(
            modifier = Modifier.align(Alignment.TopStart)
        ) {
            ThemeDropdownIcon()
            IconButton(
                onClick = { navigateWithCancel(Screen.Info.route) },
                modifier = Modifier.size(42.dp),
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.info_24px),
                    contentDescription = stringResource(
                        R.string.landing_info_content_description
                    ),
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }
        }

        Column(
            modifier = Modifier.align(Alignment.TopEnd)
        ) {
            IconButton(
                onClick = { navigateWithCancel(Screen.Settings.route) },
                modifier = Modifier.size(42.dp),
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.settings_24px),
                    contentDescription = stringResource(
                        R.string.landing_settings_content_description
                    ),
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }
            IconButton(
                onClick = { navigateWithCancel(Screen.Help.route) },
                modifier = Modifier.size(42.dp),
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.help_24px),
                    contentDescription = stringResource(
                        R.string.help_icon_content_description
                    ),
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.9f)
        ) {
            AppLogo()
            Spacer(Modifier.height(24.dp))
            Button(
                enabled = settingsReady && startController.isResumed && delaySeconds != 0,
                onClick = {
                    startController.consumeAutomaticStart()
                    if (startController.delaySeconds > 0) {
                        startController.cancel()
                    } else {
                        startMirrorOverlay()
                    }
                },
                colors = if (delaySeconds > 0)
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    )
                else
                    ButtonDefaults.buttonColors(),
                modifier = Modifier
                    .height(60.dp)
                    .widthIn(max = 300.dp)
                    .fillMaxWidth(0.9f)
            ) {
                Text(
                    when {
                        delaySeconds > 0 -> {
                            pluralStringResource(
                                id = R.plurals.button_starting_in_seconds,
                                count = delaySeconds,
                                delaySeconds
                            )
                        }
                        delaySeconds == 0 -> {
                            stringResource(
                                R.string.button_starting_now
                            )
                        }
                        else -> {
                            stringResource(
                                R.string.button_start_mirror_display,
                            )
                        }
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    autoSize = TextAutoSize.StepBased(
                        minFontSize = 8.sp,
                        maxFontSize = 28.sp
                    ),
                )
            }

            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                Spacer(Modifier.height(8.dp))
                Android14Qpr2Note()
            }
        }
    }
}
