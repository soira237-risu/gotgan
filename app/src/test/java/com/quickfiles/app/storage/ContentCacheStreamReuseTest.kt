package com.quickfiles.app.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

class ContentCacheStreamReuseTest {
    @get:Rule val temp = TemporaryFolder()

    private val mega = 1024L * 1024L

    private fun pattern(size: Int) = ByteArray(size) { ((it * 13 + (it ushr 7) + 3) and 0xff).toByte() }

    private fun readFully(channel: java.nio.channels.SeekableByteChannel, count: Int): ByteArray {
        val out = ByteArray(count)
        val buffer = ByteBuffer.wrap(out)
        while (buffer.hasRemaining()) {
            val n = channel.read(buffer)
            if (n < 0) break
        }
        assertEquals("read count", count, buffer.position())
        return out
    }

    @Test fun reusedStreamIOExceptionAtBlockFiveReopensTransparently() = runBlocking {
        val data = pattern((8 * mega).toInt())
        val provider = Provider(data).apply { breakOnceAt = 5 * mega + 100 }
        val cache = ContentCache(temp.newFolder()) { 32 * mega }
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteBuffer.allocate(64 * 1024)
        cache.channel(provider, provider.stat(StorageLocation("nas", "book.pdf"))).use { channel ->
            while (true) {
                buffer.clear()
                val n = channel.read(buffer)
                if (n < 0) break
                out.write(buffer.array(), 0, n)
            }
        }
        assertArrayEquals(data, out.toByteArray())
        assertEquals(listOf(0L, 5 * mega), provider.openOffsets)
        assertEquals("max concurrent handles", 1, provider.maxLiveHandles)
        assertEquals("closed handles", 0, provider.liveHandles)
    }

    @Test fun reusedStreamPrematureEofAtBlockThreeReopensTransparently() = runBlocking {
        val data = pattern((8 * mega).toInt())
        val provider = Provider(data).apply { truncateOnceAt = 3 * mega + 500 }
        val cache = ContentCache(temp.newFolder()) { 32 * mega }
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteBuffer.allocate(64 * 1024)
        cache.channel(provider, provider.stat(StorageLocation("nas", "book.zip"))).use { channel ->
            while (true) {
                buffer.clear()
                val n = channel.read(buffer)
                if (n < 0) break
                out.write(buffer.array(), 0, n)
            }
        }
        assertArrayEquals(data, out.toByteArray())
        assertEquals(listOf(0L, 3 * mega), provider.openOffsets)
        assertEquals(1, provider.maxLiveHandles)
        assertEquals(0, provider.liveHandles)
    }

    @Test fun backwardSeekClosesPreviousHandleAndOpensNewOffset() = runBlocking {
        val data = pattern((8 * mega).toInt())
        val provider = Provider(data)
        val cache = ContentCache(temp.newFolder()) { 32 * mega }
        cache.channel(provider, provider.stat(StorageLocation("nas", "seek.zip"))).use { channel ->
            channel.position(4 * mega)
            assertArrayEquals(data.copyOfRange((4 * mega).toInt(), (6 * mega).toInt()), readFully(channel, (2 * mega).toInt()))
            assertEquals("handle kept open at forward position", 1, provider.liveHandles)
            channel.position(0)
            assertArrayEquals(data.copyOfRange(0, (2 * mega).toInt()), readFully(channel, (2 * mega).toInt()))
            assertEquals("old handle closed before new open", 1, provider.liveHandles)
            assertEquals("single active handle", 1, provider.maxLiveHandles)
            assertEquals(listOf(4 * mega, 0L), provider.openOffsets)
        }
        assertEquals("channel.close releases handle", 0, provider.liveHandles)
    }

    @Test fun forwardSeekSkippingBlocksClosesOldHandle() = runBlocking {
        val data = pattern((8 * mega).toInt())
        val provider = Provider(data)
        val cache = ContentCache(temp.newFolder()) { 32 * mega }
        cache.channel(provider, provider.stat(StorageLocation("nas", "skip.zip"))).use { channel ->
            assertArrayEquals(data.copyOfRange(0, 4096), readFully(channel, 4096))
            assertEquals(1, provider.liveHandles)
            channel.position(5 * mega)
            assertArrayEquals(data.copyOfRange((5 * mega).toInt(), (5 * mega).toInt() + 4096), readFully(channel, 4096))
            assertEquals(1, provider.liveHandles)
            assertEquals(1, provider.maxLiveHandles)
            assertEquals(listOf(0L, 5 * mega), provider.openOffsets)
        }
        assertEquals(0, provider.liveHandles)
    }

