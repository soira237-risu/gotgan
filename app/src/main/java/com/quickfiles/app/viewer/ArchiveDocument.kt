package com.quickfiles.app.viewer

import com.quickfiles.app.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.UnicodePathExtraField
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipEncodingHelper
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.util.Locale
import java.util.zip.CRC32

/** One member of any supported archive. [size] and [crc] are -1 when the format does not record them. */
data class ArchiveItem(val name: String, val isDirectory: Boolean, val size: Long = -1, val crc: Long = -1,
    val link: Boolean = false, val encrypted: Boolean = false)

enum class Compression { GZIP, XZ, BZIP2, ZSTD }

/** Archive formats recognised by file name. */
sealed interface ArchiveFormat {
    data object Zip : ArchiveFormat
    data object SevenZ : ArchiveFormat
    data class Tar(val compression: Compression?) : ArchiveFormat
    /** A single compressed file such as `notes.txt.gz`; it holds one member named without the suffix. */
    data class Single(val compression: Compression, val inner: String) : ArchiveFormat

    companion object {
        fun detect(name: String): ArchiveFormat? {
            // Every supported suffix ends in one of these characters; rejecting other endings
            // keeps a folder of photos and videos free of string allocation and suffix scans.
            if (name.isEmpty()) return null
            val raw = name[name.length - 1]
            val last = if (raw in 'A'..'Z') raw + 32 else raw
            fun ends(suffix: String) = name.length > suffix.length && name.endsWith(suffix, ignoreCase = true)
            return when (last) {
                'z' -> when {
                    ends(".cbz") -> Zip
                    ends(".7z") -> SevenZ
                    ends(".tar.gz") || ends(".tgz") -> Tar(Compression.GZIP)
                    ends(".tar.xz") || ends(".txz") -> Tar(Compression.XZ)
                    ends(".tbz") -> Tar(Compression.BZIP2)
                    ends(".gz") -> Single(Compression.GZIP, name.dropLast(3))
                    ends(".xz") -> Single(Compression.XZ, name.dropLast(3))
                    else -> null
                }
                'p' -> if (ends(".zip")) Zip else null
                '7' -> if (ends(".cb7")) SevenZ else null
                'r' -> if (ends(".tar")) Tar(null) else null
                't' -> when {
                    ends(".cbt") -> Tar(null)
                    ends(".tar.zst") || ends(".tzst") -> Tar(Compression.ZSTD)
                    ends(".zst") -> Single(Compression.ZSTD, name.dropLast(4))
                    else -> null
                }
                '2' -> when {
                    ends(".tar.bz2") || ends(".tbz2") -> Tar(Compression.BZIP2)
                    ends(".bz2") -> Single(Compression.BZIP2, name.dropLast(4))
                    else -> null
                }
                else -> null
            }
        }
    }
}

/** A name for the folder an archive extracts into: `photos.tar.gz` gives `photos`. */
fun archiveStem(name: String): String {
    val lower = name.lowercase(Locale.ROOT)
    val suffix = listOf(".tar.gz", ".tar.xz", ".tar.bz2", ".tar.zst").firstOrNull { lower.endsWith(it) && lower.length > it.length }
    return if (suffix != null) name.dropLast(suffix.length) else name.substringBeforeLast('.').ifEmpty { name }
}

