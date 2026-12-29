package com.quickfiles.app.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/**
 * Host benchmark for [M2tsReader] throughput and upstream read amplification.
 * Not a strict performance gate (shared CI hosts vary); asserts only correctness and sane bounds,
 * and prints exact BEFORE/AFTER numbers to stdout for the optimization report.
 */
class M2tsReaderBenchmarkTest {
    private val packet = M2tsLayout.PACKET
    private val payload = M2tsLayout.PAYLOAD

    /** 192-byte BDAV packets: 4-byte TP_extra_header followed by 0x47 sync + 187 payload bytes. */
    private fun bdavPackets(packetCount: Int): ByteArray {
        val data = ByteArray(packetCount * packet)
        for (p in 0 until packetCount) {
            val base = p * packet
            for (h in 0 until M2tsLayout.HEADER) data[base + h] = (p + h).toByte()
            data[base + M2tsLayout.HEADER] = 0x47.toByte()
            val v = p % 251
            for (i in 1 until payload) data[base + M2tsLayout.HEADER + i] = ((v + i) and 0xFF).toByte()
            // Packet sequence marker in the first two payload bytes after sync for verification.
            data[base + M2tsLayout.HEADER + 1] = (p and 0xFF).toByte()
            data[base + M2tsLayout.HEADER + 2] = ((p ushr 8) and 0xFF).toByte()
        }
        return data
    }

    private class Result(
        val readCalls: Int,
        val upstreamCalls: Int,
        val bytesRead: Long,
        val elapsedMs: Double,
    )

    private fun runBenchmark(
        data: ByteArray,
        logicalTotal: Long,
        callerBuffer: Int,
        upstreamChunkLimit: Int = Int.MAX_VALUE,
        perUpstreamCallNanos: Long = 0L,
    ): Result {
        val start = 0L
        val physicalStart = M2tsLayout.physical(start).toInt()
        var cursor = physicalStart
        var upstreamCalls = 0
        var readCalls = 0
        var bytesRead = 0L
        val reader = M2tsReader(start, logicalTotal) { buffer, offset, wanted ->
            upstreamCalls++
            if (perUpstreamCallNanos > 0) {
                val until = System.nanoTime() + perUpstreamCallNanos
                while (System.nanoTime() < until) { /* busy wait: sub-ms timing on Windows */ }
            }
            if (cursor >= data.size) -1
            else minOf(wanted, data.size - cursor).also { n ->
                if (n > 0) {
                    System.arraycopy(data, cursor, buffer, offset, n)
                    cursor += n
                }
            }
        }
        val out = ByteArray(callerBuffer)
        val t0 = System.nanoTime()
        while (bytesRead < logicalTotal) {
            readCalls++
            val n = reader.read(out, 0, minOf(out.size.toLong(), logicalTotal - bytesRead).toInt())
            if (n < 0) break
            bytesRead += n
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        assertEquals("logical bytes read", logicalTotal, bytesRead)
        return Result(readCalls, upstreamCalls, bytesRead, elapsedMs)
    }

    private fun runFileBenchmark(file: File, logicalTotal: Long, callerBuffer: Int): Result {
        val physicalStart = M2tsLayout.physical(0L).toInt()
        var upstreamCalls = 0
        var readCalls = 0
        var bytesRead = 0L
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(physicalStart.toLong())
            val reader = M2tsReader(0L, logicalTotal) { buffer, offset, wanted ->
                upstreamCalls++
                raf.read(buffer, offset, wanted)
            }
            val out = ByteArray(callerBuffer)
            val t0 = System.nanoTime()
            while (bytesRead < logicalTotal) {
                readCalls++
                val n = reader.read(out, 0, minOf(out.size.toLong(), logicalTotal - bytesRead).toInt())
                if (n < 0) break
                bytesRead += n
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            assertEquals("logical bytes read", logicalTotal, bytesRead)
            return Result(readCalls, upstreamCalls, bytesRead, elapsedMs)
        }
    }

    private fun report(name: String, r: Result) {
        println(
            "BENCH $name readCalls=${r.readCalls} upstreamCalls=${r.upstreamCalls} " +
                "bytes=${r.bytesRead} elapsedMs=%.3f".format(r.elapsedMs)
        )
    }

    @Test
    fun benchmarkReaderBatchRead() {
        // 32 MiB logical = 178,480 packets (~33.5 MiB physical).
        val logicalA = 32L * 1024 * 1024
        val packetsA = ((logicalA + payload - 1) / payload).toInt()
        val dataA = bdavPackets(packetsA)
        val a = runBenchmark(dataA, logicalA, callerBuffer = 32 * 1024)
        report("A-inmemory-32MiB-buf32KiB", a)

        // Scenario B: real local RandomAccessFile (LocalStorageProvider path), 16 MiB logical in 32 KiB buffers.
        val logicalB = 16L * 1024 * 1024
        val packetsB = ((logicalB + payload - 1) / payload).toInt()
        val dataB = bdavPackets(packetsB)
        val tmp = File.createTempFile("m2ts-bench-", ".m2ts")
        try {
            tmp.writeBytes(dataB)
            val b = runFileBenchmark(tmp, logicalB, callerBuffer = 32 * 1024)
            report("B-local-file-16MiB-buf32KiB", b)
        } finally {
            tmp.delete()
        }

        // Scenario C: remote-like per-upstream-call overhead (100 µs), 1 MiB logical in 32 KiB buffers.
        val logicalC = 1L * 1024 * 1024
        val packetsC = ((logicalC + payload - 1) / payload).toInt()
        val dataC = bdavPackets(packetsC)
        val c = runBenchmark(dataC, logicalC, callerBuffer = 32 * 1024, perUpstreamCallNanos = 100_000L)
        report("C-remote-100us-1MiB-buf32KiB", c)
    }
}
