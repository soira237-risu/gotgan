package com.quickfiles.app.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile

class OfflineIndexTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeServer : StorageProvider {
        class Content(var bytes: ByteArray, var version: Long = 1)
        val files = HashMap<String, Content>()
        val failOnOpen = HashSet<String>()

        fun add(path: String, size: Int): StorageLocation {
            val location = StorageLocation("nas", path)
            files[location.key] = Content(ByteArray(size) { 1 })
            return location
        }
        fun replace(location: StorageLocation, size: Int) {
            files.getValue(location.key).apply { bytes = ByteArray(size) { 2 }; version++ }
        }
        private fun content(location: StorageLocation): Content = files[location.key]
            ?: throw StorageException(StorageError.NOT_FOUND, "missing")
        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation) = content(location).let {
            FileEntry(location, location.path.substringAfterLast('/'), false, it.bytes.size.toLong(), it.version, "\"${it.version}\"")
        }
        override suspend fun openRead(location: StorageLocation): ReadHandle {
            if (location.key in failOnOpen) throw StorageException(StorageError.READ, "open failed")
            val content = content(location)
            return ReadHandle(ByteArrayInputStream(content.bytes), content.bytes.size.toLong())
        }
    }

    private fun expectNotFound(block: suspend () -> Unit) = runBlocking {
        try { block(); fail("Expected NOT_FOUND") }
        catch (e: StorageException) { assertEquals(StorageError.NOT_FOUND, e.kind) }
    }

    @Test fun lookupsAndProviderViewsMatchLinearScan() = runBlocking {
        val store = OfflineStore(temp.newFolder("store"))
        val server = FakeServer()
        val origins = (0 until 20).map { server.add("dir/file_$it.bin", 100 + it) }
        for (origin in origins) store.keep(server, server.stat(origin))
        val expectedBytes = origins.sumOf { server.files.getValue(it.key).bytes.size.toLong() }
        assertEquals(expectedBytes, store.usedBytes())
        assertEquals(expectedBytes, store.usedBytesFlow.value)
        assertEquals(expectedBytes, store.kept.value.values.sumOf { it.size })
        assertEquals(origins.associateBy { it.key }.size, store.kept.value.size)
        for (origin in origins) {
            val kept = store.copyOf(origin)!!
            assertEquals(origin, kept.origin)
            assertEquals(kept, store.byLocation(kept.location))
            assertEquals(kept, store.kept.value[origin.key])
            val entry = store.provider.stat(kept.location)
            assertEquals(kept.file.length(), entry.size)
            assertEquals(kept.location, entry.location)
            assertEquals(kept.file.canonicalFile, store.provider.fileForRead(kept.location).canonicalFile)
            store.provider.openRead(kept.location).use { handle -> assertEquals(kept.size, handle.stream.readBytes().size.toLong()) }
        }
        assertEquals(origins.size, store.provider.list(StorageLocation(OFFLINE_SOURCE)).size)
    }

    @Test fun replacingSameOriginAdjustsTotalInsteadOfAddingTwice() = runBlocking {
        val store = OfflineStore(temp.newFolder("store"))
        val server = FakeServer()
        val origin = server.add("dir/photo.jpg", 100)
        val first = store.keep(server, server.stat(origin))
        assertEquals(100, store.usedBytes())
        assertEquals(100, store.usedBytesFlow.value)

        server.replace(origin, 350)
        val second = store.keep(server, server.stat(origin))
        assertEquals(350, store.usedBytes())
        assertEquals(350, store.usedBytesFlow.value)
        assertEquals(1, store.kept.value.size)
        assertEquals(second, store.copyOf(origin))
        assertEquals(second, store.byLocation(second.location))
        assertEquals(first.folderId, second.folderId)
        assertEquals(350, second.size)
        assertEquals(350, server.files.getValue(origin.key).bytes.size.toLong())

        // Keeping the same version again is a replacement, not a second copy in the total.
        val third = store.keep(server, server.stat(origin))
        assertEquals(350, store.usedBytes())
        assertEquals(350, store.usedBytesFlow.value)
        assertEquals(1, store.kept.value.size)
        assertEquals(third, store.byLocation(third.location))
    }

    @Test fun removingSubsetAndUnknownKeysKeepsRemainingBytesExact() = runBlocking {
        val store = OfflineStore(temp.newFolder("store"))
        val server = FakeServer()
        val one = server.add("dir/one.bin", 11)
        val two = server.add("dir/two.bin", 22)
        val three = server.add("dir/three.bin", 33)
        for (origin in listOf(one, two, three)) store.keep(server, server.stat(origin))
        val oneLocation = store.copyOf(one)!!.location
        assertEquals(66, store.usedBytes())

        store.remove(listOf(one, StorageLocation("nas", "missing.bin")))
        assertEquals(55, store.usedBytes())
        assertEquals(55, store.usedBytesFlow.value)
        assertEquals(2, store.kept.value.size)
        assertNull(store.copyOf(one))
        assertNull(store.byLocation(oneLocation))
        assertNotNull(store.copyOf(two))
        assertNotNull(store.copyOf(three))

        store.remove(emptyList())
        store.remove(listOf(StorageLocation("nas", "still-missing.bin")))
        store.remove(listOf(one))
        assertEquals(55, store.usedBytes())
        assertEquals(55, store.usedBytesFlow.value)
        assertEquals(2, store.kept.value.size)
    }

    @Test fun deletedTruncatedAndCorruptEntriesRecoverOnReload() = runBlocking {
        val store = OfflineStore(temp.newFolder("store"))
        val server = FakeServer()
        val deletedOrigin = server.add("dir/deleted.bin", 100)
        val truncatedOrigin = server.add("dir/truncated.bin", 200)
        val goodOrigin = server.add("dir/good.bin", 300)
        for (origin in listOf(deletedOrigin, truncatedOrigin, goodOrigin)) store.keep(server, server.stat(origin))
        val deletedKept = store.copyOf(deletedOrigin)!!
        val truncatedKept = store.copyOf(truncatedOrigin)!!
        val goodKept = store.copyOf(goodOrigin)!!
        assertEquals(600, store.usedBytes())

        // Backing file deleted outside the app: index still points at it, provider rejects it.
        assertTrue(deletedKept.file.delete())
        assertEquals(deletedOrigin, store.byLocation(deletedKept.location)!!.origin)
        expectNotFound { store.provider.stat(deletedKept.location) }
        expectNotFound { store.provider.fileForRead(deletedKept.location) }
        expectNotFound { store.provider.openRead(deletedKept.location) }

        // Backing file truncated outside the app: cached total stays O(1) until reload.
        RandomAccessFile(truncatedKept.file, "rw").use { it.setLength(40) }
        assertEquals(600, store.usedBytes())

        // Invalid .origin metadata is ignored while valid folders still load.
        val corruptFolder = File(store.root, OfflineStore.id(StorageLocation("nas", "dir/corrupt.bin"))).apply { mkdirs() }
        File(corruptFolder, ".origin").writeText("{broken")
        File(corruptFolder, "corrupt.bin").writeBytes(ByteArray(70))

        store.reload()
        assertEquals(2, store.kept.value.size)
        assertNull(store.copyOf(deletedOrigin))
        assertNull(store.byLocation(deletedKept.location))
        assertNull(store.copyOf(StorageLocation("nas", "dir/corrupt.bin")))
        assertEquals(40, store.copyOf(truncatedOrigin)!!.size)
        assertEquals(300, store.copyOf(goodOrigin)!!.size)
        assertEquals(340, store.usedBytes())
        assertEquals(340, store.usedBytesFlow.value)
        assertEquals(340, store.kept.value.values.sumOf { it.size })
        assertEquals(40L, store.provider.stat(truncatedKept.location).size)
        assertEquals(goodKept, store.byLocation(goodKept.location))

        // An external change to a kept copy is reflected by the next reload.
        truncatedKept.file.writeBytes(ByteArray(250))
        store.reload()
        assertEquals(250 + 300, store.usedBytes())
        assertEquals(250, store.copyOf(truncatedOrigin)!!.size)
        assertEquals(550, store.usedBytesFlow.value)
    }

    @Test fun batchKeepReportsCumulativeProgressAndCommitsOnFailure() = runBlocking {
        val store = OfflineStore(temp.newFolder("store"))
        val server = FakeServer()
        val first = server.add("batch/first.bin", 100)
        val second = server.add("batch/second.bin", 200)
        val progress = ArrayList<Pair<Long, Long?>>()
        val kept = store.keepAll(
            listOf(server.stat(first), server.stat(second)),
            providerFor = { server },
        ) { bytes, total -> progress += bytes to total }
        assertEquals(2, kept.size)
        assertTrue(progress.isNotEmpty())
        assertEquals(300L, progress.last().first)
        assertEquals(300L, progress.last().second)
        assertTrue(progress.zipWithNext().all { (a, b) -> b.first >= a.first })
        assertEquals(300, store.usedBytes())
        assertEquals(300, store.usedBytesFlow.value)

        // A failing later entry still commits the files that already finished, like one-by-one keep did.
        val good = server.add("batch/good.bin", 30)
        val bad = server.add("batch/bad.bin", 50)
        server.failOnOpen += bad.key
        try {
            store.keepAll(listOf(server.stat(good), server.stat(bad)), providerFor = { server })
            fail("Expected failure")
        } catch (e: StorageException) { assertEquals(StorageError.READ, e.kind) }
        assertNotNull(store.copyOf(good))
        assertNull(store.copyOf(bad))
        assertEquals(330, store.usedBytes())
        assertEquals(330, store.usedBytesFlow.value)
        assertFalse(store.root.listFiles().orEmpty().any { it.name.endsWith(".part") })
    }

    @Test fun batchKeepReplacesExistingSizesInOneCommit() = runBlocking {
        val store = OfflineStore(temp.newFolder("store"))
        val server = FakeServer()
        val existing = server.add("batch/existing.bin", 100)
        store.keep(server, server.stat(existing))
        server.replace(existing, 150)
        val added = server.add("batch/added.bin", 200)
        store.keepAll(listOf(server.stat(existing), server.stat(added)), providerFor = { server })
        assertEquals(2, store.kept.value.size)
        assertEquals(350, store.usedBytes())
        assertEquals(350, store.usedBytesFlow.value)
        assertEquals(150, store.copyOf(existing)!!.size)
        assertEquals(200, store.copyOf(added)!!.size)
    }

    @Test fun concurrentKeepsDoNotLoseEntriesOrDoubleCountBytes() = runBlocking {
        val store = OfflineStore(temp.newFolder("store"))
        val server = FakeServer()
        val origins = (0 until 16).map { server.add("concurrent/file_$it.bin", 10 + it) }
        coroutineScope {
            origins.map { origin -> async(Dispatchers.Default) { store.keep(server, server.stat(origin)) } }.awaitAll()
        }
        val expected = origins.sumOf { server.files.getValue(it.key).bytes.size.toLong() }
        assertEquals(16, store.kept.value.size)
        assertEquals(expected, store.usedBytes())
        assertEquals(expected, store.usedBytesFlow.value)
        assertEquals(expected, store.kept.value.values.sumOf { it.size })
        assertEquals(16, store.kept.value.values.map { it.folderId }.toSet().size)
        for (origin in origins) {
            val kept = store.copyOf(origin)!!
            assertEquals(kept, store.byLocation(kept.location))
        }
    }
}
