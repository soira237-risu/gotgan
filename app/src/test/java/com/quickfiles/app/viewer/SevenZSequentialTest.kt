package com.quickfiles.app.viewer

import com.quickfiles.app.storage.StorageError
import com.quickfiles.app.storage.StorageException
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit

/** Byte-for-byte parity for the sequential 7z cursor across solid and non-solid archives and adverse reads. */
class SevenZSequentialTest {
    private data class Member(val name: String, val isDir: Boolean, val bytes: ByteArray)

    private fun open(file: File) = runBlocking {
        ArchiveDocument.open(Files.newByteChannel(file.toPath(), StandardOpenOption.READ), ArchiveFormat.SevenZ)
    }

    private fun files(doc: ArchiveDocument) = doc.entries.filterNot { it.isDirectory }
    private fun expected(item: ArchiveItem): ByteArray = expected.getValue(item.name.trimEnd('/'))

    private fun readFull(doc: ArchiveDocument, item: ArchiveItem): ByteArray = doc.open(item).use { it.readBytes() }

    private fun assertFullForward(file: File) {
        open(file).use { doc ->
            val list = files(doc)
            assertEquals(100, list.size)
            for (item in list) assertArrayEquals(file.name + " " + item.name, expected(item), readFull(doc, item))
        }
    }

    private fun assertForwardSkipping(file: File) {
        open(file).use { doc ->
            val list = files(doc)
            for (index in listOf(0, 5, 20, 49, 99)) {
                val item = list[index]
                assertArrayEquals(file.name + " skip " + item.name, expected(item), readFull(doc, item))
            }
        }
    }

    private fun assertPartialCloseThenNext(file: File) {
        open(file).use { doc ->
            val list = files(doc)
            // Pick a large-enough entry so the first read really stops before EOF.
            var start = 0
            while (start < list.size && expected(list[start]).size < 100) start++
            assertTrue(start + 4 < list.size)

            doc.open(list[start]).use { stream ->
                val head = ByteArray(10)
                var got = 0
                while (got < head.size) {
                    val n = stream.read(head, got, head.size - got)
                    if (n < 0) break
                    got += n
                }
                assertEquals(10, got)
                assertArrayEquals(expected(list[start]).copyOf(10), head)
                // Closing the member must not disturb the shared cursor.
            }
            assertArrayEquals(file.name + " after partial " + list[start + 1].name, expected(list[start + 1]), readFull(doc, list[start + 1]))

            // Open and close without reading anything at all.
            doc.open(list[start + 2]).close()
            assertArrayEquals(file.name + " after unread " + list[start + 3].name, expected(list[start + 3]), readFull(doc, list[start + 3]))
        }
    }

    private fun assertBackwardRevisitAndForward(file: File) {
        open(file).use { doc ->
            val list = files(doc)
            for (i in 0..10) assertArrayEquals(file.name + " fwd " + i, expected(list[i]), readFull(doc, list[i]))
            // Same-entry revisit of the current cursor position.
            assertArrayEquals(file.name + " revisit 10", expected(list[10]), readFull(doc, list[10]))
            // Backward seek.
            assertArrayEquals(file.name + " back 2", expected(list[2]), readFull(doc, list[2]))
            // Forward again after a backward seek.
            assertArrayEquals(file.name + " fwd 5", expected(list[5]), readFull(doc, list[5]))
            assertArrayEquals(file.name + " fwd 15", expected(list[15]), readFull(doc, list[15]))
            // Back to the very first entry and forward once more.
            assertArrayEquals(file.name + " back 0", expected(list[0]), readFull(doc, list[0]))
            assertArrayEquals(file.name + " replay 0", expected(list[0]), readFull(doc, list[0]))
            assertArrayEquals(file.name + " replay 1", expected(list[1]), readFull(doc, list[1]))
        }
    }

