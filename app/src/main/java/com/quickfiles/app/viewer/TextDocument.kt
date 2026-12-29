package com.quickfiles.app.viewer

import com.quickfiles.app.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

data class TextDocument(val bytes: ByteArray, val complete: Boolean, val revision: Revision, val cp949: Boolean = false, val start: Long = 0, val encodingName: String? = null) {
    val bom: ByteArray get() = when {
        start != 0L -> byteArrayOf()
        bytes.size >= 3 && bytes[0] == 0xef.toByte() && bytes[1] == 0xbb.toByte() && bytes[2] == 0xbf.toByte() -> bytes.take(3).toByteArray()
        bytes.size >= 2 && ((bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte()) || (bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte())) -> bytes.take(2).toByteArray()
        else -> byteArrayOf()
    }
    val charset: Charset get() = when {
        cp949 -> Charset.forName("MS949")
        bom.size == 2 && bom[0] == 0xff.toByte() -> Charsets.UTF_16LE
        bom.size == 2 -> Charsets.UTF_16BE
        encodingName != null -> Charset.forName(encodingName)
        else -> Charsets.UTF_8
    }
    fun decode() = String(bytes, bom.size, bytes.size - bom.size, charset)
    fun encode(text: String, utf8: Boolean = false): ByteArray {
        require(complete && start == 0L && bytes.size <= EDIT_LIMIT) { "전체를 읽은 4MiB 이하 파일만 편집할 수 있습니다." }
        val encoder = (if (utf8) Charsets.UTF_8 else charset).newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val original = decode()
        val normalized = if (original.contains("\r\n") && !original.replace("\r\n", "").contains('\n')) text.replace("\r\n", "\n").replace("\n", "\r\n") else text
        val encoded = encoder.encode(CharBuffer.wrap(normalized))
        val prefix = if (utf8) byteArrayOf() else bom
        require(encoded.remaining() + prefix.size <= EDIT_LIMIT) { "저장할 내용이 4MiB를 초과합니다." }
        return prefix + ByteArray(encoded.remaining()).also { encoded.get(it) }
    }

