package com.quickfiles.app.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.quickfiles.app.operations.FakeJournal
import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.LOCAL_SOURCE
import com.quickfiles.app.storage.StorageLocation
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

/**
 * Host-side benchmark and regression checks for prefix lookups on `saved_state`.
 * The database is built from the committed Room schema on real bundled SQLite, exactly as the app's
 * version 1 database is, so `EXPLAIN QUERY PLAN` and wall-clock timings reflect the real engine.
 * Queries use the SQL constants and [SavedStatePrefix] helper that the production DAO uses.
 */
class SavedStatePrefixBenchmarkTest {
    @get:Rule val folder = TemporaryFolder()
    private val driver = BundledSQLiteDriver()

    @Test fun benchmarkPrefixQueries() {
        val rows = listOf(
            Scale(5_000, opened = 200, favorite = 10, recent = 500),
            Scale(20_000, opened = 200, favorite = 10, recent = 5_000),
            Scale(50_000, opened = 200, favorite = 10, recent = 5_000),
        )
        val prefixes = listOf("favorite:%", "recent:%", "opened:%", "backup:%")
        val out = StringBuilder()
        out.appendLine("=== saved_state prefix query benchmark (100 iterations after 10 warmups) ===")
        for (scale in rows) {
            val file = createDatabase("bench-${scale.total}.db")
            openAndFill(file, scale)
            driver.open(file.path).use { connection ->
                out.appendLine("--- total rows: ${scale.total} (opened=${scale.opened}, favorite=${scale.favorite}, recent=${scale.recent}) ---")
                for (pattern in prefixes) {
                    val range = SavedStatePrefix.rangeForLike(pattern) ?: error("expected indexable range for $pattern")
                    val likePlan = explain(connection, SavedStateSql.SELECT_LIKE, listOf(pattern, 100))
                    val rangePlan = explain(connection, SavedStateSql.SELECT_RANGE, listOf(range.first, range.second, 100))
                    val likeMs = timeQuery(connection, SavedStateSql.SELECT_LIKE, listOf(pattern, 100), 100)
                    val rangeMs = timeQuery(connection, SavedStateSql.SELECT_RANGE, listOf(range.first, range.second, 100), 100)
                    out.appendLine(String.format(Locale.US, "  %-10s LIKE  100x=%8.2fms  plan=%s", pattern, likeMs, likePlan.joinToString(" | ")))
                    out.appendLine(String.format(Locale.US, "  %-10s RANGE 100x=%8.2fms  plan=%s", pattern, rangeMs, rangePlan.joinToString(" | ")))
                    out.appendLine(String.format(Locale.US, "  %-10s speedup=%.1fx", pattern, if (rangeMs > 0) likeMs / rangeMs else Double.POSITIVE_INFINITY))
                }
            }
        }
        println(out)
    }

    @Test fun benchmarkBoundaryPrefixes() {
        val file = createDatabase("boundary.db")
        driver.open(file.path).use { connection ->
            connection.execSQL("BEGIN")
            connection.prepare("INSERT INTO saved_state (`key`, value, updated) VALUES (?, ?, ?)").use { statement ->
                val keys = listOf(
                    "favorite:a", "favorite:b", "favorite:사진/가", "favorite:%_", "favorite:가1", "favorite:가2",
                    "favorite;no", "favoritf:no", "fxvorite:1", "fa%vorite:1", "사진:1", "사진:2", "사진;no",
                    "recent:x", "opened:y", "backup:z",
                ) + (0 until 2_000).map { "favorite:item-$it" }
                keys.forEachIndexed { index, key ->
                    statement.clearBindings()
                    statement.bindText(1, key)
                    statement.bindText(2, "value-$index")
                    statement.bindLong(3, 1_700_000_000_000L + index)
                    statement.step()
                    statement.reset()
                }
            }
            connection.execSQL("COMMIT")

            val out = StringBuilder()
            out.appendLine("=== boundary prefix handling on 2,016 rows ===")
            val patterns = listOf(
                "favorite:%", "사진:%", "%", "recent:", "fav%ite:%", "f_vorite:%", "favorite:가%", "no-match:%",
            )
            for (pattern in patterns) {
                val range = SavedStatePrefix.rangeForLike(pattern)
                val (sql, binds) = if (range != null) {
                    SavedStateSql.SELECT_RANGE to listOf(range.first, range.second, 100)
                } else {
                    SavedStateSql.SELECT_LIKE to listOf(pattern, 100)
                }
                val plan = explain(connection, sql, binds)
                val count = runQuery(connection, sql, binds)
                val ms = timeQuery(connection, sql, binds, 100)
                out.appendLine(String.format(Locale.US, "  %-14s mode=%-5s rows=%3d 100x=%7.2fms range=%s plan=%s",
                    pattern, if (range != null) "RANGE" else "LIKE", count, ms, range, plan.joinToString(" | ")))
            }
            println(out)
        }
    }

