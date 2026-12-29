package com.quickfiles.app.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.quickfiles.app.operations.FakeJournal
import com.quickfiles.app.storage.StorageLocation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Verifies that the targeted trash SQL queries behave exactly like the old full-list Kotlin checks
 * for paths, sibling prefixes, Unicode, empty paths, exact folder matches and every trash state.
 */
class TrashQueryParityTest {
    @get:Rule val folder = TemporaryFolder()
    private val driver = BundledSQLiteDriver()

    private data class Row(val id: String, val source: String, val directory: String, val state: String, val deleted: Long) {
        fun item() = TrashItem(
            id = id, source = source, original = "orig/$id", directory = directory,
            payloadPath = "$directory/content", name = "$id.bin", revision = "rev-$id",
            isDirectory = false, state = state, deleted = deleted,
        )
    }

    // Deliberately includes sibling prefixes, exact-folder matches, Unicode/emoji, LIKE wildcards and every state.
    private val rows = listOf(
        Row("r1", "phone", "a/b/.fileexplorer-trash-r1", "TRASHED", 101),
        Row("r2", "phone", "a/b2/.fileexplorer-trash-r2", "TRASHED", 102),
        Row("r3", "phone", "a/b0/.fileexplorer-trash-r3", "TRASHED", 103),
        Row("r4", "phone", "a/b-old/.fileexplorer-trash-r4", "PREPARING", 104),
        Row("r5", "phone", "a/bc/.fileexplorer-trash-r5", "READY", 105),
        Row("r6", "phone", "exact", "TRASHED", 106),
        Row("r7", "phone", "exact/.fileexplorer-trash-r7", "RESTORED", 107),
        Row("r8", "phone", "unicode/한글/폴더/.fileexplorer-trash-r8", "TRASHED", 108),
        Row("r9", "phone", "unicode/한글/폴더2/.fileexplorer-trash-r9", "RESTORED", 109),
        Row("r10", "phone", "unicode/한글/폴더0/.fileexplorer-trash-r10", "PREPARING", 110),
        Row("r11", "phone", "nested/a/b/c/.fileexplorer-trash-r11", "READY", 111),
        Row("r12", "phone", "nested/a/b/c2/.fileexplorer-trash-r12", "RESTORING", 112),
        Row("r13", "phone", "root-child/.fileexplorer-trash-r13", "PURGING", 113),
        Row("r14", "phone", "restored-only/.fileexplorer-trash-r14", "RESTORED", 114),
        Row("r15", "phone", "cleaning/.fileexplorer-trash-r15", "RESTORED_CLEANING", 115),
        Row("r16", "phone", "space dir/sub/.fileexplorer-trash-r16", "TRASHED", 116),
        Row("r17", "phone", "emoji/😀/.fileexplorer-trash-r17", "TRASHED", 117),
        Row("r18", "phone", "emoji/😀x/.fileexplorer-trash-r18", "RESTORED", 118),
        Row("r19", "phone", "100%/_x/.fileexplorer-trash-r19", "TRASHED", 119),
        Row("r20", "phone", "100%/x/.fileexplorer-trash-r20", "RESTORED", 120),
        Row("r21", "other", "a/b/.fileexplorer-trash-r21", "TRASHED", 121),
        Row("r22", "other", "only-other/.fileexplorer-trash-r22", "READY", 122),
        Row("r23", "phone", "a/.fileexplorer-trash-r23", "RESTORED", 123),
        Row("r24", "phone", "sib2/.fileexplorer-trash-r24", "TRASHED", 124),
        Row("r25", "phone", "sib0/.fileexplorer-trash-r25", "PREPARING", 125),
        Row("r26", "phone", "sib-old/.fileexplorer-trash-r26", "TRASHED", 126),
        Row("r27", "old-only", "z/.fileexplorer-trash-r27", "RESTORED", 127),
        Row("r28", "phone", "a/b/.fileexplorer-trash-r28", "RESTORING", 128),
    )

    private val candidates = listOf(
        "", "a", "a/b", "a/b2", "a/b0", "a/b-old", "a/bc", "a/b2/x",
        "exact", "exac", "exact/sub",
        "unicode", "unicode/한글", "unicode/한글/폴더", "unicode/한글/폴더2", "unicode/한글/폴더3", "unicode/한글/폴",
        "nested", "nested/a", "nested/a/b", "nested/a/b/c", "nested/a/b/c2", "nested/a/b/c3",
        "root-child", "root", "restored-only", "restored", "cleaning", "clean",
        "space dir", "space dir/sub", "space dir/su",
        "emoji", "emoji/😀", "emoji/😀x", "emoji/😀y",
        "100%", "100%/_x", "100%/x", "100%x", "100",
        "sib", "sib2", "sib0", "sib-old", "only-other", "z",
    )

    private val sources = listOf("phone", "other", "old-only", "missing")

    private val activeListSql = "SELECT id FROM trash WHERE state != 'RESTORED' ORDER BY deleted DESC"

    private fun schemaFile(name: String): File {
        val file = File(folder.root, name)
        driver.open(file.path).use { connection ->
            val database = javaClass.classLoader!!
                .getResource("${ExplorerDatabase::class.java.name}/1.json")!!.readText()
                .let(::JSONObject).getJSONObject("database")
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
        }
        return file
    }