    class Session(
        private val provider: StorageProvider,
        private val entry: FileEntry,
        private val maxCachedChunks: Int = 4,
        private val maxCachedBytes: Int = 4 * CHUNK,
    ) : Closeable {
        private data class CacheKey(val offset: Long, val maximum: Int, val cp949: Boolean, val encodingName: String?)

        private val mutex = Mutex()
        @Volatile private var closed = false
        private val handleLock = Any()
        private var activeHandle: ReadHandle? = null
        private var streamNextOffset: Long = -1L
        private var carryOver: ByteArray = ByteArray(0)
        private var cachedRevision: Revision? = null
        private var cachedBytes: Int = 0
        private val cache = LinkedHashMap<CacheKey, TextDocument>(8, 0.75f, true)

        private fun closeStream() = synchronized(handleLock) {
            val h = activeHandle
            activeHandle = null
            streamNextOffset = -1L
            carryOver = ByteArray(0)
            if (h != null) runCatching { h.close() }
        }

        override fun close() {
            closed = true
            closeStream()
            synchronized(handleLock) {
                cache.clear()
                cachedBytes = 0
            }
        }

        private fun shouldKeepStream(revision: Revision, fellBackFromUnsupported: Boolean): Boolean =
            fellBackFromUnsupported || !provider.capabilities.rangedRead ||
                (provider !is FileBackedProvider && revision.strongEtag == null)

        suspend fun read(
            maximum: Int = CHUNK,
            cp949: Boolean = false,
            offset: Long = 0,
            expected: Revision? = null,
            encodingName: String? = null,
        ): TextDocument = mutex.withLock {
            withContext(Dispatchers.IO) {
                val revision = retryRead { provider.stat(entry.location).revision }
                if (expected != null && !expected.matches(revision)) {
                    synchronized(handleLock) { cache.clear(); cachedBytes = 0 }
                    closeStream()
                    throw StorageException(StorageError.CONFLICT, "읽는 동안 파일이 변경되었습니다. 다시 열어 주세요.")
                }
                if (cachedRevision != null && !cachedRevision!!.matches(revision)) {
                    synchronized(handleLock) { cache.clear(); cachedBytes = 0 }
                    closeStream()
                }
                cachedRevision = revision
                val key = CacheKey(offset, maximum, cp949, encodingName)
                if (!closed) {
                    val hit = synchronized(handleLock) { cache[key] }
                    if (hit != null) return@withContext hit
                }

                // The stream leaves the session while it is read: a cancelled or failed read must never leave one behind
                // whose position no longer matches streamNextOffset.
                var resumed: Pair<ReadHandle, ByteArray>? = takeStream(offset)
                var handle: ReadHandle? = resumed?.first
                var keep = false
                try {
                    var eof = false
                    var data: ByteArray? = null
                    resumed?.let { (stream, carried) ->
                        try { data = fill(stream, carried, maximum) { eof = true } }
                        catch (_: IOException) { resumed = null; handle = null; runCatching { stream.close() } }
                    }
                    var fellBack = false
                    val bytes = data ?: run {
                        val opened = try {
                            retryRead { provider.openRead(entry.location, offset, revision) }
                        } catch (e: StorageException) {
                            if (offset <= 0 || e.kind != StorageError.UNSUPPORTED) throw e
                            fellBack = true
                            openSkipping(offset, revision)
                        }
                        handle = opened
                        fill(opened, ByteArray(0), maximum) { eof = true }
                    }
                    if (!revision.matches(retryRead { provider.stat(entry.location).revision })) {
                        synchronized(handleLock) { cache.clear(); cachedBytes = 0 }
                        throw StorageException(StorageError.CONFLICT, "읽는 동안 파일이 변경되었습니다. 다시 열어 주세요.")
                    }
                    var doc = TextDocument(if (bytes.size > maximum) bytes.copyOf(maximum) else bytes, eof, revision, cp949, offset, encodingName)
                    if (!eof) doc = doc.copy(bytes = doc.bytes.copyOf(completePrefix(doc)))
                    if (!eof && (resumed != null || shouldKeepStream(revision, fellBack)))
                        keep = keepStream(handle!!, offset + doc.bytes.size, bytes.copyOfRange(doc.bytes.size, bytes.size))
                    remember(key, doc)
                    doc
                } finally {
                    if (!keep) handle?.let { runCatching { it.close() } }
                }
            }
        }

        /** Hands over the open stream and its unread bytes when it stands exactly at [offset]; otherwise closes it. */
        private fun takeStream(offset: Long): Pair<ReadHandle, ByteArray>? {
            synchronized(handleLock) {
                val handle = activeHandle
                if (handle != null && !closed && streamNextOffset == offset) {
                    val carried = carryOver
                    activeHandle = null; streamNextOffset = -1L; carryOver = ByteArray(0)
                    return handle to carried
                }
            }
            closeStream()
            return null
        }

        /** Keeps [handle] for the window at [next]; false when the session was closed meanwhile. */
        private fun keepStream(handle: ReadHandle, next: Long, carried: ByteArray): Boolean = synchronized(handleLock) {
            if (closed) false else { activeHandle = handle; streamNextOffset = next; carryOver = carried; true }
        }

        /** [carried] followed by the stream, up to one byte past [maximum] so the caller can tell whether more follows. */
        private suspend fun fill(handle: ReadHandle, carried: ByteArray, maximum: Int, onEnd: () -> Unit): ByteArray {
            val output = ByteArrayOutputStream()
            output.write(carried, 0, carried.size)
            val buffer = ByteArray(32 * 1024)
            while (output.size() <= maximum) {
                currentCoroutineContext().ensureActive()
                val n = handle.stream.read(buffer, 0, minOf(buffer.size, maximum + 1 - output.size()))
                if (n < 0) { onEnd(); break }
                output.write(buffer, 0, n)
            }
            return output.toByteArray()
        }

        /** For servers that refuse ranges: opens the whole file and reads past the first [offset] bytes. */
        private suspend fun openSkipping(offset: Long, revision: Revision): ReadHandle {
            val full = retryRead { provider.openRead(entry.location, 0, revision) }
            try {
                var left = offset
                val buffer = ByteArray(128 * 1024)
                while (left > 0) {
                    currentCoroutineContext().ensureActive()
                    val n = full.stream.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                    if (n < 0) throw StorageException(StorageError.CONFLICT, "파일 크기가 변경되었습니다.")
                    left -= n
                }
                return full
            } catch (error: Exception) { full.close(); throw error }
        }

        private fun remember(key: CacheKey, doc: TextDocument) {
            if (closed || doc.bytes.size > maxCachedBytes) return
            synchronized(handleLock) {
                val previous = cache.put(key, doc)
                if (previous != null) cachedBytes -= previous.bytes.size
                cachedBytes += doc.bytes.size
                val iterator = cache.entries.iterator()
                while (cache.size > maxCachedChunks || cachedBytes > maxCachedBytes) {
                    if (!iterator.hasNext()) break
                    cachedBytes -= iterator.next().value.bytes.size
                    iterator.remove()
                }
            }
        }
    }

