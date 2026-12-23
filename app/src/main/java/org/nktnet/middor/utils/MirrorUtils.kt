package org.nktnet.middor.utils

import android.content.Context
import android.content.Intent
import android.graphics.Insets
import android.graphics.Matrix
import android.graphics.Rect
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

    internal fun insetsWithinWindow(display: Rect, window: Rect, insets: Insets): Insets = Insets.of(
        remainingInset(insets.left, window.left - display.left, window.width()),
        remainingInset(insets.top, window.top - display.top, window.height()),
        remainingInset(insets.right, display.right - window.right, window.width()),
        remainingInset(insets.bottom, display.bottom - window.bottom, window.height())
    )

    private fun remainingInset(inset: Int, offset: Int, extent: Int): Int =
        (inset - offset.coerceAtLeast(0)).coerceIn(0, extent)

    internal fun captureCrop(
        display: Rect,
        capture: Size,
        reserved: Insets,
        possibleExclusions: List<Insets>
    ): Insets {
        if (reserved == Insets.NONE || capture.width <= 0 || capture.height <= 0) return Insets.NONE
        val horizontal = excludedEdges(
            display.width() - capture.width,
            possibleExclusions.map { it.left }, possibleExclusions.map { it.right }
        ) ?: return Insets.NONE
        val vertical = excludedEdges(
            display.height() - capture.height,
            possibleExclusions.map { it.top }, possibleExclusions.map { it.bottom }
        ) ?: return Insets.NONE
        val crop = Insets.of(
            (reserved.left - horizontal.first).coerceAtLeast(0),
            (reserved.top - vertical.first).coerceAtLeast(0),
            (reserved.right - horizontal.second).coerceAtLeast(0),
            (reserved.bottom - vertical.second).coerceAtLeast(0)
        )
        return crop.takeIf {
            it.left + it.right < capture.width && it.top + it.bottom < capture.height
        } ?: Insets.NONE
    }

    private fun excludedEdges(missing: Int, leading: List<Int>, trailing: List<Int>): Pair<Int, Int>? {
        if (missing == 0) return 0 to 0
        if (missing < 0) return null
        val matching = (leading + 0).filter { missing - it == 0 || missing - it in trailing }
        if (matching.isEmpty()) return null
        // When more than one edge explains the size, preserve any pixels that may still be content.
        return matching.max() to (missing - matching.min())
    }

    internal fun updatePreview(
        texture: TextureView,
        view: Size,
        capture: Size,
        crop: Insets,
        flip: Boolean,
        rotate: Boolean
    ) {
        texture.clipBounds = Rect(0, 0, view.width, view.height)
        texture.setTransform(imageTransform(
            view.width, view.height, crop.top, crop.bottom, crop.left, crop.right,
            flip, rotate, capture.width, capture.height
        ))
        // TextureView applies its pending matrix during drawing. Redraw the texture
        // itself even when a static captured app is not producing another frame.
        texture.invalidate()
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
        return Matrix().apply {
            // TextureView stretches the entire buffer first. Map the usable capture to that view.
            setScale(captureWidth.toFloat() / cropW, captureHeight.toFloat() / cropH)
            postTranslate(
                -cropLeft * (width.toFloat() / cropW),
                -cropTop * (height.toFloat() / cropH)
            )
            if (flip) postScale(-1f, 1f, width / 2f, height / 2f)
            if (rotate) postRotate(180f, width / 2f, height / 2f)
        }
    }
}
