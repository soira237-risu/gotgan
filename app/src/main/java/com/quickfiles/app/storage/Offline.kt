package com.quickfiles.app.storage

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** Server files kept on the phone so they open without a connection. */
const val OFFLINE_SOURCE = "offline"

/** Sources whose files are already on this phone: no network, no cache copy, no metered-data concerns. */
fun isDeviceSource(sourceId: String) = isLocalSource(sourceId) || sourceId == INBOX_SOURCE || sourceId == OFFLINE_SOURCE || sourceId == VAULT_SOURCE

/** A provider whose files are plain files on this phone, so readers can open them in place. */
interface FileBackedProvider : StorageProvider {
    suspend fun fileForRead(location: StorageLocation): File
}

/** One kept file: where it came from, which version was kept, and the copy itself. */
data class KeptFile(
    val origin: StorageLocation,
    val revision: Revision,
    val file: File,
    val saved: Long,
    val folderId: String = file.parentFile!!.name,
    val size: Long = file.length(),
) {
    val location: StorageLocation get() = StorageLocation(OFFLINE_SOURCE, "$folderId/${file.name}")
}

/**
 * Kept copies live in `<root>/<id>/<name>` with `<root>/<id>/.origin` describing the server file, where `<id>`
 * is a hash of the server location. They are never evicted; the user removes them.
 */
class OfflineStore(root: File, loadImmediately: Boolean = true) {
    val root: File = root.canonicalFile
    val provider = OfflineProvider(this)
    /** One immutable view of the kept copies: by server key, by offline folder id, and their total size. */
    private data class Index(val byOrigin: Map<String, KeptFile>, val byFolder: Map<String, KeptFile>, val totalBytes: Long)
    private val lock = Any()
    private val state = MutableStateFlow<Map<String, KeptFile>>(emptyMap())
    private val bytesState = MutableStateFlow(0L)
    @Volatile private var index = Index(emptyMap(), emptyMap(), 0L)
    /** Kept files by their server location key. */
    val kept: StateFlow<Map<String, KeptFile>> = state.asStateFlow()
    /** Total bytes the kept copies take, updated with [kept] so UI never stats every file on recomposition. */
    val usedBytesFlow: StateFlow<Long> = bytesState.asStateFlow()
    private val loaded = CompletableDeferred<Unit>()
    private val loadLock = Any()
    @Volatile private var loadStarted = loadImmediately

    init { if (loadImmediately) reload() }

    /** Starts the initial disk scan on [Dispatchers.IO] without blocking the caller; callers await it with [ensureLoaded]. */
    fun loadAsync(scope: CoroutineScope) {
        val start = synchronized(loadLock) {
            if (loadStarted) false else { loadStarted = true; true }
        }
        if (!start) return
        scope.launch(Dispatchers.IO) {
            try { reload() } finally { loaded.complete(Unit) }
        }
    }

    /** Waits for the first load, running it on [Dispatchers.IO] if nobody started it yet. */
    suspend fun ensureLoaded() {
        if (loaded.isCompleted) return
        val start = synchronized(loadLock) {
            if (!loadStarted) { loadStarted = true; true } else false
        }
        if (start) {
            try { withContext(Dispatchers.IO) { reload() } } finally { loaded.complete(Unit) }
        } else {
            loaded.await()
        }
    }

    fun reload() {
        synchronized(loadLock) { loadStarted = true }
        try {
            synchronized(lock) {
                val byOrigin = root.listFiles().orEmpty().filter { it.isDirectory && it.name.matches(ID) }.mapNotNull(::read).associateBy { it.origin.key }
                publish(Index(byOrigin, byOrigin.values.associateBy { it.folderId }, byOrigin.values.sumOf { it.size }))
            }
        } finally {
            loaded.complete(Unit)
        }
    }

    /** The kept copy of a server file, if there is one. */
    fun copyOf(origin: StorageLocation): KeptFile? = index.byOrigin[origin.key]

