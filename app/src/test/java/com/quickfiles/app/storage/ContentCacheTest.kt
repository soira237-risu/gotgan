package com.quickfiles.app.storage

import com.quickfiles.app.viewer.TextDocument
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer

class ContentCacheTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun pinsActiveFilesAndSeparatesAccountAndVersion() = runBlocking {
        val cache = ContentCache(temp.newFolder()) { 1024 * 1024L }
        val provider = BytesProvider(ByteArray(700 * 1024) { 7 })
        val first = cache.full(provider, provider.stat(StorageLocation("one", "a")))
        try {
            try { cache.full(provider, provider.stat(StorageLocation("two", "b"))); fail("Pinned content cannot be evicted") } catch (e: StorageException) { assertEquals(StorageError.TOO_LARGE, e.kind) }
            assertTrue(first.file.exists())
            try { cache.clearSource("one"); fail("Active source cannot be cleared") } catch (e: StorageException) { assertEquals(StorageError.BUSY, e.kind) }
        } finally { first.close() }
        val second = cache.full(provider, provider.stat(StorageLocation("two", "b")))
        assertNotEquals(first.file, second.file); assertFalse(first.file.exists()); second.close()
        provider.version++
        cache.full(provider, provider.stat(StorageLocation("two", "b"))).use { assertNotEquals(second.file, it.file) }
    }
    @Test fun cachedLooksUpOnlyWhatIsAlreadyHereWithoutReading() = runBlocking {
        val cache = ContentCache(temp.newFolder()) { 4 * 1024 * 1024L }
        val provider = BytesProvider(ByteArray(1000) { 3 })
        val entry = provider.stat(StorageLocation("nas", "photo.jpg"))
        assertNull("Nothing fetched yet", cache.cached(entry))
        assertTrue("A cache lookup must not read from the server", provider.offsets.isEmpty())
        val fetched = cache.full(provider, entry).use { it.file }
        cache.cached(entry)!!.use { assertEquals(fetched, it.file); assertEquals(1000L, it.file.length()) }
        provider.version++
        assertNull("A changed file is a different version", cache.cached(provider.stat(entry.location)))
    }
    @Test fun seekDownloadsOnlyRequestedBlockAndCanFallbackWhenRangeUnsupported() = runBlocking {
        val data = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }
        val provider = BytesProvider(data)
        val cache = ContentCache(temp.newFolder()) { 4 * 1024 * 1024L }
        cache.channel(provider, provider.stat(StorageLocation("nas", "book.zip"))).use { channel ->
            channel.position(2 * 1024 * 1024L + 123)
            val buffer = ByteBuffer.allocate(100)
            assertEquals(100, channel.read(buffer))
            assertArrayEquals(data.copyOfRange(2 * 1024 * 1024 + 123, 2 * 1024 * 1024 + 223), buffer.array())
            assertEquals(listOf(2 * 1024 * 1024L), provider.offsets)
        }
        val fallback = BytesProvider(data).apply { noRange = true }
        cache.channel(fallback, fallback.stat(StorageLocation("other", "book.zip"))).use { channel -> channel.position(1024 * 1024L); assertEquals(10, channel.read(ByteBuffer.allocate(10))) }
        assertEquals(listOf(1024 * 1024L, 0L), fallback.offsets)
    }
    @Test fun textWindowsPreserveMultibyteBoundaryAndDetectExternalChanges() = runBlocking {
        val text = "a".repeat(TextDocument.CHUNK - 1) + "한글\r\n다음"
        val provider = BytesProvider(text.toByteArray())
        val entry = provider.stat(StorageLocation("nas", "test.txt"))
        val first = TextDocument.read(provider, entry)
        assertFalse(first.complete); assertFalse(first.decode().contains('\uFFFD'))
        val next = TextDocument.read(provider, entry, offset = first.bytes.size.toLong(), expected = first.revision, encodingName = first.charset.name())
        assertEquals(text, first.decode() + next.decode()); assertTrue(next.complete)
        provider.version++
        try { TextDocument.read(provider, entry, offset = first.bytes.size.toLong(), expected = first.revision); fail("Changed text cannot be appended") } catch (e: StorageException) { assertEquals(StorageError.CONFLICT, e.kind) }
    }
    @Test fun everyTextWindowBoundaryPreservesUtf8Utf16AndCp949Characters() = runBlocking {
        for (encoding in listOf("UTF-8", "UTF-16LE", "UTF-16BE", "MS949")) {
            val text = if (encoding == "MS949") "AB한글C똠D\r\n끝" else "AB한글C😀D\r\n끝"
            val bom = when (encoding) { "UTF-16LE" -> byteArrayOf(0xff.toByte(), 0xfe.toByte()); "UTF-16BE" -> byteArrayOf(0xfe.toByte(), 0xff.toByte()); else -> byteArrayOf() }
            val bytes = bom + text.toByteArray(charset(encoding))
            for (window in 5..bytes.size) {
                val provider = BytesProvider(bytes)
                val entry = provider.stat(StorageLocation("nas", "test.txt"))
                var offset = 0L; var decoded = ""; var encodingName: String? = null
                do {
                    val doc = TextDocument.read(provider, entry, window, encoding == "MS949", offset, encodingName = encodingName)
                    decoded += doc.decode(); encodingName = doc.charset.name()
                    assertTrue("Each non-final window must advance", doc.complete || doc.bytes.isNotEmpty())
                    offset += doc.bytes.size
                } while (!doc.complete)
                assertEquals("$encoding window=$window", text, decoded)
                assertEquals(bytes.size.toLong(), offset)
            }
        }
    }
    @Test fun retryBudgetIsSharedAndNeverRetriesAuthTlsOrCancellation() = runBlocking {
        var calls = 0
        try { retryRead { retryRead { calls++; throw StorageException(StorageError.NETWORK, "temporary") } }; fail("Expected failure") } catch (_: StorageException) { }
        assertEquals(3, calls)
        for (kind in listOf(StorageError.AUTH, StorageError.TLS, StorageError.CONFLICT)) {
            calls = 0
            try { retryRead { calls++; throw StorageException(kind, "no retry") } } catch (_: StorageException) { }
            assertEquals(1, calls)
        }
    }
    @Test fun concurrentRangeDownloadsCannotExceedCacheCapacity() = runBlocking {
        val folder = temp.newFolder(); val limit = 1024 * 1024L
        val cache = ContentCache(folder) { limit }
        val bytes = BytesProvider(ByteArray(limit.toInt()) { 7 })
        val arrived = java.util.concurrent.atomic.AtomicInteger()
        val both = CompletableDeferred<Unit>()
        val provider = object : StorageProvider by bytes {
            override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
                if (arrived.incrementAndGet() == 2) both.complete(Unit)
                withTimeout(10_000) { both.await() }
                return ReadHandle(ByteArrayInputStream(bytes.bytes), limit)
            }
        }
        listOf("one", "two").map { name -> async(Dispatchers.IO) {
            runCatching { cache.channel(provider, provider.stat(StorageLocation("nas", name))).use { it.read(ByteBuffer.allocate(1)) } }
        } }.awaitAll().forEach { result -> result.exceptionOrNull()?.let { assertTrue(it is StorageException && it.kind == StorageError.TOO_LARGE) } }
        assertEquals(2, arrived.get())
        assertTrue("Concurrent reservations must not overfill the cache", folder.walkTopDown().filter { it.isFile }.sumOf { it.length() } <= limit)
    }
    @Test fun sequentialSmallReadsReturnTheRightBytesAndFetchEachBlockOnce() = runBlocking {
        val data = ByteArray(2 * 1024 * 1024 + 5000) { (it * 7 % 253).toByte() }
        val provider = BytesProvider(data)
        val cache = ContentCache(temp.newFolder()) { 8 * 1024 * 1024L }
        val out = java.io.ByteArrayOutputStream()
        cache.channel(provider, provider.stat(StorageLocation("nas", "big.zip"))).use { channel ->
            val buffer = ByteBuffer.allocate(64 * 1024 - 3)
            while (true) { buffer.clear(); val n = channel.read(buffer); if (n < 0) break; out.write(buffer.array(), 0, n) }
        }
        assertArrayEquals(data, out.toByteArray())
        assertEquals("Sequential blocks reuse one ranged stream", listOf(0L), provider.offsets)
        // A second channel finds the blocks on disk and fetches nothing.
        cache.channel(provider, provider.stat(StorageLocation("nas", "big.zip"))).use { it.position(1024 * 1024L + 10); assertEquals(4, it.read(ByteBuffer.allocate(4))) }
        assertEquals(1, provider.offsets.size)
    }
    @Test fun runningTotalKeepsTheCacheUnderItsLimitAndRecoversFromOutsideDeletes() = runBlocking {
        val folder = temp.newFolder(); val limit = 1024 * 1024L
        val cache = ContentCache(folder) { limit }
        val provider = BytesProvider(ByteArray(300 * 1024) { 3 })
        fun onDisk() = folder.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        repeat(8) { i ->
            cache.full(provider, provider.stat(StorageLocation("s$i", "f"))).use { assertTrue(it.file.exists()) }
            assertTrue("cache holds ${onDisk()} bytes", onDisk() <= limit)
        }
        // The system may clear cache files behind the app's back; the next download still fits and succeeds.
        folder.walkTopDown().filter { it.isFile }.forEach { it.delete() }
        repeat(4) { i -> cache.full(provider, provider.stat(StorageLocation("t$i", "f"))).use { assertTrue(it.file.exists()) } }
        assertTrue(onDisk() <= limit)
        assertEquals(3, folder.walkTopDown().count { it.isFile })
    }
    @Test fun openingAFileWithoutAStrongEtagStatsOnceBeforeAndOnceAfterTheDownload() = runBlocking {
        // SMB, SFTP and weak-ETag WebDAV: the channel downloads the whole file, so every stat is a network round trip.
        val bytes = BytesProvider(ByteArray(5000) { 9 })
        var stats = 0
        val provider = object : StorageProvider by bytes {
            override suspend fun stat(location: StorageLocation) = bytes.stat(location).copy(etag = null).also { stats++ }
        }
        val cache = ContentCache(temp.newFolder()) { 4 * 1024 * 1024L }
        val entry = provider.stat(StorageLocation("smb", "book.zip"))
        stats = 0
        cache.channel(provider, entry).use { assertEquals(10, it.read(ByteBuffer.allocate(10))) }
        assertEquals("Uncached: one stat to open and one change check after the download", 2, stats)
        assertEquals(listOf(0L), bytes.offsets)
        stats = 0
        cache.channel(provider, entry).use { assertEquals(10, it.read(ByteBuffer.allocate(10))) }
        assertEquals("Cached: only the stat that finds the version", 1, stats)
        assertEquals("The cached copy is read without downloading again", listOf(0L), bytes.offsets)
        bytes.version++
        stats = 0
        cache.channel(provider, entry).use { assertEquals(10, it.read(ByteBuffer.allocate(10))) }
        assertEquals("A changed file is downloaded again", listOf(0L, 0L), bytes.offsets)
        assertEquals(2, stats)
    }
    @Test fun trustEntrySkipsStatAndReusesDiskCacheAndRecoversOnConflict() = runBlocking {
        val cache = ContentCache(temp.newFolder()) { 4 * 1024 * 1024L }
        val provider = BytesProvider(ByteArray(2048) { 9 })
        val listed = provider.stat(StorageLocation("nas", "gallery-01.jpg"))
        provider.statCalls = 0
        // First fetch with trustEntry downloads in 1 openRead with 0 extra stat round-trips.
        val firstFile = cache.full(provider, listed, trustEntry = true).use { it.file }
        assertEquals(0, provider.statCalls)
        assertEquals(listOf(0L), provider.offsets)
        // Second fetch hits disk cache with 0 stat and 0 openRead calls.
        cache.full(provider, listed, trustEntry = true).use { assertEquals(firstFile, it.file) }
        assertEquals(0, provider.statCalls)
        assertEquals(1, provider.offsets.size)
        // If server changed behind a stale listing, trustEntry recovers by falling back to stat + fresh fetch.
        val stale = listed.copy(location = StorageLocation("nas", "gallery-02.jpg"), name = "gallery-02.jpg", etag = "\"stale\"")
        val recovered = cache.full(provider, stale, trustEntry = true).use { it.file }
        assertTrue(recovered.exists())
        assertTrue("Fallback must stat the server to get the current version", provider.statCalls >= 2)
    }
    /** A server that refuses the listed version once although the file is unchanged must not leave the retry waiting on its own lock. */
    @Test fun trustEntryRecoversWhenTheSameVersionIsRefusedOnce() = runBlocking {
        val bytes = BytesProvider(ByteArray(2048) { 9 })
        var refusals = 1
        val provider = object : StorageProvider by bytes {
            override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
                if (refusals-- > 0) throw StorageException(StorageError.CONFLICT, "precondition failed")
                return bytes.openRead(location, offset, expected)
            }
        }
        val cache = ContentCache(temp.newFolder()) { 4 * 1024 * 1024L }
        val listed = provider.stat(StorageLocation("nas", "photo.jpg"))
        val size = kotlinx.coroutines.withTimeout(10_000) { cache.full(provider, listed, trustEntry = true).use { it.file.length() } }
        assertEquals(2048L, size)
    }
    /** A kept copy opens at once while it is the listed version, is passed over once the server has a newer one, and still opens offline. */
    @Test fun trustEntryUsesAKeptCopyOnlyForItsOwnVersionOrOffline() = runBlocking {
        val bytes = BytesProvider(ByteArray(2048) { 9 })
        var online = true
        val provider = object : StorageProvider by bytes {
            override suspend fun stat(location: StorageLocation) = if (online) bytes.stat(location) else throw StorageException(StorageError.NETWORK, "offline")
        }
        val location = StorageLocation("nas", "photo.jpg")
        val listed = provider.stat(location)
        val copy = temp.newFile("kept.jpg").apply { writeBytes(ByteArray(10)) }
        val cache = ContentCache(temp.newFolder(), { KeptFile(location, listed.revision, copy, 0L) }) { 4 * 1024 * 1024L }
        bytes.statCalls = 0
        assertEquals(copy, cache.full(provider, listed, trustEntry = true).use { it.file })
        assertEquals("The listed version is kept: no request", 0, bytes.statCalls)
        bytes.version++
        val newer = provider.stat(location)
        assertEquals("A newer version is downloaded", 2048L, cache.full(provider, newer, trustEntry = true).use { it.file.length() })
        bytes.version++
        val newest = provider.stat(location); online = false
        assertEquals("Unreachable: the kept copy still opens", copy, cache.full(provider, newest, trustEntry = true).use { it.file })
    }
    private class BytesProvider(val bytes: ByteArray) : StorageProvider {
        var version = 1; var noRange = false; var statCalls = 0; val offsets = mutableListOf<Long>()
        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation): FileEntry {
            statCalls++
            return FileEntry(location, location.path.substringAfterLast('/'), false, bytes.size.toLong(), version.toLong(), "\"$version\"")
        }
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            offsets += offset
            if (noRange && offset > 0) throw StorageException(StorageError.UNSUPPORTED, "no range")
            val current = FileEntry(location, location.path.substringAfterLast('/'), false, bytes.size.toLong(), version.toLong(), "\"$version\"")
            if (expected != null && !expected.matches(current.revision)) throw StorageException(StorageError.CONFLICT, "changed")
            return ReadHandle(ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt()), bytes.size - offset)
        }
    }
}
