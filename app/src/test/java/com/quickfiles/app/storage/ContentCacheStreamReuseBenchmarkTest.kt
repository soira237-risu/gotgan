package com.quickfiles.app.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * Host benchmark for the sequential ranged-read path in [ContentCache.channel].
 * Measures how many remote openRead calls a 32 MiB sequential read and a mixed seek/read workload make.
 */
class ContentCacheStreamReuseBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()

    private data class Metrics(
        val label: String,
        val rttMs: Long,
        val openReads: Int,
        val bytesFetched: Long,
        val wallMs: Double,
        val liveHandles: Int,
        val maxLiveHandles: Int,
        val openOffsets: List<Long>,
    )

    @Test fun scenarioASequential32MiB() = runBlocking {
        val data = pattern(32 * 1024 * 1024)
        val expected = crc(data, 0, data.size)
        for (rtt in listOf(0L, 10L)) {
            val provider = BenchProvider(data, rtt)
            val cache = ContentCache(temp.newFolder()) { 64L * 1024 * 1024 }
            val buffer = ByteBuffer.allocate(64 * 1024)
            val crc = CRC32()
            val started = System.nanoTime()
            var read = 0L
            cache.channel(provider, provider.stat(StorageLocation("nas", "book.pdf"))).use { channel ->
                while (true) {
                    buffer.clear()
                    val n = channel.read(buffer)
                    if (n < 0) break
                    crc.update(buffer.array(), 0, n)
                    read += n
                }
            }
            val wallMs = (System.nanoTime() - started) / 1_000_000.0
            assertEquals(data.size.toLong(), read)
            assertEquals("byte parity at rtt=$rtt", expected, crc.value)
            assertEquals("no leaked handles at rtt=$rtt", 0, provider.liveHandles)
            report(Metrics("A-sequential-32MiB", rtt, provider.openOffsets.size, provider.totalBytesRead, wallMs, provider.liveHandles, provider.maxLiveHandles, provider.openOffsets))
        }
    }

    @Test fun scenarioBMixedSeekAndSequential() = runBlocking {
        val data = pattern(24 * 1024 * 1024)
        for (rtt in listOf(0L, 10L)) {
            val provider = BenchProvider(data, rtt)
            val cache = ContentCache(temp.newFolder()) { 64L * 1024 * 1024 }
            val buffer = ByteBuffer.allocate(64 * 1024)
            val crc = CRC32()
            val started = System.nanoTime()
            cache.channel(provider, provider.stat(StorageLocation("nas", "book.zip"))).use { channel ->
                readRange(channel, buffer, crc, 0L, 8 * 1024 * 1024)
                channel.position(16L * 1024 * 1024)
                readRange(channel, buffer, crc, 16L * 1024 * 1024, 8 * 1024 * 1024)
                channel.position(4L * 1024 * 1024)
                readRange(channel, buffer, crc, 4L * 1024 * 1024, 4 * 1024 * 1024)
            }
            val wallMs = (System.nanoTime() - started) / 1_000_000.0
            val expected = CRC32().apply {
                update(data, 0, 8 * 1024 * 1024)
                update(data, 16 * 1024 * 1024, 8 * 1024 * 1024)
                update(data, 4 * 1024 * 1024, 4 * 1024 * 1024)
            }.value
            assertEquals("byte parity at rtt=$rtt", expected, crc.value)
            assertEquals("no leaked handles at rtt=$rtt", 0, provider.liveHandles)
            report(Metrics("B-mixed-seek", rtt, provider.openOffsets.size, provider.totalBytesRead, wallMs, provider.liveHandles, provider.maxLiveHandles, provider.openOffsets))
        }
    }

    @Test fun scenarioCAdverseConditions() = runBlocking {
        val data = pattern(8 * 1024 * 1024)
        val expected = crc(data, 0, data.size)

        // Broken stream mid-transfer at block 5: transparent reopen recovers exact bytes.
        run {
            val provider = BenchProvider(data).apply { breakOnceAt = 5L * 1024 * 1024 + 100 }
            val cache = ContentCache(temp.newFolder()) { 32L * 1024 * 1024 }
            val buffer = ByteBuffer.allocate(64 * 1024)
            val crc = CRC32()
            val started = System.nanoTime()
            cache.channel(provider, provider.stat(StorageLocation("nas", "broken.zip"))).use { channel ->
                while (true) {
                    buffer.clear()
                    val n = channel.read(buffer)
                    if (n < 0) break
                    crc.update(buffer.array(), 0, n)
                }
            }
            val wallMs = (System.nanoTime() - started) / 1_000_000.0
            assertEquals("broken-stream parity", expected, crc.value)
            assertEquals("broken-stream handles", 0, provider.liveHandles)
            report(Metrics("C-broken-stream-block5", 0, provider.openOffsets.size, provider.totalBytesRead, wallMs, provider.liveHandles, provider.maxLiveHandles, provider.openOffsets))
        }

        // UNSUPPORTED range: falls back to full() and still delivers exact bytes.
        run {
            val provider = BenchProvider(data).apply { noRange = true }
            val cache = ContentCache(temp.newFolder()) { 32L * 1024 * 1024 }
            cache.channel(provider, provider.stat(StorageLocation("nas", "norange.zip"))).use { channel ->
                channel.position(2L * 1024 * 1024 + 123)
                val out = ByteBuffer.allocate(1024)
                val n = channel.read(out)
                assertEquals(1024, n)
                assertArrayEquals(data.copyOfRange(2 * 1024 * 1024 + 123, 2 * 1024 * 1024 + 123 + 1024), out.array())
            }
            assertEquals("unsupported handles", 0, provider.liveHandles)
            report(Metrics("C-unsupported", 0, provider.openOffsets.size, provider.totalBytesRead, 0.0, provider.liveHandles, provider.maxLiveHandles, provider.openOffsets))
        }

        // CONFLICT propagates when the server version changes.
        run {
            val provider = BenchProvider(data)
            val cache = ContentCache(temp.newFolder()) { 32L * 1024 * 1024 }
            var kind: StorageError? = null
            cache.channel(provider, provider.stat(StorageLocation("nas", "conflict.zip"))).use { channel ->
                channel.position(0)
                val first = ByteBuffer.allocate(1024)
                assertEquals(1024, channel.read(first))
                provider.version++
                channel.position(5L * 1024 * 1024)
                try {
                    channel.read(ByteBuffer.allocate(1024))
                } catch (e: StorageException) {
                    kind = e.kind
                }
            }
            assertEquals(StorageError.CONFLICT, kind)
            assertEquals("conflict handles", 0, provider.liveHandles)
            report(Metrics("C-conflict", 0, provider.openOffsets.size, provider.totalBytesRead, 0.0, provider.liveHandles, provider.maxLiveHandles, provider.openOffsets))
        }

        // channel.close() releases the open remote handle with zero leaks.
        run {
            val provider = BenchProvider(data)
            val cache = ContentCache(temp.newFolder()) { 32L * 1024 * 1024 }
            cache.channel(provider, provider.stat(StorageLocation("nas", "close.zip"))).use { channel ->
                val buffer = ByteBuffer.allocate(4096)
                assertEquals(4096, channel.read(buffer))
            }
            assertEquals("close handles", 0, provider.liveHandles)
            assertTrue("never more than one live handle", provider.maxLiveHandles <= 1)
            report(Metrics("C-close", 0, provider.openOffsets.size, provider.totalBytesRead, 0.0, provider.liveHandles, provider.maxLiveHandles, provider.openOffsets))
        }
    }

    private fun readRange(channel: java.nio.channels.SeekableByteChannel, buffer: ByteBuffer, crc: CRC32, start: Long, count: Long) {
        channel.position(start)
        var remaining = count
        while (remaining > 0) {
            buffer.clear()
            buffer.limit(minOf(buffer.capacity().toLong(), remaining).toInt())
            val n = channel.read(buffer)
            if (n < 0) error("unexpected EOF at ${start + count - remaining}")
            crc.update(buffer.array(), 0, n)
            remaining -= n
        }
    }

    private fun report(m: Metrics) {
        val offsets = if (m.openOffsets.size <= 10) m.openOffsets.toString() else "${m.openOffsets.take(8)}...(${m.openOffsets.size})"
        println("BENCH|${m.label}|rtt=${m.rttMs}ms|openRead=${m.openReads}|bytes=${m.bytesFetched}|wall=%.3fms|live=${m.liveHandles}|maxLive=${m.maxLiveHandles}|offsets=$offsets".format(m.wallMs))
    }

    private fun pattern(size: Int) = ByteArray(size) { ((it * 31 + (it ushr 8) + 7) and 0xff).toByte() }
    private fun crc(data: ByteArray, offset: Int, length: Int) = CRC32().apply { update(data, offset, length) }.value

    private class BenchProvider(
        val bytes: ByteArray,
        val latencyMs: Long = 0,
        var noRange: Boolean = false,
    ) : StorageProvider {
        var version = 1L
        val openOffsets = mutableListOf<Long>()
        var totalBytesRead = 0L
        var liveHandles = 0
        var maxLiveHandles = 0
        /** Absolute file offset where the next read throws NETWORK once (mid-transfer break). */
        var breakOnceAt: Long? = null
        /** Absolute file offset where the next stream returns premature EOF once. */
        var truncateOnceAt: Long? = null

        private fun statValue(location: StorageLocation) = FileEntry(location, location.path.substringAfterLast('/'), false, bytes.size.toLong(), version, "\"$version\"")

        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation) = statValue(location)
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)

        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            spinDelay(latencyMs)
            if (expected != null && !expected.matches(statValue(location).revision)) throw StorageException(StorageError.CONFLICT, "changed")
            if (noRange && offset > 0) throw StorageException(StorageError.UNSUPPORTED, "no range")
            synchronized(this) {
                openOffsets += offset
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
                    synchronized(this@BenchProvider) {
                        val broken = breakOnceAt
                        if (broken != null && absolute < broken && absolute + len > broken) {
                            breakOnceAt = null
                            throw StorageException(StorageError.NETWORK, "broken mid-transfer stream")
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
                        synchronized(this@BenchProvider) { totalBytesRead += n }
                    }
                    return n
                }

                override fun close() {
                    if (!closed) {
                        closed = true
                        inner.close()
                        synchronized(this@BenchProvider) { liveHandles-- }
                    }
                }
            }
            return ReadHandle(stream, bytes.size - offset)
        }
    }
}

private fun spinDelay(ms: Long) {
    if (ms <= 0) return
    val end = System.nanoTime() + ms * 1_000_000L
    while (System.nanoTime() < end) Thread.onSpinWait()
}
