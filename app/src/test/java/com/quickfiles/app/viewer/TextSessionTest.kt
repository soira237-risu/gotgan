package com.quickfiles.app.viewer

import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.ReadHandle
import com.quickfiles.app.storage.Revision
import com.quickfiles.app.storage.StorageCapabilities
import com.quickfiles.app.storage.StorageError
import com.quickfiles.app.storage.StorageException
import com.quickfiles.app.storage.StorageLocation
import com.quickfiles.app.storage.StorageProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset

class TextSessionTest {
    private class FakeProvider(
        val data: ByteArray,
        val ranged: Boolean,
        val etag: String? = null,
        modified: Long = 1_000L,
    ) : StorageProvider {
        override val capabilities = StorageCapabilities(writable = false, rangedRead = ranged)
        val location = StorageLocation("remote", "file.txt")
        var entry = FileEntry(location, "file.txt", false, data.size.toLong(), modified, etag)
        var openAttempts = 0
        var openCalls = 0
        var bytesTransferred = 0L
        var live = 0
        var maxLive = 0
        var lastStream: FakeStream? = null
        @Volatile var onRead: (Int) -> Unit = {}
        var failStatAfterOpen = false

        inner class FakeStream(start: Int) : InputStream() {
            private var position = start
            var broken = false
            private var closed = false

            override fun read(): Int {
                if (broken) throw IOException("dropped stream")
                if (closed) throw IOException("stream closed")
                if (position >= data.size) return -1
                bytesTransferred++
                return data[position++].toInt() and 0xff
            }

            override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                if (broken) throw IOException("dropped stream")
                if (closed) throw IOException("stream closed")
                if (position >= data.size) return -1
                if (len == 0) return 0
                val n = minOf(len, data.size - position)
                System.arraycopy(data, position, buffer, off, n)
                position += n
                bytesTransferred += n
                onRead(position)
                return n
            }

            override fun close() { closed = true }
        }

        fun breakActiveStream() { lastStream?.broken = true }

