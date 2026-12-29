package com.quickfiles.app.operations

import com.quickfiles.app.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class UniqueNameTest {
    private class FakeProvider(private val id: String = "nas") : WritableStorageProvider {
        data class Node(val bytes: ByteArray? = null, val version: Long)
        val nodes = linkedMapOf("" to Node(version = 0))
        private var version = 0L
        var listError: StorageException? = null
        var hiddenFromList = setOf<String>()
        var ignoreCase = false
        var statCalls = 0
        var listCalls = 0
        override val capabilities = StorageCapabilities(true, true, true)
        fun file(path: String, text: String) { nodes[path] = Node(text.toByteArray(), ++version) }
        fun folder(path: String) { nodes[path] = Node(version = ++version) }
        fun text(path: String) = nodes.getValue(path).bytes!!.toString(Charsets.UTF_8)
        private fun loc(path: String) = StorageLocation(id, path)
        private fun stored(path: String) = if (!ignoreCase) path else nodes.keys.firstOrNull { it.equals(path, ignoreCase = true) } ?: path
        private fun entry(path: String, location: StorageLocation = loc(path)): FileEntry {
            val node = nodes.getValue(path)
            return FileEntry(location, path.substringAfterLast('/'), node.bytes == null, node.bytes?.size?.toLong(), node.version, "\"${node.version}\"")
        }
        override suspend fun stat(location: StorageLocation): FileEntry {
            statCalls++
            val path = stored(location.path)
            if (path !in nodes) throw StorageException(StorageError.NOT_FOUND, "missing")
            return entry(path, location)
        }
        override suspend fun list(location: StorageLocation): List<FileEntry> {
            listCalls++
            listError?.let { throw it }
            val folder = stored(location.path)
            if (folder !in nodes) throw StorageException(StorageError.NOT_FOUND, "missing")
            if (nodes.getValue(folder).bytes != null) throw StorageException(StorageError.UNSUPPORTED, "not a folder")
            return nodes.keys.filter { it.isNotEmpty() && loc(it).parent() == location && it !in hiddenFromList }.map { entry(it) }
        }
        override suspend fun openRead(location: StorageLocation): ReadHandle {
            val node = nodes[stored(location.path)] ?: throw StorageException(StorageError.NOT_FOUND, "missing")
            val bytes = node.bytes ?: throw StorageException(StorageError.READ, "not a file")
            return ReadHandle(ByteArrayInputStream(bytes), bytes.size.toLong())
        }
        override suspend fun createDirectory(location: StorageLocation) {
            if (stored(location.path) in nodes) throw StorageException(StorageError.CONFLICT, "exists")
            folder(location.path)
        }
        override suspend fun put(location: StorageLocation, length: Long?, input: () -> InputStream, expected: Revision?, createOnly: Boolean, progress: (Long) -> Unit) {
            if (createOnly && stored(location.path) in nodes) throw StorageException(StorageError.CONFLICT, "exists")
            val bytes = input().use { it.readBytes() }
            nodes[location.path] = Node(bytes, ++version)
            progress(bytes.size.toLong())
        }
        override suspend fun move(source: StorageLocation, destination: StorageLocation, expected: Revision?) {
            if (expected != null && !expected.matches(entry(stored(source.path)).revision)) throw StorageException(StorageError.CONFLICT, "changed")
            if (stored(destination.path) in nodes) throw StorageException(StorageError.CONFLICT, "exists")
            val from = stored(source.path)
            val moving = nodes.filterKeys { it == from || it.startsWith("$from/") }
            moving.forEach { (p, n) -> nodes.remove(p); nodes[destination.path + p.removePrefix(from)] = n }
        }
        override suspend fun delete(location: StorageLocation, expected: Revision?) {
            if (expected != null && !expected.matches(entry(stored(location.path)).revision)) throw StorageException(StorageError.CONFLICT, "changed")
            check(nodes.keys.none { it.startsWith(location.path + "/") })
            nodes.remove(stored(location.path))
        }
    }

    private suspend fun failure(block: suspend () -> Unit): StorageException {
        try { block() } catch (e: StorageException) { return e }
        throw AssertionError("StorageException를 기대했습니다.")
    }

    private fun crowdedProvider(vararg existing: Pair<String, Boolean>): FakeProvider {
        val provider = FakeProvider()
        provider.folder("out")
        for ((name, directory) in existing) {
            if (directory) provider.folder("out/$name") else provider.file("out/$name", "x")
        }
        return provider
    }

    private fun loc(name: String) = StorageLocation("nas", "out/$name")

    @Test fun fileWithExtensionGetsNumberedSuffixAndSkipsExistingOnes() = runBlocking {
        val p = crowdedProvider("a.txt" to false, "a (1).txt" to false, "a (2).txt" to false, "a (3).txt" to false, "a (4).txt" to false, "a (6).txt" to false)
        val result = OperationEngine.uniqueName(p, loc("a.txt"))
        assertEquals(loc("a (5).txt"), result)
        assertEquals("requested and three probes, then one listing answers the rest", 4, p.statCalls)
        assertEquals(1, p.listCalls)
    }

    @Test fun multiDotUsesOnlyTheLastExtension() = runBlocking {
        val p = crowdedProvider("a.tar.gz" to false)
        assertEquals(loc("a.tar (1).gz"), OperationEngine.uniqueName(p, loc("a.tar.gz")))
    }

    @Test fun dotfileAndExtensionlessNamesMatchExistingParity() = runBlocking {
        val p = crowdedProvider(".env" to false, "README" to false)
        assertEquals(loc(" (1).env"), OperationEngine.uniqueName(p, loc(".env")))
        assertEquals(loc("README (1)"), OperationEngine.uniqueName(p, loc("README")))
    }

    @Test fun directoryWithDotIsNeverSplitLikeAnExtension() = runBlocking {
        val p = crowdedProvider("v1.0" to true)
        assertEquals(loc("v1.0 (1)"), OperationEngine.uniqueName(p, loc("v1.0")))
    }

    @Test fun caseInsensitiveSiblingNamesAreSkipped() = runBlocking {
        val p = crowdedProvider("photo.jpg" to false, "PHOTO (1).JPG" to false)
        p.ignoreCase = true
        assertEquals(loc("photo (2).jpg"), OperationEngine.uniqueName(p, loc("photo.jpg")))
        // The same once the listing, not the server's own lookup, decides.
        for (i in 2..5) p.file("out/PHOTO ($i).JPG", "x")
        assertEquals(loc("photo (6).jpg"), OperationEngine.uniqueName(p, loc("photo.jpg")))
        assertEquals(1, p.listCalls)
    }

    @Test fun requestedNameWithDifferentCaseOnCaseInsensitiveStorageIsStillFound() = runBlocking {
        val p = crowdedProvider("Photo.jpg" to false)
        p.ignoreCase = true
        assertEquals(loc("photo (1).jpg"), OperationEngine.uniqueName(p, loc("photo.jpg")))
        assertEquals(2, p.statCalls)
        assertEquals(0, p.listCalls)
    }

    @Test fun unlistableParentFallsBackToFindLoop() = runBlocking {
        val p = crowdedProvider("a.txt" to false, "a (1).txt" to false, "a (2).txt" to false, "a (3).txt" to false, "a (4).txt" to false, "a (6).txt" to false)
        p.listError = StorageException(StorageError.ACCESS, "권한 없음")
        val result = OperationEngine.uniqueName(p, loc("a.txt"))
        assertEquals(loc("a (5).txt"), result)
        assertEquals(1, p.listCalls)
        // stat(requested) + find(a (1)) .. find(a (5)).
        assertEquals(6, p.statCalls)
    }

    @Test fun unlistableParentFallbackKeepsDirectoryDotsIntact() = runBlocking {
        val p = crowdedProvider("v1.0" to true)
        p.listError = StorageException(StorageError.ACCESS, "권한 없음")
        assertEquals(loc("v1.0 (1)"), OperationEngine.uniqueName(p, loc("v1.0")))
    }

    @Test fun missingRequestedStillThrowsNotFound() = runBlocking {
        val p = crowdedProvider("other.txt" to false)
        val error = failure { OperationEngine.uniqueName(p, loc("missing.txt")) }
        assertEquals(StorageError.NOT_FOUND, error.kind)
        assertEquals(0, p.listCalls)
        assertEquals(1, p.statCalls)
    }

    @Test fun exhaustedNumberingThrowsConflict() = runBlocking {
        val nodes = mutableListOf("a.txt" to false)
        for (i in 1..10000) nodes += "a ($i).txt" to false
        val p = crowdedProvider(*nodes.toTypedArray())
        val error = failure { OperationEngine.uniqueName(p, loc("a.txt")) }
        assertEquals(StorageError.CONFLICT, error.kind)
        assertEquals(4, p.statCalls)
        assertEquals(1, p.listCalls)
    }

    @Test fun networkFailureOnListPropagates() = runBlocking {
        val p = crowdedProvider("a.txt" to false, "a (1).txt" to false, "a (2).txt" to false, "a (3).txt" to false)
        p.listError = StorageException(StorageError.NETWORK, "연결 끊김")
        val error = failure { OperationEngine.uniqueName(p, loc("a.txt")) }
        assertEquals(StorageError.NETWORK, error.kind)
        assertEquals(1, p.listCalls)
    }

    @Test fun concurrentCreationBetweenListAndPutNeverOverwrites() = runBlocking {
        val phone = FakeProvider("phone")
        val nas = FakeProvider("nas")
        phone.file("a.txt", "source content")
        nas.folder("out")
        nas.file("out/a.txt", "existing")
        for (i in 1..3) nas.file("out/a ($i).txt", "taken $i")
        nas.file("out/a (4).txt", "foreign content created concurrently")
        // Stale listing races with another client creating out/a (4).txt right after list().
        nas.hiddenFromList = setOf("out/a (4).txt")
        val journal = FakeJournal()
        val engine = OperationEngine(journal, { if (it == "phone") phone else nas }, recordError = { _, _, _ -> })
        val task = engine.enqueue("COPY", listOf(StorageLocation("phone", "a.txt")), StorageLocation("nas", "out"), ConflictPolicy.RENAME)
        engine.drain()
        assertEquals("FAILED", journal.task(task)!!.state)
        assertEquals("foreign content created concurrently", nas.text("out/a (4).txt"))
        assertEquals("existing", nas.text("out/a.txt"))
        assertEquals("source content", phone.text("a.txt"))
        // The unique name chosen from the stale listing was a (4), so no overwrite happened.
        assertEquals(1, nas.listCalls)
        assertTrue(journal.task(task)!!.message.contains("대상이 존재합니다"))
    }

    /** The usual "(1) is free" case must not download the listing of a huge folder for every conflicting file. */
    @Test fun aFreeLowNumberIsFoundWithoutListingTheFolder() = runBlocking {
        val p = crowdedProvider("a.txt" to false, "a (1).txt" to false)
        assertEquals(loc("a (2).txt"), OperationEngine.uniqueName(p, loc("a.txt")))
        assertEquals(0, p.listCalls)
        assertEquals(3, p.statCalls)
    }
}
