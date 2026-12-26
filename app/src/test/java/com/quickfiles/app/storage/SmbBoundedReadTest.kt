package com.quickfiles.app.storage

import org.junit.Assert.*
import org.junit.Test

/** The read loop behind SMB's bounded reads, against a fake server that answers like smbj's File.read. */
class SmbBoundedReadTest {
    /** A file of [size] bytes; each request is clamped to [buffer] (smbj's negotiated read size) and to [answer], or ends early with [end]. */
    private class FakeFile(val size: Int, val buffer: Int = 1024 * 1024, val answer: (Int) -> Int = { it }, val end: Int = -1) {
        val requests = mutableListOf<Int>()
        fun read(into: ByteArray, at: Int, count: Int): Int {
            requests += count
            val n = minOf(count, buffer, answer(count), size - at)
            if (n <= 0) return end
            for (i in 0 until n) into[at + i] = (at + i).toByte()
            return n
        }
    }

    private fun assertContent(bytes: ByteArray) = bytes.forEachIndexed { i, b -> assertEquals(i.toByte(), b) }

    @Test fun aThumbnailBlockIsOneRequestForExactlyItsLength() {
        val file = FakeFile(10 * 1024 * 1024)
        val bytes = SmbProvider.readUpTo(64 * 1024, file::read)
        assertEquals(64 * 1024, bytes.size); assertContent(bytes)
        assertEquals("Before: smbj's stream asked for 1 MiB and then 1 MiB more", listOf(64 * 1024), file.requests)
    }

    @Test fun aBlockOneByteOverTheReadSizeTakesTwoRequestsAndNoMore() {
        val file = FakeFile(10 * 1024 * 1024)
        val bytes = SmbProvider.readUpTo(1024 * 1024 + 1, file::read)
        assertEquals(1024 * 1024 + 1, bytes.size); assertContent(bytes)
        // Each call asks for what is still missing; smbj clamps the first to its 1 MiB buffer.
        assertEquals(listOf(1024 * 1024 + 1, 1), file.requests)
        assertEquals(2, file.requests.size)
    }

    @Test fun shortAnswersAreReadOnWithoutAskingPastTheLength() {
        val file = FakeFile(1_000_000, answer = { minOf(it, 10_000) })
        val bytes = SmbProvider.readUpTo(65_000, file::read)
        assertEquals(65_000, bytes.size); assertContent(bytes)
        assertEquals(7, file.requests.size)
        assertEquals(5_000, file.requests.last())
        // The data asked for never exceeds what the caller reads.
        file.requests.fold(0) { got, asked -> assertTrue(asked <= 65_000 - got); got + minOf(asked, 10_000) }
    }

    @Test fun theEndOfTheFileStopsTheRead() {
        val file = FakeFile(100)
        val bytes = SmbProvider.readUpTo(1000, file::read)
        assertEquals(100, bytes.size); assertContent(bytes)
        assertEquals(listOf(1000, 900), file.requests)
    }

    @Test fun anEmptyAnswerEndsTheReadInsteadOfLoopingForever() {
        // Some servers (IBM) answer the end of a file with no data and a success status instead of STATUS_END_OF_FILE.
        val file = FakeFile(100, end = 0)
        val bytes = SmbProvider.readUpTo(1000, file::read)
        assertEquals(100, bytes.size)
        assertEquals(2, file.requests.size)
    }
}