    @Test fun cachedBlocksAreServedFromDiskWithZeroRemoteOpens() = runBlocking {
        val data = pattern((4 * mega).toInt())
        val provider = Provider(data)
        val cache = ContentCache(temp.newFolder()) { 32 * mega }
        val entry = provider.stat(StorageLocation("nas", "cached.bin"))
        cache.channel(provider, entry).use { channel ->
            assertArrayEquals(data.copyOfRange(0, 4096), readFully(channel, 4096))
        }
        assertEquals(listOf(0L), provider.openOffsets)
        assertEquals(0, provider.liveHandles)
        // A new channel reads the cached block without touching the provider.
        cache.channel(provider, entry).use { channel ->
            assertArrayEquals(data.copyOfRange(0, 4096), readFully(channel, 4096))
        }
        assertEquals(listOf(0L), provider.openOffsets)
        assertEquals(0, provider.liveHandles)
        // Same-channel seek back to a cached block also avoids an open.
        val sameProvider = Provider(data)
        cache.channel(sameProvider, sameProvider.stat(StorageLocation("nas", "cached2.bin"))).use { channel ->
            channel.position(0)
            assertArrayEquals(data.copyOfRange(0, 4096), readFully(channel, 4096))
            channel.position(2 * mega)
            assertArrayEquals(data.copyOfRange((2 * mega).toInt(), (2 * mega).toInt() + 4096), readFully(channel, 4096))
            assertEquals(listOf(0L, 2 * mega), sameProvider.openOffsets)
            channel.position(0)
            assertArrayEquals(data.copyOfRange(0, 4096), readFully(channel, 4096))
            assertEquals("cached block served from disk", listOf(0L, 2 * mega), sameProvider.openOffsets)
            assertEquals("old handle closed before disk cache hit", 0, sameProvider.liveHandles)
        }
        assertEquals(0, sameProvider.liveHandles)
    }

    @Test fun unsupportedRangeClosesHandleAndFallsBackToFullDownload() = runBlocking {
        val data = pattern((8 * mega).toInt())
        val provider = Provider(data).apply { noRange = true }
        val cache = ContentCache(temp.newFolder()) { 32 * mega }
        cache.channel(provider, provider.stat(StorageLocation("nas", "norange.zip"))).use { channel ->
            assertArrayEquals(data.copyOfRange(0, 4096), readFully(channel, 4096))
            assertEquals("ranged handle open", 1, provider.liveHandles)
            channel.position(5 * mega)
            assertArrayEquals(data.copyOfRange((5 * mega).toInt(), (5 * mega).toInt() + 4096), readFully(channel, 4096))
            assertEquals("old handle closed before fallback", 1, provider.maxLiveHandles)
        }
        assertEquals(0, provider.liveHandles)
        assertEquals(listOf(0L, 5 * mega, 0L), provider.openOffsets)
    }

    @Test fun conflictClosesHandleAndPropagates() = runBlocking {
        val data = pattern((8 * mega).toInt())
        val provider = Provider(data)
        val cache = ContentCache(temp.newFolder()) { 32 * mega }
        cache.channel(provider, provider.stat(StorageLocation("nas", "conflict.zip"))).use { channel ->
            assertArrayEquals(data.copyOfRange(0, 4096), readFully(channel, 4096))
            assertEquals(1, provider.liveHandles)
            provider.version++
            channel.position(5 * mega)
            try {
                channel.read(ByteBuffer.allocate(4096))
                fail("Expected CONFLICT")
            } catch (e: StorageException) {
                assertEquals(StorageError.CONFLICT, e.kind)
            }
            assertEquals("handle closed on conflict", 0, provider.liveHandles)
            assertEquals(1, provider.maxLiveHandles)
        }
        assertEquals(0, provider.liveHandles)
    }

