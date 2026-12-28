package com.quickfiles.app.viewer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PdfPagePersistenceTest {
    @Test fun rapid500PageBurstSettlesToFinalPageWithOneSave() = runTest {
        val saves = mutableListOf<Int>()
        val flow = flow { for (index in 0..499) emit(index) }
        persistPdfPages(flow, initialSaved = null) { saves += it }
        assertEquals(listOf(499), saves)
    }

    @Test fun closingViewer10msAfterJumpTo321StillFlushesPage() = runTest {
        val saves = mutableListOf<Int>()
        val flow = flow {
            emit(4)
            delay(10_000)
            emit(321)
            awaitCancellation()
        }
        val job = launch { persistPdfPages(flow, initialSaved = 4) { saves += it } }
        advanceTimeBy(10_010)
        job.cancelAndJoin()
        assertEquals(listOf(321), saves)
    }

    @Test fun jumpTo321ThenCloseWithinDebounceFlushesPage() = runTest {
        val saves = mutableListOf<Int>()
        val flow = flow {
            emit(321)
            awaitCancellation()
        }
        val job = launch { persistPdfPages(flow, initialSaved = 10) { saves += it } }
        advanceTimeBy(10)
        job.cancelAndJoin()
        assertEquals(listOf(321), saves)
    }

    @Test fun scrollAwayAndBackToSavedPageWithinDebounceWritesNothing() = runTest {
        val saves = mutableListOf<Int>()
        val flow = flow {
            emit(10)
            delay(50)
            emit(15)
            delay(50)
            emit(10)
            awaitCancellation()
        }
        val job = launch { persistPdfPages(flow, initialSaved = 10) { saves += it } }
        advanceTimeBy(150)
        job.cancelAndJoin()
        assertTrue(saves.toString(), saves.isEmpty())
    }

    @Test fun duplicateConsecutiveEmissionsWriteOnce() = runTest {
        val saves = mutableListOf<Int>()
        val flow = flow {
            emit(5)
            emit(5)
            emit(5)
        }
        persistPdfPages(flow, initialSaved = null) { saves += it }
        assertEquals(listOf(5), saves)
    }

    @Test fun reopeningAtSavedPage42WithoutScrollingWritesNothing() = runTest {
        val saves = mutableListOf<Int>()
        val flow = flow {
            emit(42)
            awaitCancellation()
        }
        val job = launch { persistPdfPages(flow, initialSaved = 42) { saves += it } }
        advanceTimeBy(1_000)
        job.cancelAndJoin()
        assertTrue(saves.toString(), saves.isEmpty())
    }

    @Test fun eachSettledScrollWritesOnceAndCloseFlushesLastPendingPage() = runTest {
        val saves = mutableListOf<Int>()
        val done = CompletableDeferred<Unit>()
        val flow = flow {
            for (index in 0..10) { emit(index); delay(2) }
            delay(500)
            for (index in 10..20) { emit(index); delay(2) }
            delay(500)
            for (index in 20..30) { emit(index); delay(2) }
            done.complete(Unit)
            awaitCancellation()
        }
        val job = launch { persistPdfPages(flow, initialSaved = null) { saves += it } }
        done.await()
        advanceTimeBy(100)
        job.cancelAndJoin()
        assertEquals(listOf(10, 20, 30), saves)
    }

    @Test fun saveFailurePropagatesWithoutSwallowingOrRetrying() = runTest {
        var attempts = 0
        val flow = flow { emit(7) }
        try {
            persistPdfPages(flow, initialSaved = null) {
                attempts++
                throw IllegalStateException("disk full")
            }
            fail("Expected save failure to propagate")
        } catch (expected: IllegalStateException) {
            assertEquals("disk full", expected.message)
        }
        assertEquals(1, attempts)
    }

    @Test fun debounceCanBeShortenedForTests() = runTest {
        val saves = mutableListOf<Int>()
        val flow = flow {
            emit(1)
            delay(10)
            emit(2)
        }
        persistPdfPages(flow, initialSaved = null, debounceMs = 50) { saves += it }
        assertEquals(listOf(2), saves)
    }
}
