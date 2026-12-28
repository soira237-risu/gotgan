package com.quickfiles.app.storage

import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

class ContentCacheLruTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun touchingTheOldestEntryKeepsItAliveAndEvictsTheNextOldest() = runBlocking {
        val folder = temp.newFolder()
        val limit = 3 * 4096L
        val cache = ContentCache(folder) { limit }
        val provider = BytesProvider(ByteArray(4096) { 1 })
        val entryA = provider.stat(StorageLocation("s", "a"))
        val entryB = provider.stat(StorageLocation("s", "b"))
        val entryC = provider.stat(StorageLocation("s", "c"))
        val fileA = cache.full(provider, entryA).use { it.file }
        val fileB = cache.full(provider, entryB).use { it.file }
        val fileC = cache.full(provider, entryC).use { it.file }
        // Access order is now a (oldest), b, c. Touch a so b becomes the least recently used.
        cache.cached(entryA)!!.use { assertEquals(fileA, it.file) }
        val fileD = cache.full(provider, provider.stat(StorageLocation("s", "d"))).use { it.file }
        assertTrue("Touched oldest entry must survive", fileA.exists())
        assertFalse("Least recently used entry must be evicted", fileB.exists())
        assertTrue(fileC.exists()); assertTrue(fileD.exists())
        assertTrue(onDisk(folder) <= limit)
        assertEquals(3, folder.walkTopDown().count { it.isFile })
    }

    @Test fun pinnedLeaseIsNeverEvictedEvenWhenItIsTheOldest() = runBlocking {
        val folder = temp.newFolder()
        val limit = 2 * 4096L
        val cache = ContentCache(folder) { limit }
        val provider = BytesProvider(ByteArray(4096) { 2 })
        val leaseA = cache.full(provider, provider.stat(StorageLocation("s", "a")))
        val fileA = leaseA.file
        val fileB = cache.full(provider, provider.stat(StorageLocation("s", "b"))).use { it.file }
        try {
            // a is the oldest entry but pinned; b must be evicted instead.
            val fileC = cache.full(provider, provider.stat(StorageLocation("s", "c"))).use { it.file }
            assertTrue("Pinned lease must survive", fileA.exists())
            assertFalse(fileB.exists())
            assertTrue(fileC.exists())
            // Still pinned: another insert evicts c, never a.
            val fileD = cache.full(provider, provider.stat(StorageLocation("s", "d"))).use { it.file }
            assertTrue(fileA.exists()); assertFalse(fileC.exists()); assertTrue(fileD.exists())
            assertTrue(onDisk(folder) <= limit)
        } finally { leaseA.close() }
    }

    @Test fun externalDeletionIsReconciledWhileTheCacheLooksFull() = runBlocking {
        val folder = temp.newFolder()
        val limit = 3 * 4096L
        val cache = ContentCache(folder) { limit }
        val provider = BytesProvider(ByteArray(4096) { 3 })
        val fileA = cache.full(provider, provider.stat(StorageLocation("s", "a"))).use { it.file }
        val fileB = cache.full(provider, provider.stat(StorageLocation("s", "b"))).use { it.file }
        val fileC = cache.full(provider, provider.stat(StorageLocation("s", "c"))).use { it.file }
        // The OS clears two cached files without telling the app.
        assertTrue(fileA.delete()); assertTrue(fileB.delete())
        assertTrue(cache.cached(provider.stat(StorageLocation("s", "a"))) == null)
        // Inserting now must reuse the freed accounting instead of failing.
        val fileD = cache.full(provider, provider.stat(StorageLocation("s", "d"))).use { it.file }
        assertTrue(fileC.exists()); assertTrue(fileD.exists())
        assertTrue(onDisk(folder) <= limit)
        // Even after everything is deleted outside, the cache recovers and stays under its limit.
        folder.walkTopDown().filter { it.isFile }.forEach { it.delete() }
        val files = (0 until 4).map { i ->
            cache.full(provider, provider.stat(StorageLocation("t", "f$i"))).use { it.file }
        }
        assertFalse(files[0].exists())
        assertTrue(files.drop(1).all { it.exists() })
        assertTrue(onDisk(folder) <= limit)
        assertEquals(3, folder.walkTopDown().count { it.isFile })
    }

    @Test fun clearSourceUpdatesUsedAndRemovesOnlyThatSourcesEntries() = runBlocking {
        val folder = temp.newFolder()
        val limit = 3 * 4096L
        val cache = ContentCache(folder) { limit }
        val provider = BytesProvider(ByteArray(4096) { 4 })
        val s1a = cache.full(provider, provider.stat(StorageLocation("s1", "a"))).use { it.file }
        val s1b = cache.full(provider, provider.stat(StorageLocation("s1", "b"))).use { it.file }
        val s2a = cache.full(provider, provider.stat(StorageLocation("s2", "a"))).use { it.file }
        cache.clearSource("s1")
        assertFalse(s1a.exists()); assertFalse(s1b.exists())
        assertTrue("Another source must be untouched", s2a.exists())
        // Freed bytes are available again: two more 4 KiB files fit without evicting s2a.
        val s3a = cache.full(provider, provider.stat(StorageLocation("s3", "a"))).use { it.file }
        val s4a = cache.full(provider, provider.stat(StorageLocation("s4", "a"))).use { it.file }
        assertTrue(s2a.exists()); assertTrue(s3a.exists()); assertTrue(s4a.exists())
        assertTrue(onDisk(folder) <= limit)
        assertEquals(3, folder.walkTopDown().count { it.isFile })
    }

    @Test fun failedDownloadLeavingPartDoesNotCorruptUsedOrEntries() = runBlocking {
        val folder = temp.newFolder()
        val limit = 512 * 1024L
        val cache = ContentCache(folder) { limit }
        val good = BytesProvider(ByteArray(200 * 1024) { 5 })
        val first = cache.full(good, good.stat(StorageLocation("s", "first"))).use { it.file }
        val failing = FailingProvider(total = 300 * 1024, failAfter = 150 * 1024)
        try {
            cache.full(failing, failing.stat(StorageLocation("s", "bad")))
            fail("Download should have failed")
        } catch (_: IOException) { }
        assertFalse("Partial .part file must be cleaned up", folder.walkTopDown().any { it.isFile && it.name.endsWith(".part") })
        // If used leaked the failed download's bytes, inserting 300 KiB would evict the 200 KiB first file.
        val second = cache.full(good, good.stat(StorageLocation("s", "second"))).use { it.file }
        assertTrue("Failed download must not consume cache accounting", first.exists())
        assertTrue(second.exists())
        assertTrue(onDisk(folder) <= limit)
        assertEquals(2, folder.walkTopDown().count { it.isFile })
    }

    @Test fun zeroAndTinyLimitsBehaveSafelyWithoutInfiniteLoops() = runBlocking {
        withTimeout(5_000) {
            val zeroFolder = temp.newFolder()
            val zeroCache = ContentCache(zeroFolder) { 0L }
            val tiny = BytesProvider(ByteArray(8))
            try {
                zeroCache.full(tiny, tiny.stat(StorageLocation("s", "x")))
                fail("Zero-limit cache must reject a non-empty file")
            } catch (e: StorageException) { assertEquals(StorageError.TOO_LARGE, e.kind) }
            assertEquals(0, zeroFolder.walkTopDown().count { it.isFile })

            val tinyFolder = temp.newFolder()
            val oneByte = ContentCache(tinyFolder) { 1L }
            val one = BytesProvider(ByteArray(1))
            val two = BytesProvider(ByteArray(2))
            oneByte.full(one, one.stat(StorageLocation("s", "one"))).use { assertTrue(it.file.exists()) }
            try {
                oneByte.full(two, two.stat(StorageLocation("s", "two")))
                fail("File larger than the limit must be rejected")
            } catch (e: StorageException) { assertEquals(StorageError.TOO_LARGE, e.kind) }
            // Replacing a one-byte file with another one-byte file evicts the old one and terminates.
            val old = oneByte.full(one, one.stat(StorageLocation("s", "old"))).use { it.file }
            val new = oneByte.full(one, one.stat(StorageLocation("s", "new"))).use { it.file }
            assertFalse(old.exists()); assertTrue(new.exists())
            assertTrue(onDisk(tinyFolder) <= 1L)
        }
    }

    @Test fun concurrentInsertsAtCapacityStayUnderTheLimit() = runBlocking {
        val folder = temp.newFolder()
        val limit = 4 * 4096L
        val cache = ContentCache(folder) { limit }
        val provider = BytesProvider(ByteArray(4096) { 6 })
        val results = withTimeout(10_000) {
            (0 until 12).map { i ->
                async(Dispatchers.IO) {
                    runCatching {
                        cache.full(provider, provider.stat(StorageLocation("s", "c$i"))).use { assertTrue(it.file.exists()) }
                    }
                }
            }.map { it.await() }
        }
        results.forEach { result ->
            result.exceptionOrNull()?.let { assertTrue(it is StorageException && it.kind == StorageError.TOO_LARGE) }
        }
        assertTrue(results.any { it.isSuccess })
        assertTrue(onDisk(folder) <= limit)
        assertTrue(folder.walkTopDown().count { it.isFile } <= 4)
    }

    @Test fun cachedHitAlsoUsesTheLruOrder() = runBlocking {
        val folder = temp.newFolder()
        val limit = 4 * 1024L
        val cache = ContentCache(folder) { limit }
        val provider = BytesProvider(ByteArray(1024) { 7 })
        val loc = StorageLocation("s", "cached")
        val entry = provider.stat(loc)
        val cachedFile = cache.full(provider, entry).use { it.file }
        val other1 = cache.full(provider, provider.stat(StorageLocation("s", "o1"))).use { it.file }
        val other2 = cache.full(provider, provider.stat(StorageLocation("s", "o2"))).use { it.file }
        val other3 = cache.full(provider, provider.stat(StorageLocation("s", "o3"))).use { it.file }
        // cachedFile is oldest; a cache hit makes it newest, so o1 is evicted next.
        cache.cached(entry)!!.use { assertTrue(it.file.exists()) }
        val inserted = cache.full(provider, provider.stat(StorageLocation("s", "new"))).use { it.file }
        assertTrue(cachedFile.exists()); assertFalse(other1.exists())
        assertTrue(other2.exists()); assertTrue(other3.exists()); assertTrue(inserted.exists())
        assertTrue(onDisk(folder) <= limit)
    }

    private fun onDisk(folder: File) = folder.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private class BytesProvider(val bytes: ByteArray) : StorageProvider {
        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation) = FileEntry(location, location.path.substringAfterLast('/'), false, bytes.size.toLong(), 1L, "\"1\"")
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            val from = offset.toInt().coerceAtMost(bytes.size)
            return ReadHandle(ByteArrayInputStream(bytes, from, bytes.size - from), bytes.size - offset.toLong())
        }
    }

    private class FailingProvider(private val total: Int, private val failAfter: Int) : StorageProvider {
        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation) = FileEntry(location, location.path.substringAfterLast('/'), false, total.toLong(), 1L, "\"1\"")
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            val stream = object : InputStream() {
                private var remaining = (failAfter - offset).coerceAtLeast(0)
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (remaining <= 0) throw IOException("simulated network failure")
                    val n = minOf(len.toLong(), remaining).toInt()
                    java.util.Arrays.fill(b, off, off + n, 7)
                    remaining -= n
                    return n
                }
            }
            return ReadHandle(stream, total.toLong())
        }
    }
}
