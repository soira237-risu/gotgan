package com.quickfiles.app.playback

import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.HostKeys
import com.quickfiles.app.storage.ReadHandle
import com.quickfiles.app.storage.Revision
import com.quickfiles.app.storage.SftpProvider
import com.quickfiles.app.storage.StorageCapabilities
import com.quickfiles.app.storage.StorageException
import com.quickfiles.app.storage.StorageLocation
import com.quickfiles.app.storage.StorageProvider
import com.quickfiles.app.storage.UnverifiedHostKeyException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.FileHandle
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Measures the real playback read path: a provider's ranged [ReadHandle], the read buffering applied by
 * [StorageDataSource.open], and [M2tsReader] stripping 4-byte TP_extra_headers in 4-byte + 188-byte pieces.
 */
class PlaybackReadBufferBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()
    private val servers = mutableListOf<SshServer>()

    @After fun stop() { servers.forEach { it.stop(true) } }

    private class MemoryKeys : HostKeys {
        val keys = HashMap<String, String>()
        override suspend fun known(host: String) = keys[host]
        override suspend fun trust(host: String, key: String) { keys.putIfAbsent(host, key) }
    }

    private class ReadCounters {
        val reads = AtomicInteger()
        val bytes = AtomicLong()
        val maxRequest = AtomicInteger()
        val closes = AtomicInteger()
        fun reset() { reads.set(0); bytes.set(0); maxRequest.set(0); closes.set(0) }
        fun snapshot() = "reads=${reads.get()} bytes=${bytes.get()} maxRequest=${maxRequest.get()}"
    }

    /** Sits directly below the playback buffer, so its counts are the underlying InputStream.read calls. */
    private class CountingInputStream(
        private val inner: InputStream,
        private val counters: ReadCounters,
        private val delayMs: Long = 0,
    ) : InputStream() {
        @Volatile private var closed = false
        override fun read(): Int {
            counters.reads.incrementAndGet()
            counters.maxRequest.accumulateAndGet(1, ::maxOf)
            if (delayMs > 0) Thread.sleep(delayMs)
            return inner.read().also { if (it >= 0) counters.bytes.addAndGet(1) }
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            counters.reads.incrementAndGet()
            counters.maxRequest.accumulateAndGet(len, ::maxOf)
            if (delayMs > 0) Thread.sleep(delayMs)
            return inner.read(b, off, len).also { if (it > 0) counters.bytes.addAndGet(it.toLong()) }
        }
        override fun close() {
            if (closed) return
            closed = true
            counters.closes.incrementAndGet()
            inner.close()
        }
    }

    private class CountingProvider(
        private val delegate: StorageProvider,
        val counters: ReadCounters = ReadCounters(),
    ) : StorageProvider {
        override val capabilities get() = delegate.capabilities
        override suspend fun list(location: StorageLocation) = delegate.list(location)
        override suspend fun stat(location: StorageLocation) = delegate.stat(location)
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            val raw = delegate.openRead(location, offset, expected)
            return ReadHandle(CountingInputStream(raw.stream, counters), raw.length) { raw.close() }
        }
    }

    /** Counts SFTP READ requests on the server; a sleep in reading() adds one network round-trip per request. */
    private class SftpReadEvents : SftpEventListener {
        val requests = AtomicInteger()
        val bytes = AtomicLong()
        val closedHandles = AtomicInteger()
        @Volatile var delayMs: Long = 0
        fun reset() { requests.set(0); bytes.set(0); closedHandles.set(0) }
        override fun reading(session: org.apache.sshd.server.session.ServerSession, remoteHandle: String, localHandle: FileHandle, offset: Long, data: ByteArray, dataOffset: Int, dataLen: Int) {
            requests.incrementAndGet()
            val d = delayMs
            if (d > 0) Thread.sleep(d)
        }
        override fun read(session: org.apache.sshd.server.session.ServerSession, remoteHandle: String, localHandle: FileHandle, offset: Long, data: ByteArray, dataOffset: Int, dataLen: Int, readLen: Int, thrown: Throwable?) {
            if (readLen > 0) bytes.addAndGet(readLen.toLong())
        }
        override fun closed(session: org.apache.sshd.server.session.ServerSession, remoteHandle: String, handle: org.apache.sshd.sftp.server.Handle, thrown: Throwable?) {
            closedHandles.incrementAndGet()
        }
    }

    private fun sftpServer(root: File, keyFile: File, events: SftpReadEvents): SshServer = SshServer.setUpDefaultServer().apply {
        port = 0; host = "127.0.0.1"
        keyPairProvider = SimpleGeneratorHostKeyProvider(keyFile.toPath()).apply { algorithm = "EC" }
        setPasswordAuthenticator { user, password, _ -> user == "dj" && password == "secret" }
        fileSystemFactory = VirtualFileSystemFactory(root.toPath())
        subsystemFactories = listOf(SftpSubsystemFactory().apply { addSftpEventListener(events) })
        start()
    }.also { servers += it }

    private suspend fun firstConnect(sftp: SftpProvider, keys: MemoryKeys) {
        val unverified = runCatching { sftp.list(StorageLocation("nas")) }.exceptionOrNull()
        assertTrue("expected unverified host key, got $unverified", unverified is UnverifiedHostKeyException)
        unverified as UnverifiedHostKeyException
        keys.trust(unverified.host, unverified.key)
    }

    /** 1 MiB BDAV stream: every 192-byte packet is a 4-byte TP_extra_header followed by 188 payload bytes. */
    private fun m2tsFixture(packets: Int = 5461): Pair<ByteArray, ByteArray> {
        val physical = ByteArray(packets * M2tsLayout.PACKET)
        val stripped = ByteArray(packets * M2tsLayout.PAYLOAD)
        for (p in 0 until packets) {
            val base = p * M2tsLayout.PACKET
            physical[base] = (p and 0xff).toByte()
            physical[base + 1] = (p ushr 8).toByte()
            physical[base + 2] = 0x11
            physical[base + 3] = 0x22
            physical[base + 4] = 0x47
            for (i in 1 until M2tsLayout.PAYLOAD) physical[base + 4 + i] = (p * 31 + i * 7 + 13).toByte()
            physical.copyInto(stripped, p * M2tsLayout.PAYLOAD, base + 4, base + M2tsLayout.PACKET)
        }
        assertEquals(M2tsLayout.Kind.M2TS, M2tsLayout.detect(physical, physical.size))
        return physical to stripped
    }

    private class Opened(val stream: InputStream, val length: Long?, private val closer: () -> Unit) : Closeable {
        override fun close() = closer()
    }

    /** Uses the production wrapping and close path from StorageDataSource.open. */
    private fun openPlaybackStream(raw: ReadHandle, maxBytes: Long): Opened {
        val handle = BufferedReadHandle(raw, maxBytes)
        return Opened(handle.stream, handle.length) { handle.close() }
    }

    @Test fun bufferSizeCapsBoundedProbesAndDefaultsTo256K() {
        assertEquals(256 * 1024, BufferedReadHandle.bufferSize(-1L))
        assertEquals(1, BufferedReadHandle.bufferSize(0L))
        assertEquals(576, BufferedReadHandle.bufferSize(576L))
        assertEquals(4096, BufferedReadHandle.bufferSize(4096L))
        assertEquals(256 * 1024, BufferedReadHandle.bufferSize(256L * 1024))
        assertEquals(256 * 1024, BufferedReadHandle.bufferSize(256L * 1024 + 1))
        assertEquals(256 * 1024, BufferedReadHandle.bufferSize(Long.MAX_VALUE))
    }

    private fun readM2ts(stream: InputStream, start: Long, logicalLength: Long, chunk: Int = 4096): ByteArray {
        val reader = M2tsReader(start, logicalLength) { buffer, offset, length -> stream.read(buffer, offset, length) }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(chunk)
        while (true) {
            val n = reader.read(buffer, 0, buffer.size)
            if (n < 0) break
            if (n > 0) out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun readPlain(stream: InputStream, chunk: Int = 4096): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(chunk)
        while (true) {
            val n = stream.read(buffer, 0, buffer.size)
            if (n < 0) break
            if (n > 0) out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    @Test fun sftpM2tsBenchmark() = runBlocking {
        val (m2ts, stripped) = m2tsFixture()
        val root = temp.newFolder("sftp-m2ts")
        File(root, "movie.m2ts").writeBytes(m2ts)
        val events = SftpReadEvents()
        val server = sftpServer(root, File(temp.root, "m2ts.key"), events)
        val keys = MemoryKeys()
        val sftp = SftpProvider("nas", "sftp://127.0.0.1:${server.port}/", "dj", "secret", keys)
        try {
            firstConnect(sftp, keys)
            val location = StorageLocation("nas", "movie.m2ts")
            val physicalStart = M2tsLayout.physical(0)
            for (rtt in listOf(0L, 2L)) {
                events.reset(); events.delayMs = rtt
                val counters = ReadCounters()
                val provider = CountingProvider(sftp, counters)
                val started = System.nanoTime()
                val raw = RemoteOpener().open(provider, location, physicalStart)
                val opened = openPlaybackStream(raw, raw.length ?: -1L)
                val openedAt = System.nanoTime()
                val out = readM2ts(opened.stream, 0, stripped.size.toLong())
                val readAt = System.nanoTime()
                opened.close()
                val closedAt = System.nanoTime()
                assertArrayEquals(stripped, out)
                assertTrue("buffered client reads expected, got ${counters.reads.get()}", counters.reads.get() <= 64)
                assertEquals(1_048_508L, counters.bytes.get())
                println("BENCH sftp-m2ts rtt=${rtt}ms client(${counters.snapshot()}) server(readRequests=${events.requests.get()} bytes=${events.bytes.get()}) openMs=${(openedAt-started)/1_000_000} readMs=${(readAt-openedAt)/1_000_000} closeMs=${(closedAt-readAt)/1_000_000} totalMs=${(closedAt-started)/1_000_000}")
            }
        } finally { sftp.close() }
    }

    @Test fun sftpPlain4kExtractorReadsBenchmark() = runBlocking {
        val bytes = ByteArray(1024 * 1024) { (it * 13 + 7).toByte() }
        val root = temp.newFolder("sftp-plain")
        File(root, "movie.mp4").writeBytes(bytes)
        val events = SftpReadEvents()
        val server = sftpServer(root, File(temp.root, "plain.key"), events)
        val keys = MemoryKeys()
        val sftp = SftpProvider("nas", "sftp://127.0.0.1:${server.port}/", "dj", "secret", keys)
        try {
            firstConnect(sftp, keys)
            val location = StorageLocation("nas", "movie.mp4")
            for (rtt in listOf(0L, 2L)) {
                events.reset(); events.delayMs = rtt
                val counters = ReadCounters()
                val provider = CountingProvider(sftp, counters)
                val started = System.nanoTime()
                val raw = RemoteOpener().open(provider, location, 0)
                val opened = openPlaybackStream(raw, raw.length ?: -1L)
                val openedAt = System.nanoTime()
                val out = readPlain(opened.stream, 4096)
                val readAt = System.nanoTime()
                opened.close()
                val closedAt = System.nanoTime()
                assertArrayEquals(bytes, out)
                assertTrue("buffered client reads expected, got ${counters.reads.get()}", counters.reads.get() <= 64)
                assertEquals(1_048_576L, counters.bytes.get())
                println("BENCH sftp-plain-4k rtt=${rtt}ms client(${counters.snapshot()}) server(readRequests=${events.requests.get()} bytes=${events.bytes.get()}) openMs=${(openedAt-started)/1_000_000} readMs=${(readAt-openedAt)/1_000_000} closeMs=${(closedAt-readAt)/1_000_000} totalMs=${(closedAt-started)/1_000_000}")
            }
        } finally { sftp.close() }
    }

    private class FixtureProvider(
        private val bytes: ByteArray,
        private val delayMs: Long = 0,
        private val failAfter: Long? = null,
    ) : StorageProvider {
        val counters = ReadCounters()
        val opens = AtomicInteger()
        val liveHandles = AtomicInteger()
        val cleanups = AtomicInteger()
        val streamClosed = AtomicInteger()
        override val capabilities = StorageCapabilities(rangedRead = true)
        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation) = FileEntry(location, location.path.substringAfterLast('/'), false, bytes.size.toLong(), 1L, etag = "\"v1\"")
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            opens.incrementAndGet()
            if (offset < 0 || offset > bytes.size) throw StorageException(com.quickfiles.app.storage.StorageError.INVALID_RESPONSE, "bad offset")
            val base = ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
            val inner: InputStream = if (failAfter == null) base else object : InputStream() {
                private var emitted = 0L
                override fun read(): Int {
                    if (emitted >= failAfter) throw IOException("connection reset")
                    val value = base.read()
                    if (value >= 0) emitted++
                    return value
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (len == 0) return 0
                    if (emitted >= failAfter) throw IOException("connection reset")
                    val capped = minOf(len.toLong(), failAfter - emitted).toInt()
                    val n = base.read(b, off, capped)
                    if (n > 0) emitted += n
                    return n
                }
                override fun close() { streamClosed.incrementAndGet(); base.close() }
            }
            val counting = CountingInputStream(inner, counters, delayMs)
            liveHandles.incrementAndGet()
            return ReadHandle(counting, bytes.size - offset) {
                liveHandles.decrementAndGet()
                cleanups.incrementAndGet()
            }
        }
    }

    private fun latencyBenchmark(delay: Long) = runBlocking {
        val (m2ts, stripped) = m2tsFixture()
        val location = StorageLocation("nas", "movie.m2ts")
        val physicalStart = M2tsLayout.physical(0)
        val provider = FixtureProvider(m2ts, delayMs = delay)
        val started = System.nanoTime()
        val raw = RemoteOpener().open(provider, location, physicalStart)
        val opened = openPlaybackStream(raw, raw.length ?: -1L)
        val openedAt = System.nanoTime()
        val out = readM2ts(opened.stream, 0, stripped.size.toLong())
        val readAt = System.nanoTime()
        opened.close()
        val closedAt = System.nanoTime()
        assertArrayEquals(stripped, out)
        assertEquals(0, provider.liveHandles.get())
        assertTrue("buffered client reads expected, got ${provider.counters.reads.get()}", provider.counters.reads.get() <= 8)
        assertEquals(262_144, provider.counters.maxRequest.get())
        assertEquals(1_048_508L, provider.counters.bytes.get())
        println("BENCH latency-m2ts rtt=${delay}ms client(${provider.counters.snapshot()}) cleanups=${provider.cleanups.get()} openMs=${(openedAt-started)/1_000_000} readMs=${(readAt-openedAt)/1_000_000} closeMs=${(closedAt-readAt)/1_000_000} totalMs=${(closedAt-started)/1_000_000}")
    }

    @Test fun latencyInjectedM2tsBenchmark() = latencyBenchmark(0L)

    @Test(timeout = 10_000) fun slowNetworkM2tsBenchmark() = latencyBenchmark(10L)

    @Test fun adverseMidStreamDisconnectPropagatesAndReleasesHandle() {
        runBlocking {
            withTimeout(5_000) {
                val (m2ts, _) = m2tsFixture()
                val location = StorageLocation("nas", "movie.m2ts")
                val physicalStart = M2tsLayout.physical(0)
                // More than one 256 KiB fill, so the failure happens after the playback stream has served data.
                val provider = FixtureProvider(m2ts, failAfter = 300_000)
                val raw = RemoteOpener().open(provider, location, physicalStart)
                val opened = openPlaybackStream(raw, raw.length ?: -1L)
                val buffer = ByteArray(4096)
                val reader = M2tsReader(0, -1L) { b, o, l -> opened.stream.read(b, o, l) }
                var produced = 0
                var failure: Throwable? = null
                try {
                    while (true) {
                        val n = reader.read(buffer, 0, buffer.size)
                        if (n < 0) break
                        if (n > 0) produced += n
                    }
                } catch (e: IOException) {
                    failure = e
                }
                assertTrue("expected mid-stream IOException, produced=$produced", failure != null)
                assertTrue("should fail after serving earlier bytes", produced > 0)
                assertTrue("expected connection error text, got ${failure?.message}", failure?.message.orEmpty().contains("connection reset"))
                opened.close()
                assertEquals("handle cleanup must run on close after failure", 0, provider.liveHandles.get())
                assertTrue("underlying stream must be closed", provider.counters.closes.get() >= 1)
                assertTrue("underlying stream close must be invoked", provider.streamClosed.get() >= 1)
                assertTrue("read handle cleanup must run", provider.cleanups.get() >= 1)
                println("ADVERSE disconnect produced=$produced failedAfterUnderlyingBytes=${provider.counters.bytes.get()} closes=${provider.counters.closes.get()} live=${provider.liveHandles.get()}")
            }
        }
    }

    @Test fun adverseSeeksAndBoundedRangesDoNotOverRead() {
        runBlocking {
            withTimeout(10_000) {
                val (m2ts, stripped) = m2tsFixture()
                val location = StorageLocation("nas", "movie.m2ts")
                val provider = FixtureProvider(m2ts)
                val opener = RemoteOpener()

                // Small bounded probes (e.g. M2tsDataSource.kind's 576-byte probe) must not pull a full 256 KiB.
                for (probeBytes in listOf(576L, 4096L)) {
                    provider.counters.reset()
                    val raw = opener.open(provider, location, 0)
                    val opened = openPlaybackStream(raw, probeBytes)
                    val out = ByteArray(probeBytes.toInt())
                    var filled = 0
                    while (filled < out.size) {
                        val n = opened.stream.read(out, filled, out.size - filled)
                        if (n < 0) break
                        filled += n
                    }
                    opened.close()
                    assertArrayEquals(m2ts.copyOf(probeBytes.toInt()), out)
                    assertEquals("probe=$probeBytes over-read ${provider.counters.bytes.get()}", probeBytes, provider.counters.bytes.get())
                    assertTrue("probe=$probeBytes asked for ${provider.counters.maxRequest.get()} in one read", provider.counters.maxRequest.get() <= probeBytes.toInt())
                    assertEquals(0, provider.liveHandles.get())
                    println("BOUNDED probe=$probeBytes client(${provider.counters.snapshot()})")
                }

                // Bounded logical M2TS ranges, opened the way M2tsDataSource opens them at a seek target.
                for (startLogical in listOf(0L, 188L, 1000L, 500_000L)) {
                    val logicalLen = minOf(4096L, stripped.size - startLogical)
                    val physicalStart = M2tsLayout.physical(startLogical)
                    val physicalLen = M2tsLayout.physicalLength(startLogical, logicalLen)
                    provider.counters.reset()
                    val raw = opener.open(provider, location, physicalStart)
                    val opened = openPlaybackStream(raw, physicalLen)
                    val out = readM2ts(opened.stream, startLogical, logicalLen)
                    opened.close()
                    assertArrayEquals(stripped.copyOfRange(startLogical.toInt(), (startLogical + logicalLen).toInt()), out)
                    assertEquals("bounded range fetched ${provider.counters.bytes.get()} != physicalLen=$physicalLen", physicalLen, provider.counters.bytes.get())
                    assertTrue("bounded range max request ${provider.counters.maxRequest.get()} > physicalLen=$physicalLen", provider.counters.maxRequest.get() <= physicalLen.toInt())
                    assertEquals(0, provider.liveHandles.get())
                }

                // Frequent seeks: close + reopen at new offsets must not leak handles and must return exact bytes.
                val seeks = (0 until 25).map { (it * 37_321L) % (stripped.size - 400) }
                provider.opens.set(0)
                for (startLogical in seeks) {
                    val logicalLen = 376L
                    val physicalStart = M2tsLayout.physical(startLogical)
                    val physicalLen = M2tsLayout.physicalLength(startLogical, logicalLen)
                    val raw = opener.open(provider, location, physicalStart)
                    val opened = openPlaybackStream(raw, physicalLen)
                    val out = readM2ts(opened.stream, startLogical, logicalLen)
                    opened.close()
                    assertArrayEquals(stripped.copyOfRange(startLogical.toInt(), (startLogical + logicalLen).toInt()), out)
                    assertEquals("leaked handle after seek to $startLogical", 0, provider.liveHandles.get())
                }
                assertEquals(seeks.size, provider.opens.get())
                println("SEEKS opens=${provider.opens.get()} live=${provider.liveHandles.get()} cleanups=${provider.cleanups.get()}")
            }
        }
    }
}
