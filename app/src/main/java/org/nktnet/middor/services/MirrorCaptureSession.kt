package org.nktnet.middor.services

import android.graphics.SurfaceTexture
import android.hardware.display.VirtualDisplay
import android.util.Size
import android.view.Surface
import android.view.TextureView

/** Owns the single virtual display and its current output surface on the main thread. */
internal class MirrorCaptureSession(
    private val densityDpi: () -> Int,
    private val createDisplay: (Int, Int, Int, Surface) -> VirtualDisplay?,
    private val onGeometryChanged: (view: Size, capture: Size) -> Unit,
    private val onFailure: (RuntimeException) -> Unit
) : TextureView.SurfaceTextureListener {
    private var capturedSize: Size? = null
    private var viewSize: Size? = null
    private var displaySize: Size? = null
    private var displayDensity = 0
    private var texture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var display: VirtualDisplay? = null
    private var closed = false

    val activeCaptureSize: Size?
        get() = capturedSize.takeIf { surface != null }

    fun onCapturedContentResize(width: Int, height: Int) {
        if (closed || width <= 0 || height <= 0) return
        val size = Size(width, height)
        if (capturedSize == size) return
        capturedSize = size
        configureSurface()
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
        if (closed) return
        if (texture !== st) {
            try {
                detachSurface()
            } catch (e: RuntimeException) {
                fail(e)
                return
            }
        }
        texture = st
        viewSize = Size(w, h)
        configureSurface()
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
        if (closed || texture !== st) return
        viewSize = Size(w, h)
        // TextureView resets the default buffer size to its layout size before this callback.
        // Restore the capture size even if the projection resize arrived first.
        configureSurface()
    }

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        if (!closed && texture === st) {
            texture = null
            viewSize = null
            try {
                detachSurface()
            } catch (e: RuntimeException) {
                fail(e)
            }
        }
        // TextureView owns the SurfaceTexture. This session owns only the Surface wrapper.
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit

    private fun configureSurface() {
        val st = texture ?: return
        val view = viewSize ?: return
        val size = capturedSize ?: view
        if (size.width <= 0 || size.height <= 0) return
        try {
            val density = densityDpi()
            // The first capture resize can arrive before the first frame.
            // Keep TextureView's producer attached until Android destroys or replaces it.
            st.setDefaultBufferSize(size.width, size.height)
            val existing = display
            if (existing != null && (displaySize != size || displayDensity != density)) {
                existing.resize(size.width, size.height, density)
            }
            if (surface == null) {
                val output = Surface(st)
                surface = output
                if (existing == null) {
                    display = checkNotNull(
                        createDisplay(size.width, size.height, density, output)
                    ) { "Unable to create mirror virtual display" }
                } else {
                    existing.surface = output
                }
            }
            displaySize = size
            displayDensity = density
            if (view.width > 0 && view.height > 0) onGeometryChanged(view, size)
        } catch (e: RuntimeException) {
            fail(e)
        }
    }

    private fun detachSurface() {
        val output = surface ?: return
        display?.surface = null
        output.release()
        surface = null
    }

    private fun fail(error: RuntimeException) {
        try {
            close()
        } catch (cleanupError: RuntimeException) {
            error.addSuppressed(cleanupError)
        }
        onFailure(error)
    }

    fun close() {
        if (closed) return
        closed = true
        texture = null
        viewSize = null
        try {
            display?.release()
        } finally {
            display = null
            surface?.release()
            surface = null
        }
    }
}
