package com.quickfiles.app

import com.quickfiles.app.playback.RemoteOpener
import com.quickfiles.app.storage.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Seeks reopen the same file; the remembered revision replaces the per-open stat, and a changed file is stat'ed once more. */
class RemoteOpenerTest {
    private val file = StorageLocation("nas", "영상/a.mkv")
    private val bytes = ByteArray(2_000_000) { (it % 251).toByte() }
    private fun at(i: Int) = bytes[i].toInt() and 0xff

    /** Like SMB and SFTP: the ranged read stats the file itself and refuses a revision that no longer matches. */
    private class Checking(val bytes: ByteArray, var modified: Long = 1, val ranged: Boolean = true, val bumpEveryStat: Boolean = false) : StorageProvider {
        var stats = 0; var opens = 0
        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation): FileEntry { stats++; if (bumpEveryStat) modified++; return FileEntry(location, location.path.substringAfterLast('/'), false, bytes.size.toLong(), modified) }
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            opens++
            if (ranged) { val current = stat(location); if (expected != null && !expected.matches(current.revision)) throw StorageException(StorageError.CONFLICT, "changed") }
            else if (offset > 0) throw StorageException(StorageError.UNSUPPORTED, "no ranges")
            return ReadHandle(bytes.inputStream(offset.toInt(), bytes.size - offset.toInt()), bytes.size - offset)
        }
    }

    private fun RemoteOpener.read(provider: StorageProvider, position: Long, location: StorageLocation = file) = runBlocking { open(provider, location, position).use { it.length to it.stream.read() } }

    @Test fun seeksReuseTheFirstStat() {
        val provider = Checking(bytes); val opener = RemoteOpener()
        assertEquals(bytes.size.toLong() to 0, opener.read(provider, 0))
        assertEquals(1_000_000L to at(1_000_000), opener.read(provider, 1_000_000))
        assertEquals(bytes.size - 500L to at(500), opener.read(provider, 500))
        // One outer stat plus the one each ranged read makes itself; the old open stat'ed before every open (3 + 3).
        assertEquals(4, provider.stats); assertEquals(3, provider.opens)
    }

    @Test fun anotherFileIsStatedAfresh() {
        val provider = Checking(bytes); val opener = RemoteOpener(); val other = StorageLocation("nas", "영상/b.mkv")
        opener.read(provider, 0); opener.read(provider, 10, other); opener.read(provider, 20)
        assertEquals(3 + 3, provider.stats)
    }

    @Test fun changedRevisionIsStatedAgainOnceThenRemembered() {
        val provider = Checking(bytes); val opener = RemoteOpener()
        opener.read(provider, 0)
        provider.modified = 2 // a metadata-only change, as a ctime bump
        assertEquals(1_000_000L to at(1_000_000), opener.read(provider, 1_000_000))
        assertEquals(2 + 3, provider.stats) // first open's two; then the refused cached read, a fresh stat and the retried read
        opener.read(provider, 500)
        assertEquals(6, provider.stats)
    }

    @Test fun secondConflictStillFails() {
        val provider = Checking(bytes, bumpEveryStat = true); val opener = RemoteOpener()
        try { opener.read(provider, 0); fail("Changed file must fail") } catch (e: StorageException) { assertEquals(StorageError.CONFLICT, e.kind) }
        assertEquals(2, provider.stats); assertEquals(1, provider.opens)
    }

    @Test fun fallbackKeepsLengthAndNoticesAChangedSize() {
        val provider = Checking(bytes, ranged = false); val opener = RemoteOpener()
        assertEquals(bytes.size.toLong() to 0, opener.read(provider, 0))
        assertEquals(bytes.size - 300_000L to at(300_000), opener.read(provider, 300_000))
        assertEquals(1, provider.stats)
        val grown = Checking(bytes.copyOf(bytes.size + 10), ranged = false)
        // Same location, new size: a read from the start carries its own length, a skipped read checks the remembered one.
        assertEquals(bytes.size + 10L to 0, opener.read(grown, 0))
        assertEquals(0, grown.stats)
        assertEquals(bytes.size + 10L - 7 to at(7), opener.read(grown, 7))
        assertEquals(1, grown.stats)
    }

    @Test fun webDavSeeksSendOnePropfind() {
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val server = MockWebServer()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
        val methods = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(methods) { methods += request.method!! }
                if (request.method == "PROPFIND") return MockResponse().setResponseCode(207).setBody("""<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/a.mkv</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>${bytes.size}</d:getcontentlength><d:getetag>"v1"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""")
                val from = request.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                val body = Buffer().write(bytes, from, bytes.size - from)
                return if (from == 0) MockResponse().setHeader("ETag", "\"v1\"").setBody(body)
                else MockResponse().setResponseCode(206).setHeader("ETag", "\"v1\"").setHeader("Content-Range", "bytes $from-${bytes.size - 1}/${bytes.size}").setBody(body)
            }
        }
        server.start()
        val client = OkHttpClient.Builder().sslSocketFactory(
            HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build().sslSocketFactory(),
            HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build().trustManager,
        ).readTimeout(2, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
        try {
            val provider = WebDavProvider("nas", server.url("/dav/").newBuilder().host("localhost").build().toString(), "reader", "fixture-password", client)
            val opener = RemoteOpener(); val location = StorageLocation("nas", "a.mkv")
            assertEquals(0, opener.read(provider, 0, location).second)
            assertEquals(at(1_000_000), opener.read(provider, 1_000_000, location).second)
            assertEquals(at(500), opener.read(provider, 500, location).second)
            assertEquals(listOf("PROPFIND", "GET", "GET", "GET"), synchronized(methods) { methods.toList() })
        } finally { server.shutdown(); client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() }
    }
}
