package com.leaplink.app.session

/** Stable measured geometry; all elapsed times come from the same monotonic clock. */
internal class RenderRectStability {
    private var width = 0
    private var height = 0
    private var dpi = 0
    private var mode: String? = null
    private var changedAtMs = 0L

    @Synchronized fun update(w: Int, h: Int, density: Int, displayMode: String?, nowMs: Long) {
        val nextW = w.coerceAtLeast(0)
        val nextH = h.coerceAtLeast(0)
        val nextDpi = density.coerceAtLeast(0)
        val nextMode = displayMode?.takeIf { it.isNotBlank() } ?: mode
        if (nextW != width || nextH != height || nextDpi != dpi || nextMode != mode) {
            changedAtMs = nowMs
        }
        width = nextW
        height = nextH
        dpi = nextDpi
        mode = nextMode
    }

    @Synchronized fun settled(nowMs: Long, settleMs: Long): Boolean =
        width > 0 && height > 0 && nowMs - changedAtMs >= settleMs.coerceAtLeast(0L)
}
