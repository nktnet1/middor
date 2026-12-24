package org.nktnet.middor.managers

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import org.nktnet.middor.R
import org.nktnet.middor.config.UserSettings
import org.nktnet.middor.services.MirrorInputService

class ScreenCaptureManager(
    private val activity: ComponentActivity,
    private val onCaptureResult: (resultCode: Int, data: Intent) -> Unit
) {
    private val launcher: ActivityResultLauncher<Intent> =
        activity.registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                Log.d(TAG, "Screen sharing approved")
                try {
                    onCaptureResult(result.resultCode, data)
                } catch (e: RuntimeException) {
                    Log.e(TAG, "Unable to start mirror service", e)
                    ToastManager.show(activity, activity.getString(R.string.mirror_capture_error))
                }
            } else {
                Log.d(TAG, "Screen sharing ended without approval")
            }
        }

    fun requestCapture() {
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val mode = UserSettings.touchMode.value
        if (mode.requiresAccessibility && MirrorInputService.connected == null) {
            ToastManager.show(
                activity, activity.getString(R.string.settings_accessibility_not_connected)
            )
            return
        }
        if (mode.requiresOverlayPermission && !Settings.canDrawOverlays(activity)) {
            ToastManager.show(
                activity,
                activity.getString(
                    R.string.settings_overlay_permission_error,
                    activity.getString(R.string.app_name)
                )
            )
            return
        }
        try {
            val mpm = activity.getSystemService(
                Context.MEDIA_PROJECTION_SERVICE
            ) as MediaProjectionManager
            Log.d(TAG, "Opening the screen sharing picker")
            launcher.launch(
                mpm.createScreenCaptureIntent(
                    MediaProjectionConfig.createConfigForUserChoice()
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Unable to open the screen sharing picker", e)
            ToastManager.show(
                activity,
                activity.getString(
                    R.string.toast_error,
                    e.message
                )
            )
        }
    }

    private companion object {
        const val TAG = "ScreenCaptureManager"
    }
}
