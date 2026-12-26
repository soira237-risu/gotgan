package com.quickfiles.app.storage

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.SftpProgressMonitor
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * Server keys the user has accepted, by `host` or `[host]:port`. A server with no accepted key is never sent the
 * password: the connection stops with [UnverifiedHostKeyException] until the user confirms its fingerprint.
 * A different key later is refused.
 */
interface HostKeys {
    suspend fun known(host: String): String?
    suspend fun trust(host: String, key: String)
}

/** The server presented a key the user has not accepted yet. The connection stopped before signing in. */
class UnverifiedHostKeyException(val host: String, val key: String, cause: Throwable? = null) : StorageException(StorageError.TLS,
    "처음 연결하는 서버입니다. 서버 연결 수정에서 ‘연결 확인’을 눌러 서버 키(${hostKeyFingerprint(key)})를 확인해 주세요.", cause) {
    val fingerprint: String get() = hostKeyFingerprint(key)
}

/** OpenSSH-style `SHA256:…` fingerprint of a base64 key blob. */
fun hostKeyFingerprint(key: String): String =
    "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(key)))

/**
 * SFTP over one SSH session per connection, reconnected on demand. Each call or stream borrows an idle SFTP
 * channel and gives it back only when every reply it was sent has been read; a read stream gives it back when it
 * is closed cleanly, an upload when it succeeded.
 * Revisions use size and modification time, which is what SFTP servers offer.
 */
