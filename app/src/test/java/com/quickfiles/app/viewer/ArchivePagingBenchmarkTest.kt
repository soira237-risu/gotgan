package com.quickfiles.app.viewer

import com.quickfiles.app.storage.StorageError
import com.quickfiles.app.storage.StorageException
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.Random
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Host benchmark for archive paging. Measures both bytes pulled from the underlying channel and wall-clock time,
 * including a 2 ms-per-read channel that simulates a remote NAS.
 */
class ArchivePagingBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()

    private val pageSize = 16 * 1024
    private val tarPages = 300
    private val sevenPages = 80

    private class CountingChannel(private val inner: SeekableByteChannel, private val delayPerReadMs: Long = 0) : SeekableByteChannel {
        var bytesRead = 0L
            private set
        var readCalls = 0L
            private set
        private var delay = delayPerReadMs

        fun reset(delayMs: Long = delay) { bytesRead = 0; readCalls = 0; delay = delayMs }

        override fun read(dst: ByteBuffer): Int {
            if (delay > 0) Thread.sleep(delay)
            val n = inner.read(dst)
            readCalls++
            if (n > 0) bytesRead += n
            return n
        }
        override fun write(src: ByteBuffer): Int = inner.write(src)
        override fun position(): Long = inner.position()
        override fun position(newPosition: Long): SeekableByteChannel = inner.position(newPosition)
        override fun size(): Long = inner.size()
        override fun truncate(size: Long): SeekableByteChannel = inner.truncate(size)
        override fun isOpen(): Boolean = inner.isOpen
        override fun close() = inner.close()
    }

    private fun pageBytes(index: Int): ByteArray {
        val bytes = ByteArray(pageSize)
        Random(0x5EED_1234L + index).nextBytes(bytes)
        ByteBuffer.wrap(bytes, 0, 4).putInt(index)
        return bytes
    }

    private fun checkPage(index: Int, bytes: ByteArray) {
        assertEquals("page $index size", pageSize, bytes.size)
        assertEquals("page $index marker", index, ByteBuffer.wrap(bytes, 0, 4).int)
    }

    private fun createTarGz(file: File, count: Int) {
        TarArchiveOutputStream(GzipCompressorOutputStream(file.outputStream())).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            for (i in 0 until count) {
                val data = pageBytes(i)
                tar.putArchiveEntry(TarArchiveEntry("pages/%04d.bin".format(Locale.ROOT, i)).apply { size = data.size.toLong() })
                tar.write(data)
                tar.closeArchiveEntry()
            }
        }
    }

    private fun createSolidSevenZ(file: File, count: Int): Boolean {
        val candidates = listOfNotNull(System.getenv("SEVEN_ZIP"), "7z", "7za", "C:\\Program Files\\7-Zip\\7z.exe", "/usr/bin/7z")
        val scratch = temp.newFolder("7z-src")
        val pages = File(scratch, "pages").apply { mkdirs() }
        for (i in 0 until count) File(pages, "%04d.bin".format(Locale.ROOT, i)).writeBytes(pageBytes(i))
        file.delete()
        for (candidate in candidates) {
            try {
                val process = ProcessBuilder(candidate, "a", "-t7z", "-ms=on", "-mx=1", file.absolutePath, "pages")
                    .directory(scratch).redirectErrorStream(true).start()
                process.inputStream.use { it.readBytes() }
                if (process.waitFor() == 0 && file.isFile && file.length() > 0) return true
            } catch (_: Exception) {}
        }
        return false
    }

    private fun createSevenZ(file: File, count: Int) {
        val scratch = temp.newFolder("7z-fallback-src")
        SevenZOutputFile(file).use { out ->
            for (i in 0 until count) {
                val data = pageBytes(i)
                val source = File(scratch, "%04d.bin".format(Locale.ROOT, i)).apply { writeBytes(data) }
                out.putArchiveEntry(out.createArchiveEntry(source, "pages/%04d.bin".format(Locale.ROOT, i)))
                out.write(data)
                out.closeArchiveEntry()
            }
        }
    }

    private fun createLargeZip(file: File, count: Int, entrySize: Int) {
        val buffer = ByteArray(entrySize) { (it % 251).toByte() }
        ZipOutputStream(file.outputStream().buffered(64 * 1024)).use { zip ->
            zip.setLevel(Deflater.BEST_SPEED)
            for (i in 0 until count) {
                zip.putNextEntry(ZipEntry("pages/%04d.bin".format(Locale.ROOT, i)))
                zip.write(buffer)
                zip.closeEntry()
            }
        }
    }

    private fun scenario(
        name: String,
        file: File,
        format: ArchiveFormat,
        delayMs: Long = 0,
        setup: suspend (ArchiveDocument) -> Unit = {},
        body: suspend (ArchiveDocument, List<ArchiveItem>) -> Unit,
    ) {
        val channel = CountingChannel(Files.newByteChannel(file.toPath(), StandardOpenOption.READ), delayMs)
        val doc = runBlocking { ArchiveDocument.open(channel, format) }
        try {
            runBlocking { setup(doc) }
            channel.reset(delayMs)
            val start = System.nanoTime()
            runBlocking { body(doc, doc.entries.filterNot { it.isDirectory }) }
            val ms = (System.nanoTime() - start) / 1_000_000.0
            println(String.format(Locale.ROOT, "BENCH|%s|bytes=%d|reads=%d|ms=%.2f", name, channel.bytesRead, channel.readCalls, ms))
        } finally {
            doc.close()
        }
    }

    private fun previewAll(doc: ArchiveDocument, files: List<ArchiveItem>, indices: List<Int>) {
        for (index in indices) {
            val bytes = runBlocking { doc.preview(files[index], pageSize) }
            checkPage(index, bytes)
        }
    }

    @Test fun pagingBenchmark() {
        val tar = temp.newFile("comic.tar.gz").also { createTarGz(it, tarPages) }
        val seven = temp.newFile("comic.7z")
        val solidSeven = createSolidSevenZ(seven, sevenPages)
        if (!solidSeven) createSevenZ(seven, sevenPages)
        val sevenKind = if (solidSeven) "7z solid" else "7z non-solid"
        val large = temp.newFile("large.zip").also { createLargeZip(it, 300, 1024 * 1024) }

        val forward = (0 until tarPages).toList()
        val bounce = listOf(250, 249, 250, 248, 249, 250, 247, 248, 249, 250, 246, 247, 248, 249, 250, 245, 246, 247, 248, 249, 250)
        val revisit = List(10) { 250 }
        val reverse = (299 downTo 270).toList()
        val sevenBounce = listOf(70, 69, 70, 68, 69, 70, 67, 68, 69, 70)

        scenario("tar.gz forward 0..299", tar, ArchiveFormat.Tar(Compression.GZIP)) { doc, files -> previewAll(doc, files, forward) }
        scenario("tar.gz bounce 250 (20 steps)", tar, ArchiveFormat.Tar(Compression.GZIP)) { doc, files -> previewAll(doc, files, bounce) }
        scenario("tar.gz revisit 250 (10x)", tar, ArchiveFormat.Tar(Compression.GZIP)) { doc, files -> previewAll(doc, files, revisit) }
        scenario("tar.gz reverse 299..270 fresh", tar, ArchiveFormat.Tar(Compression.GZIP)) { doc, files -> previewAll(doc, files, reverse) }
        scenario("tar.gz reverse 299..270 warm", tar, ArchiveFormat.Tar(Compression.GZIP),
            setup = { doc -> previewAll(doc, doc.entries.filterNot { it.isDirectory }, forward) },
            body = { doc, files -> previewAll(doc, files, reverse) })
        scenario("tar.gz bounce 250 slow-2ms", tar, ArchiveFormat.Tar(Compression.GZIP), delayMs = 2) { doc, files -> previewAll(doc, files, bounce) }
        scenario("tar.gz revisit 250 slow-2ms", tar, ArchiveFormat.Tar(Compression.GZIP), delayMs = 2) { doc, files -> previewAll(doc, files, revisit) }
        scenario("$sevenKind bounce 70 (10 steps)", seven, ArchiveFormat.SevenZ) { doc, files -> previewAll(doc, files, sevenBounce) }
        scenario("$sevenKind revisit 70 (10x)", seven, ArchiveFormat.SevenZ) { doc, files -> previewAll(doc, files, revisit.map { 70 }) }
        scenario("$sevenKind bounce 70 slow-2ms", seven, ArchiveFormat.SevenZ, delayMs = 2) { doc, files -> previewAll(doc, files, sevenBounce) }
        scenario("zip 300x1MiB page all", large, ArchiveFormat.Zip) { doc, files ->
            for (i in files.indices) {
                val bytes = runBlocking { doc.preview(files[i], 1024 * 1024) }
                assertEquals(1024 * 1024, bytes.size)
                assertTrue(doc.cachedPreviewBytes <= ArchiveDocument.PREVIEW_CACHE_MAX_BYTES)
                assertTrue(doc.cachedPreviewBytes < 32L * 1024 * 1024)
                assertTrue(doc.cachedPreviewEntries <= ArchiveDocument.PREVIEW_CACHE_MAX_ENTRIES)
            }
        }

        val corrupt = temp.newFile("corrupt.tar.gz").apply { writeBytes(ByteArray(4096) { (it * 31).toByte() }) }
        val corruptChannel = CountingChannel(Files.newByteChannel(corrupt.toPath(), StandardOpenOption.READ))
        val start = System.nanoTime()
        try {
            runBlocking { ArchiveDocument.open(corruptChannel, ArchiveFormat.Tar(Compression.GZIP)) }
            fail("corrupt archive should fail to open")
        } catch (e: StorageException) {
            assertEquals(StorageError.READ, e.kind)
        }
        val ms = (System.nanoTime() - start) / 1_000_000.0
        println(String.format(Locale.ROOT, "BENCH|corrupt tar.gz open|error=READ|ms=%.2f", ms))
    }
}
