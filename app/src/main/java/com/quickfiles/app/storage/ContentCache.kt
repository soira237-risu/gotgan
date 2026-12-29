package com.quickfiles.app.storage

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/** Versioned read cache only. Transfer stages and trash never live under this root. */
/**
 * @param kept the copy of a server file the user keeps on the phone, if any. It is used instead of the network when it
 *   is still the server's version, or when the server cannot be reached at all.
 */
class ContentCache(private val root: File, private val kept: suspend (StorageLocation) -> KeptFile? = { null }, private val capacity: suspend () -> Long) {
    /** A kept copy that may stand in for the server file: current, or the server is unreachable. */
    private suspend fun keptCopy(provider: StorageProvider, location: StorageLocation): File? {
        val copy = kept(location)?.takeIf { it.file.isFile } ?: return null
        val current = try { provider.stat(location) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: StorageException) { return if (e.kind == StorageError.NETWORK || e.kind == StorageError.TLS || e.kind == StorageError.AUTH) copy.file else null }
            catch (e: java.io.IOException) { return copy.file }
        return copy.file.takeIf { copy.revision.matches(current.revision) }
    }
    private val mutex = Mutex()
    private val pins = ConcurrentHashMap<String, Int>()
    private val keyLocks = ConcurrentHashMap<String, Mutex>()
    private val indexLock = Any()
    /** Cached files in access order (eldest/LRU first) mapped to their byte sizes. Guarded by [indexLock]. */
    private val entries = LinkedHashMap<File, Long>(128, 0.75f, true)
    class Lease(val file: File, private val release: () -> Unit) : Closeable { override fun close() = release() }
    private fun key(entry: FileEntry) = sha256Hex("${entry.id}:${entry.size}:${entry.modified}:${entry.etag}")
    private val directories = ConcurrentHashMap<String, File>()
    private fun directory(source: String) = directories.getOrPut(source) { File(root, sha256Hex(source)) }.also { if (!it.isDirectory) it.mkdirs() }
    private fun pin(file: File) { pins.compute(file.absolutePath) { _, n -> (n ?: 0) + 1 } }
    private fun unpin(file: File) { pins.computeIfPresent(file.absolutePath) { _, n -> (n - 1).takeIf { it > 0 } } }
    /**
     * Bytes the cache holds, kept as a running total so writes do not walk the cache folder. -1 until first measured.
     * The on-disk index is rebuilt only on first use and when external deletions leave the running total stuck.
     */
    private val used = java.util.concurrent.atomic.AtomicLong(-1)

