package com.quickfiles.app.viewer

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host benchmark for [ArchiveSafety]. Prints wall-clock time and per-thread allocated bytes
 * for three archive shapes. Kept as a regression/measurement harness; it does not assert timings.
 */
class ArchiveSafetyBenchmarkTest {
    private val allocatedBytesOf: ((Long) -> Long)? = run {
        try {
            val factory = Class.forName("java.lang.management.ManagementFactory")
            val bean = factory.getMethod("getThreadMXBean").invoke(null)
            val beanClass = Class.forName("com.sun.management.ThreadMXBean")
            if (beanClass.isInstance(bean)) {
                val method = beanClass.getMethod("getThreadAllocatedBytes", java.lang.Long.TYPE)
                val read: (Long) -> Long = { id -> method.invoke(bean, id) as Long }
                read
            } else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun folderPathA(f: Int) = "dir0/dir1/dir2/dir3/dir4/dir5/dir6/group%03d".format(f)
    private fun folderPathB(f: Int) = "한글/ASCII_%04d/문서/사진/음악/영상/자료/백업/사진/모음_%04d".format(f, f)
    private fun folderPathC(f: Int) = (0 until 24).joinToString("/") { "d%02d".format(it) } + "/f%03d".format(f)

    private fun scenarioA(): List<ArchiveItem> {
        val folders = 100
        val total = 50_000
        val out = ArrayList<ArchiveItem>(total)
        val folderPaths = (0 until folders).map(::folderPathA)
        for (p in folderPaths) out += ArchiveItem(p, isDirectory = true)
        var i = 0
        while (out.size < total) {
            out += ArchiveItem("${folderPaths[i % folders]}/file_%05d.jpg".format(i), isDirectory = false, size = 1234)
            i++
        }
        return out
    }

    private fun scenarioB(): List<ArchiveItem> {
        val folders = 1_000
        val total = ArchiveSafety.MAX_ENTRIES
        val out = ArrayList<ArchiveItem>(total)
        val folderPaths = (0 until folders).map(::folderPathB)
        for (p in folderPaths) out += ArchiveItem(p, isDirectory = true)
        var i = 0
        while (out.size < total) {
            out += ArchiveItem("${folderPaths[i % folders]}/사진_%05d.jpg".format(i), isDirectory = false, size = 2048)
            i++
        }
        assertEqualsSize(total, out)
        return out
    }

    private fun scenarioC(): List<ArchiveItem> {
        val folders = 100
        val total = 10_000
        val out = ArrayList<ArchiveItem>(total)
        val folderPaths = (0 until folders).map(::folderPathC)
        for (p in folderPaths) out += ArchiveItem(p, isDirectory = true)
        var i = 0
        while (out.size < total) {
            out += ArchiveItem("${folderPaths[i % folders]}/deep_%05d.bin".format(i), isDirectory = false, size = 512)
            i++
        }
        assertEqualsSize(total, out)
        return out
    }

    private fun assertEqualsSize(expected: Int, entries: List<ArchiveItem>) {
        check(entries.size == expected) { "expected $expected entries, got ${entries.size}" }
    }

    private fun measure(label: String, entries: List<ArchiveItem>) {
        val beforeBytes = allocatedBytesOf?.invoke(Thread.currentThread().id) ?: -1L
        val start = System.nanoTime()
        ArchiveSafety.validate(entries)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
        val afterBytes = allocatedBytesOf?.invoke(Thread.currentThread().id) ?: -1L
        val allocated = if (beforeBytes >= 0 && afterBytes >= 0) afterBytes - beforeBytes else -1L
        println("BENCH $label entries=${entries.size} ms=%.2f allocBytes=%d allocMiB=%.2f".format(
            elapsedMs, allocated, if (allocated >= 0) allocated / (1024.0 * 1024.0) else -1.0))
        assertTrue(elapsedMs >= 0)
    }

    @Test fun benchmarkArchiveSafety() {
        println("BENCH allocator=${if (allocatedBytesOf != null) "ThreadMXBean.getThreadAllocatedBytes" else "unavailable"}")
        measure("A_depth8_50k", scenarioA())
        measure("B_depth10_100k", scenarioB())
        measure("C_depth25_10k", scenarioC())
    }
}
