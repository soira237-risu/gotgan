package com.quickfiles.app.operations

import com.quickfiles.app.storage.LocalStorageProvider
import com.quickfiles.app.storage.ReadHandle
import com.quickfiles.app.storage.Revision
import com.quickfiles.app.storage.StorageLocation
import com.quickfiles.app.storage.WritableStorageProvider
import com.quickfiles.app.storage.LOCAL_SOURCE
import com.quickfiles.app.viewer.ArchiveSafety
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.Random

/**
 * Host-side benchmark for OperationEngine.createZip. It measures the real ZIP task (with a local provider) and a
 * syscall-counting seam that mirrors the old per-write file.length()+usableSpace guard versus the buffered
 * GuardedZipOutputStream. Results are appended to app/build/createzip-bench.txt for the 10WH report.
 */
class CreateZipBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()

    private val outFile = File(System.getProperty("user.dir"), "build/createzip-bench.txt")

    private fun report(line: String) {
        outFile.parentFile?.mkdirs()
        outFile.appendText(line + "\n")
        println(line)
    }

    private fun allocatedBytes(): Long = try {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        val iface = Class.forName("com.sun.management.ThreadMXBean")
        val total = iface.methods.firstOrNull { it.name == "getTotalThreadAllocatedBytes" && it.parameterCount == 0 }
        if (total != null) {
            (total.invoke(bean) as? Long) ?: -1L
        } else {
            val ids = iface.methods.first { it.name == "getAllThreadIds" }.invoke(bean) as LongArray
            val perThread = iface.methods.firstOrNull { it.name == "getThreadAllocatedBytes" && it.parameterTypes.contentEquals(arrayOf(LongArray::class.java)) }
                ?: return -1L
            (perThread.invoke(bean, ids) as LongArray).sum()
        }
    } catch (_: Throwable) { -1L }

    private class CountingProvider(private val local: WritableStorageProvider) : WritableStorageProvider by local {
        var stats = 0
        var lists = 0
        var opens = 0
        override suspend fun stat(location: StorageLocation) = local.stat(location).also { stats++ }
        override suspend fun list(location: StorageLocation) = local.list(location).also { lists++ }
        override suspend fun openRead(location: StorageLocation): ReadHandle = local.openRead(location).also { opens++ }
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?) = local.openRead(location, offset, expected).also { opens++ }
    }

    private fun seedLarge(root: File) {
        val dir = File(root, "large").apply { mkdirs() }
        for (i in 0 until 10) {
            val bytes = ByteArray(2 * 1024 * 1024)
            if (i % 2 == 0) {
                val pattern = "곳간 ZIP benchmark compressible data ".toByteArray()
                for (j in bytes.indices) bytes[j] = pattern[j % pattern.size]
            } else {
                Random(1000L + i).nextBytes(bytes)
            }
            File(dir, "file$i.bin").writeBytes(bytes)
        }
    }

    private fun seedMany(root: File): Int {
        val dir = File(root, "many").apply { mkdirs() }
        var n = 0
        for (d in 0 until 10) {
            val folder = File(dir, "dir$d").apply { mkdirs() }
            for (i in 0 until 150) {
                val bytes = ByteArray(2048) { ((it + d * 31 + i * 7) % 251).toByte() }
                File(folder, "f%04d.txt".format(i)).writeBytes(bytes)
                n++
            }
        }
        return n
    }

    private fun runTask(label: String, root: File, sourcePath: String, zipName: String) = runBlocking {
        val journal = FakeJournal()
        val local = LocalStorageProvider(root) { true }
        val counting = CountingProvider(local)
        val engine = OperationEngine(journal, { counting }, workRoot = temp.newFolder("work-$label"), recordError = { _, _, _ -> })
        val task = engine.enqueue("ZIP", listOf(StorageLocation(LOCAL_SOURCE, sourcePath)), StorageLocation(LOCAL_SOURCE, zipName))
        val allocBefore = allocatedBytes()
        val started = System.nanoTime()
        engine.drain()
        val ms = (System.nanoTime() - started) / 1_000_000.0
        val alloc = allocatedBytes() - allocBefore
        assertEquals("COMPLETE", journal.task(task)!!.state)
        val zip = File(root, zipName)
        val entries = java.util.zip.ZipFile(zip).use { it.size() }
        report("TASK[$label] ms=%.1f provider.stat=%d provider.list=%d provider.openRead=%d allocated=%d bytes entries=%d zipBytes=%d".format(
            ms, counting.stats, counting.lists, counting.opens, alloc, entries, zip.length()))
    }

    private class SeamCounters(val simulateSlow: Boolean) {
        @Volatile var free = 10L * 1024 * 1024 * 1024
        var fileLengthCalls = 0L
        var usableSpaceCalls = 0L
        var rawWrites = 0L
        var rawBytes = 0L
        var guardEntryWrites = 0L
        val slowNanos = if (simulateSlow) 200_000L else 0L
        fun slow() {
            if (slowNanos == 0L) return
            val end = System.nanoTime() + slowNanos
            while (System.nanoTime() < end) Thread.onSpinWait()
        }
    }

    private class CountingOutputStream(private val raw: OutputStream, private val c: SeamCounters) : OutputStream() {
        override fun write(b: Int) { c.rawWrites++; c.rawBytes++; c.slow(); raw.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) { c.rawWrites++; c.rawBytes += len; c.slow(); raw.write(b, off, len) }
        override fun flush() = raw.flush()
        override fun close() = raw.close()
    }

    /** Exact mirror of the previous createZip wrapper: unbuffered, asks file.length() and usableSpace on every write. */
    private class LegacyGuardOutputStream(private val raw: CountingOutputStream, private val c: SeamCounters) : FilterOutputStream(raw) {
        override fun write(b: ByteArray, off: Int, len: Int) {
            c.fileLengthCalls++
            c.usableSpaceCalls++
            c.slow(); c.slow()
            if (c.rawBytes + len > ArchiveSafety.MAX_OUTPUT || c.free < len + 16L * 1024 * 1024) {
                throw com.quickfiles.app.storage.StorageException(com.quickfiles.app.storage.StorageError.NO_SPACE, "ZIP 임시 저장 공간이 부족하거나 20GiB를 초과했습니다.")
            }
            raw.write(b, off, len)
        }
        override fun write(b: Int) { raw.write(b) }
    }

    private fun measureSeam(label: String, directory: File, simulateSlow: Boolean, legacy: Boolean): SeamCounters {
        val c = SeamCounters(simulateSlow)
        val raw = CountingOutputStream(OutputStream.nullOutputStream(), c)
        val usable: () -> Long = { c.usableSpaceCalls++; c.slow(); c.free }
        val guard: OutputStream = if (legacy) LegacyGuardOutputStream(raw, c) else GuardedZipOutputStream(raw, usable, ArchiveSafety.MAX_OUTPUT)
        val started = System.nanoTime()
        ZipArchiveOutputStream(guard).use { zip ->
            for (file in directory.listFiles()!!.sortedBy { it.name }) {
                val record = ZipArchiveEntry("large/${file.name}").apply { time = file.lastModified() }
                zip.putArchiveEntry(record)
                val buffer = ByteArray(128 * 1024)
                file.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        c.guardEntryWrites++
                        zip.write(buffer, 0, n)
                    }
                }
                zip.closeArchiveEntry()
            }
            zip.finish()
        }
        val ms = (System.nanoTime() - started) / 1_000_000.0
        report("SEAM-%s[%s] ms=%.1f file.length=%d usableSpace=%d rawWrites=%d guardEntryWrites=%d rawBytes=%d".format(
            if (legacy) "LEGACY" else "PRODUCTION", label, ms, c.fileLengthCalls, c.usableSpaceCalls, c.rawWrites, c.guardEntryWrites, c.rawBytes))
        return c
    }

    @Test fun benchmarkCreateZip() {
        val rootA = temp.newFolder("phone-a")
        seedLarge(rootA)
        runTask("A-large", rootA, "large", "large.zip")
        val largeDir = File(rootA, "large")
        measureSeam("A-large", largeDir, simulateSlow = false, legacy = true)
        measureSeam("A-large", largeDir, simulateSlow = false, legacy = false)

        val rootB = temp.newFolder("phone-b")
        val n = seedMany(rootB)
        report("SCENARIO-B files=$n")
        runTask("B-many", rootB, "many", "many.zip")

        // Slow flash: 2 MiB (1 compressible + 1 incompressible) so the legacy unbuffered path stays measurable.
        val rootC = temp.newFolder("phone-c")
        val slowDir = File(rootC, "slow").apply { mkdirs() }
        File(slowDir, "compressible.bin").writeBytes(ByteArray(1024 * 1024) { "slow-flash-pattern".toByteArray()[it % 17] })
        File(slowDir, "random.bin").writeBytes(ByteArray(1024 * 1024).also { Random(7).nextBytes(it) })
        measureSeam("C-slow-flash", slowDir, simulateSlow = true, legacy = true)
        measureSeam("C-slow-flash", slowDir, simulateSlow = true, legacy = false)
    }
}
