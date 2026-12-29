package com.quickfiles.app.storage

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Host benchmark + adverse-condition characterization for WebDAV PROPFIND listing.
 * Prints exact wall-clock, allocated-byte and failure data so BEFORE/AFTER can be compared.
 */
class WebDavListingBenchmarkTest {
    private val provider = WebDavProvider("nas", "https://example.com/dav/", "reader", "fixture-password", OkHttpClient())
    private val parseMethod = WebDavProvider::class.java.getDeclaredMethod(
        "parse", java.io.InputStream::class.java, okhttp3.HttpUrl::class.java, StorageLocation::class.java,
    ).apply { isAccessible = true }
    private val requestUrl = "https://example.com/dav/".toHttpUrl()
    private val root = StorageLocation("nas")
    private val lines = StringBuilder()
    private val resultsFile = File("build/webdav-parse-benchmark.txt")

    private fun log(line: String) {
        println(line)
        lines.appendLine(line)
    }

    private fun flush() {
        resultsFile.parentFile?.mkdirs()
        resultsFile.appendText(lines.toString())
    }

    private fun parse(xml: String): List<FileEntry> {
        val stream = ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8))
        return parseStream(stream)
    }

    private fun parseStream(stream: java.io.InputStream): List<FileEntry> {
        @Suppress("UNCHECKED_CAST")
        return parseMethod.invoke(provider, stream, requestUrl, root) as List<FileEntry>
    }

    private fun allocatedBytes(): Long {
        // Android unit-test compilation has no java.lang.management API, so use host JDK reflection.
        return try {
            val factory = Class.forName("java.lang.management.ManagementFactory")
            val bean = factory.getMethod("getThreadMXBean").invoke(null)
            val allocated = Class.forName("com.sun.management.ThreadMXBean")
                .getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
            val value = allocated.invoke(bean, Thread.currentThread().id) as Long
            if (value < 0) 0 else value
        } catch (e: Throwable) {
            log("BENCH alloc-measurement-error=${e.javaClass.name}:${e.message}")
            0L
        }
    }

    private fun entry(href: String, index: Int, date: String = "Mon, 28 Dec 2026 12:34:56 GMT") = buildString {
        append("<d:response><d:href>").append(href).append("</d:href><d:propstat><d:prop><d:resourcetype/>")
        append("<d:getcontentlength>").append(12345 + index).append("</d:getcontentlength>")
        append("<d:getlastmodified>").append(date).append("</d:getlastmodified>")
        append("<d:getetag>\"etag-").append(index).append("\"</d:getetag>")
        append("</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>")
    }

    private fun multistatus(entries: List<String>) = buildString {
        append("<d:multistatus xmlns:d=\"DAV:\">")
        append("<d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>")
        entries.forEach { append(it) }
        append("</d:multistatus>")
    }

    private fun koreanName(index: Int, charCount: Int = 80): String {
        val base = "파일이름$index"
        return buildString {
            append(base)
            while (length < charCount) append('가')
        }.take(charCount)
    }

    private fun percentEncodeKorean(name: String): String = buildString {
        for (b in name.toByteArray(Charsets.UTF_8)) {
            val v = b.toInt() and 0xff
            if (v < 0x80) append(v.toChar()) else append('%').append("%02X".format(v))
        }
    }

    private fun measureParse(label: String, xml: String, runs: Int = 3): List<FileEntry> {
        val warm = parse(xml)
        check(warm.isNotEmpty())
        var bestMs = Long.MAX_VALUE
        var bestAlloc = Long.MAX_VALUE
        var last: List<FileEntry> = emptyList()
        repeat(runs) { run ->
            val beforeAlloc = allocatedBytes()
            val start = System.nanoTime()
            last = parse(xml)
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            val alloc = allocatedBytes() - beforeAlloc
            bestMs = minOf(bestMs, elapsedMs)
            bestAlloc = minOf(bestAlloc, alloc)
            log("BENCH parse $label run=${run + 1} ms=$elapsedMs allocBytes=$alloc entries=${last.size}")
        }
        log("BENCH parse SUMMARY $label bestMs=$bestMs bestAllocBytes=$bestAlloc entries=${last.size}")
        return last
    }

    @Test fun benchmark() {
        try {
            log("=== WebDAV PROPFIND listing benchmark ===")
            val standardXml = multistatus((1..10_000).map { entry("/dav/file-$it.txt", it) })
            log("BENCH standardXmlBytes=${standardXml.toByteArray(Charsets.UTF_8).size} entries=10000")
            measureParse("standard-10k", standardXml, runs = 3)

            val koreanXml = multistatus((1..20_000).map {
                entry("/dav/${percentEncodeKorean(koreanName(it))}", it)
            })
            val koreanBytes = koreanXml.toByteArray(Charsets.UTF_8).size
            log("BENCH koreanXmlBytes=$koreanBytes entries=20000")
            measureParse("korean-20k", koreanXml, runs = 1)

        } finally {
            flush()
        }
    }

    @Test fun benchmarkFullListHttp() {
        try {
            val standardXml = multistatus((1..10_000).map { entry("/dav/file-$it.txt", it) })
            val koreanXml = multistatus((1..20_000).map { entry("/dav/${percentEncodeKorean(koreanName(it))}", it) })
            val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
            val server = MockWebServer()
            server.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
            server.start()
            val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
            val client = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .readTimeout(30, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
            try {
                val base = server.url("/dav/").newBuilder().host("localhost").build().toString()
                val p = WebDavProvider("nas", base, "reader", "fixture-password", client)

                // Warmup connection + list
                server.enqueue(MockResponse().setResponseCode(207).setBody(multistatus((1..100).map { entry("/dav/w-$it.txt", it) })))
                check(runBlocking { p.list(root) }.size == 100)
                repeat(3) { i ->
                    server.enqueue(MockResponse().setResponseCode(207).setBody(standardXml))
                    val beforeAlloc = allocatedBytes()
                    val start = System.nanoTime()
                    val result = runBlocking { p.list(root) }
                    val ms = (System.nanoTime() - start) / 1_000_000
                    val alloc = allocatedBytes() - beforeAlloc
                    log("BENCH list-http standard-10k run=${i + 1} ms=$ms callerAllocBytes=$alloc entries=${result.size}")
                }
                server.enqueue(MockResponse().setResponseCode(207).setBody(koreanXml))
                try {
                    val start = System.nanoTime()
                    val result = runBlocking { p.list(root) }
                    val ms = (System.nanoTime() - start) / 1_000_000
                    log("BENCH list-http korean-20k SUCCESS ms=$ms entries=${result.size} firstLen=${result.firstOrNull()?.name?.length}")
                } catch (e: Throwable) {
                    val ms = 0
                    log("BENCH list-http korean-20k FAILURE error=${e.javaClass.simpleName} kind=${(e as? StorageException)?.kind} message=${e.message}")
                }
            } finally {
                server.shutdown()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        } finally {
            flush()
        }
    }

    @Test fun benchmarkAdverse() {
        try {
            val malformed = multistatus(listOf(entry("/dav/a.txt", 1, "not-a-date"), entry("/dav/b.txt", 2, "")))
            val malformedEntries = parse(malformed)
            log("BENCH adverse malformedDates " + malformedEntries.joinToString(", ") { "${it.name}=${it.modified}" })
            val mixed = multistatus(listOf(
                entry("/dav/rfc1123.txt", 1, "Mon, 28 Dec 2026 12:34:56 GMT"),
                entry("/dav/rfc1123-utc.txt", 2, "Mon, 28 Dec 2026 12:34:56 UTC"),
                entry("/dav/rfc850.txt", 3, "Monday, 28-Dec-26 12:34:56 GMT"),
                entry("/dav/asctime.txt", 4, "Mon Dec 28 12:34:56 2026"),
                entry("/dav/offset.txt", 5, "Mon, 28 Dec 2026 21:34:56 +0900"),
                entry("/dav/bad.txt", 6, "99 Foo 2026 99:99:99 GMT"),
            ))
            val mixedEntries = parse(mixed)
            log("BENCH adverse mixedDates " + mixedEntries.joinToString(", ") { "${it.name}=${it.modified}" })
            try {
                parse("<!DOCTYPE x [<!ENTITY attack SYSTEM 'file:///etc/passwd'>]><d:multistatus xmlns:d='DAV:'>&attack;</d:multistatus>")
                log("BENCH adverse dtd UNEXPECTED_SUCCESS")
            } catch (e: Throwable) {
                val cause = (e as? java.lang.reflect.InvocationTargetException)?.cause ?: e
                log("BENCH adverse dtd rejected kind=${(cause as? StorageException)?.kind}")
            }
            try {
                parse("<d:multistatus xmlns:d='DAV:'><d:response><d:propstat>")
                log("BENCH adverse truncated UNEXPECTED_SUCCESS")
            } catch (e: Throwable) {
                val cause = (e as? java.lang.reflect.InvocationTargetException)?.cause ?: e
                log("BENCH adverse truncated rejected kind=${(cause as? StorageException)?.kind}")
            }
        } finally {
            flush()
        }
    }

    @Test fun benchmarkMidStreamDisconnect() = runBlocking {
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val server = MockWebServer()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
        server.start()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val client = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .readTimeout(5, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
        try {
            val base = server.url("/dav/").newBuilder().host("localhost").build().toString()
            val p = WebDavProvider("nas", base, "reader", "fixture-password", client)
            val body = multistatus((1..2000).map { entry("/dav/file-$it.txt", it) })
            server.enqueue(MockResponse().setResponseCode(207).setBody(body).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            try {
                p.list(root)
                log("BENCH adverse midstream-disconnect UNEXPECTED_SUCCESS")
            } catch (e: StorageException) {
                log("BENCH adverse midstream-disconnect rejected kind=${e.kind}")
            }
        } finally {
            server.shutdown()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
            flush()
        }
    }
}