class SftpProvider(
    private val sourceId: String, address: String, private val username: String, private val password: String,
    private val hostKeys: HostKeys, private val timeoutMillis: Int = 20_000,
) : WritableStorageProvider, Closeable {
    private val address = RemoteAddress.parse(address).also { require(it.protocol == Protocol.SFTP) }
    override val capabilities = StorageCapabilities(writable = true, rangedRead = true)
    private val connecting = Mutex()
    @Volatile private var session: Session? = null
    @Volatile private var base: String = "/"
    private val idle = ArrayDeque<ChannelSftp>()

    override suspend fun list(location: StorageLocation): List<FileEntry> = sftp { channel ->
        val path = path(location)
        val attrs = channel.stat(quote(path))
        if (!attrs.isDir) throw StorageException(StorageError.UNSUPPORTED, "폴더가 아닙니다.")
        channel.ls(quote(path)).filter { it.filename != "." && it.filename != ".." && it.filename.none { c -> c == '/' || c == '\u0000' } }.map { item ->
            val child = location.child(item.filename)
            val resolved = if (!item.attrs.isLink) item.attrs else try { channel.stat(quote("$path/${item.filename}")) } catch (e: SftpException) { if (e.inStep()) null else throw e }
            if (resolved == null) FileEntry(child, item.filename, false, accessError = "연결 대상을 찾을 수 없는 링크입니다.", isLink = true)
            else entry(child, item.filename, resolved, item.attrs.isLink)
        }
    }

    override suspend fun stat(location: StorageLocation): FileEntry = sftp { channel ->
        val (attrs, link) = attributes(channel, path(location))
        entry(location, location.path.substringAfterLast('/').ifEmpty { address.segments.lastOrNull() ?: address.host }, attrs, link)
    }

    override suspend fun openRead(location: StorageLocation): ReadHandle = openRead(location, 0, null)

    override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
        require(offset >= 0)
        val current = stat(location)
        if (current.isDirectory) throw StorageException(StorageError.READ, "폴더는 읽을 수 없습니다.")
        if (expected != null && !expected.matches(current.revision)) throw StorageException(StorageError.CONFLICT, "파일이 변경되었습니다. 다시 열어 주세요.")
        val channel = borrow()
        try {
            val stream = MappedStream(runInterruptible(Dispatchers.IO) { channel.get(quote(path(location)), null as SftpProgressMonitor?, offset) }, channel, ::recycle)
            return ReadHandle(stream, current.size?.let { (it - offset).coerceAtLeast(0) }) { stream.close() }
        } catch (e: Exception) { channel.disconnect(); throw mapped(e) }
    }

    override suspend fun createDirectory(location: StorageLocation) = sftp<Unit> { channel ->
        if (exists(channel, path(location))) throw StorageException(StorageError.CONFLICT, "같은 이름의 항목이 있습니다.")
        channel.mkdir(quote(path(location)))
    }

    override suspend fun put(location: StorageLocation, length: Long?, input: () -> InputStream, expected: Revision?, createOnly: Boolean, progress: (Long) -> Unit) {
        require(location.path.isNotEmpty())
        val existing = find(location)
        if (createOnly && existing != null) throw StorageException(StorageError.CONFLICT, "같은 이름의 항목이 있습니다.")
        if (!createOnly) {
            if (expected == null) throw StorageException(StorageError.CONFLICT, "덮어쓰기에는 기존 파일 버전이 필요합니다.")
            if (existing == null || !expected.matches(existing.revision)) throw StorageException(StorageError.CONFLICT, "파일이 변경되었습니다. 덮어쓰지 않았습니다.")
        }
        val context = currentCoroutineContext()
        val channel = borrow()
        var count = 0L
        var done = false
        try {
            runInterruptible(Dispatchers.IO) {
                input().use { source ->
                    channel.put(source, quote(path(location)), object : SftpProgressMonitor {
                        override fun init(op: Int, src: String?, dest: String?, max: Long) {}
                        override fun count(bytes: Long): Boolean { count += bytes; progress(count); return context[kotlinx.coroutines.Job]?.isActive != false }
                        override fun end() {}
                    }, ChannelSftp.OVERWRITE)
                }
            }
            context.ensureActive()
            if (length != null && count != length) throw StorageException(StorageError.READ, "업로드할 내용을 끝까지 읽지 못했습니다.")
            done = true
        } catch (e: Exception) { throw mapped(e) } finally { if (done && context.isActive) recycle(channel) else channel.disconnect() }
    }

    override suspend fun move(source: StorageLocation, destination: StorageLocation, expected: Revision?) = sftp<Unit> { channel ->
        require(source.path.isNotEmpty() && destination.path.isNotEmpty())
        verify(channel, source, expected)
        // SFTP v3 rename refuses an existing target, so nothing is overwritten; check first for a clear message.
        if (exists(channel, path(destination))) throw StorageException(StorageError.CONFLICT, "대상이 존재합니다. 덮어쓰지 않았습니다.")
        channel.rename(quote(path(source)), quote(path(destination)))
    }

    override suspend fun delete(location: StorageLocation, expected: Revision?) = sftp<Unit> { channel ->
        require(location.path.isNotEmpty())
        val (attrs, link) = verify(channel, location, expected)
        // Deliberately non-recursive, like the phone provider: the engine removes each child itself.
        // A link is removed as a link, never through its target, even when the target is a folder.
        if (attrs.isDir && !link) channel.rmdir(quote(path(location))) else channel.rm(quote(path(location)))
    }

    override suspend fun availableBytes(location: StorageLocation): Long? = runCatching {
        sftp { channel -> channel.statVFS(quote(path(location))).let { it.availForNonRoot * 1024 } }
    }.getOrNull()

    override fun close() {
        synchronized(idle) { idle.forEach { it.disconnect() }; idle.clear() }
        session?.disconnect(); session = null
    }

    private fun verify(channel: ChannelSftp, location: StorageLocation, expected: Revision?): Pair<SftpATTRS, Boolean> {
        val (attrs, link) = attributes(channel, path(location))
        if (expected != null && !expected.matches(entry(location, "", attrs, link).revision)) throw StorageException(StorageError.CONFLICT, "작업 시작 후 파일이 변경되었습니다.")
        return attrs to link
    }

    /**
     * The item's own attributes from `lstat`, so a link is known as a link. A link reports its target's
     * attributes (what `stat` gives) for display and revisions; a dangling link reports its own, as a file.
     */
    private fun attributes(channel: ChannelSftp, path: String): Pair<SftpATTRS, Boolean> {
        val own = channel.lstat(quote(path))
        if (!own.isLink) return own to false
        val target = try { channel.stat(quote(path)) } catch (e: SftpException) { if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) own else throw e }
        return target to true
    }

    private fun exists(channel: ChannelSftp, path: String) = try { channel.lstat(quote(path)); true }
        catch (e: SftpException) { if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) false else throw e }

    private fun entry(location: StorageLocation, name: String, attrs: SftpATTRS, link: Boolean = false): FileEntry {
        val modified = attrs.mTime.toLong() * 1000
        val size = if (attrs.isDir) null else attrs.size
        return FileEntry(location, name, attrs.isDir, size, modified, etag = "\"sftp-${attrs.size}-${attrs.mTime}\"", isLink = link)
    }

    private fun path(location: StorageLocation): String = if (location.path.isEmpty()) base else base.trimEnd('/') + "/" + location.path

    /**
     * JSch matches no reply to its request, so a channel goes back to the pool only while every reply it was sent
     * has been read. A cancelled call may stop mid-reply, so it never does.
     */
    private suspend fun <T> sftp(block: (ChannelSftp) -> T): T {
        val context = currentCoroutineContext()
        val channel = borrow()
        var reusable = false
        try {
            val result = runInterruptible(Dispatchers.IO) { block(channel) }
            reusable = true
            return result
        } catch (e: SftpException) {
            reusable = e.inStep()
            throw mapped(e)
        } catch (e: StorageException) { reusable = true; throw e }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw mapped(e) }
        finally { if (reusable && context.isActive) recycle(channel) else channel.disconnect() }
    }

    private suspend fun borrow(): ChannelSftp = synchronized(idle) { idle.removeFirstOrNull() }?.takeIf { usable(it) } ?: open()

    /** Only the caller that holds [channel], once, after its last reply was read. */
    private fun recycle(channel: ChannelSftp) {
        if (usable(channel)) synchronized(idle) { if (idle.size < 4) { idle.addLast(channel); return } }
        channel.disconnect()
    }

    private fun usable(channel: ChannelSftp): Boolean {
        val current = session ?: return false
        return current.isConnected && channel.isConnected && !channel.isEOF && runCatching { channel.session }.getOrNull() === current
    }

    private suspend fun open(): ChannelSftp {
        repeat(2) { attempt ->
            val current = session()
            try {
                return runInterruptible(Dispatchers.IO) { (current.openChannel("sftp") as ChannelSftp).apply { connect(timeoutMillis) } }
            } catch (e: JSchException) {
                // The server dropped the session (sleep, network change); reconnect once.
                if (attempt == 1 || current.isConnected) throw mapped(e)
                current.disconnect(); if (session === current) session = null
            }
        }
        error("unreachable")
    }

    private suspend fun session(): Session = connecting.withLock {
        session?.takeIf { it.isConnected }?.let { return it }
        val host = address.hostKey
        val known = hostKeys.known(host)
        var presented: String? = null
        val jsch = JSch()
        jsch.hostKeyRepository = object : HostKeyRepository {
            override fun check(h: String?, key: ByteArray): Int {
                val encoded = Base64.getEncoder().encodeToString(key); presented = encoded
                // An unknown key is not trusted on sight: with StrictHostKeyChecking=yes JSch then stops before authentication.
                return when (known) { null -> HostKeyRepository.NOT_INCLUDED; encoded -> HostKeyRepository.OK; else -> HostKeyRepository.CHANGED }
            }
            override fun add(hostkey: HostKey?, ui: UserInfo?) {}
            override fun remove(host: String?, type: String?) {}
            override fun remove(host: String?, type: String?, key: ByteArray?) {}
            override fun getKnownHostsRepositoryID() = "gotgan"
            override fun getHostKey(): Array<HostKey> = getHostKey(host, null)
            // Offering the known key's type makes the server present that same key again.
            override fun getHostKey(h: String?, type: String?): Array<HostKey> =
                known?.let { runCatching { arrayOf(HostKey(host, Base64.getDecoder().decode(it))) }.getOrNull() } ?: emptyArray()
        }
        val created = jsch.getSession(username, address.host, address.port).apply {
            setPassword(password)
            userInfo = PasswordPrompt(password)
            setConfig("StrictHostKeyChecking", "yes")
            setConfig("PreferredAuthentications", "password,keyboard-interactive")
            timeout = timeoutMillis
            serverAliveInterval = 30_000
        }
        try {
            runInterruptible(Dispatchers.IO) { created.connect(timeoutMillis) }
        } catch (e: JSchException) {
            created.disconnect()
            if (known == null && presented != null) throw UnverifiedHostKeyException(host, presented!!, e)
            if (known != null && presented != null && presented != known) throw StorageException(StorageError.TLS,
                "서버 키가 바뀌었습니다(${hostKeyFingerprint(presented!!)}). 서버를 교체한 것이 아니라면 연결하지 마세요. 맞다면 연결을 삭제하고 다시 추가해 주세요.", e)
            throw mapped(e)
        }
        base = if (address.segments.isEmpty()) runCatching {
            runInterruptible(Dispatchers.IO) { (created.openChannel("sftp") as ChannelSftp).run { connect(timeoutMillis); try { home } finally { disconnect() } } }
        }.getOrDefault("/") else "/" + address.segments.joinToString("/")
        session = created
        created
    }

    private class PasswordPrompt(private val password: String) : UserInfo, UIKeyboardInteractive {
        override fun getPassphrase(): String? = null
        override fun getPassword() = password
        override fun promptPassword(message: String?) = true
        override fun promptPassphrase(message: String?) = false
        override fun promptYesNo(message: String?) = false
        override fun showMessage(message: String?) {}
        override fun promptKeyboardInteractive(destination: String?, name: String?, instruction: String?, prompt: Array<out String>, echo: BooleanArray) =
            Array(prompt.size) { password }
    }

    /**
     * SFTP read errors surface as plain IOExceptions from the stream; keep the cause. The stream owns its channel
     * and releases it once, however many threads close it: back to the pool only when no read was running, none
     * failed, overlapped another or ended without the server's end of file, and closing drained every reply
     * (JSch reads the replies to outstanding reads, then closes the file). Otherwise the channel is dropped
     * without draining, since a pipe that lost its place can block until the session times out.
     * A read after release finds the end.
     */
    private class MappedStream(private val inner: InputStream, private val channel: ChannelSftp, private val recycle: (ChannelSftp) -> Unit) : InputStream() {
        private val lock = Any()
        private var released = false
        private var reading = 0
        private var poisoned = false

        override fun read() = guard(-1) { inner.read() }
        override fun read(b: ByteArray, off: Int, len: Int) = guard(-1) { inner.read(b, off, len) }
        override fun available() = guard(0) { inner.available() }

        override fun close() {
            val clean = synchronized(lock) { if (released) return; released = true; reading == 0 && !poisoned }
            if (clean && runCatching { inner.close() }.isSuccess) recycle(channel) else channel.disconnect()
        }

        private inline fun guard(ended: Int, block: () -> Int): Int {
            synchronized(lock) { if (released) return ended; if (reading++ > 0) poisoned = true }
            var ok = false
            try {
                // JSch answers -1 for the server's end of file, and also when the channel's input ended.
                return block().also { ok = it >= 0 || (channel.isConnected && !channel.isEOF) }
            } catch (e: IOException) { throw StorageException(StorageError.NETWORK, "파일을 읽는 중 연결이 끊어졌습니다.", e) }
            finally { synchronized(lock) { if (!ok) poisoned = true; reading-- } }
        }
    }

    companion object {
        /**
         * The server refused the request and its whole reply was read, so the channel is still in step. JSch wraps a
         * broken or interrupted read (InterruptedIOException included) with a cause, and throws an empty failure on
         * an unexpected reply, sometimes before reading its body; either may leave a reply behind for the next request.
         */
        private fun SftpException.inStep() = cause == null && !message.isNullOrEmpty()

        /** JSch expands `*` and `?` in paths; escape them so names are taken literally. */
        fun quote(path: String): String = buildString { path.forEach { if (it == '\\' || it == '*' || it == '?') append('\\'); append(it) } }

        fun mapped(e: Exception): Exception = when (e) {
            is StorageException, is CancellationException -> e
            is SftpException -> when (e.id) {
                ChannelSftp.SSH_FX_NO_SUCH_FILE -> StorageException(StorageError.NOT_FOUND, "항목을 찾을 수 없습니다.", e)
                ChannelSftp.SSH_FX_PERMISSION_DENIED -> StorageException(StorageError.ACCESS, "서버에서 권한이 없습니다.", e)
                ChannelSftp.SSH_FX_OP_UNSUPPORTED -> StorageException(StorageError.UNSUPPORTED, "서버가 이 작업을 지원하지 않습니다.", e)
                else -> StorageException(StorageError.CONFLICT, "서버가 요청을 거부했습니다. 같은 이름의 항목이나 남은 공간을 확인해 주세요.", e)
            }
            is JSchException -> when {
                e.message.orEmpty().contains("Auth", ignoreCase = true) -> StorageException(StorageError.AUTH, "사용자 이름이나 비밀번호가 맞지 않습니다.", e)
                e.message.orEmpty().contains("HostKey", ignoreCase = true) -> StorageException(StorageError.TLS, "서버 키를 확인할 수 없습니다.", e)
                else -> StorageException(StorageError.NETWORK, "서버에 연결하지 못했습니다. 주소와 네트워크를 확인한 뒤 다시 시도해 주세요.", e)
            }
            is IOException -> StorageException(StorageError.NETWORK, "서버에 연결하지 못했습니다. 주소와 네트워크를 확인한 뒤 다시 시도해 주세요.", e)
            else -> StorageException(StorageError.INVALID_RESPONSE, "서버 응답을 처리하지 못했습니다.", e)
        }
    }
}
