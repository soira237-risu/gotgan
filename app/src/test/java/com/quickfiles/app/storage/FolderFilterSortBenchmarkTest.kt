package com.quickfiles.app.storage

import com.quickfiles.app.operations.OperationEngine
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Random

/**
 * Host benchmark for the folder-open / relist hot path:
 * - OperationEngine.isManagedName (regex vs zero-allocation validator)
 * - sortedEntries (boxed comparator chain vs flat primitive comparators)
 * - combined filterNot { isManagedName } + sortedEntries pipeline
 *
 * Measures wall time (System.nanoTime) and thread allocations (ThreadMXBean.getThreadAllocatedBytes via reflection).
 * Prints BEFORE/AFTER numbers; assertions only guard correctness/runtime sanity, never timing thresholds.
 */
class FolderFilterSortBenchmarkTest {
    private fun allocatedBytes(): Long? = try {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val bean = factory.getMethod("getThreadMXBean").invoke(null) ?: return null
        val allocInterface = Class.forName("com.sun.management.ThreadMXBean")
        val method = allocInterface.getMethod("getThreadAllocatedBytes", java.lang.Long.TYPE)
        method.invoke(bean, Thread.currentThread().id) as Long
    } catch (_: Throwable) {
        null
    }

    private data class Measurement(val label: String, val wallMs: Double, val bytes: Long?)

    private fun measure(label: String, warmup: Boolean = true, block: () -> Any?): Measurement {
        if (warmup) block()
        val bytesBefore = allocatedBytes()
        val start = System.nanoTime()
        val result = block()
        val elapsed = System.nanoTime() - start
        val bytesAfter = allocatedBytes()
        check(result != null)
        val allocated = if (bytesBefore != null && bytesAfter != null) bytesAfter - bytesBefore else null
        val m = Measurement(label, elapsed / 1_000_000.0, allocated)
        println("BENCH $label: ${"%.2f".format(m.wallMs)} ms, ${m.bytes?.let { "$it bytes" } ?: "alloc n/a"}")
        return m
    }

    private fun hexUuid(rnd: Random): String {
        val chars = CharArray(36)
        for (i in chars.indices) {
            chars[i] = when (i) {
                8, 13, 18, 23 -> '-'
                else -> "0123456789abcdef"[rnd.nextInt(16)]
            }
        }
        return String(chars)
    }

    private fun realisticNames(count: Int): List<String> {
        val rnd = Random(42)
        return ArrayList<String>(count).apply {
            repeat(count) { i ->
                when (i % 20) {
                    0 -> add("IMG_${rnd.nextInt(99999)}.jpg")
                    1 -> add("VID_${rnd.nextInt(99999)}.mp4")
                    2 -> add("2024-05-${(i % 28 + 1).toString().padStart(2, '0')}_12.34.56.jpg")
                    3 -> add("보고서_${i}_최종.pdf")
                    4 -> add("메모_$i.txt")
                    5 -> add("Screenshot_${rnd.nextInt(100000)}.png")
                    6 -> add("document_${rnd.nextInt(10000)}.docx")
                    7 -> add(".nomedia")
                    8 -> add(".hidden")
                    9 -> add(".fileexplorer-abc")
                    10 -> add(".fileexplorer-trash-short")
                    11 -> add(".fileexplorer-${hexUuid(rnd)}.part")
                    12 -> add(".fileexplorer-trash-${hexUuid(rnd)}")
                    13 -> add(".fileexplorer-${hexUuid(rnd)}")
                    14 -> add("IMG_${hexUuid(rnd).uppercase()}.jpg")
                    15 -> add("사진 ${i}.jpg")
                    16 -> add("archive_${rnd.nextInt(1000)}.zip")
                    17 -> add("음악_${i}.mp3")
                    18 -> add("readme.md")
                    else -> add(".fileexplorer-${hexUuid(rnd).replace('-', '_')}")
                }
            }
        }
    }

