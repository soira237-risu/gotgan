package com.quickfiles.app.viewer

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

class TextSearchTest {
    /** The viewer's earlier one-pass expression, kept here to prove the split rows and the search give the same rows. */
    private fun oldLines(text: String, search: String) =
        text.lineSequence().flatMap { if (it.length > 4096) it.chunked(4096).asSequence() else sequenceOf(it) }.filter { search.isEmpty() || it.contains(search, true) }.toList()

    private val samples = listOf(
        "", "\n", "\n\n\n", "one line", "a\nb\nc\n", "crlf\r\nline two\r\n\r\nend", "lone\rcarriage\rreturns",
        "한글 줄\n둘째 줄 검색어\n\n셋째 줄 KOREAN 한글\r\n",
        "x".repeat(4096), "y".repeat(4097), "가".repeat(10_000) + "\n짧은 줄\n" + "Ab".repeat(6000),
        (1..3000).joinToString("\n") { if (it % 7 == 0) "" else "Line $it 검색 ${"z".repeat(it % 50)}" },
    )

    @Test fun rowsAndSearchMatchTheOldExpression() = runBlocking {
        for (text in samples) {
            val rows = textRows(text)
            for (query in listOf("", "a", "AB", "ab", "line", "LINE 1", "한글", "검색어", "korean", "\r", "zzzz", "없는말", "y".repeat(5000))) {
                assertEquals("text=${text.take(20)} query=$query", oldLines(text, query), searchTextRows(rows, query))
            }
        }
    }

    @Test fun emptyQueryReturnsTheRowsThemselves() = runBlocking {
        val rows = textRows("a\nb")
        assertSame(rows, searchTextRows(rows, ""))
    }

    /** The viewer restarts its search on every key (cancel, then start again); this replays ten keys 50 ms apart. */
    private fun TestScope.typeTenKeys(scan: suspend (String) -> Unit) {
        var job: Job? = null
        "검색어를천천히입력해".forEachIndexed { i, _ ->
            val query = "검색어를천천히입력해".take(i + 1)
            job?.cancel()
            job = launch { scan(query) }
            advanceTimeBy(50)
        }
        advanceUntilIdle()
    }

    @Test fun aBurstOfKeysRunsOneScan() = runTest {
        val rows = textRows((1..20_000).joinToString("\n") { "줄 $it" })
        var scans = 0; var shown: List<String>? = null
        typeTenKeys { query -> if (query.isNotEmpty()) delay(TEXT_SEARCH_DEBOUNCE_MS); scans++; shown = searchTextRows(rows, query) }
        assertEquals(1, scans)
        assertEquals(emptyList<String>(), shown)
        // The earlier viewer had no suspension point, so every key's scan ran to the end.
        var oldScans = 0
        typeTenKeys { query -> oldLines(rows.joinToString("\n"), query); oldScans++ }
        assertEquals(10, oldScans)
    }

    @Test fun aCancelledSearchStopsWithinAThousandRows() = runBlocking {
        val rows = List(200_000) { "row $it" }
        var read = 0
        lateinit var scan: Job
        val watched = object : AbstractList<String>() { override val size = rows.size; override fun get(index: Int): String { if (++read == 5_000) scan.cancel(); return rows[index] } }
        scan = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { searchTextRows(watched, "x") }
        scan.start(); scan.join()
        assertTrue(scan.isCancelled)
        assertTrue("read $read rows after cancelling at 5000", read in 5_000..5_000 + 1_025)
    }
}
