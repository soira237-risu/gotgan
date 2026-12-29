package com.quickfiles.app.operations

import com.quickfiles.app.storage.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ExtractSelectionTest {
    private fun legacy(path: String, selected: Set<String>) =
        selected.any { path == it || path.startsWith("$it/") }

    private fun assertParity(path: String, selected: Set<String>) {
        assertEquals(path, legacy(path, selected), isSelectedArchivePath(path, selected))
    }

    @Test fun matchesExactPathAndDescendantsOnlyByWholeSegments() {
        assertParity("file.txt", setOf("file.txt"))
        assertParity("a/b/c/d/e.txt", setOf("a/b/c/d/e.txt"))
        assertParity("a/b/c/d/e.txt", setOf("a"))
        assertParity("a/b/c/d/e.txt", setOf("a/b"))
        assertParity("a/b/c/d/e.txt", setOf("a/b/c"))
        assertParity("a/b/c/d/e.txt", setOf("a/b/c/d"))
        assertParity("a/b/c/d/e.txt", setOf("a/b/c/d/e.txt"))
        assertParity("a/b/c/d/e.txt", setOf("x", "a", "z"))
        assertParity("a/b/c/d/e.txt", setOf("a/b/c/d/e.txt/child"))
        // Sibling and partial-name traps: "dir" must not match "dir2" or "dir-old".
        assertFalse(isSelectedArchivePath("dir2/file.txt", setOf("dir")))
        assertFalse(isSelectedArchivePath("dir-old/file.txt", setOf("dir")))
        assertFalse(isSelectedArchivePath("a/bc", setOf("a/b")))
        assertFalse(isSelectedArchivePath("a/b", setOf("a/bc")))
        assertParity("dir2/file.txt", setOf("dir"))
        assertParity("dir-old/file.txt", setOf("dir"))
        assertParity("a/bc", setOf("a/b"))
        assertParity("a/b", setOf("a/bc"))
        // Only a prefix ending at a slash may match.
        assertFalse(isSelectedArchivePath("folder/sub", setOf("folder/su")))
        assertFalse(isSelectedArchivePath("folder/sub", setOf("folder/sub2")))
        assertTrue(isSelectedArchivePath("folder/sub/file", setOf("folder/sub")))
        // Empty selection never matches.
        assertFalse(isSelectedArchivePath("a/b", emptySet()))
        assertEquals(legacy("a/b", emptySet()), isSelectedArchivePath("a/b", emptySet()))
        // Unicode / Korean paths.
        for (selected in listOf(setOf("사진"), setOf("사진/2026"), setOf("문서/메모.txt"), setOf("사진2"))) {
            for (path in listOf("사진/2026/가을.jpg", "사진/2026", "사진2/가을.jpg", "문서/메모.txt", "문서/메모.txt.bak")) {
                assertParity(path, selected)
            }
        }
        // Single-segment and deep chains.
        assertParity("one", setOf("one"))
        assertParity("one", setOf("on"))
        assertParity("a/b/c/d/e/f/g/h/i/j/k/l/m/n/o/p.txt", setOf("a/b/c/d/e/f/g/h/i/j/k/l/m/n/o/p.txt"))
        assertParity("a/b/c/d/e/f/g/h/i/j/k/l/m/n/o/p.txt", setOf("a"))
        assertParity("a/b/c/d/e/f/g/h/i/j/k/l/m/n/o/p.txt", setOf("nope"))
    }

    @Test fun parityAgainstLegacyAcrossGeneratedPaths() {
        val paths = listOf(
            "a", "a/b", "a/b/c", "a/bc", "ab/c", "a/b.txt", "a/b.txt/child",
            "dir", "dir/x", "dir2/x", "dir-old/x", "한글/파일.txt", "한글/파일.txt/더"
        )
        val candidates = setOf("a", "a/b", "dir", "dir2", "파일", "한글/파일.txt", "a/b.txt", "missing")
        val subsets: List<Set<String>> = listOf(emptySet<String>()) + candidates.map { setOf(it) } + listOf(
            setOf("a", "dir"),
            setOf("a/b", "dir2", "한글"),
            setOf("a", "a/b", "dir/x"),
            candidates
        )
        for (selected in subsets) for (path in paths) assertParity(path, selected)
    }

    /** Minimal provider backed by an in-memory tree, with a real Zip byte array as the archive. */
    private class ZipStorage(private val id: String, private val zipBytes: ByteArray) : WritableStorageProvider {
        val files = linkedMapOf<String, ByteArray>()
        val folders = hashSetOf("")
        private var version = 0L
        private val versions = mutableMapOf<String, Long>()
        override val capabilities = StorageCapabilities(true, true, true)
        private fun location(path: String) = StorageLocation(id, path)
        override suspend fun stat(location: StorageLocation): FileEntry {
            val path = location.path
            val bytes = if (path == "archive.zip") zipBytes else files[path]
            return when {
                bytes != null -> FileEntry(location, path.substringAfterLast('/'), false, bytes.size.toLong(), versions[path] ?: 0L)
                path in folders -> FileEntry(location, if (path.isEmpty()) "phone" else path.substringAfterLast('/'), true, null, versions[path] ?: 0L)
                else -> throw StorageException(StorageError.NOT_FOUND, "missing")
            }
        }
        override suspend fun list(location: StorageLocation): List<FileEntry> =
            (files.keys + folders).filter { it.isNotEmpty() && it.substringBeforeLast('/', "") == location.path && it != "archive.zip" }.map { stat(location(it)) }
        override suspend fun openRead(location: StorageLocation): ReadHandle {
            val bytes = if (location.path == "archive.zip") zipBytes else files[location.path]
                ?: throw StorageException(StorageError.NOT_FOUND, "missing")
            return ReadHandle(ByteArrayInputStream(bytes), bytes.size.toLong())
        }
        override suspend fun createDirectory(location: StorageLocation) {
            if (location.path in folders || location.path in files) throw StorageException(StorageError.CONFLICT, "exists")
            folders += location.path; versions[location.path] = ++version
        }
        override suspend fun put(location: StorageLocation, length: Long?, input: () -> InputStream, expected: Revision?, createOnly: Boolean, progress: (Long) -> Unit) {
            if (createOnly && (location.path in files || location.path in folders)) throw StorageException(StorageError.CONFLICT, "exists")
            val bytes = input().use { it.readBytes() }
            files[location.path] = bytes; versions[location.path] = ++version
            progress(bytes.size.toLong())
        }
        override suspend fun move(source: StorageLocation, destination: StorageLocation, expected: Revision?) {
            if (expected != null && !expected.matches(stat(source).revision)) throw StorageException(StorageError.CONFLICT, "changed")
            if (destination.path in files || destination.path in folders) throw StorageException(StorageError.CONFLICT, "exists")
            val bytes = files.remove(source.path) ?: throw StorageException(StorageError.NOT_FOUND, "missing")
            val ver = versions.remove(source.path) ?: 0L
            files[destination.path] = bytes; versions[destination.path] = ver
        }
        override suspend fun delete(location: StorageLocation, expected: Revision?) {
            if (expected != null && !expected.matches(stat(location).revision)) throw StorageException(StorageError.CONFLICT, "changed")
            files.remove(location.path); versions.remove(location.path)
        }
    }

    private class ByteArrayChannel(private val bytes: ByteArray) : java.nio.channels.SeekableByteChannel {
        private var pos = 0L
        private var open = true
        override fun read(dst: java.nio.ByteBuffer): Int {
            if (!open) throw java.nio.channels.ClosedChannelException()
            if (pos >= bytes.size) return -1
            val n = minOf(dst.remaining().toLong(), bytes.size - pos).toInt()
            dst.put(bytes, pos.toInt(), n); pos += n
            return n
        }
        override fun write(src: java.nio.ByteBuffer): Int = throw java.nio.channels.NonWritableChannelException()
        override fun position(): Long = pos
        override fun position(newPosition: Long): java.nio.channels.SeekableByteChannel { require(newPosition >= 0); pos = newPosition; return this }
        override fun size(): Long = bytes.size.toLong()
        override fun truncate(size: Long): java.nio.channels.SeekableByteChannel = throw java.nio.channels.NonWritableChannelException()
        override fun isOpen(): Boolean = open
        override fun close() { open = false }
    }

    private fun buildZip(entries: Map<String, String?>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, text) in entries) {
                zip.putNextEntry(ZipEntry(name))
                if (text != null) zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private suspend fun extract(
        zipBytes: ByteArray,
        selected: List<String>,
        destination: String = "unpacked"
    ): Pair<FakeJournal, ZipStorage> {
        val journal = FakeJournal()
        val storage = ZipStorage("phone", zipBytes)
        val engine = OperationEngine(
            journal,
            provider = { storage },
            openChannel = { _, entry -> ByteArrayChannel(storage.openRead(entry.location).stream.readBytes()) },
            recordError = { _, _, _ -> }
        )
        val task = engine.enqueue(
            "EXTRACT",
            listOf(StorageLocation("phone", "archive.zip")),
            StorageLocation("phone", destination),
            extra = JSONObject().put("entries", JSONArray(selected))
        )
        engine.drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        return journal to storage
    }

    @Test fun extractFolderSelectionWritesOnlyThatFolderAndDescendants() = runBlocking {
        val zip = buildZip(
            linkedMapOf(
                "docs/a.txt" to "a",
                "docs/sub/b.txt" to "b",
                "docs2/c.txt" to "c",
                "docs-old/d.txt" to "d",
                "other/docs/e.txt" to "e",
                "root.txt" to "r"
            )
        )
        val (_, storage) = extract(zip, listOf("docs"))
        assertEquals(setOf("unpacked/docs/a.txt", "unpacked/docs/sub/b.txt"), storage.files.keys.toSet())
        assertEquals("a", storage.files.getValue("unpacked/docs/a.txt").toString(Charsets.UTF_8))
        assertEquals("b", storage.files.getValue("unpacked/docs/sub/b.txt").toString(Charsets.UTF_8))
    }

    @Test fun extractPartialFileSelectionWritesOnlySelectedFiles() = runBlocking {
        val zip = buildZip(
            linkedMapOf(
                "a/b.txt" to "ab",
                "a/bc" to "abc",
                "a/b.txt.bak" to "bak",
                "one" to "1",
                "한글/메모.txt" to "메모",
                "한글/메모.txt.bak" to "백업"
            )
        )
        val (_, storage) = extract(zip, listOf("a/b.txt", "한글/메모.txt"))
        assertEquals(setOf("unpacked/a/b.txt", "unpacked/한글/메모.txt"), storage.files.keys.toSet())
        assertEquals("ab", storage.files.getValue("unpacked/a/b.txt").toString(Charsets.UTF_8))
        assertEquals("메모", storage.files.getValue("unpacked/한글/메모.txt").toString(Charsets.UTF_8))
    }

    @Test fun extractWithEmptySelectionCreatesNoFiles() = runBlocking {
        val zip = buildZip(linkedMapOf("a.txt" to "a", "dir/b.txt" to "b"))
        val (_, storage) = extract(zip, emptyList())
        assertTrue(storage.files.isEmpty())
    }

    @Test fun extractTopLevelFileSelectionStillWorks() = runBlocking {
        val zip = buildZip(linkedMapOf("root.txt" to "r", "dir/root.txt" to "d"))
        val (_, storage) = extract(zip, listOf("root.txt"))
        assertEquals(setOf("unpacked/root.txt"), storage.files.keys.toSet())
        assertEquals("r", storage.files.getValue("unpacked/root.txt").toString(Charsets.UTF_8))
    }
}
