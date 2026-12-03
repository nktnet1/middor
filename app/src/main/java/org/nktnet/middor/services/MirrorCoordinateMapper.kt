package org.nktnet.middor.services

import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.Rect
import android.view.TextureView

/** Snapshot the inverse of the displayed image for the lifetime of a physical gesture. */
internal class MirrorCoordinateMapper(texture: TextureView, sourceBounds: Rect) {
    private val screenToView = Matrix()
    private val viewToSource = Matrix()
    private val width = texture.width
    private val height = texture.height
    private val clip = texture.clipBounds ?: Rect(0, 0, width, height)
    private val source = Rect(sourceBounds)

    val isReady: Boolean

    init {
        val viewToScreen = Matrix().also { texture.transformMatrixToGlobal(it) }
        isReady = width > 0 && height > 0 && !source.isEmpty && !clip.isEmpty &&
            viewToScreen.invert(screenToView) &&
            texture.getTransform(Matrix()).invert(viewToSource)
    }

    fun containsImage(rawX: Float, rawY: Float): Boolean {
        if (!isReady) return false
        val point = floatArrayOf(rawX, rawY)
        screenToView.mapPoints(point)
        return point[0] >= clip.left && point[0] < clip.right &&
            point[1] >= clip.top && point[1] < clip.bottom
    }

    fun map(rawX: Float, rawY: Float): PointF {
        check(isReady)
        val point = floatArrayOf(rawX, rawY)
        screenToView.mapPoints(point)
        point[0] = point[0].coerceIn(clip.left.toFloat(), (clip.right - 1).toFloat())
        point[1] = point[1].coerceIn(clip.top.toFloat(), (clip.bottom - 1).toFloat())
        viewToSource.mapPoints(point)
        val x = source.left + point[0] / width * source.width()
        val y = source.top + point[1] / height * source.height()
        return PointF(
            x.coerceIn(source.left.toFloat(), (source.right - 1).toFloat()),
            y.coerceIn(source.top.toFloat(), (source.bottom - 1).toFloat())
        )
    }
}
