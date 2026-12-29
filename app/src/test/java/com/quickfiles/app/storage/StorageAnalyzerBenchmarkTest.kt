package com.quickfiles.app.storage

import java.io.InputStream
import java.lang.reflect.Method
import java.util.concurrent.ThreadLocalRandom
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host benchmark for [StorageAnalyzer] with synthetic, allocation-free providers.
 * Prints exact wall-clock and thread-allocated byte numbers for before/after comparison.
 */
class StorageAnalyzerBenchmarkTest {
    private data class Stats(val medianMs: Double, val minMs: Double, val allocatedBytes: Long)

    @Suppress("DEPRECATION") // Android's unit-test compile classpath omits java.lang.management, so the host JVM bean is reached reflectively.
    private val allocationProbe: Triple<Any?, Method, Long>? by lazy {
        try {
            val factory = Class.forName("java.lang.management.ManagementFactory")
            val bean = factory.getMethod("getThreadMXBean").invoke(null)
            val type = Class.forName("com.sun.management.ThreadMXBean")
            if (!type.isInstance(bean)) return@lazy null
            if (type.getMethod("isThreadAllocatedMemorySupported").invoke(bean) != true) return@lazy null
            type.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType).invoke(bean, true)
            Triple(bean, type.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType), Thread.currentThread().id)
        } catch (_: Throwable) { null }
    }

    private fun allocatedBytes(): Long {
        val probe = allocationProbe ?: return -1L
        val (bean, method, threadId) = probe
        return try { method.invoke(bean, threadId) as Long } catch (_: Throwable) { -1L }
    }

    private suspend fun <T> measure(warmups: Int, runs: Int, block: suspend () -> T): Pair<T, Stats> {
        var last: Any? = null
        repeat(warmups) { last = block() }
        val times = ArrayList<Double>(runs)
        val allocs = ArrayList<Long>(runs)
        repeat(runs) {
            val before = allocatedBytes()
            val start = System.nanoTime()
            val result = block()
            val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
            val after = allocatedBytes()
            last = result
            times += elapsedMs
            allocs += if (before >= 0 && after >= 0) after - before else -1L
        }
        val sortedTimes = times.sorted()
        val sortedAllocs = allocs.sorted()
        @Suppress("UNCHECKED_CAST")
        return (last as T) to Stats(sortedTimes[sortedTimes.size / 2], sortedTimes.first(), sortedAllocs[sortedAllocs.size / 2])
    }

    private fun log(scenario: String, stats: Stats, extra: String = "") {
        val alloc = if (stats.allocatedBytes >= 0) "${stats.allocatedBytes} bytes" else "unsupported"
        println("BENCH $scenario medianMs=${"%.2f".format(stats.medianMs)} minMs=${"%.2f".format(stats.minMs)} allocated=$alloc $extra".trim())
    }

    private interface ContentSource {
        val size: Long
        fun fill(position: Long, target: ByteArray, offset: Int, length: Int)
    }

    private class BlockSource(override val size: Long, private val head: ByteArray, private val payload: ByteArray) : ContentSource {
        override fun fill(position: Long, target: ByteArray, offset: Int, length: Int) {
            var pos = position
            var out = offset
            var left = length
            while (left > 0) {
                if (pos < head.size) {
                    val n = minOf(left, head.size - pos.toInt())
                    System.arraycopy(head, pos.toInt(), target, out, n)
                    pos += n; out += n; left -= n
                } else {
                    val rel = ((pos - head.size) % payload.size).toInt()
                    val n = minOf(left, payload.size - rel)
                    System.arraycopy(payload, rel, target, out, n)
                    pos += n; out += n; left -= n
                }
            }
        }
    }

    private class ByteArraySource(private val bytes: ByteArray) : ContentSource {
        override val size: Long get() = bytes.size.toLong()
        override fun fill(position: Long, target: ByteArray, offset: Int, length: Int) {
            System.arraycopy(bytes, position.toInt(), target, offset, length)
        }
    }

    private class SourceStream(
        private val source: ContentSource, start: Long, private val onRead: (Int) -> Unit,
    ) : InputStream() {
        private var position = start
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (position >= source.size) return -1
            val n = minOf(len.toLong(), source.size - position).toInt()
            source.fill(position, b, off, n)
            position += n
            onRead(n)
            return n
        }
        override fun available(): Int = minOf(source.size - position, Int.MAX_VALUE.toLong()).toInt()
    }

    private class CountingProvider(
        private val folders: Map<StorageLocation, List<FileEntry>>,
        private val sources: Map<StorageLocation, ContentSource> = emptyMap(),
        private val ranged: Boolean = true,
        private val throwUnsupportedOnOffset: Boolean = false,
    ) : StorageProvider {
        override val capabilities: StorageCapabilities
            get() = StorageCapabilities(rangedRead = ranged && !throwUnsupportedOnOffset)
        var bytesRead = 0L
        var offsetOpens = 0

        override suspend fun list(location: StorageLocation): List<FileEntry> =
            folders[location] ?: throw StorageException(StorageError.NOT_FOUND, "no folder ${location.path}")

        override suspend fun stat(location: StorageLocation): FileEntry {
            folders.values.forEach { list -> list.firstOrNull { it.location == location }?.let { return it } }
            throw StorageException(StorageError.NOT_FOUND, "no entry ${location.path}")
        }

        private fun openAt(location: StorageLocation, offset: Long): ReadHandle {
            val source = sources[location] ?: throw StorageException(StorageError.ACCESS, "no content ${location.path}")
            return ReadHandle(SourceStream(source, offset) { bytesRead += it }, source.size - offset)
        }

        override suspend fun openRead(location: StorageLocation): ReadHandle = openAt(location, 0)

        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            require(offset >= 0)
            if (throwUnsupportedOnOffset) throw StorageException(StorageError.UNSUPPORTED, "offset read unsupported")
            if (!ranged) throw StorageException(StorageError.UNSUPPORTED, "ranged read unsupported")
            offsetOpens++
            return openAt(location, offset)
        }
    }

    private fun entry(location: StorageLocation, name: String, size: Long) =
        FileEntry(location, name, isDirectory = false, size = size)

    // Scenario A: 50,000 files in 100 folders, no duplicate scan (folder size / analysis walk path).
    private fun scenarioA(): Pair<CountingProvider, StorageLocation> {
        val source = "benchA"
        val root = StorageLocation(source)
        val folders = LinkedHashMap<StorageLocation, List<FileEntry>>()
        val dirs = ArrayList<FileEntry>(100)
        val extensions = listOf("jpg", "mp4", "mp3", "pdf", "txt", "zip", "bin", "docx", "cbz", "JPG")
        var seed = 17L
        for (d in 0 until 100) {
            val dirLoc = root.child("dir$d")
            dirs += FileEntry(dirLoc, "dir$d", isDirectory = true)
            val files = ArrayList<FileEntry>(500)
            for (f in 0 until 500) {
                seed = (seed * 6364136223846793005L + 1442695040888963407L)
                val size = (seed ushr 16 and 0x7FFFFFFF) % 5_000_000L + 1
                val ext = extensions[(d * 7 + f) % extensions.size]
                val name = "file_${d}_$f.$ext"
                files += entry(dirLoc.child(name), name, size)
            }
            folders[dirLoc] = files
        }
        folders[root] = dirs
        return CountingProvider(folders) to root
    }

    @Test fun scenarioA_hugeTreeLargest50() = runBlocking {
        val (provider, root) = scenarioA()
        val (report, stats) = measure(warmups = 1, runs = 3) {
            StorageAnalyzer(largestCount = 50).analyze(provider, root, includeHidden = false, findDuplicates = false)
        }
        assertEquals(50_000, report.files)
        assertEquals(50, report.largest.size)
        assertEquals(report.totalBytes, report.kinds.values.sum())
        log("A-largest50", stats, "files=${report.files} bytes=${report.totalBytes}")
    }

    @Test fun scenarioA_hugeTreeLargest0FolderSize() = runBlocking {
        val (provider, root) = scenarioA()
        val (report, stats) = measure(warmups = 1, runs = 3) {
            StorageAnalyzer(largestCount = 0).analyze(provider, root, includeHidden = false, findDuplicates = false)
        }
        assertEquals(50_000, report.files)
        assertTrue(report.largest.isEmpty())
        assertEquals(report.totalBytes, report.kinds.values.sum())
        log("A-largest0", stats, "files=${report.files} bytes=${report.totalBytes}")
    }

    // Scenario B: 10 adversarial pairs (20 files) of 16 MiB with identical 64 KiB heads and different payloads/tails,
    // plus one true duplicate pair (2 files) of the same size/head. 22 files total.
    private fun scenarioB(): Triple<CountingProvider, StorageLocation, StorageLocation> {
        val source = "benchB"
        val root = StorageLocation(source)
        val size = 16L * 1024 * 1024
        val head = ByteArray(64 * 1024) { ((it * 7 + 3) % 251).toByte() }
        fun payload(seed: Int) = ByteArray(64 * 1024) { i ->
            when (i) {
                0 -> (seed and 0xFF).toByte()
                1 -> ((seed ushr 8) and 0xFF).toByte()
                else -> ((seed * 31 + i * 13 + (i ushr 8)) % 251).toByte()
            }
        }
        val sources = LinkedHashMap<StorageLocation, ContentSource>()
        val entries = ArrayList<FileEntry>(22)
        fun add(name: String, seed: Int) {
            val loc = root.child(name)
            entries += entry(loc, name, size)
            sources[loc] = BlockSource(size, head, payload(seed))
        }
        for (i in 0 until 20) add("pair_${i / 2}_${i % 2}.bin", i + 1)
        add("dup_a.bin", 1000)
        add("dup_b.bin", 1000)
        val folders = mapOf(root to entries)
        return Triple(CountingProvider(folders, sources, ranged = true), root, root.child("dup_a.bin"))
    }

    @Test fun scenarioB_adverseSameHeadLargeFiles() = runBlocking {
        val (provider, root, _) = scenarioB()
        var lastRead = 0L
        val (report, stats) = measure(warmups = 1, runs = 2) {
            provider.bytesRead = 0
            val result = StorageAnalyzer().analyze(provider, root, includeHidden = false, findDuplicates = true)
            lastRead = provider.bytesRead
            result
        }
        // Correctness: exactly the true duplicate pair, zero false positives from the 20 same-head distinct files.
        assertEquals(1, report.duplicates.size)
        val group = report.duplicates.single()
        assertEquals(listOf("dup_a.bin", "dup_b.bin"), group.files.map { it.name })
        assertEquals(16L * 1024 * 1024, group.size)
        assertEquals(1, report.duplicates.size)
        assertEquals(22, report.files)
        assertTrue(report.reclaimable == 16L * 1024 * 1024)
        log("B-adverseDupes", stats, "bytesRead=$lastRead offsetOpens=${provider.offsetOpens} duplicates=${report.duplicates.size}")
    }

    // Scenario C: 2,000 small files (4 KiB), 500 identical-content groups of 4 copies each.
    private fun scenarioC(): Pair<CountingProvider, StorageLocation> {
        val source = "benchC"
        val root = StorageLocation(source)
        val sources = LinkedHashMap<StorageLocation, ContentSource>()
        val entries = ArrayList<FileEntry>(2000)
        for (g in 0 until 500) {
            val rng = ThreadLocalRandom.current()
            val bytes = ByteArray(4096) { (g * 31 + it * 7 + rng.nextInt(4)).toByte() }
            val source = ByteArraySource(bytes)
            for (c in 0 until 4) {
                val name = "group_${g}_$c.dat"
                val loc = root.child(name)
                entries += entry(loc, name, bytes.size.toLong())
                sources[loc] = source
            }
        }
        val folders = mapOf(root to entries)
        return CountingProvider(folders, sources, ranged = true) to root
    }

    @Test fun scenarioC_manySmallSameSizeFiles() = runBlocking {
        val (provider, root) = scenarioC()
        provider.bytesRead = 0
        val (report, stats) = measure(warmups = 1, runs = 3) {
            provider.bytesRead = 0
            StorageAnalyzer().analyze(provider, root, includeHidden = false, findDuplicates = true)
        }
        assertEquals(2000, report.files)
        assertEquals(500, report.duplicates.size)
        assertEquals(500L * 4096 * 3, report.reclaimable)
        log("C-smallFiles", stats, "bytesRead=${provider.bytesRead} duplicates=${report.duplicates.size}")
    }
}
