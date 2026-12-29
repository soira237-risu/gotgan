package com.quickfiles.app.viewer

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Host benchmark and adverse-condition tests for [PdfRenderQueue].
 *
 * Simulates the remote `PdfService.render` contract: a single `@Synchronized` renderer taking
 * 20 ms per page. Compose cancels a page's render coroutine as soon as the viewport moves on,
 * but a cancelled coroutine already inside the synchronous Binder call stays queued on the
 * remote lock. The client-side queue must keep cancelled requests out of Binder entirely.
 */
class PdfRenderQueueBenchmarkTest {
    /** With a [gate], a render stays in flight until it opens, so a storm's length does not depend on the host's speed. */
    private class FakePdfService(private val renderMillis: Long = 20, private val gate: CountDownLatch? = null) {
        val renders = AtomicInteger(0)

        @Synchronized
        fun render(page: Int, width: Int): Int {
            renders.incrementAndGet()
            gate?.let { check(it.await(30, TimeUnit.SECONDS)) { "the storm never finished" } }
            val deadline = System.nanoTime() + renderMillis * 1_000_000
            while (System.nanoTime() < deadline) Thread.onSpinWait()
            return page
        }
    }

    private fun CoroutineScope.renderQueued(
        queue: PdfRenderQueue,
        service: FakePdfService,
        page: Int,
        width: Int,
        cache: ConcurrentHashMap<Long, Int>? = null,
    ): Job = launch {
        val key = page.toLong() shl 32 or width.toLong()
        try {
            withContext(Dispatchers.IO) {
                queue.render(
                    cached = { cache?.get(key) },
                    store = { cache?.put(key, it) },
                ) { service.render(page, width) }
            }
        } catch (_: CancellationException) {}
    }

    @Test
    fun flingOrJumpStormCoalescesToInFlightAndTarget() = runBlocking {
        val storm = CountDownLatch(1)
        val service = FakePdfService(gate = storm)
        val queue = PdfRenderQueue()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val start = System.nanoTime()
        var active: Job? = null
        var target: Job? = null
        for (page in 0 until 500) {
            active?.cancel()
            active = scope.renderQueued(queue, service, page, 360)
            if (page == 499) target = active
        }
        val cancelAt = System.nanoTime()
        storm.countDown()
        target!!.join()
        val targetMs = (System.nanoTime() - cancelAt) / 1_000_000
        val totalMs = (System.nanoTime() - start) / 1_000_000
        val renders = service.renders.get()
        println("BENCH-AFTER storm: renders=$renders targetMs=$targetMs totalMs=$totalMs")
        assertTrue("only one in-flight page plus the final target should render, was $renders", renders in 1..2)
        assertTrue("target page render took ${targetMs}ms", targetMs < 1_500)
        queue.close()
        scope.cancel()
    }

    @Test
    fun pinchZoomStormCoalescesToFinalWidth() = runBlocking {
        val storm = CountDownLatch(1)
        val service = FakePdfService(gate = storm)
        val queue = PdfRenderQueue()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val start = System.nanoTime()
        val finalWidth = 360 + 14 * 72
        var finalJobs: List<Job> = emptyList()
        var previous: List<Job> = emptyList()
        for (step in 0 until 15) {
            val width = 360 + step * 72
            previous.forEach { it.cancel() }
            val jobs = (0 until 4).map { page -> scope.renderQueued(queue, service, page, width) }
            previous = jobs
            if (width == finalWidth) finalJobs = jobs
        }
        val cancelAt = System.nanoTime()
        storm.countDown()
        finalJobs.forEach { it.join() }
        val targetMs = (System.nanoTime() - cancelAt) / 1_000_000
        val totalMs = (System.nanoTime() - start) / 1_000_000
        val renders = service.renders.get()
        println("BENCH-AFTER zoom: renders=$renders targetMs=$targetMs totalMs=$totalMs")
        assertTrue("only one in-flight old width plus the four final-width pages should render, was $renders", renders in 4..5)
        assertTrue("final zoom width took ${targetMs}ms", targetMs < 1_500)
        queue.close()
        scope.cancel()
    }

    @Test
    fun cancelledQueuedRequestsNeverRenderOrWedgeTheQueue() = runBlocking {
        val service = FakePdfService(renderMillis = 20)
        val queue = PdfRenderQueue()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CompletableDeferred<Unit>()
        val inFlightStarted = CompletableDeferred<Unit>()
        val inFlight = scope.async(Dispatchers.IO) {
            queue.render(cached = { null }, store = {}) {
                inFlightStarted.complete(Unit)
                release.await()
                0
            }
        }
        inFlightStarted.await()
        val attempts = AtomicInteger(0)
        val queued = (1..100).map { page ->
            scope.async(Dispatchers.IO) {
                attempts.incrementAndGet()
                try {
                    queue.render(cached = { null }, store = {}) { service.render(page, 360) }
                } catch (_: CancellationException) {}
            }
        }
        while (attempts.get() < queued.size) yield()
        delay(20)
        queued.forEach { it.cancel() }
        release.complete(Unit)
        assertEquals(0, inFlight.await())
        delay(50)
        assertEquals("cancelled queued requests must never reach the service", 0, service.renders.get())
        val next = scope.async(Dispatchers.IO) {
            queue.render(cached = { null }, store = {}) { service.render(999, 360) }
        }
        assertEquals(999, withTimeout(1_500) { next.await() })
        assertEquals(1, service.renders.get())
        queue.close()
        scope.cancel()
    }

