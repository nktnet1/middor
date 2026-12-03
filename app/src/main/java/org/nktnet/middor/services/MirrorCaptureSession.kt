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

    fun onCapturedContentResize(width: Int, height: Int) {
        if (closed || width <= 0 || height <= 0) return
        val size = Size(width, height)
        if (capturedSize == size) return
        capturedSize = size
        configureSurface()
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
        if (closed) return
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
                display?.surface = null
                surface?.release()
                surface = null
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
        val size = capturedSize ?: viewSize ?: return
        if (size.width <= 0 || size.height <= 0) return
        try {
            val density = densityDpi()
            st.setDefaultBufferSize(size.width, size.height)
            val replacement = Surface(st)
            try {
                val existing = display
                if (existing == null) {
                    display = checkNotNull(
                        createDisplay(size.width, size.height, density, replacement)
                    ) { "Unable to create mirror virtual display" }
                } else {
                    if (displaySize != size || displayDensity != density) {
                        existing.resize(size.width, size.height, density)
                    }
                    // A new Surface forces Android to update the output even when the
                    // underlying SurfaceTexture is unchanged.
                    existing.surface = replacement
                }
            } catch (e: RuntimeException) {
                replacement.release()
                throw e
            }
            val previous = surface
            surface = replacement
            displaySize = size
            displayDensity = density
            previous?.release()
        } catch (e: RuntimeException) {
            fail(e)
        }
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
