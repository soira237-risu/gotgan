package com.quickfiles.app.storage

import kotlinx.coroutines.ensureActive
import java.security.MessageDigest
import java.util.PriorityQueue
import java.util.TreeMap
import kotlin.coroutines.coroutineContext

/** What a folder's space goes to: a broad file category. */
enum class UsageKind(val label: String) { IMAGE("사진"), VIDEO("영상"), AUDIO("음악"), DOCUMENT("문서"), ARCHIVE("압축"), OTHER("기타") }

private val DOCUMENT_EXTENSIONS = setOf(
    "doc", "docx", "xls", "xlsx", "ppt", "pptx", "hwp", "hwpx", "odt", "ods", "odp", "rtf", "epub",
)
private val ARCHIVE_EXTENSIONS = setOf("7z", "rar", "tar", "gz", "tgz", "xz", "bz2", "zst", "apk")

/** Same set of suffixes as com.quickfiles.app.viewer.ArchiveFormat.detect, without allocating a lowercased name or list. */
private fun isArchiveName(name: String): Boolean {
    fun ends(suffix: String) = name.length > suffix.length && name.endsWith(suffix, ignoreCase = true)
    return ends(".zip") || ends(".cbz") || ends(".7z") || ends(".cb7") || ends(".tar") || ends(".cbt") ||
        ends(".tar.gz") || ends(".tgz") || ends(".tar.xz") || ends(".txz") ||
        ends(".tar.bz2") || ends(".tbz2") || ends(".tbz") || ends(".tar.zst") || ends(".tzst") ||
        ends(".gz") || ends(".xz") || ends(".bz2") || ends(".zst")
}

fun usageKind(entry: FileEntry): UsageKind {
    val extension = FileFormats.extension(entry.name)
    val directory = entry.isDirectory
    return when {
        !directory && extension in FileFormats.images -> UsageKind.IMAGE
        !directory && extension in FileFormats.videos -> UsageKind.VIDEO
        !directory && extension in FileFormats.audio -> UsageKind.AUDIO
        (!directory && extension == "pdf") || (!directory && extension in FileFormats.texts) || extension in DOCUMENT_EXTENSIONS -> UsageKind.DOCUMENT
        (!directory && isArchiveName(entry.name)) || extension in ARCHIVE_EXTENSIONS -> UsageKind.ARCHIVE
        else -> UsageKind.OTHER
    }
}

/** A direct child of the analysed folder with everything beneath it. */
data class ChildUsage(val entry: FileEntry, val bytes: Long, val files: Int)

/** Files with identical content; all but one are reclaimable. */
data class DuplicateGroup(val size: Long, val digest: String, val files: List<FileEntry>) {
    val reclaimable: Long get() = size * (files.size - 1)
}

data class StorageReport(
    val root: StorageLocation,
    val totalBytes: Long, val files: Int, val folders: Int,
    val children: List<ChildUsage>,
    val largest: List<FileEntry>,
    val kinds: Map<UsageKind, Long>,
    val duplicates: List<DuplicateGroup>,
    /** Duplicates were not checked (remote source, where hashing would download every candidate). */
    val duplicatesSkipped: Boolean,
    val unreadableFolders: Int,
) {
    val reclaimable: Long get() = duplicates.sumOf { it.reclaimable }
}

data class ScanProgress(val files: Int, val bytes: Long, val hashing: Boolean = false)

private class LargestCandidate(val entry: FileEntry, val size: Long, val lowerName: String, val order: Int)

private val LARGEST_ORDER = compareByDescending<LargestCandidate> { it.size }.thenBy { it.lowerName }.thenBy { it.order }
private val WORST_FIRST = Comparator<LargestCandidate> { a, b -> LARGEST_ORDER.compare(b, a) }

/**
 * Walks a folder tree once and reports where its space goes. Duplicates are found by grouping equal
 * sizes first and hashing only those candidates, so unique files are never read.
 */