    @Test fun benchmarkOverflowPruning() {
        val out = StringBuilder()
        out.appendLine("=== RecentFiles overflow pruning (200 keep + 50 overflow) ===")
        for (mode in listOf("DELETE-FULL", "WAL-NORMAL")) {
            out.appendLine("--- $mode ---")
            val deleteMs = timePrune(mode, old = true)
            val pruneMs = timePrune(mode, old = false)
            val fullOldMs = timeFullRecord(mode, batch = false)
            val fullNewMs = timeFullRecord(mode, batch = true)
            out.appendLine(String.format(Locale.US, "  prune 50 individual deletes: %8.2fms (50 transactions)", deleteMs))
            out.appendLine(String.format(Locale.US, "  prune 1 batch statement:    %8.2fms (1 transaction)", pruneMs))
            out.appendLine(String.format(Locale.US, "  full record old (save+50):  %8.2fms (51 transactions)", fullOldMs))
            out.appendLine(String.format(Locale.US, "  full record new (save+prune): %6.2fms (2 transactions)", fullNewMs))
        }
        println(out)
    }

    @Test fun rangeQueryUsesPrimaryKeyIndex() {
        val file = createDatabase("plan.db")
        openAndFill(file, Scale(1_000, opened = 50, favorite = 10, recent = 100))
        driver.open(file.path).use { connection ->
            for (prefix in listOf("favorite:", "recent:", "opened:", "backup:")) {
                val range = SavedStatePrefix.rangeForLike("$prefix%") ?: error("expected range for $prefix")
                val plan = explain(connection, SavedStateSql.SELECT_RANGE, listOf(range.first, range.second, 100))
                val text = plan.joinToString(" | ")
                assertTrue(text, plan.any { it.contains("SEARCH saved_state USING INDEX sqlite_autoindex_saved_state_1") })
                assertFalse(text, plan.any { it.contains("SCAN saved_state") })
            }
        }
    }

    @Test fun rangeMatchesLikeAndFallsBackForEdgePatterns() {
        val file = createDatabase("parity.db")
        driver.open(file.path).use { connection ->
            val rows = listOf(
                SavedValue("favorite:a", "1", 100),
                SavedValue("favorite:", "2", 200),
                SavedValue("favorite:사진/가", "3", 300),
                SavedValue("favorite:%_", "4", 400),
                SavedValue("favorite:가1", "7", 700),
                SavedValue("favorite:가2", "8", 800),
                SavedValue("favorite;no", "5", 500),
                SavedValue("favoritf:no", "6", 600),
                SavedValue("fxvorite:1", "17", 1700),
                SavedValue("fa%vorite:1", "15", 1500),
                SavedValue("사진:1", "9", 900),
                SavedValue("사진:2", "10", 1000),
                SavedValue("사진;no", "11", 1100),
                SavedValue("recent:x", "12", 1200),
                SavedValue("opened:y", "13", 1300),
                SavedValue("backup:z", "14", 1400),
            )
            insertRows(connection, rows)
            val dao = SqliteSavedStateDao(connection)
            runBlocking {
                val patterns = listOf(
                    "favorite:%", "recent:%", "opened:%", "backup:%", "사진:%",
                    "favorite:가%", "fav%ite:%", "f_vorite:%", "fa%vorite:%", "%", "favorite:", "", "no-match:%",
                )
                for (pattern in patterns) {
                    for (limit in listOf(1, 3, 100)) {
                        val expected = selectSaved(connection, SavedStateSql.SELECT_LIKE, listOf(pattern, limit))
                        assertEquals("LIKE fallback differs for $pattern/$limit", expected, dao.savedValues(pattern, limit))
                    }
                }
            }
        }

        assertEquals("favorite:" to "favorite;", SavedStatePrefix.rangeForLike("favorite:%"))
        assertEquals("사진:" to "사진;", SavedStatePrefix.rangeForLike("사진:%"))
        assertNull(SavedStatePrefix.rangeForLike("%"))
        assertNull(SavedStatePrefix.rangeForLike(""))
        assertNull(SavedStatePrefix.rangeForLike("favorite:"))
        assertNull(SavedStatePrefix.rangeForLike("fav%ite:%"))
        assertNull(SavedStatePrefix.rangeForLike("f_vorite:%"))
        assertNull(SavedStatePrefix.rangeForLike("favorite:가%"))
    }

