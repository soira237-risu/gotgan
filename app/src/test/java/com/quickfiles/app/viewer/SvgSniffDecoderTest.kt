package com.quickfiles.app.viewer

import com.quickfiles.app.storage.SvgSniff
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

/** Parity and adverse-condition tests for the streaming SVG sniff used by SniffingSvgDecoderFactory. */
class SvgSniffDecoderTest {
    private class TrickleSource(private val data: ByteArray, private val maxChunk: Int) : Source {
        private var pos = 0

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (pos >= data.size) return -1L
            val n = minOf(byteCount, maxChunk.toLong(), (data.size - pos).toLong()).toInt()
            sink.write(data, pos, n)
            pos += n
            return n.toLong()
        }

        override fun timeout() = Timeout.NONE
        override fun close() = Unit
    }

    private fun assertParity(bytes: ByteArray, label: String, chunk: Int? = null) {
        val expected = SvgSniff.looksLikeSvg(bytes)
        val buffered: BufferedSource = if (chunk == null) {
            Buffer().write(bytes)
        } else {
            TrickleSource(bytes, chunk).buffer()
        }
        val actual = looksLikeSvgSource(buffered)
        assertEquals("$label (chunk=$chunk) parity", expected, actual)
        assertArrayEquals("$label (chunk=$chunk) source preserved", bytes, buffered.readByteArray())
    }

    private fun assertParityAll(bytes: ByteArray, label: String) {
        assertParity(bytes, label)
        assertParity(bytes, label, chunk = 1)
        assertParity(bytes, label, chunk = 7)
        assertParity(bytes, label, chunk = 4096)
    }

    private fun text(s: String) = s.toByteArray()

    private fun bytes(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var offset = 0
        for (p in parts) {
            p.copyInto(out, offset)
            offset += p.size
        }
        return out
    }

    @Test fun emptyAndTinyStreamsMatch() {
        assertParityAll(ByteArray(0), "empty")
        assertParityAll(text("<"), "one <")
        assertParityAll(text(" "), "one space")
        assertParityAll(byteArrayOf(0xFF.toByte()), "one FF")
        assertParityAll(text("a"), "one a")
        assertParityAll(byteArrayOf(0xEF.toByte(), 0xBB.toByte()), "two BOM prefix")
        assertParityAll(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()), "BOM only")
        assertParityAll(byteArrayOf(0xEF.toByte()), "one EF")
    }

    @Test fun binaryImageHeadersRejected() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(128)
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()) + ByteArray(128)
        val gif = text("GIF89a") + ByteArray(128)
        val webp = text("RIFF\u0000\u0000\u0000\u0000WEBP") + ByteArray(128)
        val bmp = text("BM") + ByteArray(128)
        val heic = byteArrayOf(0x00, 0x00, 0x00, 0x18) + text("ftypheic") + ByteArray(128)
        val avif = byteArrayOf(0x00, 0x00, 0x00, 0x1C) + text("ftypavif") + ByteArray(128)
        val random = Random(1234).nextBytes(4096).also { it[0] = 0x42 }
        for ((label, data) in listOf(
            "jpeg" to jpeg, "png" to png, "gif" to gif, "webp" to webp,
            "bmp" to bmp, "heic" to heic, "avif" to avif, "random" to random,
        )) {
            assertParityAll(data, label)
            assertEquals("$label rejected", false, looksLikeSvgSource(Buffer().write(data)))
        }
    }

    @Test fun validSvgsMatch() {
        val cases = listOf(
            "<svg>" to text("<svg>"),
            "<svg >" to text("<svg >"),
            "<svg/" to text("<svg/"),
            "<svg newline" to text("<svg\n"),
            "<svg" to text("<svg"),
            "<svg\\t" to text("<svg\t"),
            "<svg> body" to text("<svg><rect/></svg>"),
            "bom svg" to bytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()), text("<svg/>")),
            "bom ws svg" to bytes(
                byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()),
                text(" \t\r\n <svg width=\"4\"/>"),
            ),
            "ws svg" to text("\n  \t<svg>"),
            "xml preamble" to text("<?xml version=\"1.0\"?>\n<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" \"x\">\n<svg>"),
            "60KiB preamble" to text("<!-- " + "x".repeat(60 * 1024) + " -->\n<svg width=\"4\">"),
            "8KiB preamble" to text("<!-- " + "x".repeat(8 * 1024) + " -->\n<svg width=\"4\" height=\"4\">"),
            "tag split chunk" to text(" ".repeat(8190) + "<svg>"),
            "tag start split" to text(" ".repeat(8191) + "<svg>"),
        )
        for ((label, data) in cases) {
            assertParityAll(data, label)
            assertEquals("$label accepted", true, looksLikeSvgSource(Buffer().write(data)))
        }
    }

    @Test fun limitBoundaryMatches() {
        val limit = SvgSniff.LIMIT
        // Tag starts at LIMIT - 4 exactly (tag ends at LIMIT, matches `next == end`).
        val endsAtLimit = text(" ".repeat(limit - 4) + "<svg" + "tail")
        assertParityAll(endsAtLimit, "tag ends at LIMIT")
        assertEquals(true, looksLikeSvgSource(Buffer().write(endsAtLimit)))

        // Tag starts at LIMIT - 5, delimiter '>' at LIMIT - 1.
        val delimiterAtLimitMinus1 = text(" ".repeat(limit - 5) + "<svg>" + "tail")
        assertParityAll(delimiterAtLimitMinus1, "delimiter at LIMIT-1")
        assertEquals(true, looksLikeSvgSource(Buffer().write(delimiterAtLimitMinus1)))

        // Tag starts at LIMIT - 3: cannot fit inside LIMIT window, even with delimiter after.
        val startsPastWindow = text(" ".repeat(limit - 3) + "<svg>" + "tail")
        assertParityAll(startsPastWindow, "tag starts past LIMIT window")
        assertEquals(false, looksLikeSvgSource(Buffer().write(startsPastWindow)))

        // Exactly LIMIT bytes holding an incomplete "<svg" at the very end.
        val incompleteAtLimit = text(" ".repeat(limit - 3) + "<sv")
        assertParityAll(incompleteAtLimit, "incomplete at LIMIT")
        assertEquals(false, looksLikeSvgSource(Buffer().write(incompleteAtLimit)))

        // Valid tag before LIMIT but delimiter lies past LIMIT.
        val delimiterPastLimit = text(" ".repeat(limit - 4) + "<svg" + "x")
        assertParityAll(delimiterPastLimit, "delimiter past LIMIT")
        assertEquals(true, looksLikeSvgSource(Buffer().write(delimiterPastLimit)))
    }

    @Test fun nonSvgTrapsMatch() {
        val cases = listOf(
            "<svgfoo>" to text("<svgfoo>"),
            "xml svgbar" to text("<?xml version=\"1.0\"?><svgbar/>"),
            "html" to text("<HTML><body>no vector here</body></html>"),
            "comment div" to text("   <!-- comment --> <div>"),
            "text before svg" to text("text before <svg>"),
            "svg colon" to text("<svg:rect/>"),
            "svg underscore" to text("<svg_foo/>"),
            "65KiB spaces" to text(" ".repeat(65 * 1024) + "<svg>"),
            "64KiB comment then svg" to text("<!-- " + "x".repeat(SvgSniff.LIMIT) + " --><svg>"),
            "nbsp leading" to bytes(byteArrayOf(0xA0.toByte()), text("<svg>")),
            "0x85 leading" to bytes(byteArrayOf(0x85.toByte()), text("<svg>")),
            "ef not bom" to bytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0x00.toByte()), text("<svg>")),
            "ef bb then svg" to bytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte()), text("<svg>")),
            "bom then nonlt" to bytes(
                byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()),
                text("x<svg>"),
            ),
            "svg no close" to text("<svg"),
            "svg partial eof" to text("<sv"),
            "invalid tag then valid" to text("<svgfoo><svg>"),
        )
        for ((label, data) in cases) {
            assertParityAll(data, label)
        }
    }

    @Test fun longWhitespacePrefixParity() {
        for (len in listOf(SvgSniff.LIMIT - 5, SvgSniff.LIMIT - 4, SvgSniff.LIMIT - 1, SvgSniff.LIMIT, SvgSniff.LIMIT + 1)) {
            val data = text(" ".repeat(len) + "<svg>")
            val expected = SvgSniff.looksLikeSvg(data)
            assertEquals("ws len=$len parity", expected, looksLikeSvgSource(Buffer().write(data)))
            assertEquals("ws len=$len parity trickle", expected, looksLikeSvgSource(TrickleSource(data, 7).buffer()))
        }
    }

    @Test fun sourcePositionIsPreserved() {
        for (data in listOf(
            text("<svg/>"),
            text("<?xml version=\"1.0\"?>\n<svg>"),
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00),
            text("<!-- " + "x".repeat(20 * 1024) + " --><svg>"),
        )) {
            val src = TrickleSource(data, 3)
            val buffered = src.buffer()
            looksLikeSvgSource(buffered)
            assertArrayEquals(data, buffered.readByteArray())
        }
    }

    @Test fun randomNoiseParity() {
        val rnd = Random(42)
        repeat(60) {
            val size = if (it % 3 == 0) 16 else rnd.nextInt(1, 300)
            val data = rnd.nextBytes(size)
            if (it % 4 == 0) data[0] = '<'.code.toByte()
            assertParity(data, "noise#$it", chunk = 7)
        }
    }
}