    /** Rebuilds [entries] from disk, oldest first, and resets the running total. Call under [indexLock]. */
    private fun rebuildIndexLocked() {
        val all = root.walkTopDown().filter { it.isFile }.toList()
        entries.clear()
        var total = 0L
        for (file in all.sortedBy { it.lastModified() }) {
            val size = file.length()
            entries[file] = size
            total += size
        }
        used.set(total)
    }
    private fun ensureIndexLocked() { if (used.get() < 0) rebuildIndexLocked() }
    private fun measured(): Long {
        val current = used.get()
        if (current >= 0) return current
        synchronized(indexLock) {
            val again = used.get()
            if (again >= 0) return again
            rebuildIndexLocked()
            return used.get()
        }
    }
    private fun forget(bytes: Long) { if (bytes > 0) used.updateAndGet { if (it < 0) it else maxOf(0, it - bytes) } }
    /** Writes one downloaded block, keeping the running total and the index in step even when the write fails part way. */
    private suspend fun storeBlock(file: File, bytes: ByteArray, limit: Long) = mutex.withLock {
        reserve(bytes.size.toLong(), limit)
        try {
            file.writeBytes(bytes)
            synchronized(indexLock) { if (used.get() >= 0) entries[file] = bytes.size.toLong() }
        } catch (e: Throwable) {
            val written = if (file.exists()) file.length() else 0L
            forget(bytes.size - written)
            throw e
        }
    }
    /** Deletes [file] and takes its size off the running total. */
    private fun discard(file: File) {
        synchronized(indexLock) {
            val known = entries[file]
            val existed = file.exists()
            val size = if (existed) file.length() else 0L
            val gone = !existed || file.delete() || !file.exists()
            if (gone) {
                entries.remove(file)
                forget(if (existed) size else known ?: 0L)
            }
        }
    }
    /** Marks [file] as most recently used without changing the running total. */
    private fun touch(file: File) {
        file.setLastModified(System.currentTimeMillis())
        synchronized(indexLock) {
            if (used.get() < 0) return
            entries[file]?.let { entries[file] = it }
        }
    }
    /** Evicts least-recently-used unpinned entries until [bytes] more fit in [limit]. Call under [mutex] and [indexLock]. */
    private fun evictLocked(bytes: Long, limit: Long): Boolean {
        var progressed = false
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (used.get() + bytes <= limit) break
            val entry = iterator.next()
            val file = entry.key
            if (pins.containsKey(file.absolutePath)) continue
            val known = entry.value
            val existed = file.exists()
            val actual = if (existed) file.length() else 0L
            val gone = !existed || file.delete() || !file.exists()
            if (!gone) continue
            iterator.remove()
            val drop = if (existed) actual else known
            if (drop > 0) used.updateAndGet { if (it < 0) it else maxOf(0, it - drop) }
            progressed = true
        }
        return progressed
    }

    /** Makes room for [bytes] more, evicting the least recently used unpinned files. Call under [mutex]. */
    private fun makeRoom(bytes: Long, limit: Long, checkDisk: Boolean) {
        if (bytes > limit) throw StorageException(StorageError.TOO_LARGE, "캐시 한도를 넘습니다. 복사 기능에서 휴대폰 저장 위치를 선택해 다운로드해 주세요.")
        if (measured() + bytes > limit) {
            synchronized(indexLock) {
                ensureIndexLocked()
                var rebuilt = false
                while (used.get() + bytes > limit) {
                    val progressed = evictLocked(bytes, limit)
                    if (used.get() + bytes <= limit) break
                    if (!progressed) {
                        // Files may have been removed or added outside the app; reconcile with disk once.
                        if (rebuilt) break
                        rebuildIndexLocked()
                        rebuilt = true
                    }
                }
                if (used.get() + bytes > limit) throw StorageException(StorageError.TOO_LARGE, "다른 뷰어에서 사용 중인 캐시가 있습니다. 뷰어를 닫거나 캐시 한도를 늘려 주세요.")
            }
        }
        if (checkDisk && root.usableSpace < bytes + 16 * 1024 * 1024) throw StorageException(StorageError.NO_SPACE, "미리보기 저장 공간이 부족합니다.")
    }
    /** Makes room for [bytes] and counts them as written. Call under [mutex], right before writing them. */
    private fun reserve(bytes: Long, limit: Long, checkDisk: Boolean = false) { makeRoom(bytes, limit, checkDisk); used.addAndGet(bytes) }

    suspend fun clearSource(source: String) = withContext(Dispatchers.IO) { mutex.withLock {
        val dir = directory(source)
        if (dir.walkTopDown().any { pins.containsKey(it.absolutePath) }) throw StorageException(StorageError.BUSY, "이 저장소의 뷰어와 재생을 먼저 닫아 주세요.")
        dir.walkBottomUp().forEach { check(it.delete() || !it.exists()) }
        synchronized(indexLock) {
            if (used.get() >= 0) {
                val dirPath = dir.absolutePath
                val prefix = dirPath + File.separator
                val iterator = entries.entries.iterator()
                var removed = 0L
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    val path = entry.key.absolutePath
                    if (path == dirPath || path.startsWith(prefix)) { removed += entry.value; iterator.remove() }
                }
                if (removed > 0) forget(removed)
            }
        }
    } }
    /** The copy of [entry] already in the cache, without touching the network; null when there is none yet. */
    suspend fun cached(entry: FileEntry): Lease? = withContext(Dispatchers.IO) {
        if (entry.etag == null && entry.modified == null) return@withContext null
        val file = File(directory(entry.location.sourceId), key(entry) + ".full")
        mutex.withLock {
            if (!file.exists()) return@withContext null
            touch(file)
            pin(file)
        }
        Lease(file) { unpin(file) }
    }
    /**
     * [trustEntry]: [supplied] comes from a listing just shown, so a copy of that version (kept or cached) opens without
     * asking the server, and a version with a strong tag downloads without a stat first; the read itself checks the tag.
     * When the server has moved on, or that try fails, it goes the usual way.
     */
    suspend fun full(provider: StorageProvider, supplied: FileEntry, maximum: Long = Long.MAX_VALUE, trustEntry: Boolean = false, progress: (Long, Long?) -> Unit = { _, _ -> }): Lease {
        if (trustEntry && provider !is FileBackedProvider) {
            val copy = withContext(Dispatchers.IO) { kept(supplied.location)?.takeIf { it.file.isFile } }
            if (copy != null && copy.revision.matches(supplied.revision)) return Lease(copy.file) {}
            cached(supplied)?.let { return it }
            if (copy == null && supplied.revision.strongEtag != null && supplied.size != null) {
                // Tried outside the download below: a retry from inside it would wait for the lock of the same file version.
                try { return full(provider, supplied, supplied, maximum, progress, trusted = true) }
                catch (e: StorageException) { if (e.kind != StorageError.CONFLICT) throw e }
            }
        }
        return full(provider, supplied, null, maximum, progress)
    }
    /**
     * [fresh] is a stat the caller made just now, after its own kept-copy check, so the first try uses it instead of
     * asking the server again; a retry after a network failure looks again, as [full] always does.
     * [trusted]: [fresh] is a listed version with a strong tag, which the read checks, so no stat follows the first try either.
     */
    private suspend fun full(provider: StorageProvider, supplied: FileEntry, fresh: FileEntry?, maximum: Long = Long.MAX_VALUE, progress: (Long, Long?) -> Unit = { _, _ -> }, trusted: Boolean = false): Lease {
        var given = fresh
        return retryRead { withContext(Dispatchers.IO) {
            val known = given.also { given = null }
            if (known == null && provider is FileBackedProvider) return@withContext Lease(provider.fileForRead(supplied.location)) {}
            if (known == null) keptCopy(provider, supplied.location)?.let { return@withContext Lease(it) {} }
            val entry = known ?: provider.stat(supplied.location)
            val versionKey = key(entry) + if (entry.etag == null && entry.modified == null) "-${java.util.UUID.randomUUID()}" else ""
            val file = File(directory(entry.location.sourceId), versionKey + ".full")
            keyLocks.getOrPut(file.absolutePath) { Mutex() }.withLock {
                // The setting is read once per download, not once per written block.
                val cacheLimit = capacity()
                mutex.withLock {
                    if (!file.exists()) makeRoom(entry.size ?: minOf(maximum, cacheLimit), cacheLimit, checkDisk = true)
                    pin(file)
                }
                try {
                    if (!file.exists()) {
                        val part = File(file.path + ".part")
                        mutex.withLock { pin(part) }
                        try {
                            val limit = minOf(maximum, cacheLimit)
                            if ((entry.size ?: 0) > limit) throw StorageException(StorageError.TOO_LARGE, "파일이 미리보기 한도(${limit / (1024 * 1024)}MiB)를 넘습니다. 저장 위치를 선택해 복사해 주세요.")
                            provider.openRead(entry.location, 0, entry.revision).use { handle ->
                                part.outputStream().use { output ->
                                    val buffer = ByteArray(128 * 1024); var count = 0L
                                    while (true) {
                                        coroutineContext.ensureActive()
                                        val read = handle.stream.read(buffer); if (read < 0) break
                                        if (count + read > limit) throw StorageException(StorageError.TOO_LARGE, "미리보기 한도를 초과했습니다.")
                                        mutex.withLock {
                                            reserve(read.toLong(), cacheLimit)
                                            try { output.write(buffer, 0, read) } catch (e: Throwable) {
                                                val written = (part.length() - count).coerceAtLeast(0)
                                                val unwritten = (read.toLong() - written).coerceAtLeast(0)
                                                if (unwritten > 0) used.updateAndGet { if (it < 0) it else maxOf(0, it - unwritten) }
                                                throw e
                                            }
                                        }
                                        count += read; progress(count, entry.size)
                                    }
                                    if (entry.size != null && count != entry.size) throw StorageException(StorageError.NETWORK, "파일을 끝까지 읽지 못했습니다.")
                                }
                            }
                            if (!(trusted && known != null) && !entry.revision.matches(provider.stat(entry.location).revision)) throw StorageException(StorageError.CONFLICT, "파일이 변경되었습니다. 다시 열어 주세요.")
                            check(part.renameTo(file)) { "캐시를 확정하지 못했습니다." }
                            synchronized(indexLock) {
                                entries.remove(part)
                                if (used.get() >= 0) entries[file] = file.length()
                            }
                        } finally { if (part.exists()) discard(part); unpin(part) }
                    }
                    touch(file)
                    Lease(file) { unpin(file) }
                } catch (e: Exception) { unpin(file); throw e }
            }
        } }
    }
    suspend fun channel(provider: StorageProvider, supplied: FileEntry): SeekableByteChannel = withContext(Dispatchers.IO) {
        if (provider is FileBackedProvider) return@withContext java.io.FileInputStream(provider.fileForRead(supplied.location)).channel
        keptCopy(provider, supplied.location)?.let { return@withContext java.io.FileInputStream(it).channel }
        val entry = provider.stat(supplied.location)
        if (isLocalSource(entry.location.sourceId) || entry.revision.strongEtag == null || entry.size == null) {
            val lease = full(provider, entry, fresh = entry)
            return@withContext LeasedChannel(RandomAccessFile(lease.file, "r").channel, lease)
        }
        // Worked out once per channel: archive and PDF readers call read() thousands of times.
        val folder = directory(entry.location.sourceId)
        val version = key(entry)
        object : SeekableByteChannel {
            private val lifetime = Job()
            private var offset = 0L
            @Volatile private var opened = true
            private var fallback: SeekableByteChannel? = null
            /** The block the last read landed in, so the many small reads inside one block skip the cache lookup and file open. */
            private var currentStart = -1L
            private var current: ByteArray? = null
            /** A forward ranged stream kept open across sequential block reads, positioned at [openPos]. */
            private var openHandle: ReadHandle? = null
            private var openPos = -1L
            private val streamLock = Any()
            override fun isOpen() = opened
            override fun position() = offset
            override fun position(newPosition: Long): SeekableByteChannel { require(newPosition >= 0); offset = newPosition; return this }
            override fun size() = entry.size
            override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
            override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
            override fun close() {
                synchronized(streamLock) { opened = false }
                lifetime.cancel()
                current = null
                discardStream()
                fallback?.close()
            }
            /** Hands over the open stream when it stands exactly at [start]; the caller must keep or close it. */
            private fun takeStream(start: Long): ReadHandle? {
                val handle = synchronized(streamLock) { if (openPos == start) openHandle.also { openHandle = null; openPos = -1L } else null }
                if (handle == null) discardStream()
                return handle
            }
            /** Keeps [handle] for the block at [next]; false when there is none or the channel was closed meanwhile. */
            private fun keepStream(handle: ReadHandle, next: Long): Boolean = synchronized(streamLock) {
                if (!opened || next >= entry.size) false else { openHandle = handle; openPos = next; true }
            }
            private fun discardStream() {
                val handle = synchronized(streamLock) { openHandle.also { openHandle = null; openPos = -1L } }
                if (handle != null) runCatching { handle.close() }
            }
            @Synchronized override fun read(dst: ByteBuffer): Int {
                check(opened)
                if (!dst.hasRemaining()) return 0
                if (offset >= entry.size) return -1
                fallback?.let { it.position(offset); return it.read(dst).also { n -> if (n > 0) offset += n } }
                val blockStart = offset / BLOCK * BLOCK
                val bytes = current?.takeIf { currentStart == blockStart } ?: load(blockStart)
                    ?: return fallback!!.let { it.position(offset); it.read(dst).also { n -> if (n > 0) offset += n } }
                val start = (offset - blockStart).toInt(); val length = minOf(dst.remaining(), bytes.size - start)
                dst.put(bytes, start, length); offset += length
                return length
            }
            /** The block's bytes from the cache, fetching them once; null when the server refused ranges and [fallback] took over. */
            private fun load(blockStart: Long): ByteArray? {
                val blockLength = minOf(BLOCK, entry.size - blockStart).toInt()
                val file = File(folder, "$version.$blockStart.block")
                val bytes = runBlocking(Dispatchers.IO + lifetime) {
                    keyLocks.getOrPut(file.absolutePath) { Mutex() }.withLock {
                        val limit = capacity()
                        mutex.withLock { if (!file.exists()) makeRoom(blockLength.toLong(), limit, checkDisk = true); pin(file) }
                        try {
                            if (!file.exists()) {
                                try {
                                    val reused = takeStream(blockStart)?.let { handle ->
                                        var keep = false
                                        try {
                                            val read = try { handle.stream.readAtMost(blockLength) } catch (_: java.io.IOException) { null }
                                            if (read == null || read.size != blockLength) null // dropped mid-block; reopened below at the exact offset
                                            else { storeBlock(file, read, limit); keep = keepStream(handle, blockStart + blockLength); read }
                                        } finally { if (!keep) runCatching { handle.close() } }
                                    }
                                    reused ?: retryRead {
                                        val handle = provider.openRead(entry.location, blockStart, entry.revision)
                                        var keep = false
                                        try {
                                            val bytes = handle.stream.readAtMost(blockLength)
                                            if (bytes.size != blockLength) throw StorageException(StorageError.NETWORK, "파일 범위를 끝까지 읽지 못했습니다.")
                                            storeBlock(file, bytes, limit)
                                            keep = keepStream(handle, blockStart + blockLength)
                                            bytes
                                        } finally { if (!keep) runCatching { handle.close() } }
                                    }
                                } catch (e: Exception) {
                                    if (file.exists()) discard(file)
                                    if (e !is StorageException || e.kind != StorageError.UNSUPPORTED) throw e
                                    discardStream()
                                    val lease = full(provider, entry)
                                    fallback = LeasedChannel(RandomAccessFile(lease.file, "r").channel, lease)
                                    null
                                }
                            } else {
                                discardStream()
                                file.readBytes().also { if (it.size != blockLength) { discard(file); throw StorageException(StorageError.READ, "캐시 블록이 손상되었습니다. 다시 열어 주세요.") } }
                            }
                        } finally { touch(file); unpin(file) }
                    }
                } ?: return null
                currentStart = blockStart; current = bytes
                return bytes
            }
        }
    }
    private class LeasedChannel(private val channel: SeekableByteChannel, private val lease: Lease) : SeekableByteChannel by channel {
        override fun close() { try { channel.close() } finally { lease.close() } }
    }
    companion object { private const val BLOCK = 1024L * 1024 }
}

private val HEX = "0123456789abcdef".toCharArray()
/** Lower-case hex SHA-256, without a String.format per byte. */
internal fun sha256Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    val out = CharArray(digest.size * 2)
    for (i in digest.indices) { val b = digest[i].toInt() and 0xff; out[2 * i] = HEX[b ushr 4]; out[2 * i + 1] = HEX[b and 0x0f] }
    return String(out)
}