object ArchiveSafety {
    const val MAX_ENTRIES = 100000
    const val MAX_OUTPUT = 20L * 1024 * 1024 * 1024
    private const val PREFIX_CACHE_LIMIT = 200000
    fun path(name: String): String {
        require(name.isNotBlank()) { "압축파일에 안전하지 않은 경로가 있습니다." }
        require(name[0] != '/') { "압축파일에 안전하지 않은 경로가 있습니다." }
        var i = 0
        while (i < name.length) {
            val c = name[i]
            require(c != '\\' && c != ':' && c != '\u0000') { "압축파일에 안전하지 않은 경로가 있습니다." }
            i++
        }
        var end = name.length
        while (end > 0 && name[end - 1] == '/') end--
        require(end > 0) { "압축파일 경로가 대상 폴더를 벗어납니다." }
        var start = 0
        i = 0
        while (i <= end) {
            if (i == end || name[i] == '/') {
                val length = i - start
                require(length > 0) { "압축파일 경로가 대상 폴더를 벗어납니다." }
                require(!(length == 1 && name[start] == '.')) { "압축파일 경로가 대상 폴더를 벗어납니다." }
                require(!(length == 2 && name[start] == '.' && name[start + 1] == '.')) { "압축파일 경로가 대상 폴더를 벗어납니다." }
                var nonBlank = false
                var j = start
                while (j < i) {
                    val c = name[j]
                    require(c.code >= 32) { "압축파일 경로가 대상 폴더를 벗어납니다." }
                    if (!c.isWhitespace()) nonBlank = true
                    j++
                }
                require(nonBlank) { "압축파일 경로가 대상 폴더를 벗어납니다." }
                start = i + 1
            }
            i++
        }
        return if (end == name.length) name else name.substring(0, end)
    }
    @JvmName("validateZip")
    fun validate(entries: List<ZipArchiveEntry>) = validate(entries.map(::item))
    fun validate(entries: List<ArchiveItem>) {
        require(entries.size <= MAX_ENTRIES) { "압축파일 항목은 최대 10만 개까지 지원합니다." }
        val capacity = minOf(entries.size * 2, 262144).coerceAtLeast(16)
        val seen = HashSet<String>(capacity)
        val files = HashSet<String>(capacity)
        val nested = ArrayList<String>()
        var bytes = 0L
        for (entry in entries) {
            val path = path(entry.name)
            require(seen.add(path)) { "중복 경로가 있는 압축파일입니다." }
            require(!entry.link && !entry.encrypted) { "심볼릭 링크와 암호화 압축파일은 지원하지 않습니다." }
            if (entry.size > 0) { require(entry.size <= MAX_OUTPUT - bytes) { "압축 해제 총량이 20GiB를 초과합니다." }; bytes += entry.size }
            if (!entry.isDirectory) files.add(path)
            if (path.indexOf('/') >= 0) nested.add(path)
        }
        if (files.isEmpty() || nested.isEmpty()) return
        val checkedPrefixes = HashSet<String>(minOf(nested.size * 2, 131072).coerceAtLeast(16))
        for (p in nested) {
            var slash = p.lastIndexOf('/')
            while (slash > 0) {
                val prefix = p.substring(0, slash)
                if (checkedPrefixes.size < PREFIX_CACHE_LIMIT) {
                    if (!checkedPrefixes.add(prefix)) break
                } else if (prefix in checkedPrefixes) {
                    break
                }
                require(prefix !in files) { "파일과 폴더 경로가 충돌하는 압축파일입니다." }
                slash = p.lastIndexOf('/', slash - 1)
            }
        }
    }
    internal fun item(entry: ZipArchiveEntry) = ArchiveItem(zipName(entry), entry.isDirectory, entry.size, entry.crc, entry.isUnixSymlink, entry.generalPurposeBit.usesEncryption())
    /**
     * ZipFile applies the InfoZIP Unicode Path field (0x7075) only while reading local headers, which [ArchiveDocument] skips,
     * so the central directory's copy is applied here the same way: only without the UTF-8 flag and only if it was written for these name bytes.
     */
    private fun zipName(entry: ZipArchiveEntry): String {
        if (entry.generalPurposeBit.usesUTF8ForNames()) return entry.name
        val field = entry.getExtraField(UnicodePathExtraField.UPATH_ID) as? UnicodePathExtraField ?: return entry.name
        val raw = entry.rawName ?: return entry.name
        if (CRC32().apply { update(raw) }.value != field.nameCRC32) return entry.name
        return try { ZipEncodingHelper.getZipEncoding(Charsets.UTF_8).decode(field.unicodeName) } catch (e: IOException) { entry.name }
    }
}

/**
 * A read-only view of a ZIP, 7z, tar (plain or gz/xz/bz2/zst compressed) or single compressed file.
 * Members open one at a time. Tar has no index, so members are read through one forward cursor:
 * visiting them in archive order (as extraction does) decompresses the archive once.
 */
class ArchiveDocument private constructor(private val backend: Backend, val entries: List<ArchiveItem>, val format: ArchiveFormat) : Closeable {
    // First occurrence wins, matching entries.indexOf(entry) exactly.
    private val entryIndex: Map<ArchiveItem, Int> = HashMap<ArchiveItem, Int>(entries.size * 2).also { map ->
        entries.forEachIndexed { index, entry -> if (entry !in map) map[entry] = index }
    }