    /**
     * Downloads [entry] from [provider] and keeps it, replacing an older kept version only once the new one is complete.
     * The server version is checked again at the end so a file changed mid-download is not kept half old, half new.
     */
    suspend fun keep(provider: StorageProvider, entry: FileEntry, progress: (Long, Long?) -> Unit = { _, _ -> }): KeptFile = withContext(Dispatchers.IO) {
        val kept = download(provider, entry, progress)
        commit(listOf(kept))
        kept
    }

    /**
     * Keeps several files while publishing one index update, so a batch does not copy the whole map once per file.
     * Progress is cumulative over the batch. Files already finished stay kept if a later one fails or is cancelled.
     */
    suspend fun keepAll(
        entries: List<FileEntry>,
        providerFor: suspend (StorageLocation) -> StorageProvider,
        progress: (Long, Long?) -> Unit = { _, _ -> },
    ): List<KeptFile> = withContext(Dispatchers.IO) {
        val keptFiles = ArrayList<KeptFile>(entries.size)
        val total = if (entries.all { it.size != null }) entries.sumOf { it.size ?: 0L } else null
        var done = 0L
        try {
            for (entry in entries) {
                val kept = download(providerFor(entry.location), entry) { bytes, _ -> progress(done + bytes, total) }
                keptFiles += kept
                done += kept.size
            }
        } finally { commit(keptFiles) }
        keptFiles
    }

    private suspend fun download(provider: StorageProvider, entry: FileEntry, progress: (Long, Long?) -> Unit): KeptFile {
        ensureLoaded()
        require(!entry.isDirectory)
        require(!isDeviceSource(entry.location.sourceId)) { "이미 휴대폰에 있는 파일입니다." }
        val current = provider.stat(entry.location)
        val folder = File(root, id(entry.location))
        val staging = File(root, ".${folder.name}.part").apply { deleteRecursively(); mkdirs() }
        try {
            val name = Inbox.sanitizeName(current.name, "파일")
            val target = File(staging, name)
            provider.openRead(current.location, 0, current.revision).use { handle ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024); var count = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = handle.stream.read(buffer); if (n < 0) break
                        if (staging.usableSpace < n) throw StorageException(StorageError.NO_SPACE, "기기에 보관할 저장 공간이 부족합니다.")
                        output.write(buffer, 0, n); count += n; progress(count, current.size)
                    }
                    if (current.size != null && count != current.size) throw StorageException(StorageError.NETWORK, "파일을 끝까지 받지 못했습니다. 다시 시도해 주세요.")
                }
            }
            if (!current.revision.matches(provider.stat(current.location).revision)) throw StorageException(StorageError.CONFLICT, "받는 동안 파일이 변경되었습니다. 다시 시도해 주세요.")
            val saved = System.currentTimeMillis()
            File(staging, ORIGIN).writeText(JSONObject().put("source", current.location.sourceId).put("path", current.location.path)
                .put("size", current.size ?: -1).put("modified", current.modified ?: -1).put("etag", current.etag ?: JSONObject.NULL).put("saved", saved).toString())
            folder.deleteRecursively()
            check(staging.renameTo(folder)) { "보관한 파일을 확정하지 못했습니다." }
            return read(folder) ?: error("보관한 파일을 확정하지 못했습니다.")
        } finally { staging.deleteRecursively() }
    }

    private fun commit(files: List<KeptFile>) {
        if (files.isEmpty()) return
        synchronized(lock) {
            val byOrigin = LinkedHashMap(index.byOrigin)
            val byFolder = LinkedHashMap(index.byFolder)
            var total = index.totalBytes
            for (kept in files) {
                val old = byOrigin.put(kept.origin.key, kept)
                if (old != null) {
                    byFolder.remove(old.folderId)
                    total -= old.size
                }
                byFolder[kept.folderId] = kept
                total += kept.size
            }
            publish(Index(byOrigin, byFolder, total))
        }
    }

    /** Forgets kept copies by server location; the server files are untouched. */
    suspend fun remove(origins: Collection<StorageLocation>) = withContext(Dispatchers.IO) {
        ensureLoaded()
        origins.forEach { File(root, id(it)).deleteRecursively() }
        val keys = origins.map { it.key }.toSet()
        synchronized(lock) {
            val byOrigin = LinkedHashMap(index.byOrigin)
            val byFolder = LinkedHashMap(index.byFolder)
            var total = index.totalBytes
            var removed = false
            for (key in keys) {
                val old = byOrigin.remove(key) ?: continue
                byFolder.remove(old.folderId)
                total -= old.size
                removed = true
            }
            if (removed) publish(Index(byOrigin, byFolder, total))
        }
    }

    /** Total bytes the kept copies take, kept as a running total from the last load and changes. */
    fun usedBytes(): Long = index.totalBytes

    internal fun byLocation(location: StorageLocation): KeptFile? {
        require(location.sourceId == OFFLINE_SOURCE)
        val folder = location.path.substringBefore('/')
        return index.byFolder[folder]
    }

    private fun publish(next: Index) {
        index = next
        state.value = next.byOrigin
        bytesState.value = next.totalBytes
    }

    private fun read(folder: File): KeptFile? = runCatching {
        val origin = JSONObject(File(folder, ORIGIN).readText())
        val file = folder.listFiles().orEmpty().single { it.isFile && it.name != ORIGIN }
        KeptFile(StorageLocation(origin.getString("source"), origin.getString("path")),
            Revision(origin.optLong("size", -1).takeIf { it >= 0 }, origin.optLong("modified", -1).takeIf { it >= 0 }, origin.optString("etag").takeIf { !origin.isNull("etag") && it.isNotEmpty() }),
            file, origin.optLong("saved"), folder.name, file.length())
    }.getOrNull()

    companion object {
        private const val ORIGIN = ".origin"
        private val ID = Regex("[0-9a-f]{32}")
        fun id(origin: StorageLocation): String = MessageDigest.getInstance("SHA-256").digest(origin.key.toByteArray()).take(16).joinToString("") { "%02x".format(it) }
    }
}

