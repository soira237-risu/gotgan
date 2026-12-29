package com.quickfiles.app.viewer

import com.quickfiles.app.storage.StorageError
import com.quickfiles.app.storage.StorageException
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.Random
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchivePreviewCacheTest {
    @get:Rule val temp = TemporaryFolder()

    private class CountingChannel(private val inner: SeekableByteChannel) : SeekableByteChannel {
        var bytesRead = 0L
            private set
        var readCalls = 0L
            private set
        fun reset() { bytesRead = 0; readCalls = 0 }
        override fun read(dst: ByteBuffer): Int {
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

    private fun pageBytes(index: Int, size: Int = 16 * 1024): ByteArray {
        val bytes = ByteArray(size)
        Random(0xC0FFEE_1234L + index).nextBytes(bytes)
        ByteBuffer.wrap(bytes, 0, 4).putInt(index)
        return bytes
    }

    private fun createTarGz(file: File, count: Int, pageSize: Int = 16 * 1024): List<ByteArray> {
        val pages = (0 until count).map { pageBytes(it, pageSize) }
        TarArchiveOutputStream(GzipCompressorOutputStream(file.outputStream())).use { tar ->
            pages.forEachIndexed { i, data ->
                tar.putArchiveEntry(TarArchiveEntry("pages/%04d.bin".format(Locale.ROOT, i)).apply { size = data.size.toLong() })
                tar.write(data)
                tar.closeArchiveEntry()
            }
        }
        return pages
    }

    private fun createZip(file: File, sizes: List<Int>): List<ByteArray> {
        val pages = sizes.mapIndexed { index, size -> pageBytes(index, size) }
        ZipOutputStream(file.outputStream().buffered(64 * 1024)).use { zip ->
            zip.setLevel(Deflater.BEST_SPEED)
            pages.forEachIndexed { i, data ->
                zip.putNextEntry(ZipEntry("pages/%04d.bin".format(Locale.ROOT, i)))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return pages
    }

    private fun open(file: File, format: ArchiveFormat): Pair<ArchiveDocument, CountingChannel> {
        val channel = CountingChannel(Files.newByteChannel(file.toPath(), StandardOpenOption.READ))
        return runBlocking { ArchiveDocument.open(channel, format) } to channel
    }

    @Test fun cachedAndUncachedPreviewsAreByteForByteIdentical() = runBlocking {
        val file = temp.newFile("pages.tar.gz")
        val pages = createTarGz(file, 20)
        val (doc, channel) = open(file, ArchiveFormat.Tar(Compression.GZIP))
        doc.use {
            val files = doc.entries.filterNot { it.isDirectory }
            for (index in listOf(5, 19, 5, 0, 19, 10, 5)) {
                val preview = doc.preview(files[index], 1024 * 1024)
                assertArrayEquals("preview page $index", pages[index], preview)
                // A fresh direct stream bypasses the preview cache and must still return the same bytes.
                val direct = doc.open(files[index]).use { it.readBytes() }
                assertArrayEquals("open page $index", pages[index], direct)
            }
            // Equal-but-not-identical ArchiveItem still resolves through the same entry.
            val equalCopy = files[5].copy()
            assertArrayEquals(pages[5], doc.preview(equalCopy, 1024 * 1024))
            channel.reset()
            assertArrayEquals(pages[5], doc.preview(files[5], 1024 * 1024))
            assertEquals("cached page needs no channel reads", 0, channel.readCalls)
            assertEquals(0L, channel.bytesRead)
        }
    }

    @Test fun smallerLimitPreviewIsNotReusedForLargerOrSmallerLimits() = runBlocking {
        val file = temp.newFile("limits.zip")
        val pages = createZip(file, listOf(4096, 4096))
        val (doc, channel) = open(file, ArchiveFormat.Zip)
        doc.use {
            val files = doc.entries.filterNot { it.isDirectory }
            val first = files[0]

            // Too small: throws and must not enter the cache.
            val tooSmall = runCatching { doc.preview(first, 100) }.exceptionOrNull()
            assertTrue(tooSmall is StorageException)
            assertEquals(StorageError.TOO_LARGE, (tooSmall as StorageException).kind)
            assertEquals(0, doc.cachedPreviewEntries)
            assertEquals(0L, doc.cachedPreviewBytes)

            // Larger limit succeeds and caches the complete member.
            assertArrayEquals(pages[0], doc.preview(first, 4096))
            assertEquals(1, doc.cachedPreviewEntries)
            assertEquals(4096L, doc.cachedPreviewBytes)

            // The complete cached member also satisfies a larger limit without reading the archive again.
            channel.reset()
            assertArrayEquals(pages[0], doc.preview(first, 64 * 1024))
            assertEquals(0, channel.readCalls)

            // A smaller limit than the cached bytes must still enforce the limit instead of returning it.
            val smaller = runCatching { doc.preview(first, 4095) }.exceptionOrNull()
            assertTrue(smaller is StorageException)
            assertEquals(StorageError.TOO_LARGE, (smaller as StorageException).kind)
            assertTrue(channel.readCalls > 0)
        }
    }

    @Test fun lruEvictsByCountAndByteBudgetAndSkipsOversizedEntries() = runBlocking {
        val countFile = temp.newFile("many.zip")
        createZip(countFile, List(40) { 1024 })
        val (countDoc, countChannel) = open(countFile, ArchiveFormat.Zip)
        countDoc.use {
            val files = countDoc.entries.filterNot { it.isDirectory }
            for (item in files) countDoc.preview(item, 1024)
            assertEquals(ArchiveDocument.PREVIEW_CACHE_MAX_ENTRIES, countDoc.cachedPreviewEntries)
            assertEquals(ArchiveDocument.PREVIEW_CACHE_MAX_ENTRIES * 1024L, countDoc.cachedPreviewBytes)
            // First entries were evicted; the most recent one is still a cache hit.
            countChannel.reset()
            countDoc.preview(files.last(), 1024)
            assertEquals(0, countChannel.readCalls)
            countChannel.reset()
            countDoc.preview(files.first(), 1024)
            assertTrue("oldest entry should have been evicted", countChannel.readCalls > 0)
        }

        val byteFile = temp.newFile("large.zip")
        val largeSize = 2 * 1024 * 1024
        createZip(byteFile, List(20) { largeSize })
        val (byteDoc, _) = open(byteFile, ArchiveFormat.Zip)
        byteDoc.use {
            val files = byteDoc.entries.filterNot { it.isDirectory }
            for (item in files) {
                assertEquals(largeSize, byteDoc.preview(item, largeSize).size)
                assertTrue(byteDoc.cachedPreviewBytes <= ArchiveDocument.PREVIEW_CACHE_MAX_BYTES)
                assertTrue(byteDoc.cachedPreviewEntries <= ArchiveDocument.PREVIEW_CACHE_MAX_ENTRIES)
            }
            assertEquals(ArchiveDocument.PREVIEW_CACHE_MAX_BYTES / largeSize, byteDoc.cachedPreviewEntries.toLong())
            assertTrue(byteDoc.cachedPreviewBytes < 32L * 1024 * 1024)
        }

        val oversizedFile = temp.newFile("oversized.zip")
        val oversized = 9 * 1024 * 1024
        createZip(oversizedFile, listOf(oversized))
        val (oversizedDoc, _) = open(oversizedFile, ArchiveFormat.Zip)
        oversizedDoc.use {
            val item = oversizedDoc.entries.single()
            assertEquals(oversized, oversizedDoc.preview(item, oversized).size)
            assertEquals("entry over per-entry budget is not cached", 0, oversizedDoc.cachedPreviewEntries)
            assertEquals(0L, oversizedDoc.cachedPreviewBytes)
        }
    }

    @Test fun closeClearsCacheImmediately() = runBlocking {
        val file = temp.newFile("close.zip")
        createZip(file, List(8) { 2048 })
        val (doc, _) = open(file, ArchiveFormat.Zip)
        val files = doc.entries.filterNot { it.isDirectory }
        for (item in files) doc.preview(item, 2048)
        assertEquals(8, doc.cachedPreviewEntries)
        assertEquals(8 * 2048L, doc.cachedPreviewBytes)
        doc.close()
        assertEquals(0, doc.cachedPreviewEntries)
        assertEquals(0L, doc.cachedPreviewBytes)
    }

    @Test fun corruptPreviewErrorsAreNotCachedAndStillThrow() = runBlocking {
        // Valid ZIP directory with deflate data bytes corrupted in place.
        val file = temp.newFile("corrupt.zip")
        val payload = ByteArray(64 * 1024) { (it % 251).toByte() }
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("page.bin"))
            zip.write(payload)
            zip.closeEntry()
        }
        val bytes = file.readBytes()
        assertEquals('P'.code.toByte(), bytes[0])
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val nameLength = header.getShort(26).toInt() and 0xffff
        val extraLength = header.getShort(28).toInt() and 0xffff
        val dataStart = 30 + nameLength + extraLength
        for (i in dataStart + 2 until dataStart + 16) bytes[i] = (bytes[i].toInt() xor 0x5A).toByte()
        file.writeBytes(bytes)

        val (doc, _) = open(file, ArchiveFormat.Zip)
        doc.use {
            val item = doc.entries.single()
            repeat(2) {
                val error = runCatching { doc.preview(item, 64 * 1024) }.exceptionOrNull()
                assertTrue("corrupt preview must throw an IO error", error is java.io.IOException)
                assertEquals("failed preview must not be cached", 0, doc.cachedPreviewEntries)
                assertEquals(0L, doc.cachedPreviewBytes)
            }
        }

        // Truncated gzip single member: opening succeeds on a valid header, preview fails cleanly and is not cached.
        val gz = temp.newFile("truncated.log.gz")
        val raw = ByteArray(256 * 1024) { (it % 199).toByte() }
        val compressed = ByteArrayOutputStream()
        GzipCompressorOutputStream(compressed).use { it.write(raw) }
        val full = compressed.toByteArray()
        gz.writeBytes(full.copyOf(full.size / 2))
        val openResult = runCatching { open(gz, ArchiveFormat.Single(Compression.GZIP, "truncated.log")) }
        if (openResult.isSuccess) {
            val (gzDoc, _) = openResult.getOrThrow()
            gzDoc.use {
                repeat(2) {
                    runCatching { runBlocking { gzDoc.preview(gzDoc.entries.single(), 1024 * 1024) } }
                    assertEquals("failed preview must not be cached", 0, gzDoc.cachedPreviewEntries)
                    assertEquals(0L, gzDoc.cachedPreviewBytes)
                }
            }
        } else {
            val error = openResult.exceptionOrNull()
            assertTrue("truncated gzip open should fail as a storage read error", error is StorageException && error.kind == StorageError.READ)
        }
    }

    @Test fun concurrentPreviewsStayConsistentWithCache() = runBlocking {
        val file = temp.newFile("concurrent.tar.gz")
        val pages = createTarGz(file, 10)
        val (doc, _) = open(file, ArchiveFormat.Tar(Compression.GZIP))
        doc.use {
            val files = doc.entries.filterNot { it.isDirectory }
            val reads = (1..30).map { i ->
                val index = (i * 3) % files.size
                index to async(Dispatchers.IO) { doc.preview(files[index], 64 * 1024) }
            }
            for ((index, read) in reads) assertArrayEquals(pages[index], read.await())
            assertTrue(doc.cachedPreviewEntries <= ArchiveDocument.PREVIEW_CACHE_MAX_ENTRIES)
            assertTrue(doc.cachedPreviewBytes <= ArchiveDocument.PREVIEW_CACHE_MAX_BYTES)
        }
    }
}