    fun open(entry: ArchiveItem): InputStream {
        val index = entryIndex[entry] ?: -1
        require(index >= 0 && !entry.isDirectory)
        return backend.open(index)
    }

    /**
     * Recent previews stay in a small LRU cache so paging back, re-opening a page or scrubbing repeatedly
     * does not decompress the same member again (tar streams and solid 7z blocks must restart).
     * Successful previews always read the whole member, so cached bytes can satisfy any limit they fit in;
     * a member that exceeded a smaller limit is never cached. Entries larger than the per-entry cap are skipped.
     */
    private val previewCache = object : LinkedHashMap<Int, ByteArray>(16, 0.75f, true) {}
    private var previewCacheBytes = 0L
    private var closed = false

    /**
     * Previews run one at a time. Paging quickly cancels a preview while its blocking read is still running;
     * tar shares one cursor, 7z is not thread-safe and a zip member's first open seeks the shared channel, so the next preview waits for that read to stop.
     */
    private val reading = Mutex()
    suspend fun preview(entry: ArchiveItem, maximum: Int): ByteArray = reading.withLock {
        val index = entryIndex[entry] ?: -1
        require(index >= 0 && !entry.isDirectory)
        synchronized(previewCache) {
            if (!closed) {
                val cached = previewCache[index]
                if (cached != null && cached.size <= maximum) return@withLock cached
            }
        }
        withContext(Dispatchers.IO) {
            backend.open(index).use { stream ->
                val bytes = stream.readAtMost(maximum + 1)
                if (bytes.size > maximum) throw StorageException(StorageError.TOO_LARGE, "압축파일 미리보기 제한을 초과했습니다.")
                if (bytes.size <= PREVIEW_CACHE_MAX_ENTRY_BYTES) synchronized(previewCache) {
                    if (!closed) {
                        previewCache.remove(index)?.let { previewCacheBytes -= it.size }
                        previewCache[index] = bytes
                        previewCacheBytes += bytes.size
                        val iterator = previewCache.entries.iterator()
                        while ((previewCache.size > PREVIEW_CACHE_MAX_ENTRIES || previewCacheBytes > PREVIEW_CACHE_MAX_BYTES) && iterator.hasNext()) {
                            val eldest = iterator.next()
                            iterator.remove()
                            previewCacheBytes -= eldest.value.size
                        }
                    }
                }
                bytes
            }
        }
    }

    internal val cachedPreviewBytes: Long get() = synchronized(previewCache) { previewCacheBytes }
    internal val cachedPreviewEntries: Int get() = synchronized(previewCache) { previewCache.size }

    override fun close() {
        synchronized(previewCache) {
            closed = true
            previewCache.clear()
            previewCacheBytes = 0
        }
        backend.close()
    }

    private interface Backend : Closeable { fun open(index: Int): InputStream }

    /**
     * The first open of a member reads its local header to find where its data starts (and checks it ends before the central directory).
     * That seeks the shared channel without the lock member streams read under, so a member must not be opened while another is read
     * on a different thread: [preview] holds [reading] around open and read, and extraction opens and reads members one after another.
     */
    private class ZipBackend(private val zip: ZipFile, private val members: List<ZipArchiveEntry>) : Backend {
        override fun open(index: Int): InputStream {
            val entry = members[index]
            if (!zip.canReadEntryData(entry)) throw StorageException(StorageError.UNSUPPORTED, "이 압축 방식을 지원하지 않습니다.")
            // A damaged local header used to fail when the archive opened; it now fails here, with the same message.
            return try { zip.getInputStream(entry) } catch (e: StorageException) { throw e }
                catch (e: IOException) { throw StorageException(StorageError.READ, "압축파일을 읽을 수 없습니다. 손상되었거나 지원하지 않는 형식입니다.", e) }
        }
        override fun close() = zip.close()
    }

    private class SevenZBackend(private var file: SevenZFile, private var members: List<SevenZArchiveEntry>, private val ordinals: List<Int>, private val reopen: () -> SevenZFile) : Backend {
        private var cursor = -1 // raw ordinal the SevenZFile cursor stands on
        private var sequential = true
        private var active: Any? = null
        private var broken = false

