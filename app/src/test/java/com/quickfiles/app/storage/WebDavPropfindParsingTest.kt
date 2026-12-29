package com.quickfiles.app.storage

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class WebDavPropfindParsingTest {
    private val pattern = "EEE, dd MMM yyyy HH:mm:ss zzz"

    private fun legacy(value: String): Long? = try {
        SimpleDateFormat(pattern, Locale.US).parse(value)?.time
    } catch (_: Exception) { null }

    @Test fun rfc1123DateParityMatchesSimpleDateFormat() {
        val parser = WebDavDateParser()
        val format = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
        val cal = GregorianCalendar(TimeZone.getTimeZone("GMT"), Locale.US)
        val years = listOf(1600, 1700, 1899, 1900, 1970, 1999, 2000, 2023, 2024, 2026, 2100, 2400, 9999)
        for (year in years) {
            for (month in 1..12) {
                val maxDay = GregorianCalendar(year, month - 1, 1).getActualMaximum(Calendar.DAY_OF_MONTH)
                val days = (1..28) + listOf(29, 30, 31).filter { it <= maxDay }
                for (day in days) {
                    for ((hour, minute, second) in listOf(
                        Triple(0, 0, 0), Triple(12, 34, 56), Triple(23, 59, 59), Triple(9, 5, 3),
                    )) {
                        cal.clear()
                        cal.set(year, month - 1, day, hour, minute, second)
                        val expected = cal.timeInMillis
                        val text = format.format(cal.time)
                        val actual = parser.parse(text)
                        assertEquals("fast path for $text", expected, actual)
                        assertEquals("legacy parity for $text", legacy(text), actual)
                    }
                }
            }
        }
    }

    @Test fun nonStandardMalformedAndOddDatesMatchLegacyParser() {
        val parser = WebDavDateParser()
        val samples = listOf(
            "",
            "not-a-date",
            "Mon, 28 Dec 2026 12:34:56 GMT",
            "Mon, 28 Dec 2026 12:34:56 UTC",
            "Mon, 28 Dec 2026 21:34:56 +0900",
            "Tuesday, 28-Dec-26 12:34:56 GMT",
            "Monday, 28-Dec-26 12:34:56 GMT",
            "Mon Dec 28 12:34:56 2026",
            "Tue, 28 Dec 2026 12:34:56 GMT", // wrong weekday: must still match legacy behavior
            "Mon, 29 Feb 2026 12:34:56 GMT", // lenient rollover in legacy parser
            "Mon, 30 Feb 2026 12:34:56 GMT",
            "Mon, 28 Dec 2026 24:00:00 GMT",
            "Mon, 28 Dec 2026 12:60:00 GMT",
            "Mon, 28 Dec 2026 12:34:60 GMT",
            "Mon, 1 Dec 2026 1:2:3 GMT",
            "mon, 28 dec 2026 12:34:56 GMT",
            "Sun, 29 Feb 1500 12:34:56 GMT",
            "Mon, 01 Jan 0000 00:00:00 GMT",
            "Mon, 28 Dec 2026 12:34:56 GMT trailing",
            "Mon, 28 Dec 2026 12:34:56 PST",
            "Mon, 28 Dec 2026 12:34:56",
            "Mon, 28 Dec 99999 12:34:56 GMT",
            "99 Foo 2026 99:99:99 GMT",
        )
        for (sample in samples) {
            assertEquals("parity for [$sample]", legacy(sample), parser.parse(sample))
        }
        assertEquals(null, parser.parse("not-a-date"))
        assertEquals(null, parser.parse("99 Foo 2026 99:99:99 GMT"))
        assertEquals(1798461296000L, parser.parse("Mon, 28 Dec 2026 12:34:56 GMT"))
    }

    @Test fun statusCodeEdgeCasesMatchOriginalSemantics() {
        val cases = listOf(
            "HTTP/1.1 200 OK", "HTTP/1.1   404   Not Found", "HTTP/1.1\t201\tCreated",
            "HTTP/2 200", "HTTP/1.1 200", "", "HTTP/1.1", "HTTP/1.1 abc", "HTTP/1.1 200OK",
            "HTTP/1.1 -1 X", "HTTP/1.1 +200 OK", "HTTP/1.1 99999999999999999999 OK",
            "  HTTP/1.1 204 No Content  ", "HTTP/1.1 0 X", "200 OK", "HTTP/1.1 507 Insufficient Storage",
        )
        for (value in cases) {
            val expected = value.trim().split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: 0
            assertEquals("status for [$value]", expected, WebDavProvider.parseStatus(value))
        }
        assertEquals(200, WebDavProvider.parseStatus(StringBuilder("HTTP/1.1 200 OK")))
        assertEquals(0, WebDavProvider.parseStatus(""))
    }

    @Test fun boundedStreamAtProductionCapRejectsOversizedBody() {
        assertEquals(64L * 1024 * 1024, WebDavProvider.PROPFIND_MAX_BYTES)
        var produced = 0L
        val endless = object : InputStream() {
            override fun read(): Int = 0
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                produced += length
                return length
            }
        }
        val bounded = BoundedInputStream(endless, WebDavProvider.PROPFIND_MAX_BYTES)
        val buffer = ByteArray(8192)
        try {
            while (bounded.read(buffer) >= 0) Unit
            fail("Response over the PROPFIND cap must be rejected")
        } catch (e: StorageException) {
            assertEquals(StorageError.TOO_LARGE, e.kind)
        }
        assertTrue(produced > WebDavProvider.PROPFIND_MAX_BYTES)
    }

    @Test fun listsTwentyThousandKoreanEntriesWithinRaisedCap() = runBlocking {
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val server = MockWebServer()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
        server.start()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val client = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .readTimeout(30, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
        try {
            val base = server.url("/dav/").newBuilder().host("localhost").build().toString()
            val provider = WebDavProvider("nas", base, "reader", "fixture-password", client)
            val body = buildString {
                append("<d:multistatus xmlns:d=\"DAV:\">")
                append("<d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>")
                for (i in 1..20_000) {
                    val name = buildString {
                        append("파일이름$i")
                        while (length < 80) append('가')
                    }.take(80)
                    val encoded = buildString {
                        for (b in name.toByteArray(Charsets.UTF_8)) {
                            val v = b.toInt() and 0xff
                            if (v < 0x80) append(v.toChar()) else append('%').append("%02X".format(v))
                        }
                    }
                    append("<d:response><d:href>/dav/").append(encoded).append("</d:href><d:propstat><d:prop><d:resourcetype/>")
                    append("<d:getcontentlength>").append(1000 + i).append("</d:getcontentlength>")
                    append("<d:getlastmodified>Mon, 28 Dec 2026 12:34:56 GMT</d:getlastmodified>")
                    append("<d:getetag>\"etag-").append(i).append("\"</d:getetag>")
                    append("</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>")
                }
                append("</d:multistatus>")
            }
            assertTrue(body.toByteArray(Charsets.UTF_8).size > 16 * 1024 * 1024)
            server.enqueue(MockResponse().setResponseCode(207).setBody(body))
            val result = provider.list(StorageLocation("nas"))
            assertEquals(20_000, result.size)
            assertEquals(80, result.first().name.length)
            assertEquals(1798461296000L, result.first().modified)
            assertEquals(1001L, result.first().size)
            assertEquals(20_000, result.last().size?.minus(1000)?.toInt())
        } finally {
            server.shutdown()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}
