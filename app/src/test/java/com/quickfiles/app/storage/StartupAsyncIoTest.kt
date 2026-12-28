package com.quickfiles.app.storage

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class StartupAsyncIoTest {
    @get:Rule val temp = TemporaryFolder()

    private class NoopGuard : Vault.KeyGuard {
        override fun wrap(key: ByteArray): ByteArray = key
        override fun unwrap(wrapped: ByteArray): ByteArray = wrapped
    }

    private class Server(private val bytes: ByteArray) : StorageProvider {
        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation) =
            FileEntry(location, location.path.substringAfterLast('/'), false, bytes.size.toLong(), 1000L, "\"1\"")
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            val slice = bytes.copyOfRange(offset.toInt(), bytes.size)
            return ReadHandle(ByteArrayInputStream(slice), slice.size.toLong())
        }
    }

    private fun seedOffline(root: File, count: Int): List<StorageLocation> {
        root.mkdirs()
        return (0 until count).map { i ->
            val origin = StorageLocation("nas", "folder-$i/file-$i.txt")
            val folder = File(root, OfflineStore.id(origin)).apply { mkdirs() }
            val content = "content-$i"
            File(folder, "file-$i.txt").writeText(content)
            File(folder, ".origin").writeText(
                JSONObject()
                    .put("source", origin.sourceId)
                    .put("path", origin.path)
                    .put("size", content.length)
                    .put("modified", 1000L + i)
                    .put("etag", "\"$i\"")
                    .put("saved", 1000L + i)
                    .toString()
            )
            origin
        }
    }

    private fun seedOpenRoot(openRoot: File, count: Int) {
        openRoot.mkdirs()
        repeat(count) { i ->
            val folder = File(openRoot, "item-$i").apply { mkdirs() }
            File(folder, "decrypted-$i.bin").writeBytes(ByteArray(1024) { (i + it).toByte() })
        }
    }

    private fun waitUntil(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        assertTrue("condition not met within $timeoutMs ms", condition())
    }

    private fun tombstones(base: File, name: String) =
        base.listFiles().orEmpty().filter { it.name.startsWith("$name-wipe-") }

    @Test fun deferredOfflineStoreDoesNotScanOnConstructionAndProviderAwaitsLoad() = runBlocking {
        val root = temp.newFolder("offline")
        val origins = seedOffline(root, 40)
        val store = OfflineStore(root, loadImmediately = false)
        assertTrue("construction must not scan the disk", store.kept.value.isEmpty())
        assertNull(store.copyOf(origins.first()))

        val listed = store.provider.list(StorageLocation(OFFLINE_SOURCE))
        assertEquals(40, listed.size)
        val expectedLocations = origins.map { StorageLocation(OFFLINE_SOURCE, "${OfflineStore.id(it)}/${it.path.substringAfterLast('/')}") }.toSet()
        assertEquals(expectedLocations, listed.map { it.location }.toSet())
        assertEquals("content-0", store.provider.openRead(listed.first { it.name == "file-0.txt" }.location).use { it.stream.reader().readText() })
    }

    @Test fun everyOfflineProviderEntryPointAwaitsDeferredLoad() = runBlocking {
        val root = temp.newFolder("offline-provider")
        val origins = seedOffline(root, 10)
        val origin = origins[3]
        val folder = OfflineStore.id(origin)
        val location = StorageLocation(OFFLINE_SOURCE, "$folder/file-3.txt")

        // Fresh store per entry point, so each one itself has to wait for the initial load.
        assertEquals(10, OfflineStore(root, loadImmediately = false).provider.list(StorageLocation(OFFLINE_SOURCE)).size)
        val stat = OfflineStore(root, loadImmediately = false).provider.stat(location)
        assertEquals("file-3.txt", stat.name)
        assertEquals("content-3".length.toLong(), stat.size)
        val file = OfflineStore(root, loadImmediately = false).provider.fileForRead(location)
        assertTrue(file.isFile)
        assertEquals("content-3", file.readText())
        assertEquals("content-3", OfflineStore(root, loadImmediately = false).provider.openRead(location).use { it.stream.reader().readText() })
        val rootEntry = OfflineStore(root, loadImmediately = false).provider.stat(StorageLocation(OFFLINE_SOURCE))
        assertTrue(rootEntry.isDirectory)
    }

    @Test fun keepAndRemoveDuringInitialAsyncLoadNeitherLoseEntriesNorGetOverwritten() = runBlocking {
        val root = temp.newFolder("offline-race")
        val origins = seedOffline(root, 250)
        val removeOrigin = origins[7]
        val newOrigin = StorageLocation("nas", "new/added.txt")
        val server = Server("added".toByteArray())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = OfflineStore(root, loadImmediately = false)
            store.loadAsync(scope)
            coroutineScope {
                val keepJob = async { store.keep(server, server.stat(newOrigin)) }
                keepJob.await()
                store.remove(listOf(removeOrigin))
            }
            store.ensureLoaded()
            assertEquals(250, store.kept.value.size)
            assertNotNull(store.copyOf(newOrigin))
            assertNull(store.copyOf(removeOrigin))
            origins.filter { it != removeOrigin }.forEach { assertNotNull(store.copyOf(it)) }
            assertEquals("added", store.copyOf(newOrigin)!!.file.readText())
            assertEquals(250, store.provider.list(StorageLocation(OFFLINE_SOURCE)).size)
        } finally {
            scope.cancel()
        }
    }

    @Test fun defaultOfflineStoreStillLoadsSynchronously() = runBlocking {
        val root = temp.newFolder("offline-sync")
        val origins = seedOffline(root, 30)
        val store = OfflineStore(root)
        assertEquals(30, store.kept.value.size)
        assertNotNull(store.copyOf(origins.first()))
        // Calling loadAsync afterwards is a no-op because the synchronous load already happened.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            store.loadAsync(scope)
            store.ensureLoaded()
            assertEquals(30, store.kept.value.size)
        } finally {
            scope.cancel()
        }
    }

    @Test fun vaultWithWipeScopeRemovesOpenRootImmediatelyAndCleansTombstone() = runBlocking {
        val base = temp.newFolder("vault-base")
        val openRoot = File(base, "vault-open")
        val root = File(base, "vault")
        val guard = NoopGuard()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            seedOpenRoot(openRoot, 100)
            val vault = Vault(root, openRoot, guard, wipeScope = scope)
            assertFalse("init must remove openRoot before returning", openRoot.exists())
            waitUntil { tombstones(base, openRoot.name).isEmpty() }
            assertTrue(base.listFiles().orEmpty().none { it.name.startsWith("${openRoot.name}-wipe-") })

            vault.unlock()
            val source = object : StorageProvider {
                override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
                override suspend fun stat(location: StorageLocation) =
                    FileEntry(location, "secret.txt", false, 6, 1000L)
                override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
                override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?) =
                    ReadHandle(ByteArrayInputStream("secret".toByteArray(), offset.toInt(), 6 - offset.toInt()), 6 - offset)
            }
            val item = vault.add(source, source.stat(StorageLocation(LOCAL_SOURCE, "secret.txt")))
            val opened = vault.open(item)
            assertTrue(opened.isFile)
            assertEquals("secret", opened.readText())

            seedOpenRoot(openRoot, 100)
            vault.lock()
            assertFalse("lock must remove openRoot before returning", openRoot.exists())
            assertFalse(opened.exists())
            assertNull(vault.items.value)
            waitUntil { tombstones(base, openRoot.name).isEmpty() }
        } finally {
            scope.cancel()
        }
    }

    @Test fun immediateUnlockAndOpenAfterAsyncLockUsesFreshOpenRoot() = runBlocking {
        val base = temp.newFolder("vault-relock-base")
        val openRoot = File(base, "vault-open")
        val root = File(base, "vault")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val vault = Vault(root, openRoot, NoopGuard(), wipeScope = scope)
            vault.unlock()
            val source = object : StorageProvider {
                override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
                override suspend fun stat(location: StorageLocation) =
                    FileEntry(location, "notes.txt", false, 5, 1000L)
                override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
                override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?) =
                    ReadHandle(ByteArrayInputStream("hello".toByteArray(), offset.toInt(), 5 - offset.toInt()), 5 - offset)
            }
            val item = vault.add(source, source.stat(StorageLocation(LOCAL_SOURCE, "notes.txt")))
            val first = vault.open(item)
            assertEquals("hello", first.readText())

            // Make the old openRoot non-trivial so the background tombstone deletion is still in flight below.
            seedOpenRoot(openRoot, 100)
            vault.lock()
            assertFalse(openRoot.exists())
            assertFalse(first.exists())

            // Unlock and open immediately, without waiting for the background tombstone deletion.
            vault.unlock()
            val second = vault.open(item)
            assertEquals("hello", second.readText())
            assertTrue(second.canonicalPath.startsWith(openRoot.canonicalPath))
            waitUntil { tombstones(base, openRoot.name).isEmpty() }
            assertTrue(second.isFile)
            assertEquals("hello", second.readText())
        } finally {
            scope.cancel()
        }
    }

    @Test fun startupSweepsOrphanedWipeTombstonesOnly() = runBlocking {
        val base = temp.newFolder("vault-orphan-base")
        val openRoot = File(base, "vault-open")
        val root = File(base, "vault")
        val orphan = File(base, "vault-open-wipe-deadbeef").apply { mkdirs() }
        File(orphan, "stale.bin").writeBytes(ByteArray(128) { 1 })
        val unrelated = File(base, "vault-open-keep").apply { mkdirs() }
        File(unrelated, "keep.txt").writeText("keep")
        seedOpenRoot(openRoot, 10)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            Vault(root, openRoot, NoopGuard(), wipeScope = scope)
            assertFalse(openRoot.exists())
            waitUntil { !orphan.exists() }
            waitUntil { tombstones(base, openRoot.name).isEmpty() }
            assertTrue("unrelated sibling must not be touched", File(unrelated, "keep.txt").isFile)
        } finally {
            scope.cancel()
        }
    }
}
