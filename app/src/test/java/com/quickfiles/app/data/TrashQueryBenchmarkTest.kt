package com.quickfiles.app.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Host benchmark for the trash queries behind directory operations and trash screens.
 * Uses real SQLite with the committed schema (no Room/Android runtime needed) and seeds
 * long-lived accounts where restored rows vastly outnumber active ones.
 *
 * Prints `BENCH|...` lines; the JUnit XML system-out captures the measured numbers.
 */
class TrashQueryBenchmarkTest {
    @get:Rule val folder = TemporaryFolder()
    private val driver = BundledSQLiteDriver()

    private data class Location(val source: String, val path: String)

    private val mixed5k = 5_000 to 4_250 // 15% active
    private val mixed20k = 20_000 to 17_000 // 15% active
    private val mostlyRestored20k = 20_000 to 19_950 // 0.25% active

    @Test fun benchmarkTrashQueries() {
        val lines = mutableListOf<String>()
        for ((total, restored) in listOf(mixed5k, mixed20k, mostlyRestored20k)) {
            val label = if (restored == 19_950) "mostlyRestored" else "mixed"
            val file = seed("bench-$label-$total.db", total, restored)
            driver.open(file.path).use { connection ->
                TrashBench(connection).use { bench ->
                    bench.verifyDataset(total, restored)
                    val checks = directoryChecks()
                    measureJournalled(bench, total, restored, label, checks, lines)
                    measurePanel(bench, total, restored, label, lines)
                    if (total == 20_000) measureConnection(bench, total, restored, label, lines)
                }
            }
        }
        lines.forEach(::println)
    }

    private fun measureJournalled(
        bench: TrashBench, total: Int, restored: Int, label: String,
        checks: List<Location>, out: MutableList<String>,
    ) {
        // Warm up both paths on a few checks.
        val warm = checks.take(5)
        val beforeWarm = warm.map { bench.beforeTrashInside(it) }
        val afterWarm = warm.map { bench.afterTrashInside(it) }
        check(beforeWarm == afterWarm) { "journalled warmup mismatch" }

        val beforeResults = bench.timeBeforeJournalled(checks)
        val beforeMs = beforeResults.second
        val after = bench.timeAfterJournalled(checks, passes = 10)
        check(beforeResults.first == after.first) {
            "journalled parity mismatch: before=${beforeResults.first} after=${after.first}"
        }
        val checksPerPass = checks.size
        val beforeRows = checksPerPass.toLong() * total
        // Report BEFORE per single 200-check pass and AFTER normalized to one 200-check pass.
        out += benchLine(
            dataset = label, total = total, restored = restored,
            workload = "journalledTrashInside(${checksPerPass} checks)",
            beforeMs = beforeMs, beforeRows = beforeRows,
            afterMs = after.second / 10.0, afterRows = 0,
            extra = "hits=${beforeResults.first.count { it }}",
        )
    }

    private fun measurePanel(bench: TrashBench, total: Int, restored: Int, label: String, out: MutableList<String>) {
        // Warm up once, then measure 5 runs and keep the median.
        bench.beforeActiveTrashList()
        bench.afterActiveTrashList()
        val beforeRuns = List(5) { bench.timeBeforeActiveTrashList() }
        val afterRuns = List(5) { bench.timeAfterActiveTrashList() }
        check(beforeRuns.map { it.first } == afterRuns.map { it.first }) { "panel active list mismatch" }
        val active = total - restored
        out += benchLine(
            dataset = label, total = total, restored = restored,
            workload = "TrashPanel activeTrashItems()",
            beforeMs = median(beforeRuns.map { it.second }), beforeRows = total.toLong(),
            afterMs = median(afterRuns.map { it.second }), afterRows = active.toLong(),
            extra = "active=$active",
        )
    }

    private fun measureConnection(bench: TrashBench, total: Int, restored: Int, label: String, out: MutableList<String>) {
        val hitSource = "phone" // has active rows
        val missSource = "old-conn" // only restored rows
        // Warm up.
        bench.beforeHasActiveTrash(hitSource); bench.afterHasActiveTrash(hitSource)
        bench.beforeHasActiveTrash(missSource); bench.afterHasActiveTrash(missSource)

        val beforeHit = bench.timeBeforeConnection(hitSource)
        val afterHit = bench.timeAfterConnection(hitSource, passes = 100)
        check(beforeHit.first == afterHit.first && afterHit.first) { "connection hit parity failure" }
        out += benchLine(
            dataset = label, total = total, restored = restored,
            workload = "connection check (hit: $hitSource)",
            beforeMs = beforeHit.second, beforeRows = total.toLong(),
            afterMs = afterHit.second / 100.0, afterRows = 0,
            extra = "result=${afterHit.first}",
        )

        val beforeMiss = bench.timeBeforeConnection(missSource)
        val afterMiss = bench.timeAfterConnection(missSource, passes = 100)
        check(beforeMiss.first == afterMiss.first && !afterMiss.first) { "connection miss parity failure" }
        out += benchLine(
            dataset = label, total = total, restored = restored,
            workload = "connection check (miss: $missSource)",
            beforeMs = beforeMiss.second, beforeRows = total.toLong(),
            afterMs = afterMiss.second / 100.0, afterRows = 0,
            extra = "result=${afterMiss.first}",
        )
    }

