package org.nktnet.middor.services

import android.graphics.SurfaceTexture
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView

/** Owns the single virtual display and its current output surface on the main thread. */
internal class MirrorCaptureSession(
    private val densityDpi: () -> Int,
    private val createDisplay: (Int, Int, Int, Surface) -> VirtualDisplay?,
    private val onGeometryChanged: (view: Size, capture: Size) -> Unit,
    private val replacePreview: () -> Unit,
    private val onFailure: (RuntimeException) -> Unit,
    private val onFrameReadyChanged: (Boolean) -> Unit = {}
) : TextureView.SurfaceTextureListener {
    private var capturedSize: Size? = null
    private var viewSize: Size? = null
    private var displaySize: Size? = null
    private var displayDensity = 0
    private var texture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var display: VirtualDisplay? = null
    private var closed = false
    private var frameReady = false
    private var retriedPreview = false
    private var frameDeadline = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val replaceOutput = Runnable(::replaceOutputSurface)
    private val checkFrame = Runnable(::checkFirstFrame)

    init {
        waitForFrame()
    }

    val activeCaptureSize: Size?
        get() = capturedSize.takeIf { frameReady && surface != null && it == displaySize }

    fun onCapturedContentResize(width: Int, height: Int) {
        if (closed || width <= 0 || height <= 0) return
        val size = Size(width, height)
        if (capturedSize == size) return
        Log.d(TAG, "Captured content resized to $size")
        capturedSize = size
        val previous = displaySize
        if (surface != null && previous != null && previous.width != width &&
            previous.height != height && switchedAxes(previous, size)
        ) {
            scheduleOutputReplacement()
        } else {
            configureSurface()
        }
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
        if (closed) return
        Log.d(TAG, "Preview texture available at ${w}x$h")
        if (texture !== st) {
            try {
                if (frameReady) waitForFrame()
                if (closed) return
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
        val size = Size(w, h)
        val rotated = switchedAxes(viewSize, size)
        if (viewSize != size) Log.d(TAG, "Preview layout resized to $size")
        viewSize = size
        // The window can rotate even if the captured app keeps its original dimensions.
        if (surface != null && capturedSize != null && rotated && switchedAxes(displaySize, size)) {
            scheduleOutputReplacement()
            return
        }
        // TextureView resets the default buffer size to its layout size before this callback.
        // Restore the capture size even if the projection resize arrived first.
        configureSurface()
    }

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        if (!closed && texture === st) {
            Log.d(TAG, "Preview texture destroyed")
            texture = null
            viewSize = null
            try {
                if (frameReady) waitForFrame()
                detachSurface()
            } catch (e: RuntimeException) {
                fail(e)
            }
        }
        // TextureView owns the SurfaceTexture. This session owns only the Surface wrapper.
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit

    private fun switchedAxes(previous: Size?, current: Size): Boolean =
        previous != null && previous.width > 0 && previous.height > 0 &&
            current.width > 0 && current.height > 0 &&
            (previous.width > previous.height) != (current.width > current.height)

    private fun scheduleOutputReplacement() {
        if (handler.hasCallbacks(replaceOutput)) return
        handler.removeCallbacks(checkFrame)
        setFrameReady(false)
        if (closed) return
        // The current TextureView may still be in a layout pass.
        handler.post(replaceOutput)
    }

    private fun replaceOutputSurface() {
        if (closed) return
        try {
            Log.d(TAG, "Replacing preview output")
            waitForFrame()
            if (closed) return
            detachSurface()
            texture = null
            viewSize = null
            // A new TextureView supplies a fresh buffer queue after its render layer is ready.
            // On availability attach it to the same virtual display and projection.
            replacePreview()
        } catch (e: RuntimeException) {
            fail(e)
        }
    }

    private fun waitForFrame() {
        frameDeadline = SystemClock.uptimeMillis() + FRAME_TIMEOUT_MS
        handler.removeCallbacks(checkFrame)
        handler.postDelayed(checkFrame, FRAME_CHECK_INTERVAL_MS)
        setFrameReady(false)
    }

    private fun setFrameReady(ready: Boolean) {
        if (frameReady == ready) return
        frameReady = ready
        onFrameReadyChanged(ready)
    }

    private fun checkFirstFrame() {
        if (closed) return
        val view = viewSize
        // TextureView can report an update before its render thread has latched a buffer.
        when {
            view != null && view.width > 0 && view.height > 0 &&
                surface != null && texture?.timestamp?.let { it != 0L } == true -> {
                val elapsed = SystemClock.uptimeMillis() - (frameDeadline - FRAME_TIMEOUT_MS)
                Log.d(TAG, "Preview frame ready after ${elapsed}ms at $displaySize")
                retriedPreview = false
                setFrameReady(true)
            }
            SystemClock.uptimeMillis() < frameDeadline ->
                handler.postDelayed(checkFrame, FRAME_CHECK_INTERVAL_MS)
            !retriedPreview -> {
                Log.w(TAG, "Timed out waiting for a preview frame. ${outputState()}")
                retriedPreview = true
                replaceOutputSurface()
            }
            else -> fail(IllegalStateException("Mirror preview did not receive a frame. ${outputState()}"))
        }
    }

    private fun outputState(): String =
        "view=$viewSize capture=$capturedSize display=$displaySize surfaceAttached=${surface != null}"

    private fun configureSurface() {
        if (handler.hasCallbacks(replaceOutput)) return
        val st = texture ?: return
        val view = viewSize ?: return
        val size = capturedSize ?: view
        if (size.width <= 0 || size.height <= 0) return
        try {
            val density = densityDpi()
            st.setDefaultBufferSize(size.width, size.height)
            val existing = display
            if (existing != null && (displaySize != size || displayDensity != density)) {
                existing.resize(size.width, size.height, density)
                Log.d(TAG, "Resized virtual display to $size density=$density")
            }
            if (surface == null) {
                val output = Surface(st)
                surface = output
                if (existing == null) {
                    display = checkNotNull(
                        createDisplay(size.width, size.height, density, output)
                    ) { "Unable to create mirror virtual display" }
                    Log.d(TAG, "Created virtual display at $size density=$density")
                } else {
                    existing.surface = output
                    Log.d(TAG, "Attached replacement surface at $size")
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
        handler.removeCallbacksAndMessages(null)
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

    private companion object {
        const val TAG = "MirrorCapture"
        const val FRAME_CHECK_INTERVAL_MS = 50L
        const val FRAME_TIMEOUT_MS = 3_000L
    }
}
