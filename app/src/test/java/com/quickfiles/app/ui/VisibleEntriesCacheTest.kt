package com.quickfiles.app.ui

import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.FileFormats
import com.quickfiles.app.storage.MIB
import com.quickfiles.app.storage.StorageLocation
import com.quickfiles.app.viewer.ArchiveFormat
import com.quickfiles.app.viewer.Compression
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

/** Parity of the fast search/filter paths with the original behavior, plus cache invalidation rules. */
class VisibleEntriesCacheTest {
    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    private fun entry(name: String, folder: Boolean = false, size: Long? = 1024L, ageDays: Double? = 0.0) =
        FileEntry(StorageLocation("phone", "Download/item"), name, folder, size, ageDays?.let { now - (it * day).toLong() })

    // Original implementations, kept here as the parity oracle.
    private fun legacyDetect(name: String): ArchiveFormat? {
        val lower = name.lowercase(Locale.ROOT)
        fun ends(vararg suffixes: String) = suffixes.firstOrNull { lower.endsWith(it) && lower.length > it.length }
        return when {
            ends(".zip", ".cbz") != null -> ArchiveFormat.Zip
            ends(".7z", ".cb7") != null -> ArchiveFormat.SevenZ
            ends(".tar", ".cbt") != null -> ArchiveFormat.Tar(null)
            ends(".tar.gz", ".tgz") != null -> ArchiveFormat.Tar(Compression.GZIP)
            ends(".tar.xz", ".txz") != null -> ArchiveFormat.Tar(Compression.XZ)
            ends(".tar.bz2", ".tbz2", ".tbz") != null -> ArchiveFormat.Tar(Compression.BZIP2)
            ends(".tar.zst", ".tzst") != null -> ArchiveFormat.Tar(Compression.ZSTD)
            else -> listOf(".gz" to Compression.GZIP, ".xz" to Compression.XZ, ".bz2" to Compression.BZIP2, ".zst" to Compression.ZSTD)
                .firstOrNull { (suffix, _) -> ends(suffix) != null }?.let { (suffix, compression) -> ArchiveFormat.Single(compression, name.dropLast(suffix.length)) }
        }
    }

    private fun legacyExtension(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT)

    @Test fun archiveDetectMatchesLegacyForEveryFormatAndCase() {
        val names = listOf(
            "a.zip", "a.ZIP", "a.Zip", "a.cbz", "a.CBZ", "a.7z", "a.7Z", "a.cb7", "a.CB7",
            "a.tar", "a.TAR", "a.cbt", "a.CBT", "a.tar.gz", "a.TAR.GZ", "a.Tar.Gz", "a.tgz", "a.TGZ",
            "a.tar.xz", "a.TAR.XZ", "a.txz", "a.TXZ", "a.tar.bz2", "a.TAR.BZ2", "a.tbz2", "a.TBZ2",
            "a.tbz", "a.TBZ", "a.tar.zst", "a.TAR.ZST", "a.tzst", "a.TZST",
            "a.gz", "a.GZ", "log.txt.gz", "LOG.TXT.GZ", "a.xz", "a.XZ", "a.bz2", "a.BZ2", "a.zst", "a.ZST",
            ".zip", ".gz", ".tar.gz", ".tar.bz2", "zip", "gz", "tar", "noext",
            "a.jpg", "a.mp4", "a.txt", "a.pdf", "a.svgz", "a.ts", ".hidden", ".hidden.zip", "foo.", ".", "", "...",
            "a.zip.gz", "a.tar.gz.gz", "a.tbz2.gz", "a.cbz.zip", "a.tar.bz", "a.tgz.bz2", "a.tar.z", "a.z", "a.7",
            "archive.tar.GZ", "archive.CBZ", "archive.TBZ2", "archive.TZST",
        )
        for (name in names) assertEquals("detect($name)", legacyDetect(name), ArchiveFormat.detect(name))
    }

