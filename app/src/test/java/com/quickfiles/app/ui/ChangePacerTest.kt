package com.quickfiles.app.ui

import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ChangePacerTest {
    @Test fun theFirstRunGoesAtOnceAndARunWithinTheGapWaitsOutTheRest() {
        var now = 5_000L
        val pacer = ChangePacer(750) { now }
        assertEquals(0, pacer.wait())
        now += 100
        assertEquals(650, pacer.wait())
        now += 650 + 750
        assertEquals("a run after the gap goes at once", 0, pacer.wait())
        now -= 60_000
        assertEquals("a clock that jumps back never waits more than one gap", 750, pacer.wait())
    }

    /** ExplorerViewModel's relist consumer: a conflated channel read in order, paced like [ExplorerViewModel] when [gapMs] > 0. */
    private fun TestScope.listings(events: Int, spanMs: Long, gapMs: Long, listMs: Long): List<Long> {
        val pacer = ChangePacer(gapMs) { testScheduler.currentTime }
        val relists = Channel<Int>(Channel.CONFLATED)
        val listed = mutableListOf<Long>()
        val start = testScheduler.currentTime
        val consumer = launch {
            for (request in relists) {
                // As in the ViewModel: wait out the gap, then take whatever newer request came in meanwhile.
                if (gapMs > 0) pacer.wait().let { if (it > 0) { delay(it); relists.tryReceive() } }
                listed += testScheduler.currentTime - start; delay(listMs)
            }
        }
        launch {
            repeat(events) { relists.trySend(it); delay(spanMs / events) }
        }
        testScheduler.advanceUntilIdle(); consumer.cancel()
        return listed
    }

    @Test fun aHundredChangesInOneSecondListTheFolderAtMostThreeTimes() = runTest {
        val lastEvent = 990L
        for (listMs in listOf(0L, 50L)) {
            val before = listings(100, 1_000, gapMs = 0, listMs = listMs)
            val after = listings(100, 1_000, gapMs = 750, listMs = listMs)
            println("listings for 100 changes in 1 s (listing takes $listMs ms): before=${before.size} after=${after.size} at $after")
            if (listMs == 0L) assertEquals(100, before.size)
            assertTrue("after ${after.size}", after.size <= 3)
            assertEquals("the first change lists at once", 0L, after.first())
            assertTrue("the last listing starts after the last change", after.last() >= lastEvent)
            assertTrue("and at most one gap after it: ${after.last()}", after.last() - lastEvent <= 750)
        }
    }

    /** ExplorerViewModel's volume refresh: one refresh at a time, each waiting out the pacer, so a burst ends with a trailing one. */
    @Test fun aHundredVolumeChangesInOneSecondRefreshTwiceEndingAfterTheLast() = runTest {
        val pacer = ChangePacer(1_000) { testScheduler.currentTime }
        var refreshing: Job? = null
        val refreshed = mutableListOf<Long>()
        repeat(100) {
            if (refreshing?.isActive != true) refreshing = launch { delay(pacer.wait()); refreshed += testScheduler.currentTime }
            delay(10)
        }
        testScheduler.advanceUntilIdle()
        println("volume refreshes for 100 changes in 1 s: before=100 after=${refreshed.size} at $refreshed")
        assertEquals(listOf(0L, 1_000L), refreshed)
    }
}