/** Read-only, flat view of kept files: the root lists every kept file, newest first. */
class OfflineProvider(private val store: OfflineStore) : FileBackedProvider {
    override val capabilities = StorageCapabilities(writable = false, rangedRead = true)

    private suspend fun kept(location: StorageLocation): KeptFile {
        store.ensureLoaded()
        require(location.sourceId == OFFLINE_SOURCE)
        val kept = store.byLocation(location)
        if (kept == null || kept.location != location || !kept.file.isFile) throw StorageException(StorageError.NOT_FOUND, "기기에 보관한 파일을 찾을 수 없습니다.")
        return kept
    }
    private fun entry(kept: KeptFile) = FileEntry(kept.location, kept.file.name, false, kept.file.length(), kept.file.lastModified())

    override suspend fun list(location: StorageLocation): List<FileEntry> = withContext(Dispatchers.IO) {
        store.ensureLoaded()
        if (location.path.isNotEmpty()) throw StorageException(StorageError.NOT_FOUND, "기기에 보관한 파일을 찾을 수 없습니다.")
        store.kept.value.values.filter { it.file.isFile }.sortedByDescending { it.saved }.map(::entry)
    }
    override suspend fun stat(location: StorageLocation): FileEntry = withContext(Dispatchers.IO) {
        store.ensureLoaded()
        if (location.path.isEmpty()) FileEntry(location, "기기에 보관한 파일", true) else entry(kept(location))
    }
    override suspend fun fileForRead(location: StorageLocation): File = withContext(Dispatchers.IO) { kept(location).file }
    override suspend fun openRead(location: StorageLocation): ReadHandle = openRead(location, 0, null)
    override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle = withContext(Dispatchers.IO) {
        require(offset >= 0)
        val kept = kept(location)
        if (expected != null && !expected.matches(entry(kept).revision)) throw StorageException(StorageError.CONFLICT, "파일이 변경되었습니다. 다시 열어 주세요.")
        val stream: InputStream = FileInputStream(kept.file).also { it.channel.position(offset) }
        ReadHandle(stream, (kept.file.length() - offset).coerceAtLeast(0))
    }
}