    @Test fun extensionMatchesLegacyForEveryShape() {
        val names = listOf(
            "a.jpg", "a.JPG", "IMG_0001.JPEG", "photo.webp", "noext", "", ".", "..", "...", "foo.",
            ".hidden", ".jpg", ".JPG", "a.b.c", "a.b.tar.gz", "A.B.C", "파일.사진", "파일.PDF",
            "dir/.hidden", "mixed.Jpg", "log.txt", "x.MP4", "a.b2", "a..jpg", "a. .JPG",
        )
        for (name in names) assertEquals("extension($name)", legacyExtension(name), FileFormats.extension(name))
    }

    private fun legacyFileKind(kind: FileKind, e: FileEntry): Boolean {
        val ext = legacyExtension(e.name)
        return !e.isDirectory && when (kind) {
            FileKind.IMAGE -> ext in FileFormats.images
            FileKind.VIDEO -> ext in FileFormats.videos
            FileKind.AUDIO -> ext in FileFormats.audio
            FileKind.DOCUMENT -> ext == "pdf" || ext in FileFormats.texts
            FileKind.ARCHIVE -> legacyDetect(e.name) != null
        }
    }

    @Test fun fileKindMatchesAllKindsAndFolders() {
        val names = listOf(
            "제주_노을.JPG", "photo.heic", "scan.DNG", "logo.svg", "강의.mp4", "clip.MKV", "녹음.m4a", "song.MP3",
            "견적서.pdf", "견적서.PDF", "회의록.txt", "notes.md", "백업.zip", "만화_01.cbz", "src.tar.gz",
            "log.txt.gz", "a.7z", "setup.exe", "noext", "", ".hidden", ".jpg", ".JPG", "foo.",
        )
        for (name in names) for (folder in listOf(false, true)) {
            val e = entry(name, folder = folder, size = if (folder) null else 1024L)
            for (kind in FileKind.entries) assertEquals("$kind matches $name folder=$folder", legacyFileKind(kind, e), kind.matches(e))
            if (folder) for (kind in FileKind.entries) assertFalse(kind.matches(e))
        }
    }

    private fun reference(source: List<FileEntry>, showHidden: Boolean, query: String, filters: SearchFilters, at: Long): List<FileEntry> =
        source.filter { (showHidden || !it.name.startsWith('.')) && it.name.contains(query, ignoreCase = true) && filters.matches(it, at) }

    private fun folder(): List<FileEntry> {
        val out = ArrayList<FileEntry>(50_000)
        val mix = listOf(
            ".jpg" to 10_000, ".mp4" to 8_000, ".mp3" to 6_000, ".txt" to 7_000,
            ".pdf" to 5_000, ".zip" to 4_000, ".tar.gz" to 3_000, ".hidden" to 7_000,
        )
        var i = 0
        for ((suffix, count) in mix) repeat(count) {
            val name = if (suffix == ".hidden") ".hidden-$i" else "IMG_%05d%s".format(Locale.ROOT, i, suffix)
            out += FileEntry(StorageLocation("phone", "Download/$name"), name, false, 1024L + (i % 10) * MIB, now - (i % 40) * day)
            i++
        }
        return out
    }

    @Test fun cacheMatchesReferenceOnFiftyThousandEntries() {
        val entries = folder()
        val cache = VisibleEntriesCache()
        val cases = listOf(
            Triple(true, "", SearchFilters()),
            Triple(false, "", SearchFilters()),
            Triple(true, "IMG_0", SearchFilters()),
            Triple(true, "IMG_1", SearchFilters()),
            Triple(true, "", SearchFilters(kind = FileKind.ARCHIVE)),
            Triple(true, "", SearchFilters(kind = FileKind.DOCUMENT)),
            Triple(true, "", SearchFilters(kind = FileKind.IMAGE)),
            Triple(true, "", SearchFilters(kind = FileKind.VIDEO)),
            Triple(true, "", SearchFilters(kind = FileKind.AUDIO)),
            Triple(true, "", SearchFilters(size = SizeFilter.LARGE)),
            Triple(true, "", SearchFilters(date = DateFilter.WEEK)),
            Triple(false, "IMG_0", SearchFilters(kind = FileKind.IMAGE, date = DateFilter.MONTH, size = SizeFilter.SMALL)),
        )
        for ((showHidden, query, filters) in cases) {
            val expected = reference(entries, showHidden, query, filters, now)
            val actual = cache.get(entries, showHidden, query, filters, now)
            assertEquals("showHidden=$showHidden query=$query filters=$filters", expected, actual)
        }
        // A repeated read of the same state is served from the last result.
        val repeatFilters = SearchFilters(kind = FileKind.ARCHIVE)
        val first = cache.get(entries, true, "", repeatFilters, now)
        val second = cache.get(entries, true, "", repeatFilters, now)
        assertSame(first, second)
        assertEquals(reference(entries, true, "", repeatFilters, now), first)
    }

