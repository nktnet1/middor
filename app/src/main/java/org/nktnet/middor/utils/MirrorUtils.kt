package org.nktnet.middor.utils

import android.content.Context
import android.content.Intent
import android.graphics.Insets
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView

object MirrorUtils {
    fun obtainProjection(
        context: Context,
        resultCode: Int,
        data: Intent,
        onStop: () -> Unit,
        onResize: (width: Int, height: Int) -> Unit,
        onVisibilityChanged: (visible: Boolean) -> Unit
    ): MediaProjection? {
        val mpm = context.getSystemService(
            Context.MEDIA_PROJECTION_SERVICE
        ) as MediaProjectionManager
        return mpm.getMediaProjection(resultCode, data)?.also { mp ->
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    super.onStop()
                    onStop()
                }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    onResize(width, height)
                }

                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    onVisibilityChanged(isVisible)
                }
            }, Handler(Looper.getMainLooper()))
        }
    }

    fun createVirtualDisplay(
        projection: MediaProjection,
        displayName: String,
        width: Int,
        height: Int,
        densityDpi: Int,
        surface: Surface
    ): VirtualDisplay? {
        return projection.createVirtualDisplay(
            displayName,
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        )
    }

    internal fun updatePreview(
        texture: TextureView,
        view: Size,
        capture: Size,
        crop: Insets,
        flip: Boolean,
        rotate: Boolean
    ) {
        // The default preview uses TextureView's full-view scaling. Cropping uses capture pixels.
        val imageSize = if (crop == Insets.NONE) view else capture
        val fit = fitScale(view.width, view.height, imageSize.width, imageSize.height)
        val left = (view.width - imageSize.width * fit) / 2f
        val top = (view.height - imageSize.height * fit) / 2f
        texture.isOpaque = left <= 0f && top <= 0f
        texture.clipBounds = Rect().also {
            RectF(left, top, view.width - left, view.height - top).roundOut(it)
        }
        texture.setTransform(imageTransform(
            view.width, view.height, crop.top, crop.bottom, crop.left, crop.right,
            flip, rotate, imageSize.width, imageSize.height
        ))
    }

    /** The same matrix renders the image and is inverted for touch mapping. */
    internal fun imageTransform(
        width: Int,
        height: Int,
        cropTop: Int,
        cropBottom: Int,
        cropLeft: Int,
        cropRight: Int,
        flip: Boolean,
        rotate: Boolean,
        captureWidth: Int = width,
        captureHeight: Int = height
    ): Matrix {
        val cropW = (captureWidth - cropLeft - cropRight).coerceAtLeast(1)
        val cropH = (captureHeight - cropTop - cropBottom).coerceAtLeast(1)
        val zoom = maxOf(captureWidth.toFloat() / cropW, captureHeight.toFloat() / cropH)
        val scale = fitScale(width, height, captureWidth, captureHeight) * zoom
        return Matrix().apply {
            // TextureView first stretches the buffer to the view's full size.
            setScale(captureWidth * scale / width, captureHeight * scale / height)
            postTranslate(
                -cropLeft * scale + (width - cropW * scale) / 2f,
                -cropTop * scale + (height - cropH * scale) / 2f
            )
            if (flip) postScale(-1f, 1f, width / 2f, height / 2f)
            if (rotate) postRotate(180f, width / 2f, height / 2f)
        }
    }

    private fun fitScale(width: Int, height: Int, captureWidth: Int, captureHeight: Int) =
        minOf(width.toFloat() / captureWidth, height.toFloat() / captureHeight)
}
