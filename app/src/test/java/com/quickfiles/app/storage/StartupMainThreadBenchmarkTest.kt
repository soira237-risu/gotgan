package com.quickfiles.app.storage

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Host benchmark for cold-start Main-Thread (caller-thread) work in [OfflineStore] and [Vault].
 * Prints exact caller-thread wall milliseconds so BEFORE (synchronous) and AFTER (async) can be compared.
 */
class StartupMainThreadBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()

    private class NoopGuard : Vault.KeyGuard {
        override fun wrap(key: ByteArray): ByteArray = key
        override fun unwrap(wrapped: ByteArray): ByteArray = wrapped
    }

    private fun seedOffline(root: File, count: Int) {
        root.mkdirs()
        repeat(count) { i ->
            val origin = StorageLocation("nas", "folder-$i/file-$i.txt")
            val folder = File(root, OfflineStore.id(origin)).apply { mkdirs() }
            File(folder, "file-$i.txt").writeText("content-$i")
            File(folder, ".origin").writeText(
                JSONObject()
                    .put("source", origin.sourceId)
                    .put("path", origin.path)
                    .put("size", "content-$i".length)
                    .put("modified", 1000L + i)
                    .put("etag", "\"$i\"")
                    .put("saved", 1000L + i)
                    .toString()
            )
        }
    }

    private fun seedOpenRoot(openRoot: File, count: Int) {
        openRoot.mkdirs()
        repeat(count) { i ->
            val folder = File(openRoot, "item-$i").apply { mkdirs() }
            File(folder, "decrypted-$i.bin").writeBytes(ByteArray(1024) { (i + it).toByte() })
        }
    }

    private inline fun measureMs(block: () -> Unit): Double {
        val start = System.nanoTime()
        block()
        return (System.nanoTime() - start) / 1_000_000.0
    }

    private fun report(label: String, ms: Double) {
        println("STARTUP_BENCH $label ms=${"%.3f".format(java.util.Locale.ROOT, ms)}")
    }

    @Test fun offlineColdConstructionCallerThread() = runBlocking {
        for (n in listOf(500, 2000)) {
            val syncRoot = temp.newFolder("offline-sync-$n")
            seedOffline(syncRoot, n)
            var syncStore: OfflineStore? = null
            val syncMs = measureMs { syncStore = OfflineStore(syncRoot) }
            report("BEFORE_OfflineStore_sync_N=$n", syncMs)
            check(syncStore!!.kept.value.size == n) { "expected $n kept files, got ${syncStore!!.kept.value.size}" }

            val asyncRoot = temp.newFolder("offline-async-$n")
            seedOffline(asyncRoot, n)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                var asyncStore: OfflineStore? = null
                val asyncMs = measureMs {
                    asyncStore = OfflineStore(asyncRoot, loadImmediately = false)
                    asyncStore!!.loadAsync(scope)
                }
                report("AFTER_OfflineStore_async_construct_N=$n", asyncMs)
                val totalMs = measureMs { asyncStore!!.ensureLoaded() }
                report("AFTER_OfflineStore_async_ensureLoaded_wait_N=$n", totalMs)
                check(asyncStore!!.kept.value.size == n) { "expected $n kept files, got ${asyncStore!!.kept.value.size}" }
            } finally {
                scope.cancel()
            }
        }
    }

    private fun waitUntilGone(prefix: String, parent: File, timeoutMs: Long = 10_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val left = parent.listFiles().orEmpty().filter { it.name.startsWith(prefix) }
            if (left.isEmpty()) return
            Thread.sleep(5)
        }
        error("tombstone not deleted: " + parent.listFiles().orEmpty().map { it.name })
    }

    @Test fun vaultConstructionAndLockCallerThread() {
        val root = temp.newFolder("vault")
        val openRoot = File(temp.root, "vault-open")
        seedOpenRoot(openRoot, 100)
        var vault: Vault? = null
        val initMs = measureMs { vault = Vault(root, openRoot, NoopGuard()) }
        report("BEFORE_Vault_init_sync_100files", initMs)
        check(!openRoot.exists())

        seedOpenRoot(openRoot, 100)
        val lockMs = measureMs { vault!!.lock() }
        report("BEFORE_Vault_lock_sync_100files", lockMs)
        check(!openRoot.exists())

        val asyncRoot = temp.newFolder("vault-async")
        val asyncOpen = File(asyncRoot, "vault-open")
        val wipeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            seedOpenRoot(asyncOpen, 100)
            var asyncVault: Vault? = null
            val asyncInitMs = measureMs { asyncVault = Vault(asyncRoot, asyncOpen, NoopGuard(), wipeScope) }
            report("AFTER_Vault_init_async_100files", asyncInitMs)
            check(!asyncOpen.exists()) { "openRoot must be gone immediately" }
            waitUntilGone("${asyncOpen.name}-wipe-", asyncRoot)

            seedOpenRoot(asyncOpen, 100)
            val asyncLockMs = measureMs { asyncVault!!.lock() }
            report("AFTER_Vault_lock_async_100files", asyncLockMs)
            check(!asyncOpen.exists()) { "openRoot must be gone immediately after lock" }
            waitUntilGone("${asyncOpen.name}-wipe-", asyncRoot)
        } finally {
            wipeScope.cancel()
        }
    }
}
