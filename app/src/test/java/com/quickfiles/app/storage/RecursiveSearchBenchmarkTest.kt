package com.quickfiles.app.storage

import com.quickfiles.app.operations.OperationEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Measures the old sequential recursive search against the bounded concurrent traversal.
 * "BEFORE" mirrors the previous ExplorerViewModel.recursiveSearch BFS exactly.
 */
class RecursiveSearchBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()

    /** In-memory remote tree where every list() costs a fixed RTT and concurrency is observable. */
    private class DelayedProvider(
        private val rttMs: Long,
        private val tree: Map<String, List<FileEntry>>,
    ) : StorageProvider {
        val listCalls = AtomicInteger()
        val active = AtomicInteger()
        val maxActive = AtomicInteger()

        override suspend fun list(location: StorageLocation): List<FileEntry> {
            listCalls.incrementAndGet()
            val now = active.incrementAndGet()
            maxActive.accumulateAndGet(now, ::maxOf)
            try {
                delay(rttMs)
                return tree[location.path].orEmpty()
            } finally {
                active.decrementAndGet()
            }
        }

        override suspend fun stat(location: StorageLocation): FileEntry = throw UnsupportedOperationException()
        override suspend fun openRead(location: StorageLocation): ReadHandle = throw UnsupportedOperationException()
    }

    private fun buildTree(topFolders: Int, subFolders: Int, filesPerFolder: Int): Map<String, List<FileEntry>> {
        val tree = HashMap<String, List<FileEntry>>()
        val root = ArrayList<FileEntry>()
        fun dir(parent: StorageLocation, name: String) = FileEntry(parent.child(name), name, isDirectory = true)
        fun file(parent: StorageLocation, name: String, size: Long) = FileEntry(parent.child(name), name, isDirectory = false, size = size, modified = 1_700_000_000_000L)
        val rootLocation = StorageLocation("remote")
        repeat(topFolders) { t ->
            val topName = "Top$t"
            val top = dir(rootLocation, topName)
            root += top
            val topChildren = ArrayList<FileEntry>()
            repeat(subFolders) { s ->
                val subName = "Sub$t-$s"
                val sub = dir(top.location, subName)
                topChildren += sub
                val leaves = ArrayList<FileEntry>()
                repeat(filesPerFolder) { f ->
                    val name = if (t == 0 && s == 0 && f == 0) "report-target.txt" else "file-$t-$s-$f.dat"
                    leaves += file(sub.location, name, 100L + f)
                }
                tree[sub.location.path] = leaves
            }
            tree[top.location.path] = topChildren
        }
        tree[rootLocation.path] = root
        return tree
    }

    /** Exactly the old sequential BFS from ExplorerViewModel.recursiveSearch (without UI publishing). */
    private suspend fun sequentialSearch(
        provider: StorageProvider,
        root: StorageLocation,
        showHidden: Boolean,
        matches: (FileEntry) -> Boolean,
    ): List<FileEntry> {
        val queue = ArrayDeque<StorageLocation>()
        queue.add(root)
        val found = mutableListOf<FileEntry>()
        while (queue.isNotEmpty()) {
            val entries = provider.list(queue.removeFirst()).filterNot { OperationEngine.isManagedName(it.name) }
            for (entry in entries) {
                if (matches(entry)) found += entry
                if (entry.isDirectory && !entry.isLink && (showHidden || !entry.name.startsWith('.'))) queue.add(entry.location)
            }
        }
        return found
    }

    private fun report(label: String, wallMs: Long, calls: Int, maxActive: Int, results: Int) {
        println("BENCH $label wallMs=$wallMs listCalls=$calls maxConcurrent=$maxActive results=$results")
    }

    @Test fun beforeBaselineScenarioA() = runBlocking {
        val tree = buildTree(topFolders = 30, subFolders = 10, filesPerFolder = 10) // 300 folders, 3000 files
        val provider = DelayedProvider(rttMs = 10, tree = tree)
        val root = StorageLocation("remote")
        val matches = { entry: FileEntry -> entry.name.contains("target", ignoreCase = true) }
        val start = System.nanoTime()
        val result = sequentialSearch(provider, root, showHidden = false, matches = matches)
        val wallMs = (System.nanoTime() - start) / 1_000_000
        report("BEFORE ScenarioA", wallMs, provider.listCalls.get(), provider.maxActive.get(), result.size)
        assertEquals(1, result.size)
        assertEquals(331, provider.listCalls.get())
    }

    @Test fun beforeBaselineScenarioB() = runBlocking {
        val tree = buildTree(topFolders = 60, subFolders = 10, filesPerFolder = 10) // 600 folders, 6000 files
        val provider = DelayedProvider(rttMs = 10, tree = tree)
        val root = StorageLocation("remote")
        val matches = { entry: FileEntry -> entry.name.contains("target", ignoreCase = true) }
        val start = System.nanoTime()
        val result = sequentialSearch(provider, root, showHidden = false, matches = matches)
        val wallMs = (System.nanoTime() - start) / 1_000_000
        report("BEFORE ScenarioB", wallMs, provider.listCalls.get(), provider.maxActive.get(), result.size)
        assertEquals(1, result.size)
        assertEquals(661, provider.listCalls.get())
    }

    @Test fun beforeBaselineScenarioC() = runBlocking {
        val rootDir = temp.newFolder("local-bench")
        // 200 folders, 2000 files
        repeat(20) { top ->
            repeat(10) { sub ->
                val dir = File(rootDir, "Top$top/Sub$top-$sub")
                dir.mkdirs()
                repeat(10) { f ->
                    val name = if (top == 0 && sub == 0 && f == 0) "report-target.txt" else "file-$top-$sub-$f.dat"
                    File(dir, name).writeText("x")
                }
            }
        }
        val provider = LocalStorageProvider(rootDir) { true }
        val root = StorageLocation(LOCAL_SOURCE)
        val matches = { entry: FileEntry -> entry.name.contains("target", ignoreCase = true) }
        val start = System.nanoTime()
        val result = sequentialSearch(provider, root, showHidden = false, matches = matches)
        val wallMs = (System.nanoTime() - start) / 1_000_000
        report("BEFORE ScenarioC", wallMs, 0, 1, result.size)
        assertEquals(1, result.size)
    }

    @Test fun afterScenarioAWebDavConcurrency6() = runBlocking {
        val tree = buildTree(topFolders = 30, subFolders = 10, filesPerFolder = 10)
        val provider = DelayedProvider(rttMs = 10, tree = tree)
        val root = StorageLocation("remote")
        val matches = { entry: FileEntry -> entry.name.contains("target", ignoreCase = true) }
        val start = System.nanoTime()
        val result = RecursiveSearch.search(provider, root, showHidden = false, matches = matches, concurrency = 6)
        val wallMs = (System.nanoTime() - start) / 1_000_000
        report("AFTER ScenarioA(c=6)", wallMs, provider.listCalls.get(), provider.maxActive.get(), result.size)
        assertEquals(1, result.size)
        assertEquals(331, provider.listCalls.get())
        assert(provider.maxActive.get() <= 6)
    }

    @Test fun afterScenarioANasConcurrency4() = runBlocking {
        val tree = buildTree(topFolders = 30, subFolders = 10, filesPerFolder = 10)
        val provider = DelayedProvider(rttMs = 10, tree = tree)
        val root = StorageLocation("remote")
        val matches = { entry: FileEntry -> entry.name.contains("target", ignoreCase = true) }
        val start = System.nanoTime()
        val result = RecursiveSearch.search(provider, root, showHidden = false, matches = matches, concurrency = 4)
        val wallMs = (System.nanoTime() - start) / 1_000_000
        report("AFTER ScenarioA(c=4)", wallMs, provider.listCalls.get(), provider.maxActive.get(), result.size)
        assertEquals(1, result.size)
        assertEquals(331, provider.listCalls.get())
        assert(provider.maxActive.get() <= 4)
    }

    @Test fun afterScenarioBWebDavConcurrency6() = runBlocking {
        val tree = buildTree(topFolders = 60, subFolders = 10, filesPerFolder = 10)
        val provider = DelayedProvider(rttMs = 10, tree = tree)
        val root = StorageLocation("remote")
        val matches = { entry: FileEntry -> entry.name.contains("target", ignoreCase = true) }
        val start = System.nanoTime()
        val result = RecursiveSearch.search(provider, root, showHidden = false, matches = matches, concurrency = 6)
        val wallMs = (System.nanoTime() - start) / 1_000_000
        report("AFTER ScenarioB(c=6)", wallMs, provider.listCalls.get(), provider.maxActive.get(), result.size)
        assertEquals(1, result.size)
        assertEquals(661, provider.listCalls.get())
        assert(provider.maxActive.get() <= 6)
    }

    @Test fun afterScenarioBWebDavConcurrency4() = runBlocking {
        val tree = buildTree(topFolders = 60, subFolders = 10, filesPerFolder = 10)
        val provider = DelayedProvider(rttMs = 10, tree = tree)
        val root = StorageLocation("remote")
        val matches = { entry: FileEntry -> entry.name.contains("target", ignoreCase = true) }
        val start = System.nanoTime()
        val result = RecursiveSearch.search(provider, root, showHidden = false, matches = matches, concurrency = 4)
        val wallMs = (System.nanoTime() - start) / 1_000_000
        report("AFTER ScenarioB(c=4)", wallMs, provider.listCalls.get(), provider.maxActive.get(), result.size)
        assertEquals(1, result.size)
        assertEquals(661, provider.listCalls.get())
        assert(provider.maxActive.get() <= 4)
    }

    @Test fun afterScenarioCLocal() = runBlocking {
        val rootDir = temp.newFolder("local-bench-after")
        repeat(20) { top ->
            repeat(10) { sub ->
                val dir = File(rootDir, "Top$top/Sub$top-$sub")
                dir.mkdirs()
                repeat(10) { f ->
                    val name = if (top == 0 && sub == 0 && f == 0) "report-target.txt" else "file-$top-$sub-$f.dat"
                    File(dir, name).writeText("x")
                }
            }
        }
        val provider = LocalStorageProvider(rootDir) { true }
        val root = StorageLocation(LOCAL_SOURCE)
        val matches = { entry: FileEntry -> entry.name.contains("target", ignoreCase = true) }
        val start = System.nanoTime()
        val result = RecursiveSearch.search(provider, root, showHidden = false, matches = matches)
        val wallMs = (System.nanoTime() - start) / 1_000_000
        val baseline = sequentialSearch(provider, root, showHidden = false, matches = matches)
        report("AFTER ScenarioC(default=4)", wallMs, 0, 4, result.size)
        assertEquals(baseline.map { it.location.path }.toSet(), result.map { it.location.path }.toSet())
        assertEquals(1, result.size)
    }
}
