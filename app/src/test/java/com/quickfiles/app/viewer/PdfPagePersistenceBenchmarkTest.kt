package com.quickfiles.app.viewer

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

/**
 * Host benchmark comparing the old unthrottled per-page SQLite write storm in [com.quickfiles.app.ui.PdfDocumentView]
 * with the debounced persistence helper. It runs against a real file-backed SQLite database using the same
 * `saved_state` schema and both `DELETE`/`FULL` (default Room-like durability) and `WAL`/`NORMAL` journal modes.
 */
class PdfPagePersistenceBenchmarkTest {
    @get:Rule val folder = TemporaryFolder()

    private data class Result(val writes: Int, val elapsedMs: Long, val saveMs: Long, val finalValue: String?)

    private class SqliteSavedStore(file: File, journalMode: String, synchronous: String) : AutoCloseable {
        private val driver = BundledSQLiteDriver()
        private val connection: SQLiteConnection = driver.open(file.path)
        var writes = 0
            private set
        var saveNanos = 0L
            private set

        init {
            connection.execSQL("PRAGMA journal_mode = $journalMode")
            connection.execSQL("PRAGMA synchronous = $synchronous")
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS saved_state (`key` TEXT NOT NULL, value TEXT NOT NULL, " +
                    "updated INTEGER NOT NULL, PRIMARY KEY(`key`))"
            )
        }

        suspend fun save(key: String, value: String) {
            val start = System.nanoTime()
            connection.prepare("INSERT OR REPLACE INTO saved_state (`key`, value, updated) VALUES (?, ?, ?)").use {
                it.bindText(1, key)
                it.bindText(2, value)
                it.bindLong(3, System.currentTimeMillis())
                it.step()
            }
            saveNanos += System.nanoTime() - start
            writes++
        }

        fun read(key: String): String? =
            connection.prepare("SELECT value FROM saved_state WHERE `key` = ?").use {
                it.bindText(1, key)
                if (it.step()) it.getText(0) else null
            }

        override fun close() = connection.close()
    }

    /** The production behaviour before this change: every visible page index is written immediately. */
    private suspend fun baselinePersist(pages: Flow<Int>, initialSaved: Int?, save: suspend (Int) -> Unit) {
        pages.distinctUntilChanged().collect { page -> save(page) }
    }

    private fun runScenario(
        name: String,
        key: String,
        initialSaved: Int?,
        pages: Flow<Int>,
        closeDelayMs: Long?,
        done: CompletableDeferred<Unit>? = null,
        journalMode: String = "DELETE",
        synchronous: String = "FULL",
        persist: suspend (Flow<Int>, Int?, suspend (Int) -> Unit) -> Unit,
    ): Result {
        val file = File(folder.newFolder(), "bench.db")
        return SqliteSavedStore(file, journalMode, synchronous).use { store ->
            if (initialSaved != null) runBlocking { store.save(key, initialSaved.toString()) }
            val writesBefore = store.writes
            val saveNanosBefore = store.saveNanos
            val start = System.nanoTime()
            runBlocking {
                val job = launch { persist(pages, initialSaved) { index -> store.save(key, index.toString()) } }
                if (done != null) {
                    done.await()
                    if (closeDelayMs != null) delay(closeDelayMs)
                    job.cancelAndJoin()
                } else if (closeDelayMs != null) {
                    delay(closeDelayMs)
                    job.cancelAndJoin()
                } else {
                    job.join()
                }
            }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            val result = Result(store.writes - writesBefore, elapsedMs, (store.saveNanos - saveNanosBefore) / 1_000_000, store.read(key))
            println(String.format(Locale.ROOT, "BENCH %s [%s+%s] writes=%d elapsedMs=%d saveMs=%d final=%s", name, journalMode, synchronous, result.writes, result.elapsedMs, result.saveMs, result.finalValue))
            result
        }
    }

