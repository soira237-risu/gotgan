package com.quickfiles.app.storage

import com.quickfiles.app.ui.ProgressPacer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

class InboxReceiveGuardTest {
    private class ChunkStream(private val total: Long, private val chunk: Int) : InputStream() {
        private var pos = 0L
        override fun read(): Int = if (pos >= total) -1 else (pos++ and 0xff).toInt()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= total) return -1
            val n = minOf(len.toLong(), chunk.toLong(), total - pos).toInt()
            for (i in 0 until n) b[off + i] = ((pos + i) and 0xff).toByte()
            pos += n
            return n
        }
    }

    private class Sink : java.io.OutputStream() {
        var bytes = 0L
        override fun write(b: Int) { bytes++ }
        override fun write(b: ByteArray, off: Int, len: Int) { bytes += len }
    }

    private fun assertNoSpace(block: () -> Unit) {
        val e = assertThrows(StorageException::class.java) { block() }
        assertEquals(StorageError.NO_SPACE, e.kind)
        assertEquals("받은 파일을 보관할 저장 공간이 부족합니다.", e.message)
    }

    @Test fun tightSpaceAcceptsWhatFitsAndRejectsWhatDoesNot() {
        // 512 KiB free: a 400 KiB file fits, a 600 KiB file is rejected exactly as before.
        var free = 512L * 1024
        var calls = 0
        val okSpace = InboxSpaceGuard(usableSpace = { calls++; free })
        val copied = copyIncomingStream(
            ChunkStream(400L * 1024, 8 * 1024),
            Sink(),
            ByteArray(128 * 1024),
            okSpace,
            {},
        ) { n -> free -= n }
        assertEquals(400L * 1024, copied)
        assertTrue("tight space must recheck every block (calls=$calls)", calls >= 50)

        free = 512L * 1024
        calls = 0
        val fullSpace = InboxSpaceGuard(usableSpace = { calls++; free })
        assertNoSpace {
            copyIncomingStream(
                ChunkStream(600L * 1024, 8 * 1024),
                Sink(),
                ByteArray(128 * 1024),
                fullSpace,
                {},
            ) { n -> free -= n }
        }
        assertEquals(0L, free)
    }

    @Test fun freeSpaceDroppingMidTransferIsCaughtAfterRecheck() {
        // Plenty of space at start (100 GiB), then another app fills the disk just before the 8 MiB recheck.
        var free = 100L * 1024 * 1024 * 1024
        var written = 0L
        var calls = 0
        val space = InboxSpaceGuard(usableSpace = { calls++; free })
        val out = Sink()
        assertNoSpace {
            copyIncomingStream(
                ChunkStream(64L * 1024 * 1024, 8 * 1024),
                out,
                ByteArray(128 * 1024),
                space,
                {},
            ) { n ->
                written += n
                free -= n
                if (written >= 7L * 1024 * 1024) free = 4 * 1024 // suddenly almost full
            }
        }
        assertTrue("must fail promptly at the next recheck (written=$written)", written < 8L * 1024 * 1024 + 64 * 1024)
        assertTrue("statfs only occasionally before the drop (calls=$calls)", calls <= 3)
    }

    @Test fun freeSpaceDroppingInsideTightZoneIsCaughtOnNextBlock() {
        var free = 512L * 1024
        val space = InboxSpaceGuard(usableSpace = { free })
        val out = Sink()
        assertNoSpace {
            copyIncomingStream(
                ChunkStream(400L * 1024, 8 * 1024),
                out,
                ByteArray(128 * 1024),
                space,
                {},
            ) { n ->
                free -= n
                if (out.bytes >= 64L * 1024) free = 1024
            }
        }
        assertTrue(out.bytes <= 72L * 1024)
    }

    @Test fun ampleSpaceChecksStatfsRarely() {
        var free = 100L * 1024 * 1024 * 1024
        var calls = 0
        val space = InboxSpaceGuard(usableSpace = { calls++; free })
        val copied = copyIncomingStream(
            ChunkStream(64L * 1024 * 1024, 8 * 1024),
            Sink(),
            ByteArray(128 * 1024),
            space,
            {},
        ) { n -> free -= n }
        assertEquals(64L * 1024 * 1024, copied)
        assertTrue("expected about one statfs per 8 MiB, got $calls", calls in 1..10)
    }

    @Test fun emptyStreamNeverAsksForFreeSpace() {
        var calls = 0
        val space = InboxSpaceGuard(usableSpace = { calls++; 100L * 1024 * 1024 })
        val copied = copyIncomingStream(ChunkStream(0, 1024), Sink(), ByteArray(128 * 1024), space, {}, {})
        assertEquals(0L, copied)
        assertEquals(0, calls)
    }

    @Test fun cancellationIsCheckedBeforeEveryRead() {
        var checks = 0
        val stream = ChunkStream(64L * 1024, 8 * 1024)
        val copyOut = ByteArrayOutputStream()
        copyIncomingStream(
            stream,
            copyOut,
            ByteArray(128 * 1024),
            InboxSpaceGuard({ 100L * 1024 * 1024 }),
            { checks++ },
            {},
        )
        assertEquals(9, checks) // 8 reads + the read that returns EOF
        assertEquals(64L * 1024, copyOut.size().toLong())
    }

    @Test fun reusedBufferKeepsMultiFileBatchByteForByteParity() {
        // A shared buffer must never leak bytes from one file into the next, even when the next is shorter.
        val files = listOf(
            "a.bin" to ByteArray(300 * 1024) { (it * 7 + 3).toByte() },
            "b.bin" to ByteArray(10) { (it + 100).toByte() },
            "c.bin" to ByteArray(128 * 1024) { (255 - it).toByte() },
            "d.bin" to ByteArray(0),
            "e.bin" to ByteArray(129 * 1024) { (it xor 0x5a).toByte() },
        )
        val sharedBuffer = ByteArray(128 * 1024)
        val space = InboxSpaceGuard({ 100L * 1024 * 1024 })
        var written = 0L
        val progress = mutableListOf<Long>()
        val outputs = files.map { (_, bytes) ->
            val out = ByteArrayOutputStream()
            val copied = copyIncomingStream(
                ByteArrayInputStream(bytes),
                out,
                sharedBuffer,
                space,
                {},
            ) { n ->
                written += n
                progress += written
            }
            assertEquals(bytes.size.toLong(), copied)
            assertArrayEquals("file mismatch at ${outputsSize(out)}", bytes, out.toByteArray())
            out.toByteArray()
        }
        assertEquals(files.size, outputs.size)
        assertTrue(progress.isNotEmpty())
    }

    private fun outputsSize(out: ByteArrayOutputStream) = out.size()

    @Test fun progressPacerDeliversFirstPeriodicAndAlwaysFinal() {
        var now = 0L
        val pacer = ProgressPacer(intervalNanos = 100_000_000, now = { now })
        // First update always passes, even at t=0.
        assertTrue(pacer.shouldEmit(8 * 1024, 1024 * 1024))
        // Within the window: suppressed.
        now += 20_000_000
        assertFalse(pacer.shouldEmit(16 * 1024, 1024 * 1024))
        now += 20_000_000
        assertFalse(pacer.shouldEmit(24 * 1024, 1024 * 1024))
        // Window elapsed: passes.
        now += 70_000_000
        assertTrue(pacer.shouldEmit(32 * 1024, 1024 * 1024))
        // Final completion passes immediately, even within the interval.
        now += 1_000_000
        assertTrue(pacer.shouldEmit(1024 * 1024, 1024 * 1024))
        // Unknown total still paces intermediate updates.
        now += 1_000_000
        assertFalse(pacer.shouldEmit(2048 * 1024, null))
        now += 100_000_000
        assertTrue(pacer.shouldEmit(3072 * 1024, null))
    }
}