    @Test fun unfilteredVisibleListingReturnsTheSourceWithoutCopying() {
        val entries = folder()
        val cache = VisibleEntriesCache()
        val result = cache.get(entries, showHidden = true, query = "", filters = SearchFilters(), now = now)
        assertSame(entries, result)
    }

    @Test fun cacheInvalidatesWhenEntriesOrSearchResultsChange() {
        val cache = VisibleEntriesCache()
        val first = listOf(entry("a.jpg"), entry("b.txt"))
        val second = listOf(entry("c.jpg"))
        val f = SearchFilters(kind = FileKind.IMAGE)
        assertEquals(listOf(first[0]), cache.get(first, true, "", f, now))
        assertEquals(listOf(second[0]), cache.get(second, true, "", f, now))
        // A filtered query over a different search-results list must not reuse old results.
        assertEquals(emptyList<FileEntry>(), cache.get(second, true, "a", SearchFilters(), now))
        assertEquals(listOf(first[0]), cache.get(first, true, "a", SearchFilters(), now))
    }

    @Test fun cacheInvalidatesWhenHiddenQueryOrFilterChange() {
        val cache = VisibleEntriesCache()
        val entries = listOf(
            entry(".hidden.jpg"), entry("photo.jpg"), entry("photo.mp4", size = 2 * MIB),
            entry("old.txt", ageDays = 90.0), entry("big.zip", size = 200 * MIB),
        )
        assertEquals(reference(entries, false, "", SearchFilters(), now), cache.get(entries, false, "", SearchFilters(), now))
        assertEquals(reference(entries, true, "", SearchFilters(), now), cache.get(entries, true, "", SearchFilters(), now))
        assertEquals(reference(entries, true, "photo", SearchFilters(), now), cache.get(entries, true, "photo", SearchFilters(), now))
        assertEquals(reference(entries, true, "", SearchFilters(kind = FileKind.IMAGE), now), cache.get(entries, true, "", SearchFilters(kind = FileKind.IMAGE), now))
        assertEquals(reference(entries, true, "", SearchFilters(date = DateFilter.WEEK), now), cache.get(entries, true, "", SearchFilters(date = DateFilter.WEEK), now))
        assertEquals(reference(entries, true, "", SearchFilters(size = SizeFilter.LARGE), now), cache.get(entries, true, "", SearchFilters(size = SizeFilter.LARGE), now))
        assertEquals(reference(entries, true, "", SearchFilters(FileKind.VIDEO, DateFilter.MONTH, SizeFilter.MEDIUM), now),
            cache.get(entries, true, "", SearchFilters(FileKind.VIDEO, DateFilter.MONTH, SizeFilter.MEDIUM), now))
    }

    @Test fun dateFilteredListingIsNeverStaleAsTimeAdvances() {
        val cache = VisibleEntriesCache()
        val recent = entry("recent.txt", ageDays = 0.5)
        val entries = listOf(recent)
        val filters = SearchFilters(date = DateFilter.DAY)
        assertEquals(listOf(recent), cache.get(entries, true, "", filters, now))
        val later = now + 2 * day
        assertTrue(cache.get(entries, true, "", filters, later).isEmpty())
        // Also when only the date filter changes away and back at a new time.
        assertSame(entries, cache.get(entries, true, "", SearchFilters(), later))
        assertTrue(cache.get(entries, true, "", filters, later).isEmpty())
    }
}