    companion object {
        const val CHUNK = 1024 * 1024
        const val EDIT_LIMIT = 4 * CHUNK
        // Android's ICU decoder may consume an incomplete character into internal state even
        // with endOfInput=false. Its ByteBuffer position is therefore not a safe file offset.
        private fun completePrefix(doc: TextDocument): Int {
            val bytes = doc.bytes
            val start = doc.bom.size
            fun unsigned(index: Int) = bytes[index].toInt() and 0xff
            if (doc.cp949) {
                var index = start
                while (index < bytes.size) {
                    val lead = unsigned(index)
                    if (lead in 0x81..0xfe) {
                        if (index + 1 == bytes.size) return index
                        val trail = unsigned(index + 1)
                        if (trail in 0x41..0x5a || trail in 0x61..0x7a || trail in 0x81..0xfe) { index += 2; continue }
                    }
                    index++
                }
                return bytes.size
            }
            if (doc.charset == Charsets.UTF_16LE || doc.charset == Charsets.UTF_16BE) {
                var end = bytes.size - (bytes.size - start) % 2
                if (end - start >= 2) {
                    val last = if (doc.charset == Charsets.UTF_16LE) unsigned(end - 2) or (unsigned(end - 1) shl 8)
                        else (unsigned(end - 2) shl 8) or unsigned(end - 1)
                    if (last in 0xd800..0xdbff) end -= 2
                }
                return end
            }
            if (doc.charset == Charsets.UTF_8 && bytes.size > start) {
                var lead = bytes.lastIndex
                while (lead > start && bytes.lastIndex - lead < 3 && unsigned(lead) in 0x80..0xbf) lead--
                val length = when (unsigned(lead)) { in 0xc2..0xdf -> 2; in 0xe0..0xef -> 3; in 0xf0..0xf4 -> 4; else -> 1 }
                if (bytes.size - lead < length) return lead
            }
            return bytes.size
        }
        suspend fun read(provider: StorageProvider, entry: FileEntry, maximum: Int = CHUNK, cp949: Boolean = false, offset: Long = 0, expected: Revision? = null, encodingName: String? = null): TextDocument = retryRead { withContext(Dispatchers.IO) {
            val revision = provider.stat(entry.location).revision
            if (expected != null && !expected.matches(revision)) throw StorageException(StorageError.CONFLICT, "읽는 동안 파일이 변경되었습니다. 다시 열어 주세요.")
            val handle = try { provider.openRead(entry.location, offset, revision) }
            catch (e: StorageException) {
                if (offset <= 0 || e.kind != StorageError.UNSUPPORTED) throw e
                val full = provider.openRead(entry.location, 0, revision)
                try {
                    var left = offset; val buffer = ByteArray(128 * 1024)
                    while (left > 0) { ensureActive(); val n = full.stream.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt()); if (n < 0) throw StorageException(StorageError.CONFLICT, "파일 크기가 변경되었습니다."); left -= n }
                    full
                } catch (error: Exception) { full.close(); throw error }
            }
            handle.use { h ->
                val output = ByteArrayOutputStream(); val buffer = ByteArray(32 * 1024)
                var eof = false
                while (output.size() <= maximum) {
                    ensureActive()
                    val n = h.stream.read(buffer, 0, minOf(buffer.size, maximum + 1 - output.size()))
                    if (n < 0) { eof = true; break }; output.write(buffer, 0, n)
                }
                val bytes = output.toByteArray()
                if (!revision.matches(provider.stat(entry.location).revision)) throw StorageException(StorageError.CONFLICT, "읽는 동안 파일이 변경되었습니다. 다시 열어 주세요.")
                var doc = TextDocument(if (bytes.size > maximum) bytes.copyOf(maximum) else bytes, eof, revision, cp949, offset, encodingName)
                if (!eof) {
                    // Keep an incomplete multibyte character for the next window, never drop its bytes.
                    doc = doc.copy(bytes = doc.bytes.copyOf(completePrefix(doc)))
                }
                doc
            }
        } }
    }
}
