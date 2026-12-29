package com.quickfiles.app.storage

import com.quickfiles.app.operations.OperationEngine
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext

/**
 * Bounded concurrent directory traversal for recursive search.
 *
 * Every worker lists one folder at a time and feeds child folders back into the shared queue. The number of
 * simultaneous listings is capped per provider so remote sessions (SFTP channels, SMB multiplexing, WebDAV
 * HTTP connections) are not overwhelmed. Traversal rules match the previous sequential BFS exactly.
 */
object RecursiveSearch {
    /**
     * Safe simultaneous listing count for a provider: SFTP matches the provider's own 4-channel pool and stays
     * under OpenSSH's default MaxSessions=10; SMB stays modest to avoid saturating a NAS; WebDAV pipelines over
     * OkHttp; local and unknown providers use 4.
     */
    fun defaultConcurrency(sourceId: String, provider: StorageProvider): Int = when (provider) {
        is SftpProvider -> 4
        is SmbProvider -> 4
        is WebDavProvider -> 6
        else -> 4
    }

    /**
     * Walks [root] and returns every entry accepted by [matches], excluding names managed by the app itself.
     * Hidden folders are only descended into when [showHidden] is true and linked folders are never descended.
     * [onProgress] is called periodically while searching and once at the end when the result grew, always with
     * monotonically growing snapshots. Provider errors cancel sibling workers and propagate to the caller.
     */
    suspend fun search(
        provider: StorageProvider,
        root: StorageLocation,
        showHidden: Boolean,
        matches: (FileEntry) -> Boolean,
        isManagedName: (String) -> Boolean = OperationEngine::isManagedName,
        concurrency: Int = defaultConcurrency(root.sourceId, provider),
        publishIntervalNs: Long = 250_000_000L,
        onProgress: suspend (List<FileEntry>) -> Unit = {},
    ): List<FileEntry> {
        val workers = concurrency.coerceAtLeast(1)
        val found = ArrayList<FileEntry>()
        val foundLock = Any()
        val stateLock = Mutex()
        val publishLock = Mutex()
        val queue = ArrayDeque<StorageLocation>()
        queue.add(root)
        val wake = Channel<Unit>(Channel.CONFLATED)
        var active = 0
        var published = 0
        var lastPublish = 0L

        suspend fun publishIfDue(force: Boolean) {
            publishLock.withLock {
                val size = synchronized(foundLock) { found.size }
                if (size == published) return
                val now = System.nanoTime()
                if (!force && now - lastPublish < publishIntervalNs) return
                val snapshot = synchronized(foundLock) { ArrayList(found) }
                published = size
                lastPublish = now
                onProgress(snapshot)
            }
        }

        coroutineScope {
            repeat(workers) {
                launch {
                    while (true) {
                        var location: StorageLocation? = null
                        var stop = false
                        stateLock.withLock {
                            val item = queue.removeFirstOrNull()
                            if (item != null) {
                                location = item
                                active++
                            } else if (active == 0) {
                                wake.close()
                                stop = true
                            }
                        }
                        if (stop) break
                        val current = location
                        if (current == null) {
                            wake.receiveCatching()
                            coroutineContext.ensureActive()
                            continue
                        }
                        val entries = provider.list(current).filterNot { isManagedName(it.name) }
                        val children = ArrayList<StorageLocation>()
                        val matched = ArrayList<FileEntry>()
                        for (entry in entries) {
                            coroutineContext.ensureActive()
                            if (entry.isDirectory && !entry.isLink && (showHidden || !entry.name.startsWith('.'))) children.add(entry.location)
                            if (matches(entry)) matched.add(entry)
                        }
                        if (matched.isNotEmpty()) synchronized(foundLock) { found.addAll(matched) }
                        var wakeCount = 0
                        stateLock.withLock {
                            for (child in children) queue.add(child)
                            active--
                            if (queue.isEmpty() && active == 0) wake.close()
                            else wakeCount = minOf(queue.size, workers)
                        }
                        repeat(wakeCount) { wake.trySend(Unit) }
                        publishIfDue(force = false)
                    }
                }
            }
        }

        val result = synchronized(foundLock) { ArrayList(found) }
        publishLock.withLock {
            if (result.size != published) {
                published = result.size
                onProgress(result)
            }
        }
        return result
    }
}