    private fun assertSingleByteAndChunkReads(file: File) {
        open(file).use { doc ->
            val list = files(doc)
            for (i in listOf(0, 1, 7, 33, 64)) {
                val item = list[i]
                val expectedBytes = expected(item)
                val single = doc.open(item).use { stream ->
                    val out = ByteArrayOutputStream()
                    while (true) {
                        val b = stream.read()
                        if (b < 0) break
                        out.write(b)
                    }
                    out.toByteArray()
                }
                assertArrayEquals(file.name + " single-byte " + item.name, expectedBytes, single)

                val chunked = doc.open(item).use { stream ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(3)
                    while (true) {
                        val n = stream.read(buf, 0, buf.size)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
                assertArrayEquals(file.name + " chunked " + item.name, expectedBytes, chunked)
            }
        }
    }

    private fun assertStaleStreamDoesNotCorrupt(file: File) {
        open(file).use { doc ->
            val list = files(doc)
            var a = 0
            while (a < list.size && expected(list[a]).size < 50) a++
            assertTrue(a + 2 < list.size)
            val old = doc.open(list[a])
            val first = ByteArray(5)
            var got = 0
            while (got < first.size) {
                val n = old.read(first, got, first.size - got)
                if (n < 0) break
                got += n
            }
            assertEquals(5, got)

            val fresh = doc.open(list[a + 1])
            // The older stream must be dead now instead of reading bytes from the newer entry.
            assertEquals(-1, old.read())
            assertArrayEquals(ByteArray(0), old.readBytes())
            assertArrayEquals(file.name + " fresh " + list[a + 1].name, expected(list[a + 1]), fresh.use { it.readBytes() })
            // Reading the older stream afterwards stays dead.
            assertEquals(-1, old.read())
        }
    }

    /** One dropped read, as on a flaky NAS link, must not make every later member of a solid archive unreadable. */
    private fun assertNextMemberAfterAFailedRead(file: File) {
        val channel = FlakyChannel(Files.newByteChannel(file.toPath(), StandardOpenOption.READ))
        runBlocking { ArchiveDocument.open(channel, ArchiveFormat.SevenZ) }.use { doc ->
            val list = files(doc)
            for (i in 0..5) assertArrayEquals(expected(list[i]), readFull(doc, list[i]))
            channel.failNext = true
            var failed = -1
            for (i in 6 until list.size) {
                if (runCatching { readFull(doc, list[i]) }.isFailure) { failed = i; break }
            }
            assertTrue("the injected failure must reach a member", failed in 6 until list.size - 1)
            // Straight on to the next member first, as a viewer paging forward does; re-reading would hide a broken cursor.
            for (i in (failed + 1 until list.size) + failed) assertArrayEquals(file.name + " after failure " + list[i].name, expected(list[i]), readFull(doc, list[i]))
        }
    }

    /** Random access, which a revisit switches to, shares the same decoder underneath and must recover as well. */
    private fun assertRandomAccessRecovers(file: File) {
        val channel = FlakyChannel(Files.newByteChannel(file.toPath(), StandardOpenOption.READ))
        runBlocking { ArchiveDocument.open(channel, ArchiveFormat.SevenZ) }.use { doc ->
            val list = files(doc)
            readFull(doc, list[3]); assertArrayEquals(expected(list[1]), readFull(doc, list[1]))
            channel.failNext = true
            val failed = (2 until list.size).first { runCatching { readFull(doc, list[it]) }.isFailure }
            for (i in failed + 1 until list.size) assertArrayEquals(file.name + " after failure " + list[i].name, expected(list[i]), readFull(doc, list[i]))
        }
    }

    private class FlakyChannel(private val inner: SeekableByteChannel) : SeekableByteChannel by inner {
        var failNext = false
        override fun read(target: ByteBuffer): Int {
            if (failNext) { failNext = false; throw IOException("connection reset") }
            return inner.read(target)
        }
    }

    @Test fun nonSolidRecoversAfterAFailedRead() = assertNextMemberAfterAFailedRead(nonSolidArchive())

    @Test fun solidRecoversAfterAFailedRead() {
        assumeTrue("7z command not available; skipping solid failure recovery", cli != null)
        assertNextMemberAfterAFailedRead(solidArchive())
    }

    @Test fun nonSolidRandomAccessRecovers() = assertRandomAccessRecovers(nonSolidArchive())

    @Test fun solidRandomAccessRecovers() {
        assumeTrue("7z command not available; skipping solid random-access recovery", cli != null)
        assertRandomAccessRecovers(solidArchive())
    }

    @Test fun nonSolidForwardFullParity() = assertFullForward(nonSolidArchive())

    @Test fun solidForwardFullParity() {
        assumeTrue("7z command not available; skipping solid archive parity", cli != null)
        assertFullForward(solidArchive())
    }

    @Test fun nonSolidForwardSkipping() = assertForwardSkipping(nonSolidArchive())

    @Test fun solidForwardSkipping() {
        assumeTrue("7z command not available; skipping solid archive skipping", cli != null)
        assertForwardSkipping(solidArchive())
    }

    @Test fun nonSolidPartialCloseThenNext() = assertPartialCloseThenNext(nonSolidArchive())

    @Test fun solidPartialCloseThenNext() {
        assumeTrue("7z command not available; skipping solid partial read", cli != null)
        assertPartialCloseThenNext(solidArchive())
    }

    @Test fun nonSolidBackwardRevisitAndForward() = assertBackwardRevisitAndForward(nonSolidArchive())

    @Test fun solidBackwardRevisitAndForward() {
        assumeTrue("7z command not available; skipping solid backward seek", cli != null)
        assertBackwardRevisitAndForward(solidArchive())
    }

    @Test fun nonSolidSingleByteAndChunkReads() = assertSingleByteAndChunkReads(nonSolidArchive())

    @Test fun solidSingleByteAndChunkReads() {
        assumeTrue("7z command not available; skipping solid chunk reads", cli != null)
        assertSingleByteAndChunkReads(solidArchive())
    }

    @Test fun nonSolidStaleStreamDoesNotCorrupt() = assertStaleStreamDoesNotCorrupt(nonSolidArchive())

    @Test fun solidStaleStreamDoesNotCorrupt() {
        assumeTrue("7z command not available; skipping solid stale stream", cli != null)
        assertStaleStreamDoesNotCorrupt(solidArchive())
    }

    @Test fun truncatedAndGarbageSevenZipFailWithStorageException() {
        val garbage = File(shared.root, "garbage-${System.nanoTime()}.7z").apply { writeBytes(ByteArray(128) { it.toByte() }) }
        assertEquals(StorageError.READ, assertThrowsStorage(garbage).kind)

        val valid = nonSolidArchive()
        val truncated = File(shared.root, "truncated-${System.nanoTime()}.7z").apply {
            val bytes = valid.readBytes()
            writeBytes(bytes.copyOf(maxOf(0, bytes.size - 200)))
        }
        assertEquals(StorageError.READ, assertThrowsStorage(truncated).kind)
    }

    private fun assertThrowsStorage(file: File): StorageException {
        try {
            open(file).use { doc -> files(doc).forEach { readFull(doc, it) } }
        } catch (e: StorageException) {
            return e
        }
        throw AssertionError("expected StorageException for " + file.name)
    }

    companion object {
        @ClassRule @JvmField val shared = TemporaryFolder()
        private const val COUNT = 100

        private val members: List<Member> by lazy {
            val list = mutableListOf(Member("문서", true, ByteArray(0)), Member("빈폴더", true, ByteArray(0)))
            for (i in 0 until COUNT) {
                val name = if (i % 5 == 0) "문서/메모%03d.txt".format(i) else "사진/img%03d.bin".format(i)
                val size = when {
                    i % 13 == 0 -> 0
                    i % 17 == 0 -> 1
                    else -> 500 + (i % 23) * 600
                }
                list += Member(name, false, content(i, size))
            }
            list
        }

        private val expected: Map<String, ByteArray> by lazy {
            members.filterNot { it.isDir }.associate { it.name to it.bytes }
        }

        private val sourceDir: File by lazy {
            val dir = File(shared.root, "archive-src").apply { mkdirs() }
            for (m in members) {
                val f = File(dir, m.name)
                if (m.isDir) f.mkdirs() else { f.parentFile?.mkdirs(); f.writeBytes(m.bytes) }
            }
            dir
        }

        private fun content(index: Int, size: Int): ByteArray {
            val out = ByteArray(size)
            var s = 0x9E3779B97F4A7C15UL xor index.toULong() * 0xBF58476D1CE4E5B9UL
            for (i in out.indices) {
                s = s xor (s shl 13); s = s xor (s shr 7); s = s xor (s shl 17)
                out[i] = (s shr 24).toByte()
            }
            return out
        }

        private fun sevenZipBinary(): File? {
            val candidates = listOfNotNull(
                System.getenv("SEVEN_ZIP"),
                "7z", "7zz", "7za",
                "C:\\Program Files\\7-Zip\\7z.exe",
                "C:\\Program Files (x86)\\7-Zip\\7z.exe",
            )
            for (c in candidates) {
                if (c.contains('/') || c.contains('\\')) {
                    val f = File(c)
                    if (f.isFile) return f
                } else {
                    val path = System.getenv("PATH") ?: continue
                    for (dir in path.split(File.pathSeparator)) {
                        val f = File(dir, c)
                        if (f.isFile) return f
                        val exe = File(dir, "$c.exe")
                        if (exe.isFile) return exe
                    }
                }
            }
            return null
        }

        private val cli: File? by lazy { sevenZipBinary() }

        private val nonSolid: File by lazy {
            val file = File(shared.root, "non-solid.7z")
            SevenZOutputFile(file).use { out ->
                for (m in members) {
                    val source = File(sourceDir, m.name)
                    out.putArchiveEntry(out.createArchiveEntry(source, m.name))
                    if (!m.isDir) out.write(m.bytes)
                    out.closeArchiveEntry()
                }
            }
            file
        }

        private val solid: File by lazy {
            val file = File(shared.root, "solid.7z")
            val command = mutableListOf(cli!!.absolutePath, "a", "-t7z", "-ms=on", "-mx=1", "-y", file.absolutePath)
            command += members.map { it.name }
            val process = ProcessBuilder(command).directory(sourceDir).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (!process.waitFor(120, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw IllegalStateException("7z failed (${process.exitValue()}): $output")
            }
            file
        }

        private fun nonSolidArchive(): File = nonSolid
        private fun solidArchive(): File = solid
    }
}
