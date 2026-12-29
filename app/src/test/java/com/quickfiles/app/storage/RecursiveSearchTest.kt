package com.quickfiles.app.storage

import com.quickfiles.app.operations.OperationEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class RecursiveSearchTest {

    private class TreeProvider(
        private val tree: Map<String, List<FileEntry>>,
        private val rttMs: Long = 0,
        private val failOn: String? = null,
    ) : StorageProvider {
        val listCalls = AtomicInteger()
        val active = AtomicInteger()
        val maxActive = AtomicInteger()
        val seen = ConcurrentHashMap.newKeySet<String>()

        override suspend fun list(location: StorageLocation): List<FileEntry> {
            listCalls.incrementAndGet()
            seen += location.path
            val now = active.incrementAndGet()
            maxActive.accumulateAndGet(now, ::maxOf)
            try {
                if (rttMs > 0) delay(rttMs)
                if (location.path == failOn) throw StorageException(StorageError.NETWORK, "network down")
                return tree[location.path].orEmpty()
            } finally {
                active.decrementAndGet()
            }
        }

        override suspend fun stat(location: StorageLocation): FileEntry = throw UnsupportedOperationException()
        override suspend fun openRead(location: StorageLocation): ReadHandle = throw UnsupportedOperationException()
    }

    private fun dir(parent: StorageLocation, name: String, link: Boolean = false) =
        FileEntry(parent.child(name), name, isDirectory = true, isLink = link)

    private fun file(parent: StorageLocation, name: String, size: Long = 10, modified: Long = 1_700_000_000_000L) =
        FileEntry(parent.child(name), name, isDirectory = false, size = size, modified = modified)

    /** Exactly the old sequential BFS from ExplorerViewModel.recursiveSearch. */
    private suspend fun sequentialSearch(
        provider: StorageProvider,
        root: StorageLocation,
        showHidden: Boolean,
        matches: (FileEntry) -> Boolean,
        isManagedName: (String) -> Boolean = OperationEngine::isManagedName,
    ): List<FileEntry> {
        val queue = ArrayDeque<StorageLocation>()
        queue.add(root)
        val found = mutableListOf<FileEntry>()
        while (queue.isNotEmpty()) {
            val entries = provider.list(queue.removeFirst()).filterNot { isManagedName(it.name) }
            for (entry in entries) {
                if (matches(entry)) found += entry
                if (entry.isDirectory && !entry.isLink && (showHidden || !entry.name.startsWith('.'))) queue.add(entry.location)
            }
        }
        return found
    }

    private fun mixedTree(): Map<String, List<FileEntry>> {
        val root = StorageLocation("p")
        val tree = HashMap<String, List<FileEntry>>()
        val docs = dir(root, "Docs")
        val hidden = dir(root, ".hidden")
        val link = dir(root, "LinkDir", link = true)
        val managed = dir(root, ".fileexplorer-trash-11111111-1111-1111-1111-111111111111")
        val empty = dir(root, "Empty")
        val targetFile = file(root, "target-root.txt")
        tree[""] = listOf(docs, hidden, link, managed, empty, targetFile, file(root, "other.txt"))
        val nested = dir(docs.location, "Nested")
        val hiddenInside = dir(docs.location, ".secret-inside")
        val linkInside = dir(docs.location, "LinkedNested", link = true)
        val managedFile = file(docs.location, ".fileexplorer-22222222-2222-2222-2222-222222222222")
        tree[docs.location.path] = listOf(
            file(docs.location, "target-doc.txt", size = 500),
            nested,
            hiddenInside,
            linkInside,
            managedFile,
            file(docs.location, "photo.jpg", size = 2_000_000, modified = 1_600_000_000_000L),
        )
        tree[hidden.location.path] = listOf(file(hidden.location, "target-hidden.txt"), dir(hidden.location, "Deep"))
        tree[hidden.location.child("Deep").path] = listOf(file(hidden.location.child("Deep"), "target-deep.txt"))
        // Linked directory has a target file: it must never be listed or matched.
        tree[link.location.path] = listOf(file(link.location, "target-link.txt"))
        tree[linkInside.location.path] = listOf(file(linkInside.location, "target-link-inside.txt"))
        tree[managed.location.path] = listOf(file(managed.location, "target-managed.txt"))
        tree[empty.location.path] = emptyList()
        tree[nested.location.path] = listOf(
            file(nested.location, "target-nested.txt"),
            file(nested.location, "movie.mp4", size = 10_000_000),
        )
        tree[hiddenInside.location.path] = listOf(file(hiddenInside.location, "target-hidden-inside.txt"))
        tree[managedFile.location.path] = emptyList()
        return tree
    }

    @Test fun parityAcrossNestedHiddenManagedAndSymlinks() = runBlocking {
        val tree = mixedTree()
        val root = StorageLocation("p")
        for (showHidden in listOf(false, true)) {
            for (term in listOf("target", "", "TARGET-DOC")) {
                val matches = { entry: FileEntry -> entry.name.contains(term, true) }
                val before = sequentialSearch(TreeProvider(tree), root, showHidden, matches)
                val after = RecursiveSearch.search(TreeProvider(tree), root, showHidden, matches, concurrency = 4)
                assertEquals(
                    "showHidden=$showHidden term='$term'",
                    before.map { it.location.path }.toSet(),
                    after.map { it.location.path }.toSet(),
                )
                assertEquals(before.size, after.size)
            }
        }
    }

    @Test fun symlinkAndHiddenFoldersAreNeverListed() = runBlocking {
        val tree = mixedTree()
        val provider = TreeProvider(tree)
        val result = RecursiveSearch.search(
            provider, StorageLocation("p"), showHidden = false,
            matches = { it.name.contains("target", true) }, concurrency = 4,
        )
        val paths = result.map { it.location.path }.toSet()
        assertTrue("Docs/Nested/target-nested.txt" in paths)
        assertTrue(paths.none { it.startsWith("LinkDir") })
        assertTrue(paths.none { it.contains(".hidden") })
        assertTrue(paths.none { it.contains(".secret-inside") })
        assertTrue(paths.none { it.contains("fileexplorer") })
        assertTrue("" in provider.seen) // root listed
        assertTrue(provider.seen.none { it.startsWith("LinkDir") || it.startsWith("LinkedNested") || it.startsWith("Docs/LinkedNested") })
        assertTrue(provider.seen.none { it.startsWith(".hidden") || it.contains("/.hidden") || it.contains("/.secret-inside") })
    }

    @Test fun hiddenFoldersAreDescendedWhenShowHidden() = runBlocking {
        val tree = mixedTree()
        val provider = TreeProvider(tree)
        val result = RecursiveSearch.search(
            provider, StorageLocation("p"), showHidden = true,
            matches = { it.name.contains("target", true) }, concurrency = 4,
        )
        val paths = result.map { it.location.path }.toSet()
        assertTrue(".hidden/target-hidden.txt" in paths)
        assertTrue(".hidden/Deep/target-deep.txt" in paths)
        assertTrue("Docs/.secret-inside/target-hidden-inside.txt" in paths)
        // Links stay off-limits even with hidden shown.
        assertTrue(paths.none { it.startsWith("LinkDir") || it.contains("LinkedNested") })
    }

    @Test fun filtersAndNameTermsMatchSequential() = runBlocking {
        val tree = mixedTree()
        val root = StorageLocation("p")
        val now = 1_700_000_000_000L
        val matches = { entry: FileEntry ->
            entry.name.contains(".txt", true) && (entry.isDirectory || (entry.size ?: 0) < 1_000 || entry.modified == now)
        }
        val before = sequentialSearch(TreeProvider(tree), root, showHidden = true, matches = matches)
        val after = RecursiveSearch.search(TreeProvider(tree), root, showHidden = true, matches = matches, concurrency = 3)
        assertEquals(before.map { it.location.path }.toSet(), after.map { it.location.path }.toSet())
        assertTrue(after.any { it.name == "target-root.txt" })
        assertTrue(after.any { it.name == "target-doc.txt" })
        assertTrue(after.any { it.name == "photo.jpg" } == false)
    }

    @Test fun singleFolderRootAndEmptyFolder() = runBlocking {
        val root = StorageLocation("p")
        val single = mapOf("" to listOf(dir(root, "Only"), dir(root, "Only2")))
        val provider = TreeProvider(single)
        val result = RecursiveSearch.search(provider, root, showHidden = false, matches = { true }, concurrency = 4)
        assertEquals(setOf("Only", "Only2"), result.map { it.location.path }.toSet())

        val emptyTree = mapOf("" to emptyList<FileEntry>())
        val emptyResult = RecursiveSearch.search(TreeProvider(emptyTree), root, showHidden = false, matches = { true }, concurrency = 4)
        assertTrue(emptyResult.isEmpty())

        val oneFolder = mapOf("" to listOf(dir(root, "Only")), "Only" to listOf(file(root.child("Only"), "target.txt")))
        val oneResult = RecursiveSearch.search(TreeProvider(oneFolder), root, showHidden = false, matches = { it.name == "target.txt" }, concurrency = 4)
        assertEquals(listOf("Only/target.txt"), oneResult.map { it.location.path })
    }

    @Test fun concurrencyCapIsStrictlyRespectedAcross500Folders() = runBlocking {
        val root = StorageLocation("p")
        val tree = HashMap<String, List<FileEntry>>()
        val rootEntries = ArrayList<FileEntry>()
        val topCount = 10
        val subCount = 50 // 10 + 500 = 510 folders
        val topLocations = (0 until topCount).map { dir(root, "T$it") }
        rootEntries += topLocations
        tree[""] = rootEntries
        for (top in topLocations) {
            val subs = ArrayList<FileEntry>()
            repeat(subCount) { s ->
                val sub = dir(top.location, "S$s")
                subs += sub
                tree[sub.location.path] = listOf(file(sub.location, "target-$s.txt"))
            }
            tree[top.location.path] = subs
        }
        for (cap in listOf(1, 4, 6)) {
            val provider = TreeProvider(tree, rttMs = 5)
            val result = RecursiveSearch.search(provider, root, showHidden = false, matches = { it.name.startsWith("target") }, concurrency = cap)
            assertEquals(topCount * subCount, result.size)
            assertTrue("cap=$cap maxActive=${provider.maxActive.get()}", provider.maxActive.get() <= cap)
            assertTrue("cap=$cap must actually parallelize", cap == 1 || provider.maxActive.get() > 1)
        }
    }

    @Test fun cancellationStopsWorkersPromptlyWithoutLeaks() = runBlocking {
        val root = StorageLocation("p")
        val tree = HashMap<String, List<FileEntry>>()
        val folders = (0 until 100).map { dir(root, "F$it") }
        tree[""] = folders
        folders.forEach { f -> tree[f.location.path] = listOf(file(f.location, "target.txt")) }
        val provider = TreeProvider(tree, rttMs = 50)
        val job = launch(Dispatchers.Default) {
            RecursiveSearch.search(provider, root, showHidden = false, matches = { true }, concurrency = 4)
        }
        delay(120)
        withTimeout(2_000) { job.cancelAndJoin() }
        delay(150)
        assertTrue(job.isCancelled)
        assertEquals(0, provider.active.get())
        assertTrue(provider.listCalls.get() < 100)
    }

    @Test fun providerErrorMidTreeCancelsSiblingsAndPropagates() = runBlocking {
        val root = StorageLocation("p")
        val tree = HashMap<String, List<FileEntry>>()
        val top = dir(root, "Top")
        tree[""] = listOf(top)
        val subs = (0 until 60).map { dir(top.location, "S$it") }
        tree[top.location.path] = subs
        subs.forEach { sub -> tree[sub.location.path] = listOf(file(sub.location, "target.txt")) }
        val failing = subs[42].location.path
        val provider = TreeProvider(tree, rttMs = 20, failOn = failing)
        try {
            withTimeout(3_000) {
                RecursiveSearch.search(provider, root, showHidden = false, matches = { true }, concurrency = 4)
            }
            fail("expected StorageException")
        } catch (e: StorageException) {
            assertEquals(StorageError.NETWORK, e.kind)
        }
        delay(150)
        assertEquals(0, provider.active.get())
        assertTrue(provider.listCalls.get() < 61)
    }

    @Test fun progressSnapshotsAreMonotonicAndFinal() = runBlocking {
        val root = StorageLocation("p")
        val tree = HashMap<String, List<FileEntry>>()
        val folders = (0 until 30).map { dir(root, "F$it") }
        tree[""] = folders
        folders.forEach { f -> tree[f.location.path] = listOf(file(f.location, "target.txt")) }
        val snapshots = ArrayList<List<String>>()
        val provider = TreeProvider(tree, rttMs = 5)
        val result = RecursiveSearch.search(
            provider, root, showHidden = false,
            matches = { it.name == "target.txt" }, concurrency = 4,
            publishIntervalNs = 1_000_000L,
        ) { snapshot -> snapshots += snapshot.map { it.location.path } }
        assertTrue(snapshots.isNotEmpty())
        for (i in 1 until snapshots.size) assertTrue(snapshots[i].size >= snapshots[i - 1].size)
        assertEquals(result.map { it.location.path }.toSet(), snapshots.last().toSet())
        assertEquals(30, result.size)
    }

    @Test fun defaultConcurrencyIsSafePerProvider() {
        val local = LocalStorageProvider(java.io.File(".")) { false }
        assertEquals(4, RecursiveSearch.defaultConcurrency("phone", local))

        val webdav = WebDavProvider("w", "https://example.com/dav", "user", "pass")
        assertEquals(6, RecursiveSearch.defaultConcurrency("w", webdav))

        val smb = SmbProvider("s", "smb://example.com/share", "user", "pass")
        assertEquals(4, RecursiveSearch.defaultConcurrency("s", smb))

        val hostKeys = object : HostKeys {
            override suspend fun known(host: String): String? = null
            override suspend fun trust(host: String, key: String) = Unit
        }
        val sftp = SftpProvider("f", "sftp://example.com/", "user", "pass", hostKeys)
        assertEquals(4, RecursiveSearch.defaultConcurrency("f", sftp))
    }
}
