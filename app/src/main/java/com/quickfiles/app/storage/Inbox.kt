package com.quickfiles.app.storage

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.coroutines.coroutineContext

/** Files other apps hand to Gotgan (share, "open with") are copied here before they are saved or viewed. */
const val INBOX_SOURCE = "inbox"

/** One file another app offers: a content stream, or plain shared text that becomes a .txt file. */
sealed interface Incoming {
    data class Content(val uri: Uri) : Incoming
    data class Text(val text: String, val subject: String? = null) : Incoming
}

/**
 * Received files live in `<root>/<batch>/<name>`. A batch is kept while a save task may still read it:
 * [attach] records the task, and [cleanup] removes batches whose task completed, batches nobody claimed
 * for a day, and unclaimed batches left over from before the current process started.
 */
class Inbox(
    root: File,
    /** Package that owns a provider authority, or null when none resolves. Used to refuse Gotgan's own providers. */
    private val authorityOwner: (String) -> String? = { null },
    private val ownPackage: String? = null,
) {
    val root: File = root.canonicalFile
    val provider = InboxProvider(this.root)

    /** Copies [items] into a new batch and returns their locations, in order. Partial batches are removed on failure. */
    suspend fun receive(resolver: ContentResolver, items: List<Incoming>, progress: (Long, Long?) -> Unit = { _, _ -> }): List<StorageLocation> = withContext(Dispatchers.IO) {
        require(items.isNotEmpty())
        items.forEach { if (it is Incoming.Content) checkSender(it.uri.scheme, it.uri.authority, ownPackage, authorityOwner) }
        val batch = UUID.randomUUID().toString()
        val folder = File(root, batch)
        if (!folder.mkdirs()) throw StorageException(StorageError.READ, "받은 파일을 보관할 공간을 만들지 못했습니다.")
        try {
            val described = items.mapIndexed { index, item -> item to describe(resolver, item, index) }
            val total = described.map { it.second.second }.takeIf { sizes -> sizes.all { it != null } }?.sumOf { it!! }
            var copied = 0L
            val taken = mutableSetOf<String>()
            val context = coroutineContext
            // Shared by every file in the batch; allocated only when a content stream is actually copied.
            var sharedBuffer: ByteArray? = null
            val space = InboxSpaceGuard(usableSpace = { folder.usableSpace })
            described.map { (item, info) ->
                val name = uniqueName(info.first, taken)
                val target = File(folder, name)
                when (item) {
                    is Incoming.Text -> { target.writeText(item.text); copied += target.length(); progress(copied, total) }
                    is Incoming.Content -> {
                        val input = resolver.openInputStream(item.uri) ?: throw StorageException(StorageError.READ, "보낸 앱에서 파일을 읽을 수 없습니다.")
                        input.use { source ->
                            target.outputStream().use { output ->
                                val buffer = sharedBuffer ?: ByteArray(128 * 1024).also { sharedBuffer = it }
                                copyIncomingStream(source, output, buffer, space, { context.ensureActive() }) { n ->
                                    copied += n; progress(copied, total)
                                }
                            }
                        }
                    }
                }
                StorageLocation(INBOX_SOURCE, "$batch/$name")
            }
        } catch (e: Throwable) {
            folder.deleteRecursively()
            if (e is SecurityException) throw StorageException(StorageError.ACCESS, "보낸 앱이 파일 읽기를 허용하지 않았습니다.", e)
            throw e
        }
    }

    /** Remembers which task copies a batch, so the batch is kept until that task completes. */
    fun attach(sources: List<StorageLocation>, taskId: String) {
        batches(sources).forEach { File(root, it).takeIf(File::isDirectory)?.let { folder -> File(folder, TASK_MARK).writeText(taskId) } }
    }

    /** Drops batches the user decided not to save. */
    fun discard(sources: List<StorageLocation>) = batches(sources).forEach { File(root, it).deleteRecursively() }

    /**
     * @param taskState current state of a task id, or null when the task no longer exists.
     * @param processStartedAt launch time; unclaimed batches from before it are orphans, since a pending
     *   destination choice never survives a restart. Batches received after launch are left alone.
     */
    suspend fun cleanup(taskState: suspend (String) -> String?, processStartedAt: Long? = null, now: Long = System.currentTimeMillis()) = withContext(Dispatchers.IO) {
        root.listFiles()?.filter { it.isDirectory }?.forEach { folder ->
            val task = File(folder, TASK_MARK).takeIf { it.isFile }?.readText()?.trim()
            val age = now - folder.lastModified()
            val remove = if (task != null) {
                val state = taskState(task)
                state == null || state == "COMPLETE" || state == "CANCELLED" || age > KEEP_FAILED_MS
            } else (processStartedAt != null && folder.lastModified() < processStartedAt) || age > UNCLAIMED_MS
            if (remove) folder.deleteRecursively()
        }
    }

    private fun batches(sources: List<StorageLocation>) = sources.filter { it.sourceId == INBOX_SOURCE }
        .map { it.path.substringBefore('/') }.filter { it.matches(BATCH) }.toSet()

    private fun describe(resolver: ContentResolver, item: Incoming, index: Int): Pair<String, Long?> = when (item) {
        is Incoming.Text -> sanitizeName(item.subject?.let { "$it.txt" }, "공유된 텍스트.txt") to item.text.toByteArray().size.toLong()
        is Incoming.Content -> {
            var name: String? = null; var size: Long? = null
            runCatching {
                resolver.query(item.uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !cursor.isNull(it) }?.let { name = cursor.getString(it) }
                        cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !cursor.isNull(it) }?.let { size = cursor.getLong(it).takeIf { s -> s >= 0 } }
                    }
                }
            }
            val extension = MimeTypes.extensionFor(runCatching { resolver.getType(item.uri) }.getOrNull())
            withExtension(sanitizeName(name, "받은 파일 ${index + 1}"), extension) to size
        }
    }

    companion object {
        private const val TASK_MARK = ".task"
        private const val UNCLAIMED_MS = 24L * 60 * 60 * 1000
        private const val KEEP_FAILED_MS = 7L * 24 * 60 * 60 * 1000
        private val BATCH = Regex("[0-9a-f-]{36}")

        /**
         * Gotgan reads what it receives with its own permissions, so a sender could otherwise name files only Gotgan
         * can read (its database, connection settings, cached remote files) and have them copied to shared storage.
         * Only content URIs are accepted, and never ones served by Gotgan's own providers. The authority may carry
         * a "userId@" prefix that the resolver strips, so the check strips it too.
         */
        fun checkSender(scheme: String?, authority: String?, ownPackage: String?, authorityOwner: (String) -> String?) {
            if (!scheme.equals("content", ignoreCase = true) || authority.isNullOrBlank())
                throw StorageException(StorageError.ACCESS, "보낸 앱이 파일을 안전한 방식(content)으로 보내지 않아 받을 수 없습니다.")
            val bare = authority.substringAfterLast('@')
            val owner = runCatching { authorityOwner(bare) }.getOrNull()
            val own = ownPackage != null && (owner == ownPackage || bare == ownPackage || bare.startsWith("$ownPackage."))
            if (own) throw StorageException(StorageError.ACCESS, "곳간 안의 파일은 받을 수 없습니다. 탐색기에서 복사해 주세요.")
        }

        /** A name other apps chose is untrusted: strip path parts and control characters, keep it a valid file name. */
        fun sanitizeName(name: String?, fallback: String): String {
            val cleaned = name.orEmpty().substringAfterLast('/').substringAfterLast('\\')
                .filter { it.code >= 32 && it != '\u0000' && it != '\u007f' }.trim()
                .trimStart('.').take(200)
            return cleaned.takeIf { it.isNotBlank() && it != TASK_MARK } ?: fallback
        }

        /** Viewers pick a format by extension, so a name that lacks one borrows it from the sender's MIME type. */
        fun withExtension(name: String, extension: String?): String =
            if (extension == null || FileFormats.extension(name).isNotEmpty()) name else "$name.$extension"

        fun uniqueName(name: String, taken: MutableSet<String>): String {
            var candidate = name
            var n = 2
            val stem = name.substringBeforeLast('.', name); val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
            while (!taken.add(candidate.lowercase())) candidate = "$stem ($n)$ext".also { n++ }
            return candidate
        }
    }
}

