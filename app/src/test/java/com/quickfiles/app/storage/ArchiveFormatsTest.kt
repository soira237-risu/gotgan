package com.quickfiles.app.storage

import com.quickfiles.app.viewer.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.zip.UnicodePathExtraField
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.zip.CRC32
import kotlin.random.Random

/** Every supported container lists the same members and returns their exact bytes, in or out of archive order. */
class ArchiveFormatsTest {
    @get:Rule val temp = TemporaryFolder()
    private val members = linkedMapOf("사진/a.jpg" to ByteArray(70_000) { (it % 251).toByte() }, "사진/b.txt" to "두 번째".toByteArray(), "readme.md" to "# hi".toByteArray())

    private fun tar(out: OutputStream, withLink: Boolean = false) = TarArchiveOutputStream(out).use { tar ->
        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
        tar.putArchiveEntry(TarArchiveEntry("사진/")); tar.closeArchiveEntry()
        members.forEach { (name, bytes) -> tar.putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong() }); tar.write(bytes); tar.closeArchiveEntry() }
        if (withLink) { tar.putArchiveEntry(TarArchiveEntry("escape", TarArchiveEntry.LF_SYMLINK).apply { linkName = "/etc/passwd" }); tar.closeArchiveEntry() }
    }

    private fun open(file: File) = runBlocking { ArchiveDocument.open(Files.newByteChannel(file.toPath(), StandardOpenOption.READ), ArchiveFormat.detect(file.name)!!) }

    private fun assertMembers(file: File) {
        open(file).use { archive ->
            assertEquals(listOf("사진/a.jpg", "사진/b.txt", "readme.md"), archive.entries.filter { !it.isDirectory }.map { it.name.trimEnd('/') })
            val files = archive.entries.filter { !it.isDirectory }
            // In archive order (extraction), then backwards (random previews).
            for (item in files + files.reversed()) assertArrayEquals(file.name + " " + item.name, members.getValue(item.name), archive.open(item).use { it.readBytes() })
            assertArrayEquals(members.getValue("사진/b.txt"), runBlocking { archive.preview(files[1], 1024) })
        }
    }

    @Test fun detectsFormatsByName() {
        assertEquals(ArchiveFormat.Zip, ArchiveFormat.detect("만화.CBZ"))
        assertEquals(ArchiveFormat.SevenZ, ArchiveFormat.detect("backup.7z"))
        assertEquals(ArchiveFormat.Tar(null), ArchiveFormat.detect("src.tar"))
        assertEquals(ArchiveFormat.Tar(Compression.GZIP), ArchiveFormat.detect("src.tar.gz"))
        assertEquals(ArchiveFormat.Tar(Compression.GZIP), ArchiveFormat.detect("src.tgz"))
        assertEquals(ArchiveFormat.Tar(Compression.XZ), ArchiveFormat.detect("src.tar.xz"))
        assertEquals(ArchiveFormat.Tar(Compression.BZIP2), ArchiveFormat.detect("src.tbz2"))
        assertEquals(ArchiveFormat.Tar(Compression.ZSTD), ArchiveFormat.detect("src.tar.zst"))
        assertEquals(ArchiveFormat.Single(Compression.GZIP, "log.txt"), ArchiveFormat.detect("log.txt.gz"))
        assertNull(ArchiveFormat.detect("image.svgz")); assertNull(ArchiveFormat.detect(".zip")); assertNull(ArchiveFormat.detect("movie.ts"))
        assertEquals("photos", archiveStem("photos.tar.gz")); assertEquals("photos", archiveStem("photos.zip")); assertEquals("noext", archiveStem("noext"))
        assertTrue(FileEntry(StorageLocation(LOCAL_SOURCE, "a.tar.xz"), "a.tar.xz", false).isArchive)
    }

    @Test fun tarInEveryCompression() {
        assertMembers(temp.newFile("plain.tar").also { tar(it.outputStream()) })
        assertMembers(temp.newFile("a.tar.gz").also { tar(GzipCompressorOutputStream(it.outputStream())) })
        assertMembers(temp.newFile("a.tar.xz").also { tar(XZCompressorOutputStream(it.outputStream())) })
        assertMembers(temp.newFile("a.tar.bz2").also { tar(BZip2CompressorOutputStream(it.outputStream())) })
        assertMembers(temp.newFile("a.tar.zst").also { tar(ZstdCompressorOutputStream(it.outputStream())) })
    }

    @Test fun zip() {
        val file = temp.newFile("a.zip")
        ZipArchiveOutputStream(file).use { zip ->
            zip.putArchiveEntry(ZipArchiveEntry("사진/")); zip.closeArchiveEntry()
            members.forEach { (name, bytes) -> zip.putArchiveEntry(ZipArchiveEntry(name)); zip.write(bytes); zip.closeArchiveEntry() }
        }
        assertMembers(file)
    }

    /** Records which 1 MiB blocks are read, as ContentCache.channel fetches a remote file. */
    private class BlockCountingChannel(private val inner: SeekableByteChannel) : SeekableByteChannel by inner {
        val blocks = sortedSetOf<Long>()
        override fun read(dst: ByteBuffer): Int {
            val start = inner.position(); val n = inner.read(dst)
            if (n > 0) for (block in start / BLOCK..(start + n - 1) / BLOCK) blocks += block
            return n
        }
        companion object { const val BLOCK = 1024L * 1024 }
    }

    @Test fun listingAZipReadsOnlyItsCentralDirectory() = runBlocking {
        // A CBZ of 1.1 MiB pages: reading every local header touched a block per page before the list could show.
        val random = Random(7); val pages = (1..20).associate { "%02d.jpg".format(it) to random.nextBytes(1_100_000) }
        val file = temp.newFile("pages.cbz")
        ZipArchiveOutputStream(file).use { zip ->
            pages.forEach { (name, bytes) ->
                zip.putArchiveEntry(ZipArchiveEntry(name).apply { method = ZipArchiveEntry.STORED; size = bytes.size.toLong(); crc = CRC32().apply { update(bytes) }.value })
                zip.write(bytes); zip.closeArchiveEntry()
            }
        }
        val total = (file.length() + BlockCountingChannel.BLOCK - 1) / BlockCountingChannel.BLOCK
        val channel = BlockCountingChannel(Files.newByteChannel(file.toPath(), StandardOpenOption.READ))
        ArchiveDocument.open(channel, ArchiveFormat.Zip).use { archive ->
            val listed = channel.blocks.size
            println("zip open: $listed of $total blocks read ${channel.blocks}")
            assertEquals(pages.keys.toList(), archive.entries.map { it.name })
            assertTrue("opening read $listed of $total blocks", listed <= 2)
            for (index in listOf(12, 0, 19, 12)) {
                val item = archive.entries[index]
                assertArrayEquals(item.name, pages.getValue(item.name), archive.preview(item, 2_000_000))
            }
            println("zip after 3 pages: ${channel.blocks.size} of $total blocks")
        }
    }

    @Test fun zipNamesWithoutTheUtf8FlagUseTheUnicodePathField() {
        // Korean Windows tools write CP949 names without the UTF-8 flag and keep the real name in the InfoZIP Unicode Path field.
        val file = temp.newFile("legacy.zip")
        val contents = mapOf("한글 폴더/" to ByteArray(0), "한글 폴더/사진 01.jpg" to "first".toByteArray(), "메모.txt" to "second".toByteArray(), "plain.txt" to "third".toByteArray())
        ZipArchiveOutputStream(file).use { zip ->
            zip.setEncoding("MS949"); zip.setUseLanguageEncodingFlag(false)
            contents.forEach { (name, bytes) ->
                val entry = ZipArchiveEntry(name)
                // A Unicode Path field written for other name bytes (the name was changed afterwards) must be ignored.
                val stale = name == "plain.txt"
                if (stale) entry.addExtraField(UnicodePathExtraField("stale.txt", "stale.txt".toByteArray()))
                zip.setCreateUnicodeExtraFields(if (stale) ZipArchiveOutputStream.UnicodeExtraFieldPolicy.NEVER else ZipArchiveOutputStream.UnicodeExtraFieldPolicy.ALWAYS)
                zip.putArchiveEntry(entry); zip.write(bytes); zip.closeArchiveEntry()
            }
        }
        open(file).use { archive ->
            assertEquals(contents.keys.toList(), archive.entries.map { it.name })
            assertEquals(listOf(true, false, false, false), archive.entries.map { it.isDirectory })
            for (item in archive.entries.filterNot { it.isDirectory }.reversed()) assertArrayEquals(item.name, contents.getValue(item.name), archive.open(item).use { it.readBytes() })
        }
    }

    @Test fun sevenZ() {
        val file = temp.newFile("a.7z")
        SevenZOutputFile(file).use { out ->
            members.forEach { (name, bytes) -> out.putArchiveEntry(out.createArchiveEntry(temp.newFile().apply { writeBytes(bytes) }, name)); out.write(bytes); out.closeArchiveEntry() }
        }
        assertMembers(file)
    }

    @Test fun singleCompressedFileHoldsOneMember() {
        val file = temp.newFile("server.log.gz")
        GzipCompressorOutputStream(file.outputStream()).use { it.write("line1\nline2\n".toByteArray()) }
        open(file).use { archive ->
            assertEquals(listOf("server.log"), archive.entries.map { it.name })
            assertEquals("line1\nline2\n", archive.open(archive.entries.single()).use { String(it.readBytes()) })
        }
    }

    @Test fun tarLinksAreLeftOutAndTraversalIsRejected() {
        val links = temp.newFile("links.tar").also { tar(it.outputStream(), withLink = true) }
        open(links).use { archive -> assertTrue(archive.entries.none { it.name == "escape" }) }
        val evil = temp.newFile("evil.tar")
        TarArchiveOutputStream(evil.outputStream()).use { tar -> tar.putArchiveEntry(TarArchiveEntry("../outside.txt").apply { size = 1 }); tar.write(1); tar.closeArchiveEntry() }
        assertThrows(IllegalArgumentException::class.java) { open(evil) }
    }

    @Test fun mislabelledFilesFailWithAReadableError() {
        val fake = temp.newFile("fake.tar.gz").apply { writeText("not gzip at all") }
        val error = assertThrows(StorageException::class.java) { open(fake) }
        assertEquals(StorageError.READ, error.kind)
    }

    @Test fun overlappingPreviewsOfOneTarEachGetTheirOwnBytes() = runBlocking {
        // Paging quickly starts a new preview while the previous read still runs; the tar cursor is shared.
        val doc = open(temp.newFile("pages.tar.gz").also { tar(GzipCompressorOutputStream(it.outputStream())) })
        doc.use {
            val files = doc.entries.filterNot { it.isDirectory }
            val reads = (1..40).map { i -> val item = files[i % files.size]; item to async(Dispatchers.IO) { doc.preview(item, 1_000_000) } }
            for ((item, read) in reads) assertArrayEquals(item.name, members.getValue(item.name), read.await())
        }
    }
}