    /** A 2 ms per-page scroll pace using a monotonic clock, so Windows' ~15.6 ms sleep granularity does not skew it. */
    private suspend fun pace(ms: Long) {
        val target = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < target) kotlinx.coroutines.yield()
    }

    private fun pagesFlow(range: IntRange, perPageDelayMs: Long = 2L): Flow<Int> = flow {
        for (index in range) {
            emit(index)
            if (perPageDelayMs > 0) pace(perPageDelayMs)
        }
    }

    private fun flingFlow(): Flow<Int> = pagesFlow(0..499, 2L)

    private fun threeScrollsFlow(done: CompletableDeferred<Unit>): Flow<Int> = flow {
        for (index in 0..100) { emit(index); pace(2L) }
        delay(500L)
        for (index in 100..250) { emit(index); pace(2L) }
        delay(500L)
        for (index in 250..499) { emit(index); pace(2L) }
        done.complete(Unit)
        kotlinx.coroutines.awaitCancellation()
    }

    private fun reopenFlow(saved: Int): Flow<Int> = flow {
        emit(saved)
        delay(10_000L)
    }

    private suspend fun baseline(flow: Flow<Int>, initial: Int?, save: suspend (Int) -> Unit) = baselinePersist(flow, initial, save)

    private suspend fun after(flow: Flow<Int>, initial: Int?, save: suspend (Int) -> Unit) {
        persistPdfPages(flow, initialSaved = initial, debounceMs = PDF_PAGE_SAVE_DEBOUNCE_MS, save = save)
    }

    @Test fun scenarioA_500PageFling_beforeAndAfter() {
        for ((mode, sync) in listOf("DELETE" to "FULL", "WAL" to "NORMAL")) {
            val before = runScenario("A-500-page-fling-before", "pdf:doc", initialSaved = null, pages = flingFlow(), closeDelayMs = null, journalMode = mode, synchronous = sync, persist = ::baseline)
            assertEquals(500, before.writes)
            assertEquals("499", before.finalValue)

            val after = runScenario("A-500-page-fling-after", "pdf:doc", initialSaved = null, pages = flingFlow(), closeDelayMs = null, journalMode = mode, synchronous = sync, persist = ::after)
            assertEquals(1, after.writes)
            assertEquals("499", after.finalValue)
        }
    }

    @Test fun scenarioB_threeScrolls_thenCloseImmediately_beforeAndAfter() {
        for ((mode, sync) in listOf("DELETE" to "FULL", "WAL" to "NORMAL")) {
            val beforeDone = CompletableDeferred<Unit>()
            val before = runScenario("B-three-scrolls-then-close-before", "pdf:doc", initialSaved = null, pages = threeScrollsFlow(beforeDone), closeDelayMs = 20L, done = beforeDone, journalMode = mode, synchronous = sync, persist = ::baseline)
            assertEquals(500, before.writes)
            assertEquals("499", before.finalValue)

            val afterDone = CompletableDeferred<Unit>()
            val after = runScenario("B-three-scrolls-then-close-after", "pdf:doc", initialSaved = null, pages = threeScrollsFlow(afterDone), closeDelayMs = 20L, done = afterDone, journalMode = mode, synchronous = sync, persist = ::after)
            assertEquals(3, after.writes)
            assertEquals("499", after.finalValue)
        }
    }

    @Test fun scenarioC_reopenAtSavedPage_beforeAndAfter() {
        for ((mode, sync) in listOf("DELETE" to "FULL", "WAL" to "NORMAL")) {
            val before = runScenario("C-reopen-at-42-before", "pdf:doc", initialSaved = 42, pages = reopenFlow(42), closeDelayMs = 100L, journalMode = mode, synchronous = sync, persist = ::baseline)
            assertEquals(1, before.writes)
            assertEquals("42", before.finalValue)

            val after = runScenario("C-reopen-at-42-after", "pdf:doc", initialSaved = 42, pages = reopenFlow(42), closeDelayMs = 100L, journalMode = mode, synchronous = sync, persist = ::after)
            assertEquals(0, after.writes)
            assertEquals("42", after.finalValue)
        }
    }
}
