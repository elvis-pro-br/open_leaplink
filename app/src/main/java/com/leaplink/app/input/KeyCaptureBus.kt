package com.leaplink.app.input

import android.view.KeyEvent
import com.leaplink.app.diagnostics.OalLog

/**
 * Global hook so the Settings "Assign key" dialog can capture hardware key
 * presses from the Activity's `dispatchKeyEvent`. Steering wheel / remote
 * buttons don't route through Compose focus chains (especially inside an
 * AlertDialog window), so we intercept at the Activity level.
 *
 * A listener observes the first ACTION_DOWN. It may suppress projection
 * forwarding only while projection is active; native handling stays available
 * when learning a key outside projection. Volume is always native.
 */
object KeyCaptureBus {
    private const val TAG = "KeyCaptureBus"

    @Volatile
    private var _listener: ((Int) -> Unit)? = null

    var listener: ((Int) -> Unit)?
        get() = _listener
        set(value) {
            val prev = _listener
            _listener = value
            OalLog.i(
                TAG,
                "listener ${if (value != null) "INSTALLED" else "CLEARED"} " +
                    "(was=${if (prev != null) "present" else "null"})",
            )
        }

    /** Returns true if the event was consumed by capture. */
    fun captureCode(code: Int): Boolean {
        val callback = _listener ?: return false
        callback(code)
        return true
    }

    fun handle(event: KeyEvent, consume: Boolean = false): Boolean {
        if (ProjectionKeyPolicy.isVolumeKey(event.keyCode)) return false
        val cb = _listener
        if (cb == null) {
            // Don't log every keystroke — only useful when we expect capture
            // to be active. Caller paths that route here always log the event
            // separately at the input/dispatchKeyEvent layer.
            return false
        }
        OalLog.i(
            TAG,
            "handle: keycode=${event.keyCode} (${KeyEvent.keyCodeToString(event.keyCode)}) " +
                "action=${event.action} repeat=${event.repeatCount} listenerPresent=true",
        )
        if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                OalLog.i(TAG, "handle: invoking listener with keycode=${event.keyCode}")
                cb(event.keyCode)
            }
            return consume
        }
        return false
    }
}
