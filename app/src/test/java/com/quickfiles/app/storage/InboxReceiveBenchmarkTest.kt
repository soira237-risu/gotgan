package com.quickfiles.app.storage

import com.quickfiles.app.ui.ProgressPacer
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * Host benchmark for shared-file receive: counts statfs (`usableSpace`) calls, buffer allocations and progress
 * emissions for a streamed 64 MiB file and a 500-file batch. The legacy loop reproduces the pre-optimisation
 * Inbox.receive() behaviour so BEFORE and AFTER run under identical conditions.
 */
class InboxReceiveBenchmarkTest {
    private val chunk = 8 * 1024
    private val total = 64L * 1024 * 1024

    private class CountingStream(private val total: Long, private val chunk: Int) : InputStream() {
        private val block = ByteArray(chunk) { (it % 251).toByte() }
        private var pos = 0L
        override fun read(): Int = if (pos >= total) -1 else block[(pos++ % chunk).toInt()].toInt() and 0xff
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= total) return -1
            val n = minOf(len.toLong(), chunk.toLong(), total - pos).toInt()
            System.arraycopy(block, 0, b, off, n)
            pos += n
            return n
        }
    }

    private class Sink : OutputStream() {
        var bytes = 0L
        override fun write(b: Int) { bytes++ }
        override fun write(b: ByteArray, off: Int, len: Int) { bytes += len }
    }

    private data class Result(
        val usableCalls: Long,
        val progressEmissions: Long,
        val wallMs: Double,
        val allocatedBytes: Long,
    )

    private fun spin(nanos: Long) {
        if (nanos <= 0) return
        val end = System.nanoTime() + nanos
        while (System.nanoTime() < end) { /* simulates statfs latency */ }
    }

    private fun allocatedByThread(): Long = runCatching {
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)!!
        val method = Class.forName("com.sun.management.ThreadMXBean").getMethod("getCurrentThreadAllocatedBytes")
        method.invoke(bean) as Long
    }.getOrDefault(-1L)

    /** Exact copy of the old Inbox.receive() content loop: statfs per chunk, fresh 128 KiB buffer per file, no pacing. */
    private fun legacyReceiveFile(dataSize: Long, statfsNanos: Long): Result {
        var usableCalls = 0L
        var emissions = 0L
        val start = System.nanoTime()
        val source = CountingStream(dataSize, chunk)
        val output = Sink()
        val buffer = ByteArray(128 * 1024)
        val free = 100L * 1024 * 1024 * 1024
        while (true) {
            val n = source.read(buffer)
            if (n < 0) break
            usableCalls++
            spin(statfsNanos)
            if (free < n) throw StorageException(StorageError.NO_SPACE, "받은 파일을 보관할 저장 공간이 부족합니다.")
            output.write(buffer, 0, n)
            emissions++
        }
        val wallMs = (System.nanoTime() - start) / 1_000_000.0
        return Result(usableCalls, emissions, wallMs, 0)
    }

    private fun legacyBatchAlloc(): Long {
        val before = allocatedByThread()
        repeat(500) {
            val src = CountingStream(4 * 1024, 4 * 1024)
            val sink = Sink()
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val n = src.read(buffer)
                if (n < 0) break
                sink.write(buffer, 0, n)
            }
        }
        return allocatedByThread() - before
    }

    private fun afterReceiveFile(dataSize: Long, statfsNanos: Long): Result {
        var usableCalls = 0L
        var emissions = 0L
        val start = System.nanoTime()
        val source = CountingStream(dataSize, chunk)
        val output = Sink()
        val buffer = ByteArray(128 * 1024)
        var free = 100L * 1024 * 1024 * 1024
        val space = InboxSpaceGuard(usableSpace = { usableCalls++; spin(statfsNanos); free })
        val pacer = ProgressPacer()
        var copied = 0L
        copied += copyIncomingStream(source, output, buffer, space, {}) { n ->
            copied += n
            if (pacer.shouldEmit(copied, dataSize)) emissions++
            free -= n
        }
        val wallMs = (System.nanoTime() - start) / 1_000_000.0
        return Result(usableCalls, emissions, wallMs, 0)
    }

    private fun afterBatchAllocAndCalls(): Pair<Long, Long> {
        val before = allocatedByThread()
        var calls = 0L
        // One shared 128 KiB buffer for the whole batch, as Inbox.receive() now does.
        val buffer = ByteArray(128 * 1024)
        val free = 100L * 1024 * 1024 * 1024
        val space = InboxSpaceGuard(usableSpace = { calls++; free })
        repeat(500) {
            val src = CountingStream(4 * 1024, 4 * 1024)
            val sink = Sink()
            copyIncomingStream(src, sink, buffer, space, {}, {})
        }
        return calls to (allocatedByThread() - before)
    }

    private fun pacedEmissions(chunks: Int, chunkNanos: Long): Long {
        var now = 0L
        var emissions = 0L
        val pacer = ProgressPacer(intervalNanos = 100_000_000, now = { now })
        for (i in 1..chunks) {
            now += chunkNanos
            val bytes = i.toLong() * chunk
            if (pacer.shouldEmit(bytes, chunks.toLong() * chunk)) emissions++
        }
        return emissions
    }

    @Test fun compareBeforeAndAfter() {
        val lines = mutableListOf<String>()

        // Sanity: allocation counter works; otherwise report -1 honestly.
        val sanityBefore = allocatedByThread()
        val scratch = ByteArray(1024 * 1024); scratch[0] = 1
        val sanityDelta = allocatedByThread() - sanityBefore
        lines += "allocation counter sanity: before=$sanityBefore delta=$sanityDelta"

        val before0 = legacyReceiveFile(total, 0)
        val before50 = legacyReceiveFile(total, 50_000)
        val after0 = afterReceiveFile(total, 0)
        val after50 = afterReceiveFile(total, 50_000)
        val chunks = (total / chunk).toInt()
        lines += "=== BEFORE (legacy loop) ==="
        lines += "A 64MiB/8KiB 0us statfs: usableCalls=${before0.usableCalls} emissions=${before0.progressEmissions} wallMs=${"%.2f".format(before0.wallMs)}"
        lines += "A 64MiB/8KiB 50us statfs: usableCalls=${before50.usableCalls} emissions=${before50.progressEmissions} wallMs=${"%.2f".format(before50.wallMs)}"
        val legacyAllocB = legacyBatchAlloc()
        lines += "B 500x4KiB files: usableCalls=500 bufferAllocBytes=$legacyAllocB"
        // legacy paced equivalent with the same simulator, counted by hand
        var legacyPaced = 0L; var legacyLast = 0L; var now = 0L
        for (i in 1..chunks) { now += 200_000; if (now - legacyLast >= 100_000_000) { legacyLast = now; legacyPaced++ } }
        lines += "A progress emissions (legacy paced 200us/chunk)=$legacyPaced"

        lines += "=== AFTER (InboxSpaceGuard + copyIncomingStream + ProgressPacer + shared buffer) ==="
        lines += "A 64MiB/8KiB 0us statfs: usableCalls=${after0.usableCalls} emissions=${after0.progressEmissions} wallMs=${"%.2f".format(after0.wallMs)}"
        lines += "A 64MiB/8KiB 50us statfs: usableCalls=${after50.usableCalls} emissions=${after50.progressEmissions} wallMs=${"%.2f".format(after50.wallMs)}"
        val (callsB, allocB) = afterBatchAllocAndCalls()
        lines += "B 500x4KiB files: usableCalls=$callsB bufferAllocBytes=$allocB"
        lines += "A progress emissions: unpaced=8192 paced(200us/chunk)=${pacedEmissions(chunks, 200_000)}"

        val out = File("build/inbox-receive-benchmark-after.txt")
        out.parentFile?.mkdirs()
        out.writeText(lines.joinToString("\n") + "\n")
        lines.forEach { println(it) }
        assertTrue(before0.usableCalls == chunks.toLong())
        assertTrue("after should ask statfs far less: ${after0.usableCalls}", after0.usableCalls <= 10)
    }
}