        /**
         * SevenZFile keeps one decoder per solid block, even for random access, and a read that failed (a dropped
         * connection, a damaged block) leaves it unusable. The next member opened then starts from a fresh one.
         */
        private inline fun <T> guarded(block: () -> T): T = try { block() }
            catch (e: PasswordRequiredException) { broken = true; throw StorageException(StorageError.UNSUPPORTED, "암호가 걸린 7z 파일은 지원하지 않습니다.", e) }
            catch (e: Exception) { broken = true; throw e }

        override fun open(index: Int): InputStream {
            if (broken) {
                // The old SevenZFile is dropped, not closed: closing it would close the channel both share.
                val fresh = reopen()
                val entries = fresh.entries.toList()
                file = fresh; members = ordinals.map { entries[it] }
                cursor = -1; sequential = true; broken = false
            }
            active = null
            val target = ordinals[index]
            if (sequential && target > cursor) {
                // Keep the solid folder's decoder alive and walk forward one entry at a time.
                guarded {
                    while (cursor < target) {
                        file.nextEntry ?: throw StorageException(StorageError.READ, "압축파일이 중간에 끝났습니다.")
                        cursor++
                    }
                }
                val token = Any()
                active = token
                return object : InputStream() {
                    private fun live() = active === token
                    override fun read(): Int {
                        if (!live()) return -1
                        val one = ByteArray(1)
                        val n = read(one, 0, 1)
                        return if (n < 0) -1 else one[0].toInt() and 0xff
                    }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (len == 0) return 0
                        if (!live()) return -1
                        return guarded { file.read(b, off, len) }
                    }
                    // Closing a member must not close the cursor shared by later members.
                    override fun close() {}
                }
            }
            // Backward seek or revisit: random access reads independently; later opens stay independent too.
            sequential = false
            return object : FilterInputStream(guarded { file.getInputStream(members[index]) }) {
                override fun read(): Int = guarded { super.read() }
                override fun read(b: ByteArray, off: Int, len: Int): Int = guarded { super.read(b, off, len) }
            }
        }
        override fun close() { active = null; file.close() }
    }

    private class TarBackend(private val channel: SeekableByteChannel, private val compression: Compression?, private val ordinals: List<Int>) : Backend {
        private var tar: TarArchiveInputStream? = null
        private var position = -1 // raw ordinal of the entry the cursor stands on
        override fun open(index: Int): InputStream {
            val target = ordinals[index]
            if (tar == null || target <= position) { tar?.close(); tar = TarArchiveInputStream(decompressed(channel, compression)); position = -1 }
            val stream = tar!!
            while (position < target) { stream.nextEntry ?: throw StorageException(StorageError.READ, "압축파일이 중간에 끝났습니다."); position++ }
            // Closing a member must not close the cursor shared by later members.
            return object : FilterInputStream(stream) { override fun close() {} }
        }
        override fun close() { try { tar?.close() } finally { channel.close() } }
    }

    private class SingleBackend(private val channel: SeekableByteChannel, private val compression: Compression) : Backend {
        override fun open(index: Int): InputStream { require(index == 0); return decompressed(channel, compression) }
        override fun close() = channel.close()
    }

    companion object {
        internal const val PREVIEW_CACHE_MAX_ENTRIES = 32
        internal const val PREVIEW_CACHE_MAX_BYTES = 24L * 1024 * 1024
        internal const val PREVIEW_CACHE_MAX_ENTRY_BYTES = 8 * 1024 * 1024

        /** Opens [channel] as [format]; the document owns the channel and closes it. */
        suspend fun open(channel: SeekableByteChannel, format: ArchiveFormat = ArchiveFormat.Zip): ArchiveDocument = withContext(Dispatchers.IO) {
            try {
                when (format) {
                    ArchiveFormat.Zip -> {
                        // Everything listed and checked (name, sizes, CRC, encryption, links) is in the central directory, so local headers are
                        // left until a member opens: over a remote file the list then costs the archive's tail instead of a read near every member.
                        val zip = ZipFile.builder().setSeekableByteChannel(channel).setIgnoreLocalFileHeader(true).get()
                        try {
                            val members = mutableListOf<ZipArchiveEntry>()
                            val enumeration = zip.entries
                            while (enumeration.hasMoreElements()) {
                                ensureActive(); require(members.size < ArchiveSafety.MAX_ENTRIES) { "압축파일 항목이 10만 개를 초과합니다." }; members += enumeration.nextElement()
                            }
                            val items = members.map(ArchiveSafety::item)
                            ArchiveSafety.validate(items)
                            ArchiveDocument(ZipBackend(zip, members), items, format)
                        } catch (e: Exception) { zip.close(); throw e }
                    }
                    ArchiveFormat.SevenZ -> {
                        val parse = { channel.position(0); SevenZFile.builder().setSeekableByteChannel(channel).get() }
                        val file = try { parse() }
                            catch (e: PasswordRequiredException) { throw StorageException(StorageError.UNSUPPORTED, "암호가 걸린 7z 파일은 지원하지 않습니다.", e) }
                        try {
                            val members = mutableListOf<SevenZArchiveEntry>()
                            val ordinals = mutableListOf<Int>()
                            var ordinal = -1
                            for (entry in file.entries) {
                                ordinal++
                                if (entry.isAntiItem) continue
                                require(members.size < ArchiveSafety.MAX_ENTRIES) { "압축파일 항목이 10만 개를 초과합니다." }
                                members += entry
                                ordinals += ordinal
                            }
                            // SevenZFile checks each member's CRC itself while reading, so no CRC is passed on.
                            val items = members.map { ArchiveItem(it.name, it.isDirectory, if (it.isDirectory) -1 else it.size) }
                            ArchiveSafety.validate(items)
                            ArchiveDocument(SevenZBackend(file, members, ordinals, parse), items, format)
                        } catch (e: Exception) { file.close(); throw e }
                    }
                    is ArchiveFormat.Tar -> {
                        val items = mutableListOf<ArchiveItem>(); val ordinals = mutableListOf<Int>()
                        TarArchiveInputStream(decompressed(channel, format.compression)).use { tar ->
                            var ordinal = -1
                            while (true) {
                                ensureActive()
                                val entry: TarArchiveEntry = tar.nextEntry ?: break
                                ordinal++
                                require(ordinal < ArchiveSafety.MAX_ENTRIES) { "압축파일 항목이 10만 개를 초과합니다." }
                                // Links, devices and FIFOs are not files Gotgan can recreate safely; they are left out.
                                if (entry.isSymbolicLink || entry.isLink || entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO || !(entry.isDirectory || entry.isFile)) continue
                                items += ArchiveItem(entry.name, entry.isDirectory, if (entry.isDirectory) -1 else entry.size); ordinals += ordinal
                            }
                        }
                        ArchiveSafety.validate(items)
                        ArchiveDocument(TarBackend(channel, format.compression, ordinals), items, format)
                    }
                    is ArchiveFormat.Single -> {
                        val name = ArchiveSafety.path(format.inner.substringAfterLast('/').ifBlank { "압축 해제된 파일" })
                        // Probe the header now so a damaged or mislabelled file fails on open, not on extract.
                        decompressed(channel, format.compression).use { it.read() }
                        ArchiveDocument(SingleBackend(channel, format.compression), listOf(ArchiveItem(name, false)), format)
                    }
                }
            } catch (e: Exception) {
                channel.close()
                if (e is IOException && e !is StorageException) throw StorageException(StorageError.READ, "압축파일을 읽을 수 없습니다. 손상되었거나 지원하지 않는 형식입니다.", e)
                throw e
            }
        }

        private fun decompressed(channel: SeekableByteChannel, compression: Compression?): InputStream {
            channel.position(0)
            val raw = BufferedInputStream(ChannelInput(channel), 64 * 1024)
            return when (compression) {
                null -> raw
                Compression.GZIP -> GzipCompressorInputStream(raw, true)
                Compression.XZ -> XZCompressorInputStream(raw)
                Compression.BZIP2 -> BZip2CompressorInputStream(raw, true)
                Compression.ZSTD -> ZstdCompressorInputStream(raw)
            }
        }
    }

    /** Reads the channel from its current position; closing it leaves the channel open for the next pass. */
    private class ChannelInput(private val channel: SeekableByteChannel) : InputStream() {
        override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            var n: Int
            do { n = channel.read(ByteBuffer.wrap(b, off, len)) } while (n == 0)
            return n
        }
    }
}
