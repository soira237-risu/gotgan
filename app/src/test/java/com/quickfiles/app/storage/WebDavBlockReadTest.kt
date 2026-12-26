package com.quickfiles.app.storage

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ServerSocketFactory

/**
 * PDF and archive viewers read a remote file in 1 MiB cache blocks. Each block must ask the server for that block only,
 * so the response ends where the reader stops: the connection is kept for the next block and the server sends no
 * bytes that are thrown away. Measured against a slow server that honours bounded and open-ended ranges.
 */
class WebDavBlockReadTest {
    @get:Rule val temp = TemporaryFolder()
    private val data = ByteArray(4 * 1024 * 1024) { (it * 7 % 251).toByte() }
    private val sent = AtomicLong()
    private val accepted = AtomicInteger()
    private val gets: MutableList<Pair<String?, Int>> = Collections.synchronizedList(mutableListOf())
    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Test fun cacheBlocksAskForOneBlockAndReuseTheConnectionOverHttp1() = runBlocking {
        val bytes = readThreeBlocks(listOf(Protocol.HTTP_1_1))
        assertEquals(listOf("bytes=0-1048575", "bytes=1048576-2097151", "bytes=2097152-3145727"), gets.map { it.first })
        assertEquals("One connection serves the listing and all three blocks", 1, accepted.get())
        assertEquals(listOf(2, 3, 4), gets.map { it.second })
        // Three 1 MiB bodies plus headers and TLS framing; an open-ended read sends far more.
        assertTrue("server sent $bytes bytes", bytes < 3 * 1024 * 1024 + 64 * 1024)
    }

    @Test fun cacheBlocksAskForOneBlockOverHttp2() = runBlocking {
        val bytes = readThreeBlocks(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
        assertEquals(listOf("bytes=0-1048575", "bytes=1048576-2097151", "bytes=2097152-3145727"), gets.map { it.first })
        assertEquals(1, accepted.get())
        assertTrue("server sent $bytes bytes", bytes < 3 * 1024 * 1024 + 64 * 1024)
    }

    /** Reads one byte from each of the first three blocks and returns the bytes the server wrote to its sockets. */
    private suspend fun readThreeBlocks(protocols: List<Protocol>): Long {
        start(protocols)
        val provider = WebDavProvider("nas", server.url("/dav/").newBuilder().host("localhost").build().toString(), "reader", "fixture-password", client)
        val cache = ContentCache(temp.newFolder()) { 64L * 1024 * 1024 }
        val started = System.nanoTime()
        cache.channel(provider, provider.stat(StorageLocation("nas", "big.zip"))).use { channel ->
            for (block in 0 until 3) {
                val at = block * 1024 * 1024L + 5
                val one = ByteBuffer.allocate(1)
                assertEquals(1, channel.position(at).read(one))
                assertEquals(data[at.toInt()], one.get(0))
            }
        }
        val millis = (System.nanoTime() - started) / 1_000_000
        Thread.sleep(300) // let abandoned responses run into their closed sockets
        val bytes = sent.get()
        println("WEBDAV-BLOCKS ${protocols.first()} gets=${gets.size} ranges=${gets.map { it.first }} sequence=${gets.map { it.second }} connections=${accepted.get()} serverBytes=$bytes millis=$millis")
        return bytes
    }

    private fun start(protocols: List<Protocol>) {
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        server = MockWebServer()
        server.serverSocketFactory = object : ServerSocketFactory() {
            override fun createServerSocket(): ServerSocket = CountingServerSocket()
            override fun createServerSocket(port: Int) = CountingServerSocket().apply { bind(java.net.InetSocketAddress(port)) }
            override fun createServerSocket(port: Int, backlog: Int) = CountingServerSocket().apply { bind(java.net.InetSocketAddress(port), backlog) }
            override fun createServerSocket(port: Int, backlog: Int, address: InetAddress?) = CountingServerSocket().apply { bind(java.net.InetSocketAddress(address, port), backlog) }
        }
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
        server.protocols = protocols
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "PROPFIND") return MockResponse().setResponseCode(207).setBody(
                    """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/big.zip</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>${data.size}</d:getcontentlength><d:getetag>"v1"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""")
                gets += request.getHeader("Range") to request.sequenceNumber
                val range = Regex("bytes=(\\d+)-(\\d*)").matchEntire(request.getHeader("Range").orEmpty())
                val first = range?.groupValues?.get(1)?.toInt() ?: 0
                val last = range?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.toInt()?.coerceAtMost(data.size - 1) ?: (data.size - 1)
                val response = if (range == null) MockResponse() else MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $first-$last/${data.size}")
                // About 6 MB/s: a remote NAS, not loopback, so a reader that stops early cannot quietly drain the rest.
                return response.setHeader("ETag", "\"v1\"").setBody(Buffer().write(data, first, last - first + 1)).throttleBody(64 * 1024L, 10, TimeUnit.MILLISECONDS)
            }
        }
        server.start()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        client = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .readTimeout(5, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
    }
    @After fun stop() { server.shutdown(); client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() }

    private inner class CountingServerSocket : ServerSocket() {
        override fun accept(): Socket = CountingSocket().also { implAccept(it); accepted.incrementAndGet() }
    }
    private inner class CountingSocket : Socket() {
        private var counted: OutputStream? = null
        @Synchronized override fun getOutputStream(): OutputStream = counted ?: object : FilterOutputStream(super.getOutputStream()) {
            override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); sent.addAndGet(len.toLong()) }
            override fun write(b: Int) { out.write(b); sent.incrementAndGet() }
        }.also { counted = it }
    }
}