    @Test fun recentFilesRecordAndPruneKeepTheNewestRows() {
        val file = createDatabase("record.db")
        driver.open(file.path).use { connection ->
            val opened = (0 until 250).map { SavedValue("opened:item-$it", "old-$it", 1_000L + it) }
            val recent = (0 until 250).map { SavedValue("recent:folder-$it", "place-$it", 2_000L + it) }
            val others = (0 until 5).map { SavedValue("favorite:$it", "fav-$it", 3_000L + it) } +
                (0 until 5).map { SavedValue("playback:$it", "media-$it", 4_000L + it) }
            insertRows(connection, opened + recent + others)
            val dao = SqliteSavedStateDao(connection)
            runBlocking {
                val entry = FileEntry(StorageLocation(LOCAL_SOURCE, "Download/report.pdf"), "report.pdf", false, 123, 456, "\"etag\"")
                RecentFiles.record(dao, entry, now = 9_000_000L)

                val openedAfter = selectSaved(connection, SavedStateSql.SELECT_RANGE, listOf("opened:", "opened;", 1_000))
                assertEquals(200, openedAfter.size)
                assertEquals(entry, RecentFiles.decode(openedAfter.first().value))
                assertEquals("opened:item-51", openedAfter.last().key)
                assertTrue(openedAfter.none { it.key == "opened:item-50" })

                assertEquals(50, dao.pruneSavedPrefix("recent:%", SavedStatePrefix.RECENT_PLACES_KEEP))
                val recentAfter = selectSaved(connection, SavedStateSql.SELECT_RANGE, listOf("recent:", "recent;", 1_000))
                assertEquals(SavedStatePrefix.RECENT_PLACES_KEEP, recentAfter.size)
                assertEquals("recent:folder-249", recentAfter.first().key)
                assertEquals("recent:folder-50", recentAfter.last().key)
                assertTrue(recentAfter.none { it.key == "recent:folder-49" })

                // Unrelated prefixes must be untouched by pruning.
                assertEquals(5, selectSaved(connection, SavedStateSql.SELECT_RANGE, listOf("favorite:", "favorite;", 1_000)).size)
                assertEquals(5, selectSaved(connection, SavedStateSql.SELECT_RANGE, listOf("playback:", "playback;", 1_000)).size)
            }
        }
    }

    private data class Scale(val total: Int, val opened: Int, val favorite: Int, val recent: Int)

    // Mirrors the saved_state part of ExplorerDao on real SQLite so production helpers and Default methods run on host.
    private inner class SqliteSavedStateDao(private val connection: SQLiteConnection) : FakeJournal() {
        override suspend fun save(value: SavedValue) {
            connection.prepare("INSERT OR REPLACE INTO saved_state (`key`, value, updated) VALUES (?, ?, ?)").use { statement ->
                statement.bindText(1, value.key)
                statement.bindText(2, value.value)
                statement.bindLong(3, value.updated)
                statement.step()
            }
        }

        override suspend fun saved(key: String): SavedValue? =
            connection.prepare("SELECT * FROM saved_state WHERE `key` = ?").use { statement ->
                statement.bindText(1, key)
                if (!statement.step()) null else SavedValue(statement.getText(0), statement.getText(1), statement.getLong(2))
            }

        override suspend fun savedValuesLike(prefix: String, limit: Int): List<SavedValue> =
            selectSaved(connection, SavedStateSql.SELECT_LIKE, listOf(prefix, limit))

        override suspend fun savedValuesRange(start: String, end: String, limit: Int): List<SavedValue> =
            selectSaved(connection, SavedStateSql.SELECT_RANGE, listOf(start, end, limit))

        override suspend fun removeSaved(key: String) {
            connection.prepare("DELETE FROM saved_state WHERE `key` = ?").use { statement ->
                statement.bindText(1, key)
                statement.step()
            }
        }

        override suspend fun pruneSavedRange(start: String, end: String, keep: Int): Int {
            connection.prepare(SavedStateSql.PRUNE_RANGE).use { statement ->
                statement.bindText(1, start)
                statement.bindText(2, end)
                statement.bindLong(3, keep.toLong())
                statement.step()
            }
            return connection.prepare("SELECT changes()").use { statement ->
                statement.step()
                statement.getLong(0).toInt()
            }
        }
    }