    @Test
    fun duplicateConcurrentRequestsRenderOnce() = runBlocking {
        val service = FakePdfService()
        val queue = PdfRenderQueue()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cache = ConcurrentHashMap<Long, Int>()
        val jobs = (0 until 8).map { scope.renderQueued(queue, service, 7, 720, cache) }
        jobs.forEach { it.join() }
        val key = (7L shl 32) or 720L
        assertEquals(1, service.renders.get())
        assertEquals(7, cache[key])
        queue.close()
        scope.cancel()
    }

    @Test
    fun failingRenderDoesNotWedgeLaterPages() = runBlocking {
        val service = FakePdfService(renderMillis = 5)
        val queue = PdfRenderQueue()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val started = CompletableDeferred<Unit>()
        val failing = scope.async(Dispatchers.IO) {
            runCatching {
                queue.render(cached = { null }, store = {}) {
                    started.complete(Unit)
                    throw IOException("PDF 처리 프로세스가 종료되었습니다.")
                }
            }
        }
        started.await()
        val followers = (1..3).map { page ->
            scope.async(Dispatchers.IO) {
                queue.render(cached = { null }, store = {}) { service.render(page, 360) }
            }
        }
        val failure = failing.await()
        assertTrue(failure.exceptionOrNull() is IOException)
        assertEquals(listOf(1, 2, 3), followers.awaitAll())
        assertEquals(3, service.renders.get())
        queue.close()
        scope.cancel()
    }

    @Test
    fun closeAbortsQueuedWaitersImmediately() = runBlocking {
        val queue = PdfRenderQueue()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CompletableDeferred<Unit>()
        val inFlightStarted = CompletableDeferred<Unit>()
        val inFlight = scope.async(Dispatchers.IO) {
            queue.render(cached = { null }, store = {}) {
                inFlightStarted.complete(Unit)
                release.await()
                1
            }
        }
        inFlightStarted.await()
        val attempts = AtomicInteger(0)
        val waiters = (2..10).map { key ->
            scope.async(Dispatchers.IO) {
                attempts.incrementAndGet()
                runCatching {
                    queue.render(cached = { null }, store = {}) {
                        delay(60_000)
                        key
                    }
                }
            }
        }
        while (attempts.get() < waiters.size) yield()
        delay(10)
        val closeAt = System.nanoTime()
        queue.close()
        val outcomes = withTimeout(1_500) { waiters.awaitAll() }
        val abortMs = (System.nanoTime() - closeAt) / 1_000_000
        assertTrue("all queued waiters should fail with a closed-document error", outcomes.all { it.exceptionOrNull() is IOException })
        assertFalse("in-flight render is isolated from close()", inFlight.isCompleted)
        release.complete(Unit)
        assertEquals(1, withTimeout(1_500) { inFlight.await() })
        println("ADVERSE close: aborted=${outcomes.size} waiters in ${abortMs}ms")
        scope.cancel()
    }

    @Test
    fun cancellingInFlightRenderLetsNextPageProceed() = runBlocking {
        val service = FakePdfService(renderMillis = 50)
        val queue = PdfRenderQueue()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val started = CompletableDeferred<Unit>()
        val first = scope.async(Dispatchers.IO) {
            queue.render(cached = { null }, store = {}) {
                started.complete(Unit)
                service.render(0, 360)
            }
        }
        started.await()
        first.cancel()
        val second = scope.async(Dispatchers.IO) {
            queue.render(cached = { null }, store = {}) { service.render(1, 360) }
        }
        try { first.await() } catch (_: CancellationException) {}
        assertEquals(1, withTimeout(1_500) { second.await() })
        assertEquals(2, service.renders.get())
        queue.close()
        scope.cancel()
    }

    /** A waiter handed the permit while it is still registering must not be resumed twice, which lost the permit for good. */
    @Test
    fun rapidHandoffsNeverResumeAWaiterTwice() = runBlocking {
        val queue = PdfRenderQueue()
        withTimeout(30_000) {
            withContext(Dispatchers.IO) {
                // Two at a time: with more, a new waiter stands behind others and is never handed the permit that early.
                (0 until 2).map { worker ->
                    launch { repeat(300_000) { queue.render(cached = { null }, store = {}) { worker } } }
                }.joinAll()
            }
        }
        queue.close()
    }
}
