package com.quickfiles.app.storage

import java.io.InputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parity and adverse-condition tests for [StorageAnalyzer]. */
class StorageAnalyzerParityTest {
    private val head = 64 * 1024

    private class MapProvider(
        private val folders: Map<StorageLocation, List<FileEntry>>,
        private val contents: Map<StorageLocation, ByteArray>,
        private val ranged: Boolean = true,
        private val throwUnsupportedOnOffset: Boolean = false,
        private val unreadable: Set<StorageLocation> = emptySet(),
        private val failAfterTotalBytes: Map<StorageLocation, Long> = emptyMap(),
    ) : StorageProvider {
        override val capabilities: StorageCapabilities get() = StorageCapabilities(rangedRead = ranged)
        var bytesRead = 0L
        var offsetOpens = 0
        private val totalRead = HashMap<StorageLocation, Long>()

        override suspend fun list(location: StorageLocation): List<FileEntry> =
            folders[location] ?: throw StorageException(StorageError.NOT_FOUND, "missing folder")

        override suspend fun stat(location: StorageLocation): FileEntry =
            throw StorageException(StorageError.NOT_FOUND, "unused")

        private fun openAt(location: StorageLocation, offset: Long): ReadHandle {
            if (location in unreadable) throw StorageException(StorageError.ACCESS, "unreadable")
            val bytes = contents[location] ?: throw StorageException(StorageError.ACCESS, "no content")
            if (offset < 0 || offset > bytes.size) throw StorageException(StorageError.CONFLICT, "offset out of range")
            val threshold = failAfterTotalBytes[location] ?: Long.MAX_VALUE
            val stream = object : InputStream() {
                private var position = offset.toInt()
                override fun read(): Int {
                    val one = ByteArray(1)
                    return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (len == 0) return 0
                    if (position >= bytes.size) return -1
                    val n = minOf(len, bytes.size - position)
                    val already = totalRead[location] ?: 0L
                    if (already + n > threshold) throw StorageException(StorageError.ACCESS, "unreadable mid-read")
                    System.arraycopy(bytes, position, b, off, n)
                    position += n
                    totalRead[location] = already + n
                    bytesRead += n
                    return n
                }
            }
            return ReadHandle(stream, bytes.size - offset)
        }

        override suspend fun openRead(location: StorageLocation): ReadHandle = openAt(location, 0)

        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            require(offset >= 0)
            if (throwUnsupportedOnOffset) {
                offsetOpens++
                throw StorageException(StorageError.UNSUPPORTED, "offset read unsupported")
            }
            if (!ranged) throw StorageException(StorageError.UNSUPPORTED, "ranged read unsupported")
            offsetOpens++
            return openAt(location, offset)
        }
    }

    private fun providerFor(
        entries: List<FileEntry>, contents: Map<String, ByteArray>, source: String = "parity",
        ranged: Boolean = true, throwUnsupportedOnOffset: Boolean = false,
        unreadable: Set<String> = emptySet(), failAfterTotalBytes: Map<String, Long> = emptyMap(),
    ): Pair<MapProvider, StorageLocation> {
        val root = StorageLocation(source)
        return MapProvider(
            mapOf(root to entries),
            contents.mapKeys { root.child(it.key) },
            ranged, throwUnsupportedOnOffset,
            unreadable.map { root.child(it) }.toSet(),
            failAfterTotalBytes.mapKeys { root.child(it.key) },
        ) to root
    }

    private fun file(root: StorageLocation, name: String, size: Long?): FileEntry =
        FileEntry(root.child(name), name, isDirectory = false, size = size)

    /** The original classification logic, used as the parity oracle. */
    private fun referenceUsageKind(entry: FileEntry): UsageKind = when {
        entry.isImage -> UsageKind.IMAGE
        entry.isVideo -> UsageKind.VIDEO
        entry.isAudio -> UsageKind.AUDIO
        entry.isPdf || entry.isText || entry.extension in setOf("doc", "docx", "xls", "xlsx", "ppt", "pptx", "hwp", "hwpx", "odt", "ods", "odp", "rtf", "epub") -> UsageKind.DOCUMENT
        entry.isArchive || entry.extension in setOf("7z", "rar", "tar", "gz", "tgz", "xz", "bz2", "zst", "apk") -> UsageKind.ARCHIVE
        else -> UsageKind.OTHER
    }

    @Test fun usageKindMatchesOriginalClassification() {
        val names = listOf(
            "photo.jpg", "photo.JPG", "raw.DNG", "scan.heic", "icon.svg", "clip.mp4", "movie.MKV",
            "song.mp3", "voice.m4a", "doc.pdf", "DOC.PDF", "note.txt", "readme.md", "log.LOG",
            "report.docx", "plan.hwp", "plan.HWPX", "sheet.xlsx", "slides.pptx", "book.epub",
            "backup.zip", "comic.cbz", "archive.tar.gz", "archive.TAR.GZ", "archive.tar.xz", "archive.tar.bz2",
            "archive.tar.zst", "single.tgz", "single.gz", "single.xz", "single.bz2", "single.zst",
            "pack.7z", "pack.cb7", "tape.tar", "tape.cbt", "app.apk", "file.rar", "notes.txt.gz",
            "mystery.xyz", "noext", ".gitignore", ".zip", "a.ZIP", "a.CBZ", "a.APK", "data.bin",
            "photo.jpg.txt", "photo.txt.jpg", "a.tar.gz.bak", "a.gz", "a.GZ", "weird.tar.tbz2",
        )
        for (directory in listOf(false, true)) {
            for (name in names) {
                val entry = FileEntry(StorageLocation("parity", "dir/$name"), name, isDirectory = directory, size = 10)
                assertEquals("name=$name directory=$directory", referenceUsageKind(entry), usageKind(entry))
            }
        }
    }

    @Test fun largestTieBreakingAndKindsMatchReference() = runBlocking {
        val root = StorageLocation("parity-largest")
        val names = listOf(
            "z.bin", "A.bin", "a.BIN", "B.bin", "b.BIN", "m.txt", "M.TXT", "x.jpg", "X.JPG",
            "zero.bin", "zero2.bin", "null.bin", "unknown.xyz",
        )
        val sizes = listOf<Long?>(300, 300, 300, 200, 200, 200, 200, 100, 100, 0, 0, null, 50)
        val entries = names.indices.map { i -> file(root, names[i], sizes[i]) }.toMutableList()
        // Add many more mixed-case same-size files so ties are dense and stable ordering matters.
        for (i in 0 until 180) {
            val name = when (i % 4) {
                0 -> "Photo_${i % 9}.JPG"
                1 -> "photo_${i % 9}.jpg"
                2 -> "Alpha_$i.bin"
                else -> "alpha_$i.BIN"
            }
            entries += file(root, name, listOf(400L, 300L, 200L, 100L)[i % 4])
        }
        val provider = MapProvider(mapOf(root to entries), emptyMap())
        val expectedByKind = entries.groupBy(::referenceUsageKind).mapValues { (_, files) -> files.sumOf { it.size ?: 0 } }
            .toSortedMap(compareBy { it.ordinal })
        for (count in listOf(0, 1, 3, 5, 20, 50, entries.size, entries.size + 10)) {
            val report = StorageAnalyzer(largestCount = count)
                .analyze(provider, root, includeHidden = false, findDuplicates = false)
            val expectedLargest = if (count <= 0) emptyList() else entries.sortedWith(
                compareByDescending<FileEntry> { it.size ?: 0L }.thenBy { it.name.lowercase() },
            ).take(count)
            assertEquals("largestCount=$count", expectedLargest, report.largest)
            assertEquals("kinds values count=$count", expectedByKind, report.kinds)
            assertEquals("kinds key order count=$count", expectedByKind.keys.toList(), report.kinds.keys.toList())
            assertEquals(entries.size, report.files)
        }
    }

    @Test fun largestOnEmptyFolderIsEmpty() = runBlocking {
        val root = StorageLocation("empty")
        val provider = MapProvider(mapOf(root to emptyList()), emptyMap())
        for (count in listOf(0, 50)) {
            val report = StorageAnalyzer(largestCount = count)
                .analyze(provider, root, includeHidden = false, findDuplicates = false)
            assertEquals(0, report.files); assertEquals(0L, report.totalBytes)
            assertTrue(report.largest.isEmpty()); assertTrue(report.kinds.isEmpty())
        }
    }

    @Test fun trueDuplicatesAtEveryBoundarySize() = runBlocking {
        val root = StorageLocation("dup-sizes")
        val sizes = listOf(100, head, head + 1, head * 2, head * 2 + 1, 4 * 1024 * 1024)
        val entries = mutableListOf<FileEntry>()
        val contents = mutableMapOf<String, ByteArray>()
        for (size in sizes) {
            val bytes = if (size == 4 * 1024 * 1024) ByteArray(size) { (it % 251).toByte() }
                else ByteArray(size) { ((it * 17 + size) % 251).toByte() }
            for (suffix in listOf("a", "b")) {
                val name = "dup_${size}_$suffix.bin"
                entries += file(root, name, size.toLong())
                contents[name] = bytes
            }
        }
        val (provider, _) = providerFor(entries, contents, source = "dup-sizes")
        val report = StorageAnalyzer().analyze(provider, root, includeHidden = false, findDuplicates = true)
        assertEquals(sizes.size, report.duplicates.size)
        assertEquals(sizes.sortedDescending(), report.duplicates.map { it.size.toInt() })
        for (group in report.duplicates) {
            assertEquals(2, group.files.size)
            assertEquals(listOf("dup_${group.size}_a.bin", "dup_${group.size}_b.bin"), group.files.map { it.name })
            assertEquals(group.size, group.reclaimable)
            assertTrue(group.digest.isNotEmpty())
        }
    }

    @Test fun identicalHeadAndTailWithDifferentMiddleIsNotADuplicate() = runBlocking {
        val root = StorageLocation("dup-middle")
        val size = head * 4
        val base = ByteArray(size) { (it % 251).toByte() }
        val differentMiddle = base.copyOf().also { it[head + 10] = (it[head + 10].toInt() + 1).toByte() }
        val entries = listOf("a1.bin", "a2.bin", "middle.bin").map { file(root, it, size.toLong()) }
        val contents = mapOf(
            "a1.bin" to base, "a2.bin" to base, "middle.bin" to differentMiddle,
        )
        val (provider, _) = providerFor(entries, contents, source = "dup-middle")
        val report = StorageAnalyzer().analyze(provider, root, includeHidden = false, findDuplicates = true)
        assertEquals(1, report.duplicates.size)
        assertEquals(listOf("a1.bin", "a2.bin"), report.duplicates.single().files.map { it.name })
        assertFalse(report.duplicates.single().files.any { it.name == "middle.bin" })
        // Head + tail hashes match for all three, so a full read of each was required to reject middle.bin.
        assertEquals(3L * (head + head + size), provider.bytesRead)
    }

    @Test fun duplicateGroupsSortByReclaimableThenFirstNameLowercase() = runBlocking {
        val root = StorageLocation("dup-sort")
        val entries = mutableListOf<FileEntry>()
        val contents = mutableMapOf<String, ByteArray>()
        fun add(name: String, size: Int, seed: Int) {
            entries += file(root, name, size.toLong())
            contents[name] = ByteArray(size) { ((it + seed) % 251).toByte() }
        }
        add("z1.bin", 1000, 1); add("z2.bin", 1000, 1)
        add("B1.bin", 2000, 2); add("B2.bin", 2000, 2)
        add("A1.bin", 1000, 3); add("A2.bin", 1000, 3)
        val (provider, _) = providerFor(entries, contents, source = "dup-sort")
        val report = StorageAnalyzer().analyze(provider, root, includeHidden = false, findDuplicates = true)
        assertEquals(3, report.duplicates.size)
        assertEquals(listOf("B1.bin", "A1.bin", "z1.bin"), report.duplicates.map { it.files.first().name })
    }

    @Test fun nonRangedAndUnsupportedOffsetProvidersStillFindAllTrueDuplicates() = runBlocking {
        val root = StorageLocation("dup-fallback")
        val sizes = listOf(head * 3, head * 4)
        val entries = mutableListOf<FileEntry>()
        val contents = mutableMapOf<String, ByteArray>()
        for ((index, size) in sizes.withIndex()) {
            val bytes = ByteArray(size) { ((it * 13 + index * 7) % 251).toByte() }
            for (suffix in listOf("a", "b")) {
                val name = "s${size}_$suffix.bin"
                entries += file(root, name, size.toLong())
                contents[name] = bytes
            }
        }
        val expected = sizes.sortedDescending().map { size ->
            "s$size" to listOf("s${size}_a.bin", "s${size}_b.bin")
        }

        val (nonRanged, _) = providerFor(entries, contents, source = "dup-fallback", ranged = false)
        val nonRangedReport = StorageAnalyzer().analyze(nonRanged, root, includeHidden = false, findDuplicates = true)
        assertEquals(expected, nonRangedReport.duplicates.map { it.files.first().name.substringBeforeLast('_') to it.files.map { f -> f.name } })
        assertEquals(0, nonRanged.offsetOpens)

        val (unsupported, _) = providerFor(
            entries, contents, source = "dup-fallback", ranged = true, throwUnsupportedOnOffset = true,
        )
        val unsupportedReport = StorageAnalyzer().analyze(unsupported, root, includeHidden = false, findDuplicates = true)
        assertEquals(expected, unsupportedReport.duplicates.map { it.files.first().name.substringBeforeLast('_') to it.files.map { f -> f.name } })
        assertTrue(unsupported.offsetOpens > 0)
    }

    @Test fun unreadableFileMidDuplicateGroupIsSkippedWithoutAbortingOthers() = runBlocking {
        val root = StorageLocation("dup-unreadable")
        val big = head * 4
        val bigContent = ByteArray(big) { (it % 251).toByte() }
        val small = 1024
        val smallContent = ByteArray(small) { ((it * 5) % 251).toByte() }
        val entries = mutableListOf<FileEntry>()
        val contents = mutableMapOf<String, ByteArray>()
        fun add(name: String, size: Int, bytes: ByteArray) {
            entries += file(root, name, size.toLong()); contents[name] = bytes
        }
        add("a1.bin", big, bigContent)
        add("a2.bin", big, bigContent)
        add("a_bad_full.bin", big, bigContent)      // head + tail succeed, full read fails
        add("a_bad_head.bin", big, bigContent)      // head read fails
        add("b1.bin", small, smallContent)
        add("b2.bin", small, smallContent)
        add("b_bad_head.bin", small, smallContent)  // head read fails in another size group

        val (provider, _) = providerFor(
            entries, contents, source = "dup-unreadable",
            unreadable = setOf("a_bad_head.bin", "b_bad_head.bin"),
            failAfterTotalBytes = mapOf("a_bad_full.bin" to 2L * head + 50),
        )
        val report = StorageAnalyzer().analyze(provider, root, includeHidden = false, findDuplicates = true)
        assertEquals(2, report.duplicates.size)
        val bigGroup = report.duplicates.single { it.size == big.toLong() }
        assertEquals(listOf("a1.bin", "a2.bin"), bigGroup.files.map { it.name })
        val smallGroup = report.duplicates.single { it.size == small.toLong() }
        assertEquals(listOf("b1.bin", "b2.bin"), smallGroup.files.map { it.name })
        assertEquals(7, report.files)
    }
}