    private fun createDatabase(name: String): File {
        val database = checkNotNull(
            javaClass.classLoader!!.getResource("${ExplorerDatabase::class.java.name}/1.json")?.readText()?.let(::JSONObject)
        ).getJSONObject("database")
        val file = File(folder.root, name)
        driver.open(file.path).use { connection ->
            val entities = database.getJSONArray("entities")
            for (e in 0 until entities.length()) {
                val entity = entities.getJSONObject(e)
                val table = entity.getString("tableName")
                connection.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                entity.optJSONArray("indices")?.let { indices ->
                    for (i in 0 until indices.length()) connection.execSQL(indices.getJSONObject(i).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setup = database.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) connection.execSQL(setup.getString(i))
            connection.execSQL("PRAGMA user_version = 1")
        }
        return file
    }

    private fun openAndFill(file: File, scale: Scale) {
        driver.open(file.path).use { connection ->
            connection.execSQL("BEGIN")
            connection.prepare("INSERT INTO saved_state (`key`, value, updated) VALUES (?, ?, ?)").use { statement ->
                for (i in 0 until scale.total) {
                    val key = when {
                        i < scale.opened -> "opened:src/$i/file-$i.bin"
                        i < scale.opened + scale.favorite -> "favorite:src/folder-$i"
                        i < scale.opened + scale.favorite + scale.recent -> "recent:src/folder-$i"
                        else -> when (i % 3) {
                            0 -> "playback:media-$i"
                            1 -> "pdf:document-$i"
                            else -> "view:src/folder-$i"
                        }
                    }
                    val value = "json-value-$i-" + "x".repeat(72)
                    val updated = 1_700_000_000_000L + ((i.toLong() * 2_654_435_761L) and 0x7fff_ffffL)
                    statement.clearBindings()
                    statement.bindText(1, key)
                    statement.bindText(2, value)
                    statement.bindLong(3, updated)
                    statement.step()
                    statement.reset()
                }
            }
            connection.execSQL("COMMIT")
        }
    }

    private fun insertRows(connection: SQLiteConnection, rows: List<SavedValue>) {
        connection.execSQL("BEGIN")
        connection.prepare("INSERT INTO saved_state (`key`, value, updated) VALUES (?, ?, ?)").use { statement ->
            for (row in rows) {
                statement.clearBindings()
                statement.bindText(1, row.key)
                statement.bindText(2, row.value)
                statement.bindLong(3, row.updated)
                statement.step()
                statement.reset()
            }
        }
        connection.execSQL("COMMIT")
    }

    private fun selectSaved(connection: SQLiteConnection, sql: String, binds: List<Any>): List<SavedValue> =
        connection.prepare(sql).use { statement ->
            bind(statement, binds)
            buildList {
                while (statement.step()) add(SavedValue(statement.getText(0), statement.getText(1), statement.getLong(2)))
            }
        }

    private fun explain(connection: SQLiteConnection, sql: String, binds: List<Any>): List<String> =
        connection.prepare("EXPLAIN QUERY PLAN $sql").use { statement ->
            bind(statement, binds)
            val detailColumn = (0 until statement.getColumnCount()).firstOrNull { statement.getColumnName(it).equals("detail", ignoreCase = true) } ?: 3
            buildList { while (statement.step()) add(statement.getText(detailColumn)) }
        }

    private fun timeQuery(connection: SQLiteConnection, sql: String, binds: List<Any>, iterations: Int): Double {
        repeat(10) { runQuery(connection, sql, binds) }
        val start = System.nanoTime()
        repeat(iterations) { runQuery(connection, sql, binds) }
        return (System.nanoTime() - start) / 1_000_000.0
    }

    private fun runQuery(connection: SQLiteConnection, sql: String, binds: List<Any>): Int {
        connection.prepare(sql).use { statement ->
            bind(statement, binds)
            var count = 0
            while (statement.step()) {
                statement.getText(0)
                statement.getText(1)
                statement.getLong(2)
                count++
            }
            return count
        }
    }

    private fun bind(statement: SQLiteStatement, binds: List<Any>) {
        statement.clearBindings()
        binds.forEachIndexed { index, value ->
            when (value) {
                is String -> statement.bindText(index + 1, value)
                is Int -> statement.bindLong(index + 1, value.toLong())
                is Long -> statement.bindLong(index + 1, value)
                else -> error("Unsupported bind $value")
            }
        }
    }

    private fun preparePruneDatabase(mode: String, rows: Int = 250): File {
        val file = createDatabase("prune-${mode.lowercase()}-${System.nanoTime()}.db")
        driver.open(file.path).use { connection ->
            configureJournal(connection, mode)
            connection.execSQL("BEGIN")
            seedOpened(connection, rows)
            connection.execSQL("COMMIT")
        }
        return file
    }

    private fun configureJournal(connection: SQLiteConnection, mode: String) {
        if (mode == "WAL-NORMAL") {
            connection.execSQL("PRAGMA journal_mode = WAL")
            connection.execSQL("PRAGMA synchronous = NORMAL")
        } else {
            connection.execSQL("PRAGMA journal_mode = DELETE")
            connection.execSQL("PRAGMA synchronous = FULL")
        }
    }

    private fun seedOpened(connection: SQLiteConnection, rows: Int, newRow: Boolean = false) {
        connection.prepare("INSERT INTO saved_state (`key`, value, updated) VALUES (?, ?, ?)").use { statement ->
            if (newRow) {
                statement.bindText(1, "opened:item-new")
                statement.bindText(2, "json-value-new-" + "x".repeat(72))
                statement.bindLong(3, 1_700_000_000_000L)
                statement.step()
                statement.reset()
                statement.clearBindings()
            }
            for (i in 0 until rows) {
                statement.bindText(1, "opened:item-$i")
                statement.bindText(2, "json-value-$i-" + "x".repeat(72))
                statement.bindLong(3, 1_700_000_000_000L + i)
                statement.step()
                statement.reset()
                statement.clearBindings()
            }
        }
    }

    private fun timePrune(mode: String, old: Boolean): Double {
        val trials = 3
        val times = mutableListOf<Double>()
        repeat(trials) {
            val file = preparePruneDatabase(mode)
            driver.open(file.path).use { connection ->
                configureJournal(connection, mode)
                val start = System.nanoTime()
                if (old) {
                    // Old RecentFiles.record path: read the newest window, then delete 50 overflow keys one by one.
                    val keys = connection.prepare(SavedStateSql.SELECT_LIKE).use { statement ->
                        bind(statement, listOf("opened:%", 250))
                        buildList { while (statement.step()) add(statement.getText(0)) }.drop(200)
                    }
                    connection.prepare("DELETE FROM saved_state WHERE `key` = ?").use { statement ->
                        for (key in keys) {
                            statement.clearBindings()
                            statement.bindText(1, key)
                            statement.step()
                            statement.reset()
                        }
                    }
                } else {
                    connection.prepare(SavedStateSql.PRUNE_RANGE).use { statement ->
                        bind(statement, listOf("opened:", "opened;", 200))
                        statement.step()
                    }
                }
                times += (System.nanoTime() - start) / 1_000_000.0
                val remaining = connection.prepare("SELECT COUNT(*) FROM saved_state").use { it.step(); it.getLong(0) }
                assertEquals(200L, remaining)
            }
        }
        return times.sorted()[trials / 2]
    }

    private fun timeFullRecord(mode: String, batch: Boolean): Double {
        val trials = 3
        val times = mutableListOf<Double>()
        repeat(trials) {
            // 249 old rows + 1 new row = 250 => exactly 50 overflow rows beyond keep=200.
            val file = preparePruneDatabase(mode, rows = 249)
            driver.open(file.path).use { connection ->
                configureJournal(connection, mode)
                val start = System.nanoTime()
                if (batch) {
                    seedOpened(connection, 0, newRow = true)
                    connection.prepare(SavedStateSql.PRUNE_RANGE).use { statement ->
                        bind(statement, listOf("opened:", "opened;", 200))
                        statement.step()
                    }
                } else {
                    seedOpened(connection, 0, newRow = true)
                    val keys = connection.prepare(SavedStateSql.SELECT_LIKE).use { statement ->
                        bind(statement, listOf("opened:%", 250))
                        buildList { while (statement.step()) add(statement.getText(0)) }.drop(200)
                    }
                    connection.prepare("DELETE FROM saved_state WHERE `key` = ?").use { statement ->
                        for (key in keys) {
                            statement.clearBindings()
                            statement.bindText(1, key)
                            statement.step()
                            statement.reset()
                        }
                    }
                }
                times += (System.nanoTime() - start) / 1_000_000.0
                val remaining = connection.prepare("SELECT COUNT(*) FROM saved_state").use { it.step(); it.getLong(0) }
                assertEquals(200L, remaining)
            }
        }
        return times.sorted()[trials / 2]
    }
}
