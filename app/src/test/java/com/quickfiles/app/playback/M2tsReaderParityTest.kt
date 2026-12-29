package com.quickfiles.app.playback

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.random.Random

/**
 * Byte-for-byte parity and bounded-length safety checks for the batched [M2tsReader]
 * against the original per-packet unbuffered implementation.
 */
class M2tsReaderParityTest {
    private val packet = M2tsLayout.PACKET
    private val payload = M2tsLayout.PAYLOAD
    private val header = M2tsLayout.HEADER

    private fun bdav(packetCount: Int): ByteArray {
        val data = ByteArray(packetCount * packet)
        for (p in 0 until packetCount) {
            val base = p * packet
            for (h in 0 until header) data[base + h] = (0xA0 + h + p).toByte()
            data[base + header] = 0x47.toByte()
            for (i in 1 until payload) data[base + header + i] = ((p * 31 + i * 7) and 0xFF).toByte()
        }
        return data
    }

    private fun strippedOf(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var p = 0
        while (p + header <= data.size) {
            val end = minOf(p + packet, data.size)
            val from = p + header
            if (from < end) out.write(data, from, end - from)
            p += packet
        }
        return out.toByteArray()
    }

    /** Verbatim old implementation used as the byte-for-byte parity oracle. */
    private class ReferenceReader(
        logicalStart: Long,
        private var remaining: Long,
        private val upstream: (ByteArray, Int, Int) -> Int,
    ) {
        private var payloadLeft = M2tsLayout.PAYLOAD - (logicalStart % M2tsLayout.PAYLOAD).toInt()
        private val header = ByteArray(M2tsLayout.HEADER)

        fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) return END
            if (payloadLeft == 0) {
                var skipped = 0
                while (skipped < M2tsLayout.HEADER) {
                    val n = upstream(this.header, skipped, M2tsLayout.HEADER - skipped)
                    if (n < 0) return END
                    skipped += n
                }
                payloadLeft = M2tsLayout.PAYLOAD
            }
            var wanted = minOf(length, payloadLeft)
            if (remaining > 0) wanted = minOf(wanted.toLong(), remaining).toInt()
            val n = upstream(buffer, offset, wanted)
            if (n < 0) return END
            payloadLeft -= n
            if (remaining > 0) remaining -= n
            return n
        }

        companion object { const val END = -1 }
    }

    /**
     * Drives a reader to END, returning the concatenated output and physical bytes consumed.
     * When [boundedPhysicalLimit] >= 0, also asserts the reader never requests past that limit.
     */
    private fun drain(
        data: ByteArray,
        physicalStart: Int,
        logicalStart: Long,
        remaining: Long,
        callerSize: Int,
        trickle: (java.util.Random) -> Int = { Int.MAX_VALUE },
        boundedPhysicalLimit: Long = -1L,
        seed: Long = logicalStart * 31 + remaining + callerSize,
    ): Pair<ByteArray, Int> {
        val random = java.util.Random(seed)
        var cursor = physicalStart
        var consumed = 0
        val reader = M2tsReader(logicalStart, remaining) { buffer, offset, wanted ->
            if (boundedPhysicalLimit >= 0) {
                val consumedAfter = (cursor - physicalStart).toLong() + wanted
                assertTrue(
                    "request over-reads bounded physical length: consumed=$consumed, wanted=$wanted, limit=$boundedPhysicalLimit",
                    consumedAfter <= boundedPhysicalLimit,
                )
            }
            if (cursor >= data.size) return@M2tsReader -1
            val max = minOf(wanted, trickle(random))
            if (max <= 0) return@M2tsReader 0
            val n = minOf(max, data.size - cursor)
            System.arraycopy(data, cursor, buffer, offset, n)
            cursor += n
            consumed += n
            n
        }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(callerSize)
        while (true) {
            val n = reader.read(buffer, 0, buffer.size)
            if (n == M2tsReader.END) break
            assertTrue("read returned $n", n > 0)
            out.write(buffer, 0, n)
        }
        return out.toByteArray() to consumed
    }

    private fun referenceDrain(
        data: ByteArray,
        physicalStart: Int,
        logicalStart: Long,
        remaining: Long,
        callerSize: Int,
    ): ByteArray {
        var cursor = physicalStart
        val reader = ReferenceReader(logicalStart, remaining) { buffer, offset, wanted ->
            if (cursor >= data.size) -1
            else minOf(wanted, data.size - cursor).also { n ->
                System.arraycopy(data, cursor, buffer, offset, n)
                cursor += n
            }
        }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(callerSize)
        while (true) {
            val n = reader.read(buffer, 0, buffer.size)
            if (n == ReferenceReader.END) break
            assertTrue(n > 0)
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    @Test
    fun parityAcrossEveryPacketOffsetReadSizeAndBoundedLength() {
        val data = bdav(8)
        val stripped = strippedOf(data)
        // Starting offsets 0..575 cover all 188 byte positions across packets 0, 1 and 2.
        for (start in 0..575) {
            val logicalStart = start.toLong()
            val physicalStart = M2tsLayout.physical(logicalStart).toInt()
            val remainingChoices = listOf(0L, 1L, 187L, 188L, 189L, 1000L, 100_000L, stripped.size - logicalStart, -1L)
            for (remaining in remainingChoices) {
                val expectedEnd = when {
                    remaining == 0L -> logicalStart
                    remaining < 0L -> stripped.size.toLong()
                    else -> minOf(stripped.size.toLong(), logicalStart + remaining)
                }
                val expected = stripped.copyOfRange(logicalStart.toInt(), expectedEnd.toInt())
                val boundedLimit = if (remaining > 0L) {
                    minOf(M2tsLayout.physicalLength(logicalStart, remaining), (data.size - physicalStart).toLong())
                } else -1L
                for (callerSize in listOf(1, 2, 3, 4, 187, 188, 189, 1000, 32768, 65536, 131072)) {
                    val (actual, consumed) = drain(
                        data, physicalStart, logicalStart, remaining, callerSize,
                        boundedPhysicalLimit = if (remaining > 0L) M2tsLayout.physicalLength(logicalStart, remaining) else -1L,
                    )
                    assertArrayEquals(
                        "start=$start remaining=$remaining callerSize=$callerSize",
                        expected, actual,
                    )
                    if (remaining > 0L) {
                        // Bounded read must consume exactly the physical bytes needed (capped by actual EOF).
                        assertEquals(
                            "consumed start=$start remaining=$remaining callerSize=$callerSize",
                            boundedLimit, consumed.toLong(),
                        )
                    }
                    val reference = referenceDrain(data, physicalStart, logicalStart, remaining, callerSize)
                    assertArrayEquals(
                        "reference start=$start remaining=$remaining callerSize=$callerSize",
                        reference, actual,
                    )
                }
            }
        }
    }

    @Test
    fun parityUnderAdverseTrickleUpstream() {
        val data = bdav(16)
        val stripped = strippedOf(data)
        val patterns: List<Pair<String, (java.util.Random) -> Int>> = listOf(
            "one" to { _ -> 1 },
            "three" to { _ -> 3 },
            "five" to { _ -> 5 },
            "seven-plus-header" to { _ -> header + 3 },
            "random-1..500" to { r -> r.nextInt(500) + 1 },
        )
        val starts = listOf(0L, 1L, 3L, 186L, 187L, 188L, 189L, 375L, 376L, 188L * 5 + 17)
        val lengths = listOf(-1L, 0L, 1L, 3L, 187L, 188L, 189L, 1000L, 100_000L)
        for ((name, trickle) in patterns) {
            for (start in starts) {
                if (start >= stripped.size) continue
                val physicalStart = M2tsLayout.physical(start).toInt()
                for (remaining in lengths) {
                    val expectedEnd = when {
                        remaining == 0L -> start
                        remaining < 0L -> stripped.size.toLong()
                        else -> minOf(stripped.size.toLong(), start + remaining)
                    }
                    val expected = stripped.copyOfRange(start.toInt(), expectedEnd.toInt())
                    for (callerSize in listOf(1, 5, 97, 188, 32768)) {
                        val (actual, consumed) = drain(
                            data, physicalStart, start, remaining, callerSize,
                            trickle = trickle,
                            boundedPhysicalLimit = if (remaining > 0L) M2tsLayout.physicalLength(start, remaining) else -1L,
                        )
                        assertArrayEquals(
                            "trickle=$name start=$start remaining=$remaining callerSize=$callerSize",
                            expected, actual,
                        )
                        if (remaining > 0L) {
                            val expectedPhysical = minOf(
                                M2tsLayout.physicalLength(start, remaining),
                                (data.size - physicalStart).toLong(),
                            )
                            assertEquals(
                                "trickle=$name consumed=$consumed start=$start remaining=$remaining",
                                expectedPhysical, consumed.toLong(),
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun truncatedFilesAtEveryHeaderAndPayloadBoundary() {
        val full = bdav(4)
        val cutPoints = linkedSetOf(
            0, 1, 2, 3, 4, 5,
            header + payload - 1,
            header + payload,
            packet, packet + 1, packet + 2, packet + 3, packet + header,
            packet + header + 1,
            packet + header + payload - 1,
            packet + header + payload,
            2 * packet, full.size - 1, full.size,
        )
        for (cut in cutPoints.filter { it in 0..full.size }) {
            val truncated = full.copyOf(cut)
            val expected = strippedOf(truncated)
            for (start in listOf(0L, 1L, 3L, 187L, 188L, 189L)) {
                if (start > expected.size) continue
                val physicalStart = M2tsLayout.physical(start).toInt()
                if (physicalStart > truncated.size) continue
                for (remaining in listOf(-1L, 1L, 188L, 100_000L, (expected.size - start).toLong())) {
                    val expectedEnd = when {
                        remaining == 0L -> start
                        remaining < 0L -> expected.size.toLong()
                        else -> minOf(expected.size.toLong(), start + remaining)
                    }
                    val want = expected.copyOfRange(start.toInt(), expectedEnd.toInt())
                    for (callerSize in listOf(1, 3, 97, 188, 32768)) {
                        val (actual, _) = drain(
                            truncated, physicalStart, start, remaining, callerSize,
                            boundedPhysicalLimit = if (remaining > 0L) M2tsLayout.physicalLength(start, remaining) else -1L,
                        )
                        assertArrayEquals(
                            "cut=$cut start=$start remaining=$remaining callerSize=$callerSize",
                            want, actual,
                        )
                        assertArrayEquals(
                            "cut=$cut ref start=$start remaining=$remaining callerSize=$callerSize",
                            referenceDrain(truncated, physicalStart, start, remaining, callerSize),
                            actual,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun zeroLengthReadDoesNotCallUpstream() {
        var calls = 0
        val reader = M2tsReader(0L, 1000L) { _, _, _ -> calls++; -1 }
        assertEquals(0, reader.read(ByteArray(16), 0, 0))
        assertEquals("length==0 must not touch upstream", 0, calls)

        val second = M2tsReader(0L, 1000L) { _, _, _ -> calls++; -1 }
        assertEquals(0, second.read(ByteArray(0), 0, 0))
        assertEquals(0, calls)
    }
}