internal const val INBOX_NO_SPACE = "받은 파일을 보관할 저장 공간이 부족합니다."

/**
 * Free-space check for [Inbox.receive]. Asking statfs (`File.usableSpace`) for every 8–128 KiB read block was a
 * system call per block; while space is ample this keeps a running estimate and rechecks every [RECHECK] bytes.
 * Near the limit (below [LOW] bytes free) it checks on every block with the exact `usableSpace < n` rule, so a
 * device with only a few MiB free keeps the same accept/reject behaviour.
 */
internal class InboxSpaceGuard(
    private val usableSpace: () -> Long,
    private val recheckBytes: Long = RECHECK,
    private val low: Long = LOW,
) {
    private var free = 0L
    private var sinceCheck = 0L
    private var initialized = false

    fun take(bytes: Int) {
        if (!initialized || sinceCheck >= recheckBytes || free < bytes + low) {
            free = usableSpace()
            sinceCheck = 0
            initialized = true
        }
        if (free < bytes) throw StorageException(StorageError.NO_SPACE, INBOX_NO_SPACE)
        free -= bytes
        sinceCheck += bytes
    }

    companion object {
        const val RECHECK = 8L * 1024 * 1024
        const val LOW = 8L * 1024 * 1024
    }
}

/** Copies one incoming stream into [output], checking cancellation before each read and free space before each write. */
internal fun copyIncomingStream(
    source: InputStream,
    output: OutputStream,
    buffer: ByteArray,
    space: InboxSpaceGuard,
    checkCancel: () -> Unit,
    onChunk: (Int) -> Unit,
): Long {
    var copied = 0L
    while (true) {
        checkCancel()
        val n = source.read(buffer)
        if (n < 0) break
        space.take(n)
        output.write(buffer, 0, n)
        copied += n
        onChunk(n)
    }
    return copied
}

