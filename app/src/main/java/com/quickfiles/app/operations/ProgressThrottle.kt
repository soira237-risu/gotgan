package com.quickfiles.app.operations

/**
 * Limits how often transfer progress rebuilds the notification. The engine reports progress once per copied file,
 * so a folder of small files would rebuild and post it thousands of times, and Android drops updates past a few per
 * second anyway. The first report, a different task and a changed state always pass, so a task's final state is never
 * dropped; other reports pass at most once per [intervalMs].
 */
class ProgressThrottle(private val intervalMs: Long = 500, private val clock: () -> Long = System::currentTimeMillis) {
    private var id: String? = null
    private var state: String? = null
    private var last = 0L

    /** True when this report should update the notification. */
    @Synchronized fun allow(id: String, state: String): Boolean {
        val now = clock()
        if (id == this.id && state == this.state && now - last < intervalMs) return false
        this.id = id; this.state = state; last = now
        return true
    }
}
