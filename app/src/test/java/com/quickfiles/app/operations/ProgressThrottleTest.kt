package com.quickfiles.app.operations

import org.junit.Assert.*
import org.junit.Test

class ProgressThrottleTest {
    private var now = 1_000_000L
    private val throttle = ProgressThrottle(500) { now }

    @Test fun manyReportsOfOneRunningTaskWithinASecondPassAtMostThreeTimes() {
        val passed = (0 until 1000).count { now += 1; throttle.allow("a", "RUNNING") }
        assertTrue("passed $passed", passed in 1..3)
    }

    @Test fun everyStateChangeAndADifferentTaskPass() {
        assertTrue(throttle.allow("a", "RUNNING"))
        assertFalse(throttle.allow("a", "RUNNING"))
        for (state in listOf("COMPLETE", "RUNNING", "PAUSED", "RUNNING", "FAILED", "RUNNING", "CANCELLED", "PARTIAL")) assertTrue(state, throttle.allow("a", state))
        assertTrue(throttle.allow("b", "PARTIAL"))
        assertFalse(throttle.allow("b", "PARTIAL"))
        now += 500
        assertTrue("after the interval the same report passes again", throttle.allow("b", "PARTIAL"))
    }

    // Call pattern of OperationEngine for one COPY of 1,000 small top-level files finishing in ~5 s: "준비 중" once,
    // per file one "SHA-256 내용 검증 중" report plus one after the target, then the final state.
    @Test fun aThousandFileCopyRebuildsTheNotificationAboutTwicePerSecond() {
        val reports = mutableListOf("RUNNING")
        repeat(1000) { reports += "RUNNING"; reports += "RUNNING" }
        reports += "COMPLETE"
        val step = 5000.0 / reports.size
        var passed = 0; var shown = ""
        reports.forEachIndexed { i, state -> now = 1_000_000L + (i * step).toLong(); if (throttle.allow("copy", state)) { passed++; shown = state } }
        println("notification rebuilds: before=${reports.size} after=$passed")
        assertEquals(2002, reports.size)
        assertTrue("passed $passed", passed in 10..12)
        assertEquals("the notification ends on the final state", "COMPLETE", shown)
    }
}