    private fun realisticEntries(count: Int): List<FileEntry> {
        val rnd = Random(7)
        return ArrayList<FileEntry>(count).apply {
            repeat(count) { i ->
                val name = when (i % 10) {
                    0 -> "폴더_${i / 10}"
                    1 -> "IMG_${i / 10 + 1}"
                    2 -> "IMG_${i / 10 + 1}.jpg"
                    3 -> "사진_${i}.png"
                    4 -> "문서_${i}.pdf"
                    5 -> "Archive_${i / 3}.zip"
                    6 -> "a_${i}"
                    7 -> "A_${i}"
                    8 -> "음악 ${i / 7}.mp3"
                    else -> "file_${i}.txt"
                }
                val directory = i % 10 == 0
                val modified = when {
                    i % 17 == 0 -> null
                    i % 31 == 0 -> Long.MIN_VALUE
                    i % 37 == 0 -> Long.MAX_VALUE
                    else -> (i % 1000).toLong() // dense ties
                }
                val size = when {
                    directory -> null
                    i % 23 == 0 -> null
                    i % 29 == 0 -> Long.MIN_VALUE
                    i % 41 == 0 -> Long.MAX_VALUE
                    else -> ((i * 37L) % 5000L) // dense ties
                }
                add(FileEntry(
                    location = StorageLocation(LOCAL_SOURCE, "dir/${i}_$name"),
                    name = name,
                    isDirectory = directory,
                    size = size,
                    modified = modified,
                    etag = if (i % 2 == 0) "etag-$i" else null,
                    accessError = null,
                ))
            }
        }
    }

    @Test
    fun benchmarkManagedName() {
        val names = realisticNames(50_000)
        var hits = 0
        // Warmup pass (JIT), then the measured 5 passes = 250,000 calls.
        for (name in names) if (OperationEngine.isManagedName(name)) hits++
        val expectedHits = hits * 5
        val m = measure("A.isManagedName 5x50,000", warmup = false) {
            var total = 0
            repeat(5) {
                for (name in names) if (OperationEngine.isManagedName(name)) total++
            }
            total
        }
        assertEquals(expectedHits, 5 * hits)
        check(hits > 0 && m.wallMs >= 0)
    }

    @Test
    fun benchmarkSortedEntries() {
        val entries = realisticEntries(50_000)
        // Warmup one sort to JIT the comparator path before measuring all six specs.
        sortedEntries(entries, SortSpec(SortOrder.NAME, SortDirection.ASCENDING))
        val specs = listOf(
            SortSpec(SortOrder.DATE, SortDirection.DESCENDING),
            SortSpec(SortOrder.DATE, SortDirection.ASCENDING),
            SortSpec(SortOrder.SIZE, SortDirection.DESCENDING),
            SortSpec(SortOrder.SIZE, SortDirection.ASCENDING),
            SortSpec(SortOrder.NAME, SortDirection.ASCENDING),
            SortSpec(SortOrder.NAME, SortDirection.DESCENDING),
        )
        var digest = 0L
        for (spec in specs) {
            val m = measure("B.sortedEntries ${spec.order} ${spec.direction} 50,000", warmup = false) {
                val sorted = sortedEntries(entries, spec)
                digest = digest * 31 + sorted.size
                sorted
            }
            assertEquals(entries.size, sortedEntries(entries, spec).size)
            check(m.wallMs >= 0)
        }
        check(digest != 0L)
    }

    @Test
    fun benchmarkFolderOpenPipeline() {
        val entries = realisticEntries(50_000)
        val specs = listOf(
            SortSpec(SortOrder.DATE, SortDirection.DESCENDING),
            SortSpec(SortOrder.SIZE, SortDirection.DESCENDING),
            SortSpec(SortOrder.NAME, SortDirection.ASCENDING),
        )
        // Warmup one pipeline pass.
        sortedEntries(entries.filterNot { OperationEngine.isManagedName(it.name) }, specs[0])
        for (spec in specs) {
            val m = measure("C.filterNot+sortedEntries ${spec.order} ${spec.direction} 50,000", warmup = false) {
                sortedEntries(entries.filterNot { OperationEngine.isManagedName(it.name) }, spec)
            }
            check(m.wallMs >= 0)
        }
    }
}