    private fun benchLine(
        dataset: String, total: Int, restored: Int, workload: String,
        beforeMs: Double, beforeRows: Long, afterMs: Double, afterRows: Long, extra: String,
    ): String {
        val speedup = if (afterMs > 0) beforeMs / afterMs else Double.POSITIVE_INFINITY
        return "BENCH|dataset=$dataset|rows=$total|restored=$restored|workload=$workload|" +
            "BEFORE_ms=%.3f|BEFORE_rows=$beforeRows|AFTER_ms=%.3f|AFTER_rows=$afterRows|speedup=%.1fx|$extra"
                .format(beforeMs, afterMs, speedup)
    }

    private fun median(values: List<Double>): Double = values.sorted()[values.size / 2]

    private fun directoryChecks(): List<Location> {
        val checks = mutableListOf<Location>()
        // 30 hits on directories that contain active trash.
        for (i in 0 until 30) checks += Location("phone", "active${i % 10}")
        // 10 nested hits (parent and exact nested folder).
        for (i in 0 until 5) checks += Location("phone", "nested")
        for (i in 0 until 5) checks += Location("phone", "nested/a/b")
        // 10 root checks (must never match; old startsWith("/") is false).
        for (i in 0 until 10) checks += Location("phone", "")
        // 40 sibling-prefix misses: active trash lives in dir2/, dir-old/, dir0/, never dir/.
        for (i in 0 until 40) checks += Location("phone", "dir")
        // 10 misses on folders whose trash is all restored.
        for (i in 0 until 10) checks += Location("phone", "restored${i % 10}")
        // 50 prefix-trap misses: "active" must not match "active0/..." etc.
        for (i in 0 until 50) checks += Location("phone", "active")
        // 50 prefix-trap misses for restored categories.
        for (i in 0 until 50) checks += Location("phone", "restored")
        check(checks.size == 200)
        return checks
    }

