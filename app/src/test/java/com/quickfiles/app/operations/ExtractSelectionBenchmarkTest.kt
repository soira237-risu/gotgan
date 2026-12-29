package com.quickfiles.app.operations

import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.ReadHandle
import com.quickfiles.app.storage.Revision
import com.quickfiles.app.storage.StorageCapabilities
import com.quickfiles.app.storage.StorageError
import com.quickfiles.app.storage.StorageException
import com.quickfiles.app.storage.StorageLocation
import com.quickfiles.app.storage.WritableStorageProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Host benchmark for archive extraction selection matching (BEFORE vs AFTER). */
class ExtractSelectionBenchmarkTest {
    // The Android unit-test compile classpath uses android.jar, which omits java.lang.management;
    // the host JVM still provides it at runtime, so reach it through reflection.
    private val mxBean: Any? = runCatching {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        factory.getMethod("getThreadMXBean").invoke(null)
    }.getOrNull()
    private val mxBeanType: Class<*>? = listOf("java.lang.management.ThreadMXBean", "com.sun.management.ThreadMXBean")
        .firstNotNullOfOrNull { name ->
            runCatching { Class.forName(name) }.getOrNull()?.takeIf { type ->
                runCatching { type.getMethod("isThreadAllocatedMemorySupported") }.isSuccess &&
                    runCatching { type.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType) }.isSuccess
            }
        }
    private val memorySupported: Boolean = runCatching {
        mxBeanType?.getMethod("isThreadAllocatedMemorySupported")?.invoke(mxBean) as? Boolean ?: false
    }.getOrDefault(false)

    @Volatile private var sink = 0

    private fun allocatedBytes(threadId: Long): Long {
        if (!memorySupported) return -1L
        return runCatching {
            mxBeanType!!.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType).invoke(mxBean, threadId) as Long
        }.getOrDefault(-1L)
    }

    private fun allocatedAllThreads(): Long {
        if (!memorySupported) return -1L
        return runCatching {
            val ids = mxBeanType!!.getMethod("getAllThreadIds").invoke(mxBean) as LongArray
            ids.sumOf { id -> allocatedBytes(id).coerceAtLeast(0L) }
        }.getOrDefault(-1L)
    }

    private fun measure(block: () -> Unit): Pair<Double, Long> {
        val thread = Thread.currentThread().id
        val before = allocatedBytes(thread)
        val start = System.nanoTime()
        block()
        val ms = (System.nanoTime() - start) / 1_000_000.0
        val after = allocatedBytes(thread)
        return ms to (after - before)
    }

    private fun median(values: List<Double>) = values.sorted()[values.size / 2]

    /** Returns true when the entry is selected; the original per-entry scan used by extractZip. */
    private fun beforeSelected(path: String, names: Set<String>): Boolean =
        names.any { path == it || path.startsWith("$it/") }

    /** The production O(depth) matcher under test. */
    private fun afterSelected(path: String, names: Set<String>): Boolean =
        isSelectedArchivePath(path, names)

    private fun runSelection(entries: List<String>, names: Set<String>, matcher: (String, Set<String>) -> Boolean): Int {
        var matched = 0
        for (path in entries) if (matcher(path, names)) matched++
        return matched
    }

    private fun benchSelection(label: String, entries: List<String>, names: Set<String>) {
        // Warm up both paths before measuring.
        sink += runSelection(entries, names, ::beforeSelected)
        sink += runSelection(entries, names, ::afterSelected)

        val beforeMs = mutableListOf<Double>()
        val beforeBytes = mutableListOf<Long>()
        val afterMs = mutableListOf<Double>()
        val afterBytes = mutableListOf<Long>()
        repeat(3) {
            val (bMs, bBytes) = measure { sink += runSelection(entries, names, ::beforeSelected) }
            beforeMs += bMs; beforeBytes += bBytes
            val (aMs, aBytes) = measure { sink += runSelection(entries, names, ::afterSelected) }
            afterMs += aMs; afterBytes += aBytes
        }
        val bMedMs = median(beforeMs); val aMedMs = median(afterMs)
        val bMedBytes = beforeBytes.sorted()[beforeBytes.size / 2]
        val aMedBytes = afterBytes.sorted()[afterBytes.size / 2]
        val speedup = if (aMedMs > 0.0) bMedMs / aMedMs else Double.POSITIVE_INFINITY
        println(
            "BENCH $label entries=${entries.size} selected=${names.size} " +
                "before_ms=${"%.3f".format(bMedMs)} before_bytes=$bMedBytes " +
                "after_ms=${"%.3f".format(aMedMs)} after_bytes=$aMedBytes " +
                "speedup=${"%.1f".format(speedup)}x"
        )
        // Both matchers must agree on every entry.
        assertEquals(
            entries.count { beforeSelected(it, names) },
            entries.count { afterSelected(it, names) }
        )
    }

    @Test fun scenarioAAndBSelectionMatch() {
        // Scenario A: 10,000 entries, all 10,000 selected.
        val allSelected = (0 until 10_000).map { "pack/folder${it / 100}/file$it.txt" }
        benchSelection("A", allSelected, allSelected.toSet())

        // Scenario B (adverse): 20,000 entries, only 5,000 selected.
        // The 15,000 non-matching entries scan all 5,000 selected names in the original code.
        val selected = (0 until 5_000).map { "sel/folder${it / 100}/file$it.txt" }
        val others = (0 until 15_000).map { "other/folder${it / 100}/file$it.txt" }
        benchSelection("B", selected + others, selected.toSet())
    }

    private fun buildZip(count: Int): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for (i in 0 until count) {
                zip.putNextEntry(ZipEntry("e%05d.txt".format(i)))
                zip.write('x'.code)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /** Minimal ByteArray-backed SeekableByteChannel for ArchiveDocument. */
    private class ByteArrayChannel(private val bytes: ByteArray) : SeekableByteChannel {
        private var pos = 0L
        private var open = true
        override fun read(dst: ByteBuffer): Int {
            if (!open) throw java.nio.channels.ClosedChannelException()
            if (pos >= bytes.size) return -1
            val n = minOf(dst.remaining().toLong(), bytes.size - pos).toInt()
            dst.put(bytes, pos.toInt(), n)
            pos += n
            return n
        }
        override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
        override fun position(): Long = pos
        override fun position(newPosition: Long): SeekableByteChannel { require(newPosition >= 0); pos = newPosition; return this }
        override fun size(): Long = bytes.size.toLong()
        override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
        override fun isOpen(): Boolean = open
        override fun close() { open = false }
    }

    /** O(1) in-memory provider so end-to-end extraction measures the engine, not a test fixture. */
    private class FastStorage(private val id: String) : WritableStorageProvider {
        private val nodes = hashMapOf("" to null as ByteArray?)
        private val versions = hashMapOf("" to 0L)
        private var counter = 0L
        override val capabilities = StorageCapabilities(true, true, true)
        fun file(path: String, bytes: ByteArray) { nodes[path] = bytes; versions[path] = ++counter }
        private fun location(path: String) = StorageLocation(id, path)
        private fun entry(path: String): FileEntry {
            val bytes = nodes[path] ?: throw StorageException(StorageError.NOT_FOUND, "missing")
            val loc = location(path)
            return FileEntry(loc, if (path.isEmpty()) "phone" else path.substringAfterLast('/'), false, bytes.size.toLong(), versions[path])
        }
        override suspend fun stat(location: StorageLocation): FileEntry {
            if (location.path !in nodes) throw StorageException(StorageError.NOT_FOUND, "missing")
            val bytes = nodes[location.path]
            return if (bytes == null) FileEntry(location, "phone", true, null, versions[location.path])
            else FileEntry(location, location.path.substringAfterLast('/'), false, bytes.size.toLong(), versions[location.path])
        }
        override suspend fun list(location: StorageLocation): List<FileEntry> =
            nodes.keys.filter { it.isNotEmpty() && it.substringBeforeLast('/', "") == location.path }.map { stat(location(it)) }
        override suspend fun openRead(location: StorageLocation): ReadHandle {
            val bytes = nodes[location.path] ?: throw StorageException(StorageError.NOT_FOUND, "missing")
            return ReadHandle(ByteArrayInputStream(bytes), bytes.size.toLong())
        }
        override suspend fun createDirectory(location: StorageLocation) {
            if (location.path in nodes) throw StorageException(StorageError.CONFLICT, "exists")
            nodes[location.path] = null; versions[location.path] = ++counter
        }
        override suspend fun put(location: StorageLocation, length: Long?, input: () -> InputStream, expected: Revision?, createOnly: Boolean, progress: (Long) -> Unit) {
            if (createOnly && location.path in nodes) throw StorageException(StorageError.CONFLICT, "exists")
            val bytes = input().use { it.readBytes() }
            nodes[location.path] = bytes; versions[location.path] = ++counter
            progress(bytes.size.toLong())
        }
        override suspend fun move(source: StorageLocation, destination: StorageLocation, expected: Revision?) {
            if (expected != null && !expected.matches(stat(source).revision)) throw StorageException(StorageError.CONFLICT, "changed")
            if (destination.path in nodes) throw StorageException(StorageError.CONFLICT, "exists")
            val bytes = nodes.remove(source.path) ?: throw StorageException(StorageError.NOT_FOUND, "missing")
            val version = versions.remove(source.path) ?: 0L
            nodes[destination.path] = bytes; versions[destination.path] = version
        }
        override suspend fun delete(location: StorageLocation, expected: Revision?) {
            if (expected != null && !expected.matches(stat(location).revision)) throw StorageException(StorageError.CONFLICT, "changed")
            nodes.remove(location.path); versions.remove(location.path)
        }
    }

    @Test fun scenarioCExtractEndToEnd() = runBlocking {
        val count = 3_000
        val zipBytes = buildZip(count)
        val names = (0 until count).map { "e%05d.txt".format(it) }
        val selectedJson = JSONObject().put("entries", JSONArray(names))

        suspend fun runOnce(run: Int): Pair<Double, Long> {
            val journal = FakeJournal()
            val storage = FastStorage("phone")
            storage.file("archive.zip", zipBytes)
            val engine = OperationEngine(
                journal,
                provider = { storage },
                openChannel = { _, entry -> ByteArrayChannel(storage.openRead(entry.location).stream.readBytes()) },
                recordError = { _, _, _ -> }
            )
            val out = StorageLocation("phone", "out$run")
            val task = engine.enqueue(
                "EXTRACT",
                listOf(StorageLocation("phone", "archive.zip")),
                out,
                extra = selectedJson
            )
            val allBefore = allocatedAllThreads()
            val start = System.nanoTime()
            engine.drain()
            val ms = (System.nanoTime() - start) / 1_000_000.0
            val allAfter = allocatedAllThreads()
            assertEquals("COMPLETE", journal.task(task)!!.state)
            // 3,000 extracted files in the destination folder.
            assertEquals(count, storage.list(out).size)
            return ms to (allAfter - allBefore)
        }

        // Warm up the JVM and code paths once.
        runOnce(0)
        val times = mutableListOf<Double>()
        val allocs = mutableListOf<Long>()
        for (run in 1..3) {
            val (ms, bytes) = runOnce(run)
            times += ms; allocs += bytes
        }
        val medMs = median(times)
        val medBytes = allocs.sorted()[allocs.size / 2]
        println(
            "BENCH C entries=$count selected=$count runs=${times.joinToString(",") { "%.1f".format(it) }} " +
                "median_ms=${"%.3f".format(medMs)} approx_all_thread_bytes=$medBytes memory_supported=$memorySupported"
        )
        println("BENCH sink=$sink")
    }
}
