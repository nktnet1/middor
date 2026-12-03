package org.nktnet.middor.managers

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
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
                try {
                    onCaptureResult(result.resultCode, data)
                } catch (_: RuntimeException) {
                    MirrorInputService.connected?.releasePreparedInput()
                    ToastManager.show(activity, activity.getString(R.string.mirror_capture_error))
                }
            } else {
                MirrorInputService.connected?.releasePreparedInput()
            }
        }

    fun requestCapture() {
        if (UserSettings.touchControls.value &&
            MirrorInputService.connected?.prepareInput() != true
        ) {
            ToastManager.show(
                activity, activity.getString(R.string.settings_accessibility_not_connected)
            )
            return
        }
        try {
            val mpm = activity.getSystemService(
                Context.MEDIA_PROJECTION_SERVICE
            ) as MediaProjectionManager
            launcher.launch(
                mpm.createScreenCaptureIntent(
                    MediaProjectionConfig.createConfigForUserChoice()
                )
            )
        } catch (e: Exception) {
            MirrorInputService.connected?.releasePreparedInput()
            ToastManager.show(
                activity,
                activity.getString(
                    R.string.toast_error,
                    e.message
                )
            )
        }
    }
}
