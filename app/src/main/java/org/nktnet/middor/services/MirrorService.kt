package org.nktnet.middor.services

import android.app.Activity
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.os.IBinder
import android.provider.Settings
import android.util.Log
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
    }

    override fun onCreate() {
        super.onCreate()
        CustomNotificationManager.createNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                stopMirror()
                return START_NOT_STICKY
            }
            ACTION_START_OVERLAY -> {
                try {
                    startForeground(
                        1,
                        CustomNotificationManager.buildNotification(this),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                } catch (e: RuntimeException) {
                    stopForCaptureFailure(e)
                    return START_NOT_STICKY
                }

                val resultCode = intent.getIntExtra(
                    EXTRA_RESULT_CODE, Activity.RESULT_CANCELED
                )
                val data = intent.getParcelableExtra(
                    EXTRA_RESULT_INTENT, Intent::class.java
                ) ?: run {
                    Log.w(TAG, "Missing screen sharing result")
                    stopMirror()
                    return START_NOT_STICKY
                }

                startFullScreenOverlay(resultCode, data)
                return START_NOT_STICKY
            }
            else -> Unit
        }
        return START_NOT_STICKY
    }

    private fun startFullScreenOverlay(resultCode: Int, data: Intent) {
        if (captureSession != null) removeOverlay()
        val mode = UserSettings.touchMode.value
        val accessibility = MirrorInputService.connected.takeIf { mode.requiresAccessibility }
        Log.d(TAG, "Starting mirror touchMode=$mode")
        if (mode.requiresAccessibility && accessibility == null) {
            ToastManager.show(this, getString(R.string.settings_accessibility_not_connected))
            stopSelf()
            return
        }
        if (mode.requiresOverlayPermission && !Settings.canDrawOverlays(this)) {
            ToastManager.show(
                this,
                getString(R.string.settings_overlay_permission_error, getString(R.string.app_name))
            )
            stopSelf()
            return
        }
        inputService = accessibility

        val overlay = MirrorOverlayView(
            accessibility ?: this,
            touchMode = mode,
            onClose = ::stopMirror,
            onPreviewChanged = { inputService?.invalidateTouchTarget() }
        )
        var captureVisible: Boolean? = null
        val capture = MirrorCaptureSession(
            densityDpi = { resources.displayMetrics.densityDpi },
            createDisplay = { w, h, density, surface ->
                projection?.let {
                    MirrorUtils.createVirtualDisplay(it, VIRTUAL_DISPLAY_NAME, w, h, density, surface)
                }
            },
            onGeometryChanged = overlay::updateCaptureGeometry,
            replacePreview = overlay::replacePreview,
            onFailure = ::stopForCaptureFailure,
            onFrameReadyChanged = { ready ->
                try {
                    if (mode.requiresAccessibility) {
                        inputService?.setPreviewReady(ready)
                    } else if (viewOnlyOverlay === overlay) {
                        overlay.setPreviewVisible(windowManager, ready)
                    }
                } catch (e: RuntimeException) {
                    stopForCaptureFailure(e)
                }
            }
        )
        overlay.texture.surfaceTextureListener = capture
        captureSession = capture
        try {
            projection = MirrorUtils.obtainProjection(
                context = this,
                resultCode = resultCode,
                data = data,
                onStop = {
                    if (captureSession === capture) {
                        Log.d(TAG, "Screen sharing stopped by Android")
                        stopMirror()
                    }
                },
                onResize = capture::onCapturedContentResize,
                onVisibilityChanged = { visible ->
                    if (captureSession === capture && captureVisible != visible) {
                        captureVisible = visible
                        Log.d(TAG, "Captured content visible=$visible")
                        inputService?.invalidateTouchTarget()
                    }
                }
            )
        } catch (e: RuntimeException) {
            stopForCaptureFailure(e)
            return
        }
        if (projection == null) {
            stopForCaptureFailure(IllegalStateException("MediaProjection was unavailable"))
            return
        }
        Log.d(TAG, "Obtained MediaProjection")

        if (!mode.requiresAccessibility) {
            try {
                viewOnlyOverlay = overlay
                windowManager.addView(
                    overlay,
                    MirrorOverlayView.layoutParams(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                )
                Log.d(TAG, "Attached view-only overlay while waiting for a frame")
                return
            } catch (e: RuntimeException) {
                stopForCaptureFailure(e)
                return
            }
        } else if (accessibility?.showMirror(overlay) {
            capture.activeCaptureSize.takeIf { captureVisible == true }
        } == true) {
            Log.d(TAG, "Attached accessibility overlay while waiting for a frame")
            return
        }
        stopMirror()
        ToastManager.show(this, getString(R.string.settings_accessibility_overlay_error))
    }

    private fun stopForCaptureFailure(error: RuntimeException) {
        Log.e(TAG, "Unable to show mirror capture", error)
        stopMirror()
        ToastManager.show(this, getString(R.string.mirror_capture_error))
    }

    private fun stopMirror() {
        removeOverlay()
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
        val accessibility = inputService
        inputService = null
        val overlay = viewOnlyOverlay
        viewOnlyOverlay = null
        val previousProjection = projection
        projection = null
        accessibility?.hideMirror()
        overlay?.texture?.surfaceTextureListener = null
        try {
            if (overlay?.parent != null) windowManager.removeViewImmediate(overlay)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to remove view-only overlay", e)
        } finally {
            overlay?.removeAllViews()
        }
        try {
            capture?.close()
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to release mirror capture", e)
        }
        try {
            previousProjection?.stop()
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to stop screen sharing", e)
        }
        if (capture != null) Log.d(TAG, "Stopped mirror")
    }
}