        override suspend fun list(location: StorageLocation): List<FileEntry> = listOf(entry)
        override suspend fun stat(location: StorageLocation): FileEntry {
            if (failStatAfterOpen && live > 0) throw StorageException(StorageError.ACCESS, "refused")
            return entry
        }
        override suspend fun openRead(location: StorageLocation): ReadHandle = openRead(location, 0, null)
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            openAttempts++
            if (expected != null && !expected.matches(entry.revision)) {
                throw StorageException(StorageError.CONFLICT, "파일이 변경되었습니다. 다시 열어 주세요.")
            }
            if (offset > 0 && !ranged) throw StorageException(StorageError.UNSUPPORTED, "이 서버는 범위 읽기를 지원하지 않습니다.")
            openCalls++
            live++
            if (live > maxLive) maxLive = live
            val start = offset.coerceIn(0, data.size.toLong()).toInt()
            val stream = FakeStream(start)
            lastStream = stream
            return ReadHandle(stream, (data.size - start).toLong()) { live-- }
        }
    }

    private fun ascii(size: Int): ByteArray = ByteArray(size) { ('a'.code + it % 26).toByte() }

    @Suppress("UNCHECKED_CAST")
    private fun cacheOf(session: TextDocument.Session): Map<Any?, Any?> {
        val field = TextDocument.Session::class.java.getDeclaredField("cache")
        field.isAccessible = true
        return field.get(session) as Map<Any?, Any?>
    }

    private fun intField(session: TextDocument.Session, name: String): Int {
        val field = TextDocument.Session::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(session) as Int
    }

    /** Reads the whole file in pages through both APIs and compares every chunk byte-for-byte and decoded. */
    private suspend fun assertParity(
        data: ByteArray,
        maximum: Int,
        cp949: Boolean = false,
        charsetName: String? = null,
    ) {
        val sessionProvider = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val staticProvider = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val session = TextDocument.Session(sessionProvider, sessionProvider.entry)
        try {
            val assembled = ByteArrayOutputStream()
            var offset = 0L
            var chunks = 0
            while (true) {
                check(++chunks < 10_000) { "too many chunks without reaching EOF" }
                val encodingName = if (offset == 0L) null else charsetName
                val expected = TextDocument.read(
                    staticProvider, staticProvider.entry, maximum, cp949, offset, null, encodingName,
                )
                val actual = session.read(maximum, cp949, offset, null, encodingName)
                assertArrayEquals("bytes at offset $offset", expected.bytes, actual.bytes)
                assertEquals("complete at offset $offset", expected.complete, actual.complete)
                assertEquals("start at offset $offset", expected.start, actual.start)
                assertEquals("cp949 at offset $offset", expected.cp949, actual.cp949)
                assertEquals("bom at offset $offset", expected.bom.size, actual.bom.size)
                assertEquals("decoded at offset $offset", expected.decode(), actual.decode())
                assertTrue("chunk at offset $offset must advance", actual.bytes.isNotEmpty())
                assembled.write(actual.bytes)
                offset += actual.bytes.size
                if (actual.complete) break
            }
            assertArrayEquals(data, assembled.toByteArray())
        } finally {
            session.close()
        }
        assertEquals(0, sessionProvider.live)
        assertEquals(0, staticProvider.live)
    }

    private fun utf8Sample(): ByteArray {
        val text = buildString {
            repeat(12) { append("곳간 파일 관리자 10WH 성능 테스트 📁📄🔒 The quick brown fox. 줄 $it\n") }
        }
        return text.toByteArray(Charsets.UTF_8)
    }

    private fun cp949Text() = buildString {
        repeat(12) { append("곳간 CP949 한글 테스트 파일 관리자 줄 $it abcdefghijklmnop\n") }
    }

    @Test fun parityUtf8KoreanAndEmojiAcrossChunks() = runBlocking {
        assertParity(utf8Sample(), maximum = 37, cp949 = false, charsetName = "UTF-8")
    }

    @Test fun parityUtf16LeAndBeWithBomAndSurrogates() = runBlocking {
        val text = buildString {
            repeat(10) { append("곳간 UTF-16 테스트 😀🔒 한글 줄 $it\n") }
        }
        val le = byteArrayOf(0xff.toByte(), 0xfe.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        val be = byteArrayOf(0xfe.toByte(), 0xff.toByte()) + text.toByteArray(Charsets.UTF_16BE)
        assertParity(le, maximum = 41, cp949 = false, charsetName = "UTF-16LE")
        assertParity(be, maximum = 41, cp949 = false, charsetName = "UTF-16BE")
    }

    @Test fun parityCp949StraddlingChunkBoundaries() = runBlocking {
        val text = cp949Text()
        val cp949 = Charset.forName("MS949")
        val data = text.toByteArray(cp949)
        assertParity(data, maximum = 17, cp949 = true, charsetName = null)

        val provider = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val session = TextDocument.Session(provider, provider.entry)
        try {
            val doc = session.read(TextDocument.CHUNK, cp949 = true)
            assertTrue(doc.complete)
            assertArrayEquals(data, doc.bytes)
            assertEquals(text, doc.decode())
        } finally { session.close() }
        assertEquals(0, provider.live)
    }

    @Test fun weakEtagForwardTenChunksReusesSingleOpenAndClosesAtEof() = runBlocking {
        val data = ascii(10 * TextDocument.CHUNK)
        val provider = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val session = TextDocument.Session(provider, provider.entry)
        try {
            val assembled = ByteArrayOutputStream()
            var offset = 0L
            var chunks = 0
            while (true) {
                val doc = session.read(TextDocument.CHUNK, false, offset)
                assertTrue(doc.bytes.isNotEmpty())
                assembled.write(doc.bytes)
                offset = doc.start + doc.bytes.size
                chunks++
                if (doc.complete) break
            }
            assertEquals(10, chunks)
            assertEquals(1, provider.openCalls)
            assertArrayEquals(data, assembled.toByteArray())
            assertEquals(0, provider.live)
        } finally { session.close() }
        assertEquals(0, provider.live)
    }

    @Test fun backwardPagingUsesCacheWithoutOpensAndLruIsBounded() = runBlocking {
        val data = ascii(12 * TextDocument.CHUNK)
        val provider = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val session = TextDocument.Session(provider, provider.entry, maxCachedChunks = 4, maxCachedBytes = 4 * TextDocument.CHUNK)
        try {
            var offset = 0L
            val offsets = mutableListOf<Long>()
            val docs = mutableListOf<TextDocument>()
            repeat(4) {
                val doc = session.read(TextDocument.CHUNK, false, offset)
                docs.add(doc)
                offsets.add(doc.start)
                offset = doc.start + doc.bytes.size
            }
            assertEquals(1, provider.openCalls)
            val opensBefore = provider.openCalls
            val bytesBefore = provider.bytesTransferred
            for (i in listOf(2, 1, 0)) {
                val doc = session.read(TextDocument.CHUNK, false, offsets[i])
                assertArrayEquals(docs[i].bytes, doc.bytes)
            }
            assertEquals(opensBefore, provider.openCalls)
            assertEquals(bytesBefore, provider.bytesTransferred)
        } finally { session.close() }
        assertEquals(0, provider.live)

        val small = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val bounded = TextDocument.Session(small, small.entry, maxCachedChunks = 2, maxCachedBytes = 2 * TextDocument.CHUNK)
        try {
            val d0 = bounded.read(TextDocument.CHUNK, false, 0)
            val d1 = bounded.read(TextDocument.CHUNK, false, d0.start + d0.bytes.size)
            bounded.read(TextDocument.CHUNK, false, d1.start + d1.bytes.size)
            assertTrue(cacheOf(bounded).size <= 2)
            assertTrue(intField(bounded, "cachedBytes") <= 2 * TextDocument.CHUNK)
            val opens = small.openCalls
            // Chunk 0 is the eldest and was evicted, so paging back must open again.
            val again0 = bounded.read(TextDocument.CHUNK, false, 0)
            assertArrayEquals(d0.bytes, again0.bytes)
            assertTrue(small.openCalls > opens)
            assertTrue(cacheOf(bounded).size <= 2)
            assertTrue(intField(bounded, "cachedBytes") <= 2 * TextDocument.CHUNK)
        } finally { bounded.close() }
        assertEquals(0, small.live)
    }

    @Test fun droppedIdleStreamRecoversTransparently() = runBlocking {
        val data = ascii(8 * TextDocument.CHUNK)
        val provider = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val session = TextDocument.Session(provider, provider.entry)
        val assembled = ByteArrayOutputStream()
        try {
            var offset = 0L
            repeat(4) {
                val doc = session.read(TextDocument.CHUNK, false, offset)
                assembled.write(doc.bytes)
                offset = doc.start + doc.bytes.size
            }
            assertEquals(1, provider.live)
            provider.breakActiveStream()
            val before = provider.openAttempts
            while (true) {
                val doc = session.read(TextDocument.CHUNK, false, offset)
                assembled.write(doc.bytes)
                offset = doc.start + doc.bytes.size
                if (doc.complete) break
            }
            assertArrayEquals(data, assembled.toByteArray())
            assertTrue(provider.openAttempts > before)
            assertEquals(0, provider.live)
        } finally { session.close() }
        assertEquals(0, provider.live)
    }

    @Test fun externalRevisionChangeConflictsClosesHandleAndClearsCache() = runBlocking {
        val data = ascii(4 * TextDocument.CHUNK)
        val provider = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val session = TextDocument.Session(provider, provider.entry)
        try {
            val first = session.read(TextDocument.CHUNK, false, 0)
            assertEquals(1, provider.live)
            assertEquals(1, cacheOf(session).size)

            data[0] = 'Z'.code.toByte()
            provider.entry = provider.entry.copy(modified = 2_000L)

            var conflict = false
            try {
                session.read(TextDocument.CHUNK, false, 0, first.revision)
            } catch (e: StorageException) {
                conflict = e.kind == StorageError.CONFLICT
            }
            assertTrue(conflict)
            assertEquals(0, provider.live)
            assertEquals(0, cacheOf(session).size)
            assertEquals(0, intField(session, "cachedBytes"))

            // Same cache key as the first read; stale cache would return the old byte 'a'.
            val second = session.read(TextDocument.CHUNK, false, 0)
            assertEquals('Z'.code.toByte(), second.bytes[0])
            assertEquals(2_000L, second.revision.modified)
        } finally { session.close() }
        assertEquals(0, provider.live)
    }

    @Test fun encodingToggleToCp949AtOffsetZeroMatchesStaticRead() = runBlocking {
        val text = cp949Text()
        val data = text.toByteArray(Charset.forName("MS949"))
        val provider = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val session = TextDocument.Session(provider, provider.entry)
        try {
            val utf8 = session.read(TextDocument.CHUNK, false, 0)
            assertArrayEquals(data, utf8.bytes)
            val cp949Doc = session.read(TextDocument.CHUNK, true, 0)
            assertTrue(cp949Doc.complete)
            assertTrue(cp949Doc.cp949)
            assertArrayEquals(data, cp949Doc.bytes)
            assertEquals(text, cp949Doc.decode())
            val static = TextDocument.read(provider, provider.entry, TextDocument.CHUNK, true, 0)
            assertEquals(static.decode(), cp949Doc.decode())
            assertArrayEquals(static.bytes, cp949Doc.bytes)
        } finally { session.close() }
        assertEquals(0, provider.live)
    }

    @Test fun rangedStrongEtagClosesEveryHandleAndBackwardCacheHits() = runBlocking {
        val data = ascii(12 * TextDocument.CHUNK)
        val provider = FakeProvider(data, ranged = true, etag = "\"v1\"")
        val session = TextDocument.Session(provider, provider.entry)
        try {
            var offset = 0L
            val offsets = mutableListOf<Long>()
            val docs = mutableListOf<TextDocument>()
            repeat(6) {
                val doc = session.read(TextDocument.CHUNK, false, offset)
                assertEquals(0, provider.live)
                offsets.add(doc.start)
                docs.add(doc)
                offset = doc.start + doc.bytes.size
            }
            assertEquals(6, provider.openCalls)
            val bytes = provider.bytesTransferred
            for (i in listOf(4, 3)) {
                val doc = session.read(TextDocument.CHUNK, false, offsets[i])
                assertArrayEquals(docs[i].bytes, doc.bytes)
                assertEquals(0, provider.live)
            }
            assertEquals(6, provider.openCalls)
            assertEquals(bytes, provider.bytesTransferred)
        } finally { session.close() }
        assertEquals(0, provider.live)
    }

    @Test fun closeDropsLiveHandleAndClearsCache() = runBlocking {
        val data = ascii(4 * TextDocument.CHUNK)
        val provider = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val session = TextDocument.Session(provider, provider.entry)
        val first = session.read(TextDocument.CHUNK, false, 0)
        assertEquals(1, provider.live)
        assertTrue(cacheOf(session).isNotEmpty())

        session.close()
        assertEquals(0, provider.live)
        assertTrue(cacheOf(session).isEmpty())
        assertEquals(0, intField(session, "cachedBytes"))

        session.close()
        assertEquals(0, provider.live)

        val again = session.read(TextDocument.CHUNK, false, 0)
        assertArrayEquals(first.bytes, again.bytes)
        assertEquals(0, provider.live)
        assertTrue(cacheOf(session).isEmpty())
        session.close()
    }

    /** A read cancelled part way leaves the stream further along than the session believes; it must not serve the next read. */
    @Test fun cancelledForwardReadNeverServesAStreamAtTheWrongPosition() = runBlocking {
        val data = ByteArray(3 * TextDocument.CHUNK) { ('a'.code + (it / 1024) % 26).toByte() }
        val provider = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val session = TextDocument.Session(provider, provider.entry)
        val first = session.read()
        val next = first.bytes.size.toLong()
        val job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { session.read(offset = next) }
        provider.onRead = { position -> if (position > next + 100_000) job.cancel() }
        job.join()
        assertTrue("the read must really be cancelled part way", job.isCancelled)
        provider.onRead = {}
        val retried = session.read(offset = next)
        assertArrayEquals(data.copyOfRange(next.toInt(), next.toInt() + retried.bytes.size), retried.bytes)
        session.close()
        assertEquals(0, provider.live)
    }

    @Test fun failedVersionCheckAfterReadingClosesTheHandle() = runBlocking {
        val data = ascii(3 * TextDocument.CHUNK)
        val provider = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val session = TextDocument.Session(provider, provider.entry)
        provider.failStatAfterOpen = true
        try { session.read(); throw AssertionError("expected a failure") } catch (e: StorageException) { assertEquals(StorageError.ACCESS, e.kind) }
        assertEquals("the opened stream leaked", 0, provider.live)
        provider.failStatAfterOpen = false
        session.read()
        session.close()
        assertEquals(0, provider.live)
    }
}
