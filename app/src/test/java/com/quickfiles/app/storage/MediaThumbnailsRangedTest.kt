package com.quickfiles.app.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** Parity and adverse-condition checks for reusable ranged reads and fast thumbnail key hashing. */
class MediaThumbnailsRangedTest {
    private class TestProvider(private val data: ByteArray) : StorageProvider {
        val offsets = mutableListOf<Long>()
        var attempts = 0
        var live = 0
        var maxLive = 0
        var bytesFetched = 0L
        val failOpen = mutableMapOf<Long, Exception>()
        val readFailOnce = mutableMapOf<Long, Exception>()
        val readFailAlways = mutableMapOf<Long, Exception>()
        val shortReadOnce = mutableMapOf<Long, Int>()
        override val capabilities = StorageCapabilities(rangedRead = true)
        override suspend fun list(location: StorageLocation): List<FileEntry> = emptyList()
        override suspend fun stat(location: StorageLocation): FileEntry = error("not used")
        override suspend fun openRead(location: StorageLocation): ReadHandle = error("not used")
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            attempts++
            failOpen[offset]?.let { throw it }
            val start = offset.toInt()
            var position = offset
            val stream = object : InputStream() {
                private var closed = false
                private var truncated = false
                override fun read(): Int {
                    val b = ByteArray(1)
                    val n = read(b, 0, 1)
                    return if (n < 0) -1 else b[0].toInt() and 0xff
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (closed) throw IOException("stream closed")
                    if (truncated) return -1
                    if (len == 0) return 0
                    readFailAlways[position]?.let { throw it }
                    readFailOnce.remove(position)?.let { throw it }
                    shortReadOnce.remove(position)?.let { limit ->
                        if (position >= data.size) return -1
                        val n = minOf(len, limit, data.size - position.toInt())
                        if (n <= 0) return -1
                        System.arraycopy(data, position.toInt(), b, off, n)
                        position += n
                        bytesFetched += n
                        truncated = true
                        return n
                    }
                    if (position >= data.size) return -1
                    val n = minOf(len.toLong(), data.size - position).toInt()
                    System.arraycopy(data, position.toInt(), b, off, n)
                    position += n
                    bytesFetched += n
                    return n
                }
                override fun close() { closed = true }
            }
            offsets += offset
            live++
            if (live > maxLive) maxLive = live
            return ReadHandle(stream, (data.size - start).coerceAtLeast(0).toLong()) { live-- }
        }
    }

    private fun data(size: Int) = ByteArray(size) { (it * 31 + 7).toByte() }
    private fun entry(size: Long) = FileEntry(
        StorageLocation("nas", "media/clip.mp4"), "clip.mp4", isDirectory = false,
        size = size, modified = 1_700_000_000_000L, etag = "\"v1\""
    )

    private fun reader(provider: TestProvider, size: Int, block: Long = 1024, kept: Int = 4, budget: Long = 1_000_000) =
        RangedBlocks(provider, entry(size.toLong()), size.toLong(), budget = budget, block = block, kept = kept)

    @Test fun readsMatchExactBytesAcrossFileLayouts() {
        for (size in listOf(1, 100, 1023, 1024, 1025, 5000)) {
            val expected = data(size)
            val provider = TestProvider(expected)
            val reader = reader(provider, size, block = 1024, kept = 3)
            val chunk = ByteArray(777 + 3)
            var at = 0
            while (at < size) {
                val want = minOf(777, size - at)
                val n = reader.readAt(at.toLong(), chunk, 3, want)
                assertEquals("size=$size at=$at", want, n)
                assertArrayEquals(expected.copyOfRange(at, at + want), chunk.copyOfRange(3, 3 + want))
                at += n
            }
            assertTrue(provider.maxLive <= 1)
            assertEquals("EOF closes the handle", 0, provider.live)
            assertEquals(-1, reader.readAt(size.toLong(), chunk, 0, 1))
            assertEquals(-1, reader.readAt(size + 10L, chunk, 0, 1))
            reader.close()
            assertEquals(0, provider.live)
        }
    }

    @Test fun readsSpanningBlocksRespectBufferOffsetAndPartialTail() {
        val expected = data(5000)
        val provider = TestProvider(expected)
        val reader = reader(provider, expected.size, block = 1024, kept = 4)
        val buffer = ByteArray(3010) { 0x5a }
        assertEquals(3000, reader.readAt(900, buffer, 7, 3000))
        assertArrayEquals(expected.copyOfRange(900, 3900), buffer.copyOfRange(7, 3007))
        for (i in 0 until 7) assertEquals("before offset untouched", 0x5a.toByte(), buffer[i])
        for (i in 3007 until buffer.size) assertEquals("after range untouched", 0x5a.toByte(), buffer[i])
        // Reaching the final short block reports exactly the rest of the file.
        assertEquals(100, reader.readAt(4900, buffer, 0, 500))
        assertArrayEquals(expected.copyOfRange(4900, 5000), buffer.copyOfRange(0, 100))
        assertEquals(-1, reader.readAt(5000, buffer, 0, 1))
        reader.close()
        assertEquals(0, provider.live)
    }

    @Test fun forwardJumpsBackwardSeeksAndCachedHitsStayExact() {
        val expected = data(20_000)
        val provider = TestProvider(expected)
        val reader = reader(provider, expected.size, block = 1024, kept = 8)
        val buffer = ByteArray(1024)
        assertEquals(1024, reader.readAt(0, buffer, 0, 1024))
        assertArrayEquals(expected.copyOfRange(0, 1024), buffer)
        assertEquals(listOf(0L), provider.offsets)
        // Forward jump closes the old handle and opens once at the new block.
        assertEquals(1024, reader.readAt(5120, buffer, 0, 1024))
        assertArrayEquals(expected.copyOfRange(5120, 6144), buffer)
        assertEquals(listOf(0L, 5120L), provider.offsets)
        // Sequential continuation reuses the open handle.
        assertEquals(1024, reader.readAt(6144, buffer, 0, 1024))
        assertArrayEquals(expected.copyOfRange(6144, 7168), buffer)
        assertEquals(listOf(0L, 5120L), provider.offsets)
        // Cached blocks fetch nothing.
        assertEquals(200, reader.readAt(6000, buffer, 3, 200))
        assertArrayEquals(expected.copyOfRange(6000, 6200), buffer.copyOfRange(3, 203))
        assertEquals(500, reader.readAt(100, buffer, 0, 500))
        assertArrayEquals(expected.copyOfRange(100, 600), buffer.copyOfRange(0, 500))
        assertEquals(listOf(0L, 5120L), provider.offsets)
        // A backward seek to an uncached block opens at that block's start.
        assertEquals(1024, reader.readAt(3000, buffer, 0, 1024))
        assertArrayEquals(expected.copyOfRange(3000, 4024), buffer)
        assertEquals(listOf(0L, 5120L, 2048L), provider.offsets)
        assertEquals(300, reader.readAt(5300, buffer, 0, 300))
        assertArrayEquals(expected.copyOfRange(5300, 5600), buffer.copyOfRange(0, 300))
        assertEquals(listOf(0L, 5120L, 2048L), provider.offsets)
        assertTrue(provider.maxLive <= 1)
        reader.close()
        assertEquals(0, provider.live)
    }

    @Test fun brokenStreamMidSequenceTransparentlyReopensAtExactOffset() {
        val expected = data(10_000)
        val provider = TestProvider(expected)
        provider.readFailOnce[3 * 1024L] = IOException("dropped")
        val reader = reader(provider, expected.size, block = 1024, kept = 8)
        val buffer = ByteArray(expected.size)
        assertEquals(expected.size, reader.readAt(0, buffer, 0, expected.size))
        assertArrayEquals(expected, buffer)
        assertEquals(listOf(0L, 3072L), provider.offsets)
        assertEquals(2, provider.attempts)
        assertEquals(expected.size.toLong(), reader.fetched)
        assertEquals(expected.size.toLong(), provider.bytesFetched)
        assertEquals(1, provider.maxLive)
        assertEquals("EOF closes the handle", 0, provider.live)
        reader.close()
        assertEquals(0, provider.live)
    }

    @Test fun prematureEofOnReusedStreamTransparentlyReopensAtExactOffset() {
        val expected = data(10_000)
        val provider = TestProvider(expected)
        provider.shortReadOnce[3 * 1024L] = 17
        val reader = reader(provider, expected.size, block = 1024, kept = 8)
        val buffer = ByteArray(expected.size)
        assertEquals(expected.size, reader.readAt(0, buffer, 0, expected.size))
        assertArrayEquals(expected, buffer)
        assertEquals(listOf(0L, 3072L), provider.offsets)
        assertEquals(2, provider.attempts)
        assertEquals(expected.size.toLong(), reader.fetched)
        assertEquals("stale partial read was discarded", (expected.size + 17).toLong(), provider.bytesFetched)
        assertEquals(1, provider.maxLive)
        assertEquals(0, provider.live)
        reader.close()
        assertEquals(0, provider.live)
    }

    @Test fun overBudgetBoundaryClosesTheActiveHandle() {
        val expected = data(10_000)
        val provider = TestProvider(expected)
        val reader = reader(provider, expected.size, block = 1024, budget = 2048)
        val buffer = ByteArray(1)
        assertEquals(1, reader.readAt(0, buffer, 0, 1))
        assertEquals(data(1)[0], buffer[0])
        assertEquals(1024L, reader.fetched)
        // Exactly fills the budget: allowed.
        assertEquals(1, reader.readAt(5000, buffer, 0, 1))
        assertEquals(expected[5000], buffer[0])
        assertEquals(2048L, reader.fetched)
        assertEquals(listOf(0L, 4096L), provider.offsets)
        assertEquals(1, provider.live)
        assertThrows(RangedBlocks.OverBudget::class.java) { reader.readAt(9000, buffer, 0, 1) }
        assertEquals(2048L, reader.fetched)
        assertEquals("over-budget closes the active handle", 0, provider.live)
        assertEquals(1, provider.maxLive)
        // A cached block is still served without opening anything.
        val cached = ByteArray(5)
        assertEquals(5, reader.readAt(0, cached, 0, 5))
        assertArrayEquals(expected.copyOfRange(0, 5), cached)
        assertEquals(0, provider.live)
        assertThrows(RangedBlocks.OverBudget::class.java) { reader.readAt(9500, buffer, 0, 1) }
        reader.close()
        assertEquals(0, provider.live)
    }

    @Test fun storageConflictOnOpenPropagatesWithoutLeaking() {
        val expected = data(10_000)
        val provider = TestProvider(expected)
        val reader = reader(provider, expected.size, block = 1024)
        val buffer = ByteArray(1)
        assertEquals(1, reader.readAt(0, buffer, 0, 1))
        assertEquals(1, provider.live)
        provider.failOpen[2048L] = StorageException(StorageError.CONFLICT, "changed")
        val error = assertThrows(StorageException::class.java) { reader.readAt(2100, buffer, 0, 1) }
        assertEquals(StorageError.CONFLICT, error.kind)
        assertEquals(0, provider.live)
        assertEquals(1, provider.maxLive)
        assertEquals(2, provider.attempts)
        assertEquals(1024L, reader.fetched)
        reader.close()
        assertEquals(0, provider.live)
    }

    @Test fun storageNetworkOnReusedStreamRetriesOnceThenPropagatesWithoutLeaking() {
        val expected = data(10_000)
        val provider = TestProvider(expected)
        val reader = reader(provider, expected.size, block = 1024)
        val buffer = ByteArray(1)
        assertEquals(1, reader.readAt(0, buffer, 0, 1))
        provider.readFailAlways[1024L] = StorageException(StorageError.NETWORK, "offline")
        val error = assertThrows(StorageException::class.java) { reader.readAt(1024, buffer, 0, 1) }
        assertEquals(StorageError.NETWORK, error.kind)
        assertEquals("one retry at the exact block offset", 2, provider.attempts)
        assertEquals(listOf(0L, 1024L), provider.offsets)
        assertEquals(0, provider.live)
        assertEquals(1, provider.maxLive)
        assertEquals(1024L, reader.fetched)
        reader.close()
        assertEquals(0, provider.live)
    }

    @Test fun storageNetworkOnFreshOpenPropagatesWithoutLeaking() {
        val expected = data(10_000)
        val provider = TestProvider(expected)
        provider.readFailAlways[0L] = StorageException(StorageError.NETWORK, "offline")
        val reader = reader(provider, expected.size, block = 1024)
        val error = assertThrows(StorageException::class.java) { reader.readAt(0, ByteArray(1), 0, 1) }
        assertEquals(StorageError.NETWORK, error.kind)
        assertEquals(1, provider.attempts)
        assertEquals(0, provider.live)
        assertEquals(1, provider.maxLive)
        assertEquals(0L, reader.fetched)
        reader.close()
        assertEquals(0, provider.live)
    }

    @Test fun rangedStreamSingleByteMultiByteSkipMarkResetMatchTheFile() {
        val expected = data(10_000)
        val provider = TestProvider(expected)
        val blocks = reader(provider, expected.size, block = 1024, kept = 8)
        val stream = RangedStream(blocks, expected.size.toLong())
        for (i in 0 until 10) assertEquals(expected[i].toInt() and 0xff, stream.read())
        val head = ByteArray(100 + 5)
        assertEquals(100, stream.read(head, 5, 100))
        assertArrayEquals(expected.copyOfRange(10, 110), head.copyOfRange(5, 105))
        stream.mark(0)
        val marked = ByteArray(50)
        assertEquals(50, stream.readNBytes(marked, 0, 50))
        assertArrayEquals(expected.copyOfRange(110, 160), marked)
        stream.reset()
        val again = ByteArray(50)
        assertEquals(50, stream.readNBytes(again, 0, 50))
        assertArrayEquals(marked, again)
        // Skip advances without fetching anything new.
        val opensBeforeSkip = provider.attempts
        assertEquals(5000L - 160L, stream.skip(5000L - 160L))
        assertEquals(opensBeforeSkip, provider.attempts)
        assertEquals(5000, stream.available())
        val rest = ByteArray(5000)
        assertEquals(5000, stream.readNBytes(rest, 0, 5000))
        assertArrayEquals(expected.copyOfRange(5000, 10_000), rest)
        assertEquals(-1, stream.read())
        assertEquals(-1, stream.read(ByteArray(4), 0, 4))
        assertEquals(0, stream.available())
        assertEquals(0, provider.live)
        stream.close()
        assertEquals(0, provider.live)
    }

    @Test fun rangedStreamSkipClampsAndNegativeSkipDoesNothing() {
        val expected = data(100)
        val provider = TestProvider(expected)
        val stream = RangedStream(reader(provider, expected.size, block = 64), expected.size.toLong())
        assertEquals(0L, stream.skip(-5))
        assertEquals(expected.size.toLong(), stream.skip(Long.MAX_VALUE))
        assertEquals(0, stream.available())
        assertEquals(-1, stream.read())
        stream.close()
        assertEquals(0, provider.live)
    }

    @Test fun rangedStreamCapturesNonBudgetFailureOnly() {
        val expected = data(10_000)
        val provider = TestProvider(expected)
        provider.failOpen[2048L] = StorageException(StorageError.NETWORK, "offline")
        val stream = RangedStream(reader(provider, expected.size, block = 1024, budget = 100_000), expected.size.toLong())
        assertEquals(expected[0].toInt() and 0xff, stream.read())
        stream.skip(2048L - 1L)
        val thrown = try { stream.read(); null } catch (e: Exception) { e }
        assertTrue(thrown is StorageException)
        assertSame(thrown, stream.failure)
        assertEquals(StorageError.NETWORK, (stream.failure as StorageException).kind)
        assertEquals(0, provider.live)
        stream.close()
        assertEquals(0, provider.live)
    }

    @Test fun rangedStreamDoesNotRememberOverBudgetAsFailure() {
        val expected = data(10_000)
        val provider = TestProvider(expected)
        val blocks = reader(provider, expected.size, block = 1024, budget = 1024)
        val stream = RangedStream(blocks, expected.size.toLong())
        val first = ByteArray(1024)
        assertEquals(1024, stream.readNBytes(first, 0, 1024))
        assertArrayEquals(expected.copyOfRange(0, 1024), first)
        val thrown = try { stream.read(); null } catch (e: Exception) { e }
        assertTrue(thrown is RangedBlocks.OverBudget)
        assertNull(stream.failure)
        assertEquals(1024L, blocks.fetched)
        assertEquals(0, provider.live)
        stream.close()
        assertEquals(0, provider.live)
    }

    private fun legacyHash(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    @Test fun thumbnailKeyMatchesLegacySha256HexAcrossInputs() {
        val entries = listOf(
            FileEntry(StorageLocation("nas", "media/clip.mp4"), "clip.mp4", false, 123456789L, 1_700_000_000_000L, "\"v1\""),
            FileEntry(StorageLocation("phone", "사진/강아지.jpg"), "강아지.jpg", false, 42L, null, null),
            FileEntry(StorageLocation("nas", "음악/노래.mp3"), "노래.mp3", false, null, 1L, "\"한글-etag\""),
            FileEntry(StorageLocation("webdav", ""), "", false, null, null, null),
            FileEntry(StorageLocation("nas", "a/b/c.bin"), "c.bin", false, 0L, 0L, "")
        )
        for (entry in entries) for (size in listOf(1, 320, 640)) {
            val value = "${entry.id}:${entry.size}:${entry.modified}:${entry.etag}:$size"
            val expected = legacyHash(value)
            val actual = MediaThumbnails.key(entry, size)
            assertEquals("value=$value", expected, actual)
            assertEquals(64, actual.length)
            assertTrue("lowercase hex: $actual", actual.all { it in '0'..'9' || it in 'a'..'f' })
        }
    }
}
