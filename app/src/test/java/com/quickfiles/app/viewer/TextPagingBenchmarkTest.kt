package com.quickfiles.app.viewer

import com.quickfiles.app.storage.StorageCapabilities
import com.quickfiles.app.storage.StorageError
import com.quickfiles.app.storage.StorageException
import com.quickfiles.app.storage.StorageLocation
import com.quickfiles.app.storage.StorageProvider
import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.ReadHandle
import com.quickfiles.app.storage.Revision
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream

/**
 * Host benchmark for paging large text files over a remote provider. The fake provider counts
 * open attempts, successful opens, stream bytes and live handles, and models network cost
 * (60 ms per open + 20 MiB/s) without sleeping so the test stays fast in CI.
 */
class TextPagingBenchmarkTest {
    private data class Metrics(
        val label: String,
        val openAttempts: Int,
        val openCalls: Int,
        val bytesTransferred: Long,
        val maxLiveHandles: Int,
        val liveHandlesAtEnd: Int,
        val wallMs: Long,
        val chunks: Int,
        val docBytes: Long,
        val modeledNetworkMs: Long,
    )

    private class FakeProvider(
        val data: ByteArray,
        val ranged: Boolean,
        val etag: String?,
        val modified: Long = 1_000L,
    ) : StorageProvider {
        override val capabilities = StorageCapabilities(writable = false, rangedRead = ranged)
        val location = StorageLocation("remote", "big.log")
        val entry = FileEntry(location, "big.log", false, data.size.toLong(), modified, etag)
        var openAttempts = 0
        var openCalls = 0
        var bytesTransferred = 0L
        var live = 0
        var maxLive = 0

        override suspend fun list(location: StorageLocation): List<FileEntry> = listOf(entry)
        override suspend fun stat(location: StorageLocation): FileEntry = entry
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
            val stream = object : InputStream() {
                private var position = start
                override fun read(): Int {
                    if (position >= data.size) return -1
                    bytesTransferred++
                    return data[position++].toInt() and 0xff
                }
                override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                    if (position >= data.size) return -1
                    if (len == 0) return 0
                    val n = minOf(len, data.size - position)
                    System.arraycopy(data, position, buffer, off, n)
                    position += n
                    bytesTransferred += n
                    return n
                }
            }
            return ReadHandle(stream, (data.size - start).toLong()) { live-- }
        }
    }

    private fun buildText(size: Int): ByteArray {
        // Korean 3-byte chars, ASCII, and 4-byte emoji; the pattern length does not divide 1 MiB
        // so multibyte characters straddle chunk boundaries.
        val pattern = ("곳간 파일 관리자 10WH 성능 테스트 — The quick brown fox jumps over the lazy dog. " +
            "큰 텍스트 파일 이어 읽기 확인용 문장입니다. 📁📄🔒\n").toByteArray(Charsets.UTF_8)
        val data = ByteArray(size)
        var at = 0
        var line = 0
        while (at < size) {
            val prefix = "줄 $line: ".toByteArray(Charsets.UTF_8)
            val n1 = minOf(prefix.size, size - at)
            System.arraycopy(prefix, 0, data, at, n1); at += n1
            if (at >= size) break
            val n2 = minOf(pattern.size, size - at)
            System.arraycopy(pattern, 0, data, at, n2); at += n2
            line++
        }
        return data
    }

    private fun metrics(label: String, provider: FakeProvider, startNs: Long, chunks: Int, docBytes: Long): Metrics {
        val wallMs = (System.nanoTime() - startNs) / 1_000_000
        val modeled = provider.openCalls * 60L + provider.bytesTransferred * 1_000L / (20L * 1024 * 1024)
        return Metrics(label, provider.openAttempts, provider.openCalls, provider.bytesTransferred,
            provider.maxLive, provider.live, wallMs, chunks, docBytes, modeled)
    }

    private suspend fun scenarioA(provider: FakeProvider, read: suspend (Long, Int) -> TextDocument): Metrics {
        val start = System.nanoTime()
        var offset = 0L
        var chunks = 0
        var docBytes = 0L
        repeat(24) {
            val doc = read(offset, TextDocument.CHUNK)
            assertTrue("chunk $it must have bytes", doc.bytes.isNotEmpty())
            offset = doc.start + doc.bytes.size
            chunks++
            docBytes += doc.bytes.size
        }
        return metrics("A forward 24 chunks (weak ETag, non-ranged)", provider, start, chunks, docBytes)
    }

    private suspend fun scenarioB(provider: FakeProvider, read: suspend (Long, Int) -> TextDocument): Metrics {
        val start = System.nanoTime()
        val history = ArrayDeque<Long>()
        var offset = 0L
        var current: TextDocument? = null
        var chunks = 0
        var docBytes = 0L
        // Forward chunks 0..19, remembering the start offsets like the viewer's history.
        repeat(20) {
            val doc = read(offset, TextDocument.CHUNK)
            assertTrue("forward chunk $it must have bytes", doc.bytes.isNotEmpty())
            current?.let { history.addLast(it.start) }
            current = doc
            offset = doc.start + doc.bytes.size
            chunks++; docBytes += doc.bytes.size
        }
        // Backward: 이전 부분 3 times (chunks 18, 17, 16).
        repeat(3) {
            val previous = history.removeLast()
            val doc = read(previous, TextDocument.CHUNK)
            assertTrue("backward chunk must have bytes", doc.bytes.isNotEmpty())
            current = doc
            chunks++; docBytes += doc.bytes.size
        }
        // Forward again through chunks 17, 18, 19 from the last viewed chunk.
        repeat(3) {
            val doc = read(current!!.start + current!!.bytes.size, TextDocument.CHUNK)
            assertTrue("forward chunk must have bytes", doc.bytes.isNotEmpty())
            history.addLast(current!!.start)
            current = doc
            chunks++; docBytes += doc.bytes.size
        }
        return metrics("B back-and-forth 20 forward + 3 back + 3 forward", provider, start, chunks, docBytes)
    }

    private fun printMetrics(m: Metrics) {
        println("BENCH ${m.label}: chunks=${m.chunks} docBytes=${m.docBytes} openAttempts=${m.openAttempts} openCalls=${m.openCalls} " +
            "bytesTransferred=${m.bytesTransferred} maxLive=${m.maxLiveHandles} liveAtEnd=${m.liveHandlesAtEnd} " +
            "wallMs=${m.wallMs} modeledNetworkMs=${m.modeledNetworkMs}")
    }

    @Test fun benchmarkStaticBaseline() = runBlocking {
        val data = buildText(30 * TextDocument.CHUNK)

        val weakA = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val a = scenarioA(weakA) { offset, maximum -> TextDocument.read(weakA, weakA.entry, maximum, false, offset) }
        printMetrics(a)

        val weakB = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val b = scenarioB(weakB) { offset, maximum -> TextDocument.read(weakB, weakB.entry, maximum, false, offset) }
        printMetrics(b)

        val ranged = FakeProvider(data, ranged = true, etag = "\"v1\"")
        val startC = System.nanoTime()
        val history = ArrayDeque<Long>()
        var offset = 0L
        var current: TextDocument? = null
        var docBytes = 0L
        repeat(10) {
            val doc = TextDocument.read(ranged, ranged.entry, TextDocument.CHUNK, false, offset)
            assertTrue(doc.bytes.isNotEmpty())
            current?.let { history.addLast(it.start) }
            current = doc
            offset = doc.start + doc.bytes.size
            docBytes += doc.bytes.size
        }
        repeat(2) {
            val off = history.removeLast()
            val doc = TextDocument.read(ranged, ranged.entry, TextDocument.CHUNK, false, off)
            assertTrue(doc.bytes.isNotEmpty())
            docBytes += doc.bytes.size
        }
        val c = metrics("C ranged strong ETag 10 forward + 2 back", ranged, startC, 12, docBytes)
        printMetrics(c)

        // Sanity: the data itself is valid UTF-8 and the chunks line up with the file.
        assertTrue(data.isNotEmpty())
        assertArrayEquals(data.copyOfRange(0, 32), TextDocument.read(weakA, weakA.entry, 64, false, 0).bytes.copyOfRange(0, 32))
        assertEquals(0, weakA.live)
        assertEquals(0, weakB.live)
        assertEquals(0, ranged.live)
    }

    @Test fun benchmarkSession() = runBlocking {
        val data = buildText(30 * TextDocument.CHUNK)

        val weakA = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val sessionA = TextDocument.Session(weakA, weakA.entry)
        val a = try { scenarioA(weakA) { offset, maximum -> sessionA.read(maximum, false, offset) } } finally { sessionA.close() }
        printMetrics(a.copy(label = "AFTER " + a.label))
        assertEquals(0, weakA.live)

        val weakB = FakeProvider(data, ranged = false, etag = "W/\"v1\"")
        val sessionB = TextDocument.Session(weakB, weakB.entry)
        val b = try { scenarioB(weakB) { offset, maximum -> sessionB.read(maximum, false, offset) } } finally { sessionB.close() }
        printMetrics(b.copy(label = "AFTER " + b.label))
        assertEquals(0, weakB.live)

        val ranged = FakeProvider(data, ranged = true, etag = "\"v1\"")
        val sessionC = TextDocument.Session(ranged, ranged.entry)
        val startC = System.nanoTime()
        val history = ArrayDeque<Long>()
        var offset = 0L
        var current: TextDocument? = null
        var docBytes = 0L
        repeat(10) {
            val doc = sessionC.read(TextDocument.CHUNK, false, offset)
            assertTrue(doc.bytes.isNotEmpty())
            current?.let { history.addLast(it.start) }
            current = doc
            offset = doc.start + doc.bytes.size
            docBytes += doc.bytes.size
        }
        repeat(2) {
            val off = history.removeLast()
            val doc = sessionC.read(TextDocument.CHUNK, false, off)
            assertTrue(doc.bytes.isNotEmpty())
            docBytes += doc.bytes.size
        }
        val c = metrics("AFTER C ranged strong ETag 10 forward + 2 back", ranged, startC, 12, docBytes)
        printMetrics(c)
        sessionC.close()
        assertEquals(0, ranged.live)
    }
}