/** Read-only view of received files, so the transfer engine and viewers treat them like any other source. */
class InboxProvider(private val root: File) : FileBackedProvider {
    override val capabilities = StorageCapabilities(writable = false, rangedRead = true)

    private fun resolve(location: StorageLocation): File {
        require(location.sourceId == INBOX_SOURCE)
        val file = File(root, location.path).canonicalFile
        if (file != root && !file.toPath().startsWith(root.toPath())) throw StorageException(StorageError.ACCESS, "받은 파일 보관함 밖의 경로입니다.")
        return file
    }
    private fun entry(file: File, location: StorageLocation) = FileEntry(location, if (location.path.isEmpty()) "받은 파일" else file.name, file.isDirectory,
        if (file.isDirectory) null else file.length(), file.lastModified())

    override suspend fun list(location: StorageLocation): List<FileEntry> = withContext(Dispatchers.IO) {
        val folder = resolve(location)
        if (!folder.isDirectory) throw StorageException(StorageError.NOT_FOUND, "받은 파일을 찾을 수 없습니다. 다시 공유해 주세요.")
        folder.listFiles().orEmpty().filter { !it.name.startsWith('.') }.map { entry(it, location.child(it.name)) }
    }
    override suspend fun stat(location: StorageLocation): FileEntry = withContext(Dispatchers.IO) {
        val file = resolve(location)
        if (!file.exists()) throw StorageException(StorageError.NOT_FOUND, "받은 파일을 찾을 수 없습니다. 다시 공유해 주세요.")
        entry(file, location)
    }
    override suspend fun fileForRead(location: StorageLocation): File = withContext(Dispatchers.IO) {
        resolve(location).takeIf { it.isFile } ?: throw StorageException(StorageError.NOT_FOUND, "받은 파일을 찾을 수 없습니다. 다시 공유해 주세요.")
    }
    override suspend fun openRead(location: StorageLocation): ReadHandle = openRead(location, 0, null)
    override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle = withContext(Dispatchers.IO) {
        require(offset >= 0)
        val file = resolve(location)
        if (!file.isFile) throw StorageException(StorageError.NOT_FOUND, "받은 파일을 찾을 수 없습니다. 다시 공유해 주세요.")
        if (expected != null && !expected.matches(entry(file, location).revision)) throw StorageException(StorageError.CONFLICT, "파일이 변경되었습니다. 다시 열어 주세요.")
        val stream: InputStream = FileInputStream(file).also { it.channel.position(offset) }
        ReadHandle(stream, (file.length() - offset).coerceAtLeast(0))
    }
}
