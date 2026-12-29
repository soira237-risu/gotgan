package com.quickfiles.app.storage

import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import kotlin.system.measureTimeMillis

/**
 * Host benchmark for remote thumbnail ranged reads and key hashing.
 * It records openRead calls, fetched bytes, live handles, wall time and thread allocations.
 * The reported numbers are also written to the file named by the BENCH_OUT environment variable.
 */
class MediaThumbnailsRangedBenchmarkTest {
    private class FakeRemote(private val data: ByteArray, private val latencyMs: Long = 0) : StorageProvider {
        var opens = 0
        val offsets = mutableListOf<Long>()
        var bytesFetched = 0L
        var live = 0
        var maxLive = 0
        override val capabilities = StorageCapabilities(rangedRead = true)
        override suspend fun list(location: StorageLocation): List<FileEntry> = emptyList()
        override suspend fun stat(location: StorageLocation): FileEntry = error("not used")
        override suspend fun openRead(location: StorageLocation): ReadHandle = error("not used")
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            if (latencyMs > 0) Thread.sleep(latencyMs)
            val start = offset.toInt()
            val inner = ByteArrayInputStream(data, start, data.size - start)
            val stream = object : InputStream() {
                override fun read(): Int = inner.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len).also {
                    if (it > 0) bytesFetched += it
                }
            }
            synchronized(this) {
                opens++
                offsets += offset
                live++
                if (live > maxLive) maxLive = live
            }
            return ReadHandle(stream, (data.size - start).toLong()) {
                synchronized(this) { live-- }
            }
        }
    }

    private fun entry(size: Int) = FileEntry(
        StorageLocation("nas", "media/clip.mp4"), "clip.mp4", isDirectory = false,
        size = size.toLong(), modified = 1_700_000_000_000L, etag = "\"v1\""
    )

    private fun data(size: Int) = ByteArray(size) { (it * 31 + 7).toByte() }

    private class AllocationProbe(val bean: Any, val method: java.lang.reflect.Method)

    private fun allocationBean(): AllocationProbe? = try {
        // Android's compile classpath has no java.lang.management, so the host JDK bean is reached reflectively.
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val bean = factory.getMethod("getThreadMXBean").invoke(null) as Any
        val mx = Class.forName("com.sun.management.ThreadMXBean")
        val method = mx.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        AllocationProbe(bean, method)
    } catch (_: Exception) { null }

    private fun allocated(probe: AllocationProbe?): Long =
        try { probe?.let { it.method.invoke(it.bean, Thread.currentThread().id) as Long } ?: -1L }
        catch (_: Exception) { -1L }

    private fun delta(before: Long, after: Long): Long = if (before < 0 || after < 0) -1L else after - before

    /** Scenario A: sequential 16 MiB scan, 64 x 256 KiB blocks. */
    private fun scenarioA(latencyMs: Long): String {
        val size = 16 * MIB_INT
        val bytes = data(size)
        val provider = FakeRemote(bytes, latencyMs)
        val reader = RangedBlocks(provider, entry(size), size.toLong(), budget = 24L * 1024 * 1024, block = 256 * 1024L, kept = 8)
        val buffer = ByteArray(256 * 1024)
        val ms = measureTimeMillis {
            var at = 0
            while (at < size) {
                val n = reader.readAt(at.toLong(), buffer, 0, minOf(buffer.size, size - at))
                if (n <= 0) error("read stopped at $at")
                at += n
            }
        }
        val fetched = reader.fetched
        reader.close()
        return "A latency=${latencyMs}ms opens=${provider.opens} fetched=$fetched wallMs=$ms maxLive=${provider.maxLive} liveAfterClose=${provider.live}"
    }

    /** Scenario B: header 1 MiB, tail moov 2 MiB at 20 MiB, back to 4 MiB for 1 MiB. */
    private fun scenarioB(latencyMs: Long): String {
        val size = 32 * MIB_INT
        val bytes = data(size)
        val provider = FakeRemote(bytes, latencyMs)
        val reader = RangedBlocks(provider, entry(size), size.toLong(), budget = 24L * 1024 * 1024, block = 256 * 1024L, kept = 8)
        val buffer = ByteArray(256 * 1024)
        fun range(start: Long, blocks: Int) {
            var at = start
            repeat(blocks) {
                val n = reader.readAt(at, buffer, 0, buffer.size)
                if (n != buffer.size) error("short read at $at")
                if (buffer[0] != bytes[at.toInt()]) error("bad byte at $at")
                at += n
            }
        }
        val ms = measureTimeMillis {
            range(0, 4)
            range(20L * 1024 * 1024, 8)
            range(4L * 1024 * 1024, 4)
        }
        val fetched = reader.fetched
        reader.close()
        return "B latency=${latencyMs}ms opens=${provider.opens} fetched=$fetched wallMs=$ms maxLive=${provider.maxLive} liveAfterClose=${provider.live}"
    }

    /** Scenario C: EXIF-style single-byte RangedStream reads across 4 x 64 KiB blocks (256 KiB total). */
    private fun scenarioC(): String {
        val size = 1 * MIB_INT
        val bytes = data(size)
        val count = 256 * 1024
        // Warm the same code path with a smaller pass before measuring allocations.
        run {
            val warmProvider = FakeRemote(bytes)
            val warmBlocks = RangedBlocks(warmProvider, entry(size), size.toLong(), budget = 512 * 1024L, block = 64 * 1024L, kept = 4)
            val warm = RangedStream(warmBlocks, size.toLong())
            repeat(16 * 1024) { if (warm.read() < 0) error("unexpected eof") }
            warm.close()
        }
        val provider = FakeRemote(bytes)
        val blocks = RangedBlocks(provider, entry(size), size.toLong(), budget = 512 * 1024L, block = 64 * 1024L, kept = 4)
        val stream = RangedStream(blocks, size.toLong())
        val bean = allocationBean()
        val before = allocated(bean)
        var sum = 0
        val ms = measureTimeMillis {
            for (i in 0 until count) {
                val b = stream.read()
                if (b < 0) error("unexpected eof at $i")
                if (b != (bytes[i].toInt() and 0xff)) error("bad byte at $i")
                sum = sum * 31 + b
            }
        }
        val after = allocated(bean)
        val fetched = blocks.fetched
        stream.close()
        return "C bytes=$count block=64KiB opens=${provider.opens} fetched=$fetched wallMs=$ms allocatedBytes=${delta(before, after)} maxLive=${provider.maxLive} liveAfterClose=${provider.live} checksum=$sum"
    }

    /** Scenario D: 20,000 thumbnail key computations. */
    private fun scenarioD(): String {
        val entries = Array(20_000) { i ->
            FileEntry(
                StorageLocation("nas", "media/file$i.mp4"), "file$i.mp4", isDirectory = false,
                size = (i * 7919L) + 13, modified = 1_700_000_000_000L + i, etag = "\"v${i % 97}\""
            )
        }
        var warm = 0
        for (i in 0 until 1_000) warm += MediaThumbnails.key(entries[i], 320).length
        val bean = allocationBean()
        val before = allocated(bean)
        var checksum = warm
        val ms = measureTimeMillis {
            for (e in entries) {
                val k = MediaThumbnails.key(e, 320)
                checksum = checksum * 31 + k.hashCode()
            }
        }
        val after = allocated(bean)
        return "D keys=${entries.size} wallMs=$ms allocatedBytes=${delta(before, after)} checksum=$checksum"
    }

    @Test fun benchmark() {
        val report = buildString {
            appendLine("MediaThumbnails ranged benchmark")
            appendLine("latencyMethod=Thread.sleep")
            appendLine(scenarioA(0))
            appendLine(scenarioA(10))
            appendLine(scenarioB(0))
            appendLine(scenarioB(10))
            appendLine(scenarioC())
            appendLine(scenarioD())
        }
        println(report)
        System.getenv("BENCH_OUT")?.takeIf { it.isNotBlank() }?.let { path ->
            File(path).apply { parentFile?.mkdirs(); writeText(report) }
        }
    }

    private companion object { const val MIB_INT = 1024 * 1024 }
}
