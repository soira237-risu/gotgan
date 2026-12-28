package com.quickfiles.app.playback

/**
 * BDAV MPEG-2 transport streams (.mts/.m2ts from AVCHD camcorders and Blu-ray) prefix every
 * 188-byte TS packet with a 4-byte TP_extra_header. Media3's TsExtractor only accepts 188-byte
 * packets, so playback presents these files as a plain TS stream with the headers removed.
 *
 * "Logical" positions address the stripped 188-byte stream; "physical" positions address the file.
 */
internal object M2tsLayout {
    const val PACKET = 192
    const val PAYLOAD = 188
    const val HEADER = PACKET - PAYLOAD
    private const val SYNC = 0x47.toByte()
    /** Three packets are enough to tell the two packet sizes apart without trusting a lucky sync byte. */
    const val PROBE_BYTES = PACKET * 3

    val extensions = setOf("mts", "m2ts", "m2t", "ts")

    enum class Kind { M2TS, PLAIN }

    /** Classifies the first bytes of a file; [length] may be shorter than [PROBE_BYTES] for tiny files. */
    fun detect(data: ByteArray, length: Int): Kind {
        val bdavPackets = (0 until 3).map { HEADER + it * PACKET }.filter { it < length }
        if (bdavPackets.isNotEmpty() && bdavPackets.all { data[it] == SYNC }) return Kind.M2TS
        return Kind.PLAIN
    }

    fun physical(logical: Long): Long {
        require(logical >= 0)
        return logical / PAYLOAD * PACKET + HEADER + logical % PAYLOAD
    }

    /** Number of payload bytes that lie before [physicalEnd]; also converts a file length. */
    fun logicalEnd(physicalEnd: Long): Long {
        require(physicalEnd >= 0)
        return physicalEnd / PACKET * PAYLOAD + (physicalEnd % PACKET - HEADER).coerceAtLeast(0)
    }

    /** Physical byte count needed from [physical] ([logical]) to cover [length] logical bytes. */
    fun physicalLength(logical: Long, length: Long): Long {
        require(length > 0)
        return physical(logical + length - 1) + 1 - physical(logical)
    }
}

/**
 * Strips the 4-byte headers from an upstream reader that was opened at [M2tsLayout.physical]
 * of [logicalStart]. [upstream] follows the DataSource contract: bytes read, or -1 at the end.
 */
internal class M2tsReader(logicalStart: Long, private var remaining: Long, private val upstream: (ByteArray, Int, Int) -> Int) {
    private var payloadLeft = M2tsLayout.PAYLOAD - (logicalStart % M2tsLayout.PAYLOAD).toInt()
    private var headerLeft = 0
    private val raw = ByteArray(BUFFER_SIZE)
    private var rawPos = 0
    private var rawEnd = 0

    /**
     * Physical bytes still required from the current position to deliver [remaining] logical bytes.
     * Returns [BUFFER_SIZE] when the logical length is unknown (negative).
     */
    private fun physicalRemaining(): Int {
        val left = remaining
        if (left < 0L) return BUFFER_SIZE
        if (left == 0L) return 0
        val firstPayload = minOf(left, payloadLeft.toLong())
        var need = headerLeft.toLong() + firstPayload
        val afterFirst = left - firstPayload
        if (afterFirst > 0L) {
            val full = afterFirst / M2tsLayout.PAYLOAD
            val tail = afterFirst % M2tsLayout.PAYLOAD
            need += full * M2tsLayout.PACKET + if (tail > 0L) M2tsLayout.HEADER + tail else 0L
        }
        need -= (rawEnd - rawPos).toLong()
        return need.coerceIn(0L, BUFFER_SIZE.toLong()).toInt()
    }

    /** [remaining] < 0 means the logical length is unknown. */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return END
        var written = 0
        while (written < length && remaining != 0L) {
            if (rawPos == rawEnd) {
                if (written > 0) return written
                val cap = physicalRemaining()
                if (cap <= 0) return END
                val n = upstream(raw, 0, cap)
                if (n < 0) return END
                if (n == 0) return 0
                rawPos = 0
                rawEnd = n
            }
            if (headerLeft > 0) {
                val skip = minOf(headerLeft, rawEnd - rawPos)
                rawPos += skip
                headerLeft -= skip
                continue
            }
            val available = rawEnd - rawPos
            var take = minOf(available, payloadLeft, length - written)
            if (remaining > 0L) take = minOf(take.toLong(), remaining).toInt()
            if (take > 0) {
                System.arraycopy(raw, rawPos, buffer, offset + written, take)
                rawPos += take
                written += take
                payloadLeft -= take
                if (remaining > 0L) remaining -= take
                if (payloadLeft == 0) {
                    headerLeft = M2tsLayout.HEADER
                    payloadLeft = M2tsLayout.PAYLOAD
                }
            }
        }
        return if (written > 0) written else END
    }

    companion object {
        const val END = -1
        /** Multiple of [M2tsLayout.PACKET]: 341 * 192 = 65,472 bytes (~64 KiB). */
        const val BUFFER_SIZE = 341 * M2tsLayout.PACKET
    }
}
