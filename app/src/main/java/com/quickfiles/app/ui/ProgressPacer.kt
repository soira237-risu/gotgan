package com.quickfiles.app.ui

/**
 * Paces hand-off progress updates: the first update and a known completion always pass, intermediate ones at
 * most once per [intervalNanos]. A copy loop reading 128 KiB blocks would otherwise emit thousands of updates.
 */
internal class ProgressPacer(
    private val intervalNanos: Long = 100_000_000,
    private val now: () -> Long = System::nanoTime,
) {
    private var last = 0L
    private var emitted = false

    fun shouldEmit(bytes: Long, total: Long?): Boolean {
        val t = now()
        if (!emitted || (total != null && bytes >= total) || t - last >= intervalNanos) {
            emitted = true
            last = t
            return true
        }
        return false
    }
}