    @Test fun channelCloseImmediatelyReleasesRemoteHandleAndFinalBlockClosesIt() = runBlocking {
        val data = pattern((8 * mega).toInt())
        val provider = Provider(data)
        val cache = ContentCache(temp.newFolder()) { 32 * mega }
        val channel = cache.channel(provider, provider.stat(StorageLocation("nas", "close.zip")))
        assertArrayEquals(data.copyOfRange(0, 4096), readFully(channel, 4096))
        assertEquals("forward handle open before close", 1, provider.liveHandles)
        channel.close()
        assertEquals("channel.close releases remote handle", 0, provider.liveHandles)

        // Reading to the end of the file closes the finished stream even before channel.close().
        val small = pattern((2 * mega).toInt())
        val smallProvider = Provider(small)
        val smallCache = ContentCache(temp.newFolder()) { 16 * mega }
        val smallChannel = smallCache.channel(smallProvider, smallProvider.stat(StorageLocation("nas", "small.zip")))
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteBuffer.allocate(64 * 1024)
        while (true) {
            buffer.clear()
            val n = smallChannel.read(buffer)
            if (n < 0) break
            out.write(buffer.array(), 0, n)
        }
        assertArrayEquals(small, out.toByteArray())
        assertEquals("finished stream closed immediately", 0, smallProvider.liveHandles)
        smallChannel.close()
        assertEquals(0, smallProvider.liveHandles)
    }

    /** Leaving a viewer while a block is still arriving must close that stream too, or its connection leaks. */
    @Test fun closingWhileABlockIsLoadingReleasesTheHandle() = runBlocking {
        val provider = Provider(pattern((4 * mega).toInt()))
        val cache = ContentCache(temp.newFolder()) { 32 * mega }
        val channel = cache.channel(provider, provider.stat(StorageLocation("nas", "leave.pdf")))
        provider.onRead = { absolute -> if (absolute == mega) channel.close() }
        runCatching { channel.read(ByteBuffer.allocate(4096)) }
        assertTrue("the first block must have been requested", provider.openOffsets.isNotEmpty())
        assertEquals("handle leaked after close", 0, provider.liveHandles)
    }

    private class Provider(val bytes: ByteArray) : StorageProvider {
        /** Called with the stream's absolute position after each read. */
        var onRead: (Long) -> Unit = {}
        var version = 1L
        var noRange = false
        val openOffsets = mutableListOf<Long>()
        var totalBytesRead = 0L
        var liveHandles = 0
        var maxLiveHandles = 0
        /** Absolute offset where the next stream read throws IOException once. */
        var breakOnceAt: Long? = null
        /** Absolute offset where the next stream returns premature EOF once. */
        var truncateOnceAt: Long? = null

        private fun statValue(location: StorageLocation) = FileEntry(location, location.path.substringAfterLast('/'), false, bytes.size.toLong(), version, "\"$version\"")

        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation) = statValue(location)
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)

        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            synchronized(this) { openOffsets += offset }
            if (expected != null && !expected.matches(statValue(location).revision)) throw StorageException(StorageError.CONFLICT, "changed")
            if (noRange && offset > 0) throw StorageException(StorageError.UNSUPPORTED, "no range")
            synchronized(this) {
                liveHandles++
                if (liveHandles > maxLiveHandles) maxLiveHandles = liveHandles
            }
            val stream = object : InputStream() {
                private val inner = ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
                private var absolute = offset
                private var closed = false
                private var eofForced = false

                override fun read(): Int {
                    val one = ByteArray(1)
                    val n = read(one, 0, 1)
                    return if (n < 0) -1 else one[0].toInt() and 0xff
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (closed) throw IOException("stream closed")
                    if (eofForced) return -1
                    if (len == 0) return 0
                    synchronized(this@Provider) {
                        val broken = breakOnceAt
                        if (broken != null && absolute < broken && absolute + len > broken) {
                            breakOnceAt = null
                            throw IOException("broken reused stream")
                        }
                        val cut = truncateOnceAt
                        if (cut != null && absolute < cut && absolute + len > cut) {
                            truncateOnceAt = null
                            val allowed = (cut - absolute).toInt()
                            val n = inner.read(b, off, allowed)
                            if (n > 0) { absolute += n; totalBytesRead += n }
                            eofForced = true
                            return n
                        }
                    }
                    val n = inner.read(b, off, len)
                    if (n > 0) {
                        absolute += n
                        synchronized(this@Provider) { totalBytesRead += n }
                        onRead(absolute)
                    }
                    return n
                }

                override fun close() {
                    if (!closed) {
                        closed = true
                        inner.close()
                        synchronized(this@Provider) { liveHandles-- }
                    }
                }
            }
            return ReadHandle(stream, bytes.size - offset)
        }
    }
}
