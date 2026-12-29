package com.quickfiles.app.viewer

import com.quickfiles.app.storage.SvgSniff
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Test

/**
 * Host benchmark for the SVG sniffing decoder factory. Measures bytes pulled from the underlying
 * source, the number of source read() calls, heap allocation and wall time for the old 64 KiB
 * buffered check vs the streaming early-exit check.
 */
class SvgSniffDecoderBenchmarkTest {
    private class CountingSource(private val data: ByteArray) : Source {
        private var pos = 0
        var bytesRead = 0L
        var readCalls = 0

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (pos >= data.size) return -1L
            val n = minOf(byteCount, (data.size - pos).toLong(), 8192L).toInt()
            sink.write(data, pos, n)
            pos += n
            bytesRead += n
            readCalls++
            return n.toLong()
        }

        override fun timeout() = Timeout.NONE
        override fun close() = Unit
    }

    private class Result(
        val name: String,
        val iterations: Int,
        val wallMs: Double,
        val sourceReadCalls: Long,
        val bytesPulled: Long,
        val allocatedBytes: Long,
    )

    private fun payload(size: Int, header: ByteArray, repeatByte: Byte = 'x'.code.toByte()): ByteArray {
        val out = ByteArray(size) { repeatByte }
        header.copyInto(out, 0, 0, minOf(header.size, size))
        return out
    }

    private val jpeg = payload(128 * 1024, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
    private val png = payload(128 * 1024, byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()))
    private val webp = payload(128 * 1024, "RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray())
    private val heic = payload(128 * 1024, byteArrayOf(0x00, 0x00, 0x00, 0x18) + "ftypheic".toByteArray())
    private val svgImmediate = payload(
        128 * 1024,
        "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10 10\"><path d=\"M0 0\"/></svg>".toByteArray(),
    )
    private val svgPreamble = payload(
        128 * 1024,
        ("<!-- " + "x".repeat(2 * 1024) + " -->\n<svg width=\"4\" height=\"4\">").toByteArray(),
    )
    private val xmlNoSvg = payload(
        128 * 1024,
        ("<?xml version=\"1.0\"?>\n<!-- " + "x".repeat(512) + " -->\n<document><item/></document>").toByteArray(),
    )
    private val html = payload(
        128 * 1024,
        ("<!DOCTYPE html><html><body>" + "<div>text</div>".repeat(20)).toByteArray(),
    )

    private val nonSvgCycle = arrayOf(jpeg, png, webp, heic)
    private val svgCycle = arrayOf(svgImmediate, svgPreamble)
    private val xmlCycle = arrayOf(xmlNoSvg, html)

    @Suppress("DEPRECATION")
    private fun measure(
        name: String,
        iterations: Int,
        payloads: Array<ByteArray>,
        sniff: (BufferedSource) -> Boolean,
    ): Result {
        var readCalls = 0L
        var bytesPulled = 0L
        val threadMx = Class.forName("java.lang.management.ManagementFactory")
            .getMethod("getThreadMXBean").invoke(null)
        val sunMx = runCatching { Class.forName("com.sun.management.ThreadMXBean") }.getOrNull()
        val allocMethod = runCatching {
            sunMx?.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        }.getOrNull()
        val allocatedSupported = allocMethod != null &&
            runCatching { sunMx!!.getMethod("isThreadAllocatedMemorySupported").invoke(threadMx) as Boolean }.getOrDefault(false)
        if (allocatedSupported) {
            runCatching {
                sunMx!!.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType).invoke(threadMx, true)
                true
            }.onFailure { println("BENCH|alloc-enable-failed: $it") }
        }
        val threadId = Thread.currentThread().id
        fun allocatedNow(): Long =
            if (allocatedSupported) allocMethod!!.invoke(threadMx, threadId) as Long else 0L

        // Warm up JIT / class loading.
        repeat(200) { idx ->
            val src = CountingSource(payloads[idx % payloads.size])
            sniff(src.buffer())
        }

        val allocBefore = allocatedNow()
        val startNs = System.nanoTime()
        var svgCount = 0
        for (i in 0 until iterations) {
            val src = CountingSource(payloads[i % payloads.size])
            if (sniff(src.buffer())) svgCount++
            readCalls += src.readCalls
            bytesPulled += src.bytesRead
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val allocAfter = allocatedNow()
        println(
            "BENCH|${name.padEnd(26)}|iters=$iterations|svg=$svgCount|" +
                "wallMs=%.2f|reads=%d|pulledBytes=%d|allocBytes=%d|allocPerIter=%d".format(
                    elapsedMs, readCalls, bytesPulled, allocAfter - allocBefore, (allocAfter - allocBefore) / iterations,
                ),
        )
        return Result(name, iterations, elapsedMs, readCalls, bytesPulled, allocAfter - allocBefore)
    }

    private fun oldSniff(source: BufferedSource): Boolean {
        val peek = source.peek()
        val head = Buffer()
        while (head.size < SvgSniff.LIMIT && peek.read(head, SvgSniff.LIMIT - head.size) != -1L) Unit
        return SvgSniff.looksLikeSvg(head.readByteArray())
    }

    private fun runSuite(label: String, sniff: (BufferedSource) -> Boolean) {
        println("=== $label ===")
        measure("A nonSVG 5000", 5000, nonSvgCycle, sniff)
        measure("B svg 1000", 1000, svgCycle, sniff)
        measure("C xmlHtml 1000", 1000, xmlCycle, sniff)
    }

    @Test fun benchmark() {
        runSuite("BEFORE", ::oldSniff)
        runSuite("AFTER", ::looksLikeSvgSource)
    }
}
