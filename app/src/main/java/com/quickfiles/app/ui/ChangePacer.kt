package com.quickfiles.app.ui

/**
 * Spaces out work that a stream of changes asks for. A copy announces its folder once per file, so a 2,000-photo
 * copy would re-read the open folder 2,000 times back to back. The first run goes at once; a run asked for within
 * [gapMs] of the last one's start waits out the rest of the gap, so runs start at most once per [gapMs].
 */
class ChangePacer(private val gapMs: Long, private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var next: Long? = null

    /** How long to wait before running now; the run counts as started once that wait is over. */
    @Synchronized fun wait(): Long {
        val now = clock()
        // Never longer than one gap, even if the clock jumps.
        val wait = next?.let { (it - now).coerceIn(0, gapMs) } ?: 0
        next = now + wait + gapMs
        return wait
    }
}
