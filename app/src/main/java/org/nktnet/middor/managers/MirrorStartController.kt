package org.nktnet.middor.managers

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/** Owns the launch attempt and countdown while the landing screen is resumed. */
internal class MirrorStartController(
    automaticStartPending: Boolean,
    private val requestCapture: () -> Unit
) : DefaultLifecycleObserver {
    var automaticStartPending by mutableStateOf(automaticStartPending)
        private set
    var isResumed by mutableStateOf(false)
        private set
    var delaySeconds by mutableIntStateOf(-1)
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var lifecycleOwner: LifecycleOwner? = null
    private var deadline = 0L
    private val reset = Runnable { delaySeconds = -1 }
    private val tick = Runnable(::onTick)

    fun attach(owner: LifecycleOwner) {
        if (lifecycleOwner === owner) return
        close()
        lifecycleOwner = owner
        owner.lifecycle.addObserver(this)
    }

    fun detach(owner: LifecycleOwner) {
        if (lifecycleOwner === owner) close()
    }

    fun close() {
        lifecycleOwner?.lifecycle?.removeObserver(this)
        lifecycleOwner = null
        leaveLanding()
    }

    fun attemptAutomaticStart(settingsReady: Boolean, enabled: Boolean, start: () -> Unit) {
        if (!automaticStartPending || !settingsReady || !isResumed) return
        automaticStartPending = false
        if (enabled) start()
    }

    fun consumeAutomaticStart() {
        automaticStartPending = false
    }

    fun start(seconds: Int) {
        if (!isResumed || delaySeconds >= 0) return
        consumeAutomaticStart()
        delaySeconds = seconds.coerceIn(0, 60)
        deadline = SystemClock.uptimeMillis() + delaySeconds * 1000L
        handler.postDelayed(tick, if (delaySeconds == 0) 0L else 1000L)
    }

    private fun onTick() {
        if (!isResumed || delaySeconds < 0) return
        val remaining = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        delaySeconds = ((remaining + 999L) / 1000L).toInt()
        if (remaining > 0L) {
            handler.postDelayed(tick, minOf(1000L, remaining))
        } else {
            // Disable Start before requesting Android's consent activity. The user
            // can only cancel a pending countdown, not a request already dispatched.
            requestCapture()
            if (isResumed && delaySeconds == 0) handler.postDelayed(reset, 500L)
        }
    }

    fun cancel() {
        handler.removeCallbacks(tick)
        handler.removeCallbacks(reset)
        delaySeconds = -1
    }

    fun stop() {
        consumeAutomaticStart()
        cancel()
    }

    override fun onResume(owner: LifecycleOwner) {
        if (lifecycleOwner === owner) isResumed = true
    }

    override fun onPause(owner: LifecycleOwner) {
        if (lifecycleOwner === owner) leaveLanding()
    }

    override fun onStop(owner: LifecycleOwner) {
        if (lifecycleOwner === owner) leaveLanding()
    }

    override fun onDestroy(owner: LifecycleOwner) = detach(owner)

    private fun leaveLanding() {
        isResumed = false
        cancel()
    }
}