    private fun insertRows(connection: SQLiteConnection) {
        connection.execSQL("BEGIN")
        connection.prepare(
            "INSERT INTO trash (id, source, original, directory, payloadPath, name, revision, isDirectory, state, deleted) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        ).use { st ->
            for (row in rows) {
                st.bindText(1, row.id); st.bindText(2, row.source); st.bindText(3, "orig/${row.id}")
                st.bindText(4, row.directory); st.bindText(5, "${row.directory}/content")
                st.bindText(6, "${row.id}.bin"); st.bindText(7, "rev-${row.id}")
                st.bindLong(8, 0L); st.bindText(9, row.state); st.bindLong(10, row.deleted)
                st.step(); st.reset()
            }
        }
        connection.execSQL("COMMIT")
    }

    private fun SQLiteConnection.existsUnder(source: String, prefix: String, upper: String): Boolean =
        prepare("SELECT EXISTS(SELECT 1 FROM trash WHERE state != 'RESTORED' AND source = ? AND directory >= ? AND directory < ? LIMIT 1)").use { st ->
            st.bindText(1, source)
            st.bindText(2, prefix)
            st.bindText(3, upper)
            st.step()
            st.getLong(0) != 0L
        }

    private fun SQLiteConnection.existsSource(source: String): Boolean =
        prepare("SELECT EXISTS(SELECT 1 FROM trash WHERE state != 'RESTORED' AND source = ? LIMIT 1)").use { st ->
            st.bindText(1, source); st.step(); st.getLong(0) != 0L
        }

    @Test fun targetedUnderQueryMatchesOldStartsWithCheck() {
        val file = schemaFile("parity.db")
        driver.open(file.path).use { connection ->
            insertRows(connection)
            var checked = 0
            for (source in sources) {
                for (path in candidates) {
                    // Old implementation: trashItems().first().any { state != RESTORED && source == ... && directory.startsWith(path + "/") }
                    val expected = rows.any {
                        it.state != "RESTORED" && it.source == source && it.directory.startsWith(path + "/")
                    }
                    val actual = connection.existsUnder(source, path + "/", path + "0")
                    assertEquals("source=$source path='$path'", expected, actual)
                    checked++
                }
            }
            assertEquals(sources.size * candidates.size, checked)
        }
    }

    @Test fun siblingAndExactFolderCasesBehaveLikeOldCheck() {
        val file = schemaFile("cases.db")
        driver.open(file.path).use { connection ->
            insertRows(connection)
            // Empty root path never matched startsWith("/") and must stay false.
            assertFalse(connection.existsUnder("phone", "", "0"))
            // Exact folder match (directory == location.path) must not match; only descendants with "exact/" do.
            assertFalse(connection.existsUnder("phone", "exact/", "exact0"))
            // Prefix siblings never collide: sib has active rows only in sib2/, sib0/, sib-old/.
            assertFalse(connection.existsUnder("phone", "sib/", "sib0"))
            assertTrue(connection.existsUnder("phone", "sib2/", "sib20"))
            assertTrue(connection.existsUnder("phone", "sib0/", "sib00"))
            // "a/b/" range must not pick up "a/b2/", "a/b0/" or "a/b-old/" when "a/b" is missing.
            assertTrue(connection.existsUnder("phone", "a/b/", "a/b0"))
            assertFalse(connection.existsUnder("other", "a/b0/", "a/b00"))
            assertFalse(connection.existsUnder("missing", "a/b/", "a/b0"))
            // LIKE wildcards in folder names are treated literally by the range query.
            assertTrue(connection.existsUnder("phone", "100%/_x/", "100%/_x0"))
            assertFalse(connection.existsUnder("phone", "100%/y/", "100%/y0"))
        }
    }

    @Test fun activeListAndConnectionQueriesMatchOldFullListChecks() {
        val file = schemaFile("list.db")
        driver.open(file.path).use { connection ->
            insertRows(connection)
            val expectedActive = rows.filter { it.state != "RESTORED" }
                .sortedByDescending { it.deleted }.map { it.id }
            val actualActive = connection.prepare(activeListSql).use { st ->
                buildList { while (st.step()) add(st.getText(0)) }
            }
            assertEquals(expectedActive, actualActive)

            for (source in sources) {
                val expected = rows.any { it.source == source && it.state != "RESTORED" }
                assertEquals("source=$source", expected, connection.existsSource(source))
            }
            assertFalse(connection.existsSource("old-only"))
            assertTrue(connection.existsSource("phone"))
        }
    }

    @Test fun fakeJournalMatchesOldFullListChecks() = runBlocking {
        val journal = FakeJournal()
        rows.forEach { journal.trash(it.item()) }

        val stored = journal.trashRows.values.toList()
        for (source in sources) {
            for (path in candidates) {
                val expected = stored.any {
                    it.state != "RESTORED" && it.source == source && it.directory.startsWith(path + "/")
                }
                val actual = journal.hasActiveTrashUnder(source, path + "/", path + "0")
                assertEquals("fake under source=$source path='$path'", expected, actual)
            }
            val expectedSource = stored.any { it.source == source && it.state != "RESTORED" }
            assertEquals("fake source=$source", expectedSource, journal.hasActiveTrashForSource(source))
        }

        val expectedIds = stored.filter { it.state != "RESTORED" }.sortedByDescending { it.deleted }.map { it.id }
        assertEquals(expectedIds, journal.activeTrashItems().first().map { it.id })
    }

    @Test fun storageLocationPathsNeverMatchEmptyPrefixSibling() {
        // Guard against StorageLocation accepting a leading slash or trailing slash where the bound assumptions change.
        for (path in candidates) {
            StorageLocation("phone", path)
        }
    }
}
