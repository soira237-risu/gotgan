package com.quickfiles.app.ui

import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.StorageLocation
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Host benchmark for the browser's visible-entry filtering on a 50,000-entry mixed folder.
 * Not a pass/fail gate: it prints wall-clock time and current-thread allocated bytes so the
 * before/after difference of the search/filter fast path can be verified with real numbers.
 *
 * The "visibleEntries" scenarios exercise the production VisibleEntriesCache with a fresh
 * cache per trial (the first call fills it, the rest of the 20 ticks hit it), which models
 * repeated reads of one unchanged listing by the header and folder content.
 */
class VisibleEntriesBenchmarkTest {
    private val now = 1_800_000_000_000L

    private fun folder(): List<FileEntry> {
        val out = ArrayList<FileEntry>(50_000)
        var i = 0
        fun add(name: String, size: Long? = 1024L, ageDays: Long = 30) {
            out.add(FileEntry(StorageLocation("phone", "Download/$name"), name, false, size, now - ageDays * DAY))
        }
        val mix = listOf(
            ".jpg" to 10_000, ".mp4" to 8_000, ".mp3" to 6_000, ".txt" to 7_000,
            ".pdf" to 5_000, ".zip" to 4_000, ".tar.gz" to 3_000, ".hidden" to 7_000,
        )
        for ((suffix, count) in mix) {
            repeat(count) {
                val n = if (suffix == ".hidden") ".hidden-${i}" else String.format(Locale.ROOT, "IMG_%05d%s", i, suffix)
                add(n, size = 1024L + i, ageDays = (i % 40).toLong())
                i++
            }
        }
        return out
    }

    private fun visible(cache: VisibleEntriesCache, source: List<FileEntry>, showHidden: Boolean, query: String, filters: SearchFilters, at: Long): List<FileEntry> =
        cache.get(source, showHidden, query, filters, at)

    private val allocBean: Any? = runCatching {
        Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
    }.getOrNull()
    private val allocMethod: java.lang.reflect.Method? = runCatching {
        Class.forName("com.sun.management.ThreadMXBean").getMethod("getCurrentThreadAllocatedBytes")
    }.getOrNull()
    private fun allocated(): Long {
        val bean = allocBean ?: return -1L
        val method = allocMethod ?: return -1L
        return runCatching { method.invoke(bean) as Long }.getOrDefault(-1L)
    }

    private data class Sample(val ms: Double, val bytes: Long)

    private fun measure(trials: Int = 5, workload: () -> Long): Sample {
        repeat(3) { workload() }
        val samples = ArrayList<Sample>(trials)
        repeat(trials) {
            val bytes0 = allocated()
            val t0 = System.nanoTime()
            val checksum = workload()
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            val bytes = if (bytes0 >= 0) allocated() - bytes0 else -1L
            if (checksum == Long.MIN_VALUE) throw AssertionError("unreachable")
            samples += Sample(ms, bytes)
        }
        val sortedMs = samples.map { it.ms }.sorted()
        val sortedBytes = samples.map { it.bytes }.sorted()
        return Sample(sortedMs[sortedMs.size / 2], sortedBytes[sortedBytes.size / 2])
    }

    private fun run(name: String, description: String, trials: Int = 5, workload: () -> Long): List<String> {
        val s = measure(trials, workload)
        val line = String.format(Locale.ROOT, "%-34s | %10.3f ms | %10.3f MB | %s", name, s.ms, s.bytes / (1024.0 * 1024.0), description)
        println(line)
        return listOf(name, s.ms.toString(), s.bytes.toString())
    }

    @Test fun benchmark50kFolder() {
        val entries = folder()
        var sink = 0L
        val lines: MutableList<List<String>> = ArrayList()
        lines.add(run("A normal showHidden=true", "40 calls (2 x 20 ticks)") {
            val cache = VisibleEntriesCache()
            repeat(20) {
                sink += visible(cache, entries, showHidden = true, query = "", filters = SearchFilters(), at = now).size
                sink += visible(cache, entries, showHidden = true, query = "", filters = SearchFilters(), at = now).size
            }
            sink
        })
        lines.add(run("B normal showHidden=false", "40 calls (2 x 20 ticks)") {
            val cache = VisibleEntriesCache()
            repeat(20) {
                sink += visible(cache, entries, showHidden = false, query = "", filters = SearchFilters(), at = now).size
                sink += visible(cache, entries, showHidden = false, query = "", filters = SearchFilters(), at = now).size
            }
            sink
        })
        val archive = SearchFilters(kind = FileKind.ARCHIVE)
        lines.add(run("C1 ARCHIVE direct matches", "5 passes over 50k entries", trials = 3) {
            repeat(5) {
                var count = 0
                for (i in entries.indices) if (archive.matches(entries[i], now)) count++
                sink += count
            }
            sink
        })
        lines.add(run("C2 ARCHIVE visibleEntries", "10 calls over 50k entries", trials = 3) {
            val cache = VisibleEntriesCache()
            repeat(10) { sink += visible(cache, entries, showHidden = true, query = "", filters = archive, at = now).size }
            sink
        })
        val document = SearchFilters(kind = FileKind.DOCUMENT)
        lines.add(run("D1 DOCUMENT direct matches", "5 passes over 50k entries", trials = 3) {
            repeat(5) {
                var count = 0
                for (i in entries.indices) if (document.matches(entries[i], now)) count++
                sink += count
            }
            sink
        })
        lines.add(run("D2 DOCUMENT visibleEntries", "10 calls over 50k entries", trials = 3) {
            val cache = VisibleEntriesCache()
            repeat(10) { sink += visible(cache, entries, showHidden = true, query = "", filters = document, at = now).size }
            sink
        })
        lines.add(run("E1 query IMG_0 repeated", "20 calls same query", trials = 3) {
            val cache = VisibleEntriesCache()
            repeat(20) { sink += visible(cache, entries, showHidden = true, query = "IMG_0", filters = SearchFilters(), at = now).size }
            sink
        })
        lines.add(run("E2 query changing", "10 calls, distinct queries", trials = 3) {
            val cache = VisibleEntriesCache()
            repeat(10) { q -> sink += visible(cache, entries, showHidden = true, query = "IMG_${q}", filters = SearchFilters(), at = now).size }
            sink
        })
        assertTrue(sink > 0)
        println("BENCHMARK_JSON_BEGIN")
        lines.forEach { println(it.joinToString("\t")) }
        println("BENCHMARK_JSON_END")
    }

    private companion object { const val DAY = 24L * 60 * 60 * 1000 }
}