    private fun seed(name: String, total: Int, restored: Int): File {
        val file = File(folder.root, name)
        driver.open(file.path).use { connection ->
            val database = checkNotNull(
                javaClass.classLoader!!.getResource("${ExplorerDatabase::class.java.name}/1.json")?.readText()
            ).let(::JSONObject).getJSONObject("database")
            val entities = database.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                connection.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                entity.optJSONArray("indices")?.let { indices ->
                    for (j in 0 until indices.length()) {
                        connection.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                }
            }
            val setup = database.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) connection.execSQL(setup.getString(i))

            connection.execSQL("BEGIN")
            connection.prepare(
                "INSERT INTO trash (id, source, original, directory, payloadPath, name, revision, isDirectory, state, deleted) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
            ).use { st ->
                for (i in 0 until total) {
                    val active = i >= restored
                    val j = i - restored
                    val source = if (!active && i < 500) "old-conn" else "phone"
                    val directory = when {
                        !active -> "restored${i % 50}/.fileexplorer-trash-t$i"
                        j % 7 == 0 -> "nested/a/b/.fileexplorer-trash-t$i"
                        j % 11 == 0 -> when ((j / 11) % 3) {
                            0 -> "dir2/.fileexplorer-trash-t$i"
                            1 -> "dir-old/.fileexplorer-trash-t$i"
                            else -> "dir0/.fileexplorer-trash-t$i"
                        }
                        else -> "active${j % 10}/.fileexplorer-trash-t$i"
                    }
                    val state = when {
                        active -> if (j % 4 == 0) "TRASHED" else if (j % 4 == 1) "READY" else if (j % 4 == 2) "PREPARING" else "RESTORING"
                        else -> "RESTORED"
                    }
                    // Restored rows are older (lower deleted); active rows are recent.
                    val deleted = 1_000_000L + i
                    st.bindText(1, "t$i")
                    st.bindText(2, source)
                    st.bindText(3, "orig/$i.bin")
                    st.bindText(4, directory)
                    st.bindText(5, "$directory/content")
                    st.bindText(6, "$i.bin")
                    st.bindText(7, "rev$i")
                    st.bindLong(8, if (i % 2 == 0) 0L else 1L)
                    st.bindText(9, state)
                    st.bindLong(10, deleted)
                    st.step()
                    st.reset()
                }
            }
            connection.execSQL("COMMIT")
        }
        return file
    }

    /** Prepared statements mirroring Room's generated DAO queries. */
    private class TrashBench(private val connection: SQLiteConnection) : AutoCloseable {
        private val allOrdered = connection.prepare(
            "SELECT id, source, original, directory, payloadPath, name, revision, isDirectory, state, deleted " +
                "FROM trash ORDER BY deleted DESC"
        )
        private val activeOrdered = connection.prepare(
            "SELECT id, source, original, directory, payloadPath, name, revision, isDirectory, state, deleted " +
                "FROM trash WHERE state != 'RESTORED' ORDER BY deleted DESC"
        )
        private val existsUnder = connection.prepare(
            "SELECT EXISTS(SELECT 1 FROM trash WHERE state != 'RESTORED' AND source = ? AND directory >= ? AND directory < ? LIMIT 1)"
        )
        private val existsSource = connection.prepare(
            "SELECT EXISTS(SELECT 1 FROM trash WHERE state != 'RESTORED' AND source = ? LIMIT 1)"
        )

        private fun loadAll(): List<TrashItem> {
            allOrdered.reset(); allOrdered.clearBindings()
            val rows = ArrayList<TrashItem>(20_000)
            while (allOrdered.step()) {
                rows += TrashItem(
                    id = allOrdered.getText(0),
                    source = allOrdered.getText(1),
                    original = allOrdered.getText(2),
                    directory = allOrdered.getText(3),
                    payloadPath = allOrdered.getText(4),
                    name = allOrdered.getText(5),
                    revision = allOrdered.getText(6),
                    isDirectory = allOrdered.getLong(7) != 0L,
                    state = allOrdered.getText(8),
                    deleted = allOrdered.getLong(9),
                )
            }
            return rows
        }

        private fun loadActive(): List<TrashItem> {
            activeOrdered.reset(); activeOrdered.clearBindings()
            val rows = ArrayList<TrashItem>(4_000)
            while (activeOrdered.step()) {
                rows += TrashItem(
                    id = activeOrdered.getText(0),
                    source = activeOrdered.getText(1),
                    original = activeOrdered.getText(2),
                    directory = activeOrdered.getText(3),
                    payloadPath = activeOrdered.getText(4),
                    name = activeOrdered.getText(5),
                    revision = activeOrdered.getText(6),
                    isDirectory = activeOrdered.getLong(7) != 0L,
                    state = activeOrdered.getText(8),
                    deleted = activeOrdered.getLong(9),
                )
            }
            return rows
        }

        fun beforeTrashInside(location: Location): Boolean = loadAll().any {
            it.state != "RESTORED" && it.source == location.source && it.directory.startsWith(location.path + "/")
        }

        fun afterTrashInside(location: Location): Boolean {
            existsUnder.reset(); existsUnder.clearBindings()
            existsUnder.bindText(1, location.source)
            existsUnder.bindText(2, location.path + "/")
            existsUnder.bindText(3, location.path + "0")
            existsUnder.step()
            return existsUnder.getLong(0) != 0L
        }

        fun timeBeforeJournalled(checks: List<Location>): Pair<List<Boolean>, Double> {
            val start = System.nanoTime()
            val results = checks.map(::beforeTrashInside)
            val ms = (System.nanoTime() - start) / 1_000_000.0
            return results to ms
        }

        fun timeAfterJournalled(checks: List<Location>, passes: Int): Pair<List<Boolean>, Double> {
            var results: List<Boolean> = emptyList()
            val start = System.nanoTime()
            repeat(passes) { results = checks.map(::afterTrashInside) }
            val ms = (System.nanoTime() - start) / 1_000_000.0
            return results to ms
        }

        fun beforeActiveTrashList(): List<String> = loadAll().filter { it.state != "RESTORED" }.map { it.id }

        fun afterActiveTrashList(): List<String> = loadActive().map { it.id }

        fun timeBeforeActiveTrashList(): Pair<List<String>, Double> {
            val start = System.nanoTime()
            val ids = beforeActiveTrashList()
            return ids to (System.nanoTime() - start) / 1_000_000.0
        }

        fun timeAfterActiveTrashList(): Pair<List<String>, Double> {
            val start = System.nanoTime()
            val ids = afterActiveTrashList()
            return ids to (System.nanoTime() - start) / 1_000_000.0
        }

        fun beforeHasActiveTrash(source: String): Boolean = loadAll().any { it.source == source && it.state != "RESTORED" }

        fun afterHasActiveTrash(source: String): Boolean {
            existsSource.reset(); existsSource.clearBindings()
            existsSource.bindText(1, source)
            existsSource.step()
            return existsSource.getLong(0) != 0L
        }

        fun timeBeforeConnection(source: String): Pair<Boolean, Double> {
            val start = System.nanoTime()
            val result = beforeHasActiveTrash(source)
            return result to (System.nanoTime() - start) / 1_000_000.0
        }

        fun timeAfterConnection(source: String, passes: Int): Pair<Boolean, Double> {
            var result = false
            val start = System.nanoTime()
            repeat(passes) { result = afterHasActiveTrash(source) }
            return result to (System.nanoTime() - start) / 1_000_000.0
        }

        fun verifyDataset(total: Int, restored: Int) {
            val all = loadAll()
            check(all.size == total) { "seeded ${all.size} rows, expected $total" }
            check(all.count { it.state != "RESTORED" } == total - restored) { "active count mismatch" }
            check(all.first().deleted > all.last().deleted) { "rows not ordered by deleted DESC" }
        }

        override fun close() {
            allOrdered.close(); activeOrdered.close(); existsUnder.close(); existsSource.close()
        }
    }
}
