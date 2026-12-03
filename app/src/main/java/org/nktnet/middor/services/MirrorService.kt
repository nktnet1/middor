package org.nktnet.middor.services

import android.app.Activity
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Insets
import android.media.projection.MediaProjection
import android.os.IBinder
import android.util.Log
import android.view.TextureView
import android.view.WindowManager
import androidx.core.graphics.toColorInt
import org.nktnet.middor.R
import org.nktnet.middor.config.UserSettings
import org.nktnet.middor.managers.CustomNotificationManager
import org.nktnet.middor.managers.ToastManager
import org.nktnet.middor.utils.MirrorUtils

class MirrorService : Service() {

    private var projection: MediaProjection? = null
    private var inputService: MirrorInputService? = null
    private var captureSession: MirrorCaptureSession? = null
    private var viewOnlyOverlay: MirrorOverlayView? = null
    private val windowManager by lazy { getSystemService(WINDOW_SERVICE) as WindowManager }

    companion object {
        private const val TAG = "MirrorService"
        val CLOSE_BUTTON_COLOUR = "#80FF0000".toColorInt()
        const val ACTION_STOP_SERVICE = "org.nktnet.middor.action.STOP_SERVICE"
        const val ACTION_START_OVERLAY = "org.nktnet.middor.action.START_OVERLAY"
        const val VIRTUAL_DISPLAY_NAME = "mirror"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_INTENT = "extra_result_intent"
        const val EXTRA_CROP_TOP = "extra_crop_top"
        const val EXTRA_CROP_BOTTOM = "extra_crop_bottom"
        const val EXTRA_CROP_LEFT = "extra_crop_left"
        const val EXTRA_CROP_RIGHT = "extra_crop_right"
    }

    override fun onCreate() {
        super.onCreate()
        CustomNotificationManager.createNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                removeOverlay()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_OVERLAY -> {
                startForeground(
                    1,
                    CustomNotificationManager.buildNotification(this),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )

                val resultCode = intent.getIntExtra(
                    EXTRA_RESULT_CODE, Activity.RESULT_CANCELED
                )
                val data = intent.getParcelableExtra(
                    EXTRA_RESULT_INTENT, Intent::class.java
                ) ?: run {
                    stopSelf()
                    return START_NOT_STICKY
                }

                val crop = if (UserSettings.removeSystemBars.value) {
                    Insets.of(
                        intent.getIntExtra(EXTRA_CROP_LEFT, 0),
                        intent.getIntExtra(EXTRA_CROP_TOP, 0),
                        intent.getIntExtra(EXTRA_CROP_RIGHT, 0),
                        intent.getIntExtra(EXTRA_CROP_BOTTOM, 0)
                    )
                } else Insets.NONE
                startFullScreenOverlay(resultCode, data, crop)
                return START_NOT_STICKY
            }
            else -> Unit
        }
        return START_NOT_STICKY
    }

    private fun startFullScreenOverlay(resultCode: Int, data: Intent, crop: Insets) {
        if (captureSession != null) removeOverlay()
        val accessibility = MirrorInputService.connected
        if (UserSettings.touchControls.value && accessibility == null) {
            ToastManager.show(this, getString(R.string.settings_accessibility_not_connected))
            stopSelf()
            return
        }

        val textureView = TextureView(this)
        val flip = UserSettings.flipHorizontally.value
        val rotate = UserSettings.rotate180.value
        var captureVisible = false
        val capture = MirrorCaptureSession(
            densityDpi = { resources.displayMetrics.densityDpi },
            createDisplay = { w, h, density, surface ->
                projection?.let {
                    MirrorUtils.createVirtualDisplay(it, VIRTUAL_DISPLAY_NAME, w, h, density, surface)
                }
            },
            onGeometryChanged = { view, content ->
                MirrorUtils.updatePreview(textureView, view, content, crop, flip, rotate)
                inputService?.invalidateTouchTarget()
            },
            onFailure = {
                Log.e(TAG, "Unable to configure mirror capture surface", it)
                stopSelf()
            }
        )
        textureView.surfaceTextureListener = capture
        captureSession = capture
        projection = MirrorUtils.obtainProjection(
            context = this,
            resultCode = resultCode,
            data = data,
            onStop = { if (captureSession === capture) stopSelf() },
            onResize = capture::onCapturedContentResize,
            onVisibilityChanged = { visible ->
                if (captureSession === capture && captureVisible != visible) {
                    captureVisible = visible
                    inputService?.invalidateTouchTarget()
                }
            }
        )
        if (projection == null) {
            stopSelf()
            return
        }

        if (!UserSettings.touchControls.value) {
            try {
                val overlay = MirrorOverlayView(this).apply {
                    setup(textureView) { stopSelf() }
                }
                viewOnlyOverlay = overlay
                windowManager.addView(
                    overlay,
                    MirrorOverlayView.layoutParams(
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, touchable = true
                    )
                )
                return
            } catch (e: RuntimeException) {
                Log.e(TAG, "Unable to attach view-only mirror", e)
            }
        } else if (accessibility?.showMirror(
            textureView,
            visibleCaptureSize = { capture.activeCaptureSize.takeIf { captureVisible } },
            onClose = { stopSelf() }
        ) == true) {
            inputService = accessibility
            return
        }
        ToastManager.show(this, getString(R.string.settings_accessibility_overlay_error))
        stopSelf()
    }

    override fun onDestroy() {
        removeOverlay()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun removeOverlay() {
        val capture = captureSession
        captureSession = null
        capture?.close()
        inputService?.hideMirror()
        inputService = null
        viewOnlyOverlay?.let {
            if (it.parent != null) windowManager.removeViewImmediate(it)
            it.removeAllViews()
        }
        viewOnlyOverlay = null
        val previousProjection = projection
        projection = null
        previousProjection?.stop()
    }
}