class StorageAnalyzer(
    private val largestCount: Int = 50, private val minimumDuplicateSize: Long = 1,
    /** Names the app manages itself (trash, partial transfers), which are not the user's files. */
    private val isManagedName: (String) -> Boolean = { false },
) {
    suspend fun analyze(
        provider: StorageProvider, root: StorageLocation, includeHidden: Boolean, findDuplicates: Boolean,
        progress: (ScanProgress) -> Unit = {},
    ): StorageReport {
        val all = if (findDuplicates) ArrayList<FileEntry>(1024) else null
        val childTotals = LinkedHashMap<String, Pair<Long, Int>>()
        val childEntries = LinkedHashMap<String, FileEntry>()
        val kindCounts = IntArray(UsageKind.entries.size)
        val kindBytes = LongArray(UsageKind.entries.size)
        val largestHeap = if (largestCount > 0) PriorityQueue(minOf(largestCount, 256).coerceAtLeast(1), WORST_FIRST) else null
        var folders = 0; var unreadable = 0; var bytes = 0L; var fileCount = 0

        fun considerLargest(entry: FileEntry, size: Long, order: Int) {
            val heap = largestHeap ?: return
            if (heap.size < largestCount) {
                heap.add(LargestCandidate(entry, size, entry.name.lowercase(), order))
                return
            }
            val worst = heap.peek() ?: return
            if (size < worst.size) return
            if (size > worst.size) {
                heap.poll()
                heap.add(LargestCandidate(entry, size, entry.name.lowercase(), order))
                return
            }
            val lower = entry.name.lowercase()
            if (lower < worst.lowerName) {
                heap.poll()
                heap.add(LargestCandidate(entry, size, lower, order))
            }
        }

        fun visible(entry: FileEntry) = (includeHidden || !entry.name.startsWith('.')) && !isManagedName(entry.name)
        val top = provider.list(root).filter(::visible)
        val queue = ArrayDeque<Pair<FileEntry, String>>() // entry, top-level child id it belongs to
        for (entry in top) { childEntries[entry.id] = entry; childTotals[entry.id] = 0L to 0; queue.add(entry to entry.id) }
        while (queue.isNotEmpty()) {
            coroutineContext.ensureActive()
            val (entry, owner) = queue.removeFirst()
            if (entry.isLinkedDirectory) continue // its files belong to the link's target and a link can loop back up the tree
            if (entry.isDirectory) {
                folders++
                val children = try { provider.list(entry.location) } catch (e: StorageException) { unreadable++; continue }
                children.filter(::visible).forEach { queue.add(it to owner) }
            } else {
                val size = entry.size ?: 0
                if (all != null) all += entry
                fileCount++; bytes += size
                childTotals[owner] = childTotals.getValue(owner).let { (b, n) -> (b + size) to (n + 1) }
                val kind = usageKind(entry)
                kindCounts[kind.ordinal]++; kindBytes[kind.ordinal] += size
                considerLargest(entry, size, fileCount)
                if (fileCount % 200 == 0) progress(ScanProgress(fileCount, bytes))
            }
        }
        progress(ScanProgress(fileCount, bytes))
        val children = childEntries.values.map { e -> childTotals.getValue(e.id).let { (b, n) -> ChildUsage(e, b, n) } }
            .sortedWith(compareByDescending<ChildUsage> { it.bytes }.thenBy { it.entry.name.lowercase() })
        val largest = largestHeap?.toList()?.sortedWith(LARGEST_ORDER)?.map { it.entry } ?: emptyList()
        val kinds = TreeMap<UsageKind, Long>(compareBy { it.ordinal })
        for (kind in UsageKind.entries) {
            if (kindCounts[kind.ordinal] > 0) kinds[kind] = kindBytes[kind.ordinal]
        }
        val duplicates = if (findDuplicates) duplicates(provider, all ?: emptyList(), progress) else emptyList()
        return StorageReport(root, bytes, fileCount, folders, children, largest, kinds, duplicates, !findDuplicates, unreadable)
    }

    /**
     * Same-size files are first compared by a hash of their first [HEAD_BYTES]; only files whose start also matches
     * are read further. Large files on ranged-read providers additionally compare their last [HEAD_BYTES], so
     * same-size containers with identical headers but different endings are never read in full.
     */
    private suspend fun duplicates(provider: StorageProvider, files: List<FileEntry>, progress: (ScanProgress) -> Unit): List<DuplicateGroup> {
        val candidates = files.filter { (it.size ?: 0) >= minimumDuplicateSize }.groupBy { it.size!! }.filterValues { it.size > 1 }
        val groups = mutableListOf<DuplicateGroup>()
        var hashed = 0; var hashedBytes = 0L
        val buffer = ByteArray(128 * 1024)
        val sha = MessageDigest.getInstance("SHA-256")
        val ranged = provider.capabilities.rangedRead
        for ((size, sameSize) in candidates) {
            val byHead = LinkedHashMap<String, MutableList<FileEntry>>()
            for (file in sameSize) {
                coroutineContext.ensureActive()
                val head = try { digest(provider, file, 0L, HEAD_BYTES, buffer, sha) } catch (_: java.io.IOException) { continue }
                byHead.getOrPut(head) { mutableListOf() } += file
                hashedBytes += minOf(size, HEAD_BYTES)
                progress(ScanProgress(hashed, hashedBytes, hashing = true))
            }
            for ((head, sameHead) in byHead) {
                hashed += sameHead.size
                if (sameHead.size < 2) continue
                if (size <= HEAD_BYTES) {
                    // A file no longer than the head was read whole already; its head hash is its full hash.
                    groups += DuplicateGroup(size, head, sameHead.sortedBy { it.location.path.lowercase() })
                    progress(ScanProgress(hashed, hashedBytes, hashing = true))
                } else {
                    val fullGroups = LinkedHashMap<FileEntry, Int>(sameHead.size * 2).also { index ->
                        sameHead.forEachIndexed { i, file -> index[file] = i }
                    }
                    val local = mutableListOf<Pair<Int, DuplicateGroup>>()
                    suspend fun fullHash(candidatesToHash: List<FileEntry>) {
                        val byDigest = LinkedHashMap<String, MutableList<FileEntry>>()
                        for (file in candidatesToHash) {
                            coroutineContext.ensureActive()
                            val digest = try { digest(provider, file, 0L, Long.MAX_VALUE, buffer, sha) } catch (_: java.io.IOException) { continue }
                            hashedBytes += size
                            byDigest.getOrPut(digest) { mutableListOf() } += file
                            progress(ScanProgress(hashed, hashedBytes, hashing = true))
                        }
                        byDigest.forEach { (digest, same) ->
                            if (same.size > 1) {
                                val earliest = same.minOf { fullGroups.getValue(it) }
                                local += earliest to DuplicateGroup(size, digest, same.sortedBy { it.location.path.lowercase() })
                            }
                        }
                    }
                    if (ranged && size > HEAD_BYTES * 2) {
                        val byTail = LinkedHashMap<String, MutableList<FileEntry>>()
                        var tailUnsupported = false
                        for (file in sameHead) {
                            coroutineContext.ensureActive()
                            val tail = try {
                                digest(provider, file, size - HEAD_BYTES, HEAD_BYTES, buffer, sha)
                            } catch (e: StorageException) {
                                if (e.kind == StorageError.UNSUPPORTED) { tailUnsupported = true; break } else continue
                            } catch (_: java.io.IOException) { continue }
                            byTail.getOrPut(tail) { mutableListOf() } += file
                            hashedBytes += HEAD_BYTES
                            progress(ScanProgress(hashed, hashedBytes, hashing = true))
                        }
                        if (tailUnsupported) {
                            fullHash(sameHead)
                        } else {
                            for ((_, sameTail) in byTail) {
                                if (sameTail.size >= 2) fullHash(sameTail)
                            }
                        }
                    } else {
                        fullHash(sameHead)
                    }
                    local.sortBy { it.first }
                    local.forEach { groups += it.second }
                    progress(ScanProgress(hashed, hashedBytes, hashing = true))
                }
            }
            progress(ScanProgress(hashed, hashedBytes, hashing = true))
        }
        return groups.sortedWith(compareByDescending<DuplicateGroup> { it.reclaimable }.thenBy { it.files.first().name.lowercase() })
    }

    /** SHA-256 of the file's [limit] bytes starting at [offset]. */
    private suspend fun digest(
        provider: StorageProvider, file: FileEntry, offset: Long, limit: Long, buffer: ByteArray, sha: MessageDigest,
    ): String {
        sha.reset()
        val handle = if (offset == 0L) provider.openRead(file.location) else provider.openRead(file.location, offset, null)
        handle.use {
            var left = limit
            while (left > 0) {
                coroutineContext.ensureActive()
                val n = it.stream.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (n < 0) break
                sha.update(buffer, 0, n); left -= n
            }
        }
        return toHex(sha.digest())
    }

    private fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        var j = 0
        for (b in bytes) {
            val value = b.toInt() and 0xFF
            out[j++] = HEX[value ushr 4]
            out[j++] = HEX[value and 0x0F]
        }
        return String(out)
    }

    private companion object {
        const val HEAD_BYTES = 64 * 1024L
        val HEX = "0123456789abcdef".toCharArray()
    }
}
