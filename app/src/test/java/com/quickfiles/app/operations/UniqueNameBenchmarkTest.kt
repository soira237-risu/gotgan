package com.quickfiles.app.operations

import com.quickfiles.app.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Host benchmark for [OperationEngine.uniqueName]: counts remote stat/find and list calls and injects 5 ms RTT.
 * Run with `./gradlew :app:testDebugUnitTest --tests '*UniqueNameBenchmarkTest' -i` to see the BENCH lines.
 */
class UniqueNameBenchmarkTest {
    private class CountingRemoteStorage(private val id: String, val latencyMs: Long) : WritableStorageProvider {
        data class Node(val bytes: ByteArray? = null, val version: Long)
        val nodes = linkedMapOf("" to Node(version = 0))
        private var version = 0L
        var statCalls = 0
        var listCalls = 0
        override val capabilities = StorageCapabilities(true, true, true)
        fun file(path: String, text: String) { nodes[path] = Node(text.toByteArray(), ++version) }
        fun folder(path: String) { nodes[path] = Node(version = ++version) }
        private fun loc(path: String) = StorageLocation(id, path)
        // Busy wait for an accurate sub-tick round trip on Windows (Thread.sleep/delay quantize to ~15.6 ms).
        private suspend fun rtt() {
            if (latencyMs <= 0) return
            val deadline = System.nanoTime() + latencyMs * 1_000_000
            while (System.nanoTime() < deadline) Thread.onSpinWait()
        }
        private fun entry(path: String): FileEntry {
            val node = nodes.getValue(path)
            return FileEntry(loc(path), path.substringAfterLast('/'), node.bytes == null, node.bytes?.size?.toLong(), node.version, "\"${node.version}\"")
        }
        override suspend fun stat(location: StorageLocation): FileEntry {
            statCalls++; rtt()
            if (location.path !in nodes) throw StorageException(StorageError.NOT_FOUND, "missing")
            return entry(location.path)
        }
        override suspend fun list(location: StorageLocation): List<FileEntry> {
            listCalls++; rtt()
            if (location.path !in nodes) throw StorageException(StorageError.NOT_FOUND, "missing")
            return nodes.keys.filter { it.isNotEmpty() && loc(it).parent() == location }.map { entry(it) }
        }
        override suspend fun openRead(location: StorageLocation): ReadHandle {
            val bytes = nodes[location.path]?.bytes ?: throw StorageException(StorageError.READ, "not a file")
            return ReadHandle(ByteArrayInputStream(bytes), bytes.size.toLong())
        }
        override suspend fun createDirectory(location: StorageLocation) {
            if (location.path in nodes) throw StorageException(StorageError.CONFLICT, "exists")
            folder(location.path)
        }
        override suspend fun put(location: StorageLocation, length: Long?, input: () -> InputStream, expected: Revision?, createOnly: Boolean, progress: (Long) -> Unit) {
            if (createOnly && location.path in nodes) throw StorageException(StorageError.CONFLICT, "exists")
            val bytes = input().use { it.readBytes() }
            nodes[location.path] = Node(bytes, ++version)
            progress(bytes.size.toLong())
        }
        override suspend fun move(source: StorageLocation, destination: StorageLocation, expected: Revision?) {
            if (expected != null && !expected.matches(entry(source.path).revision)) throw StorageException(StorageError.CONFLICT, "changed")
            if (destination.path in nodes) throw StorageException(StorageError.CONFLICT, "exists")
            val moving = nodes.filterKeys { it == source.path || it.startsWith(source.path + "/") }
            moving.forEach { (p, n) -> nodes.remove(p); nodes[destination.path + p.removePrefix(source.path)] = n }
        }
        override suspend fun delete(location: StorageLocation, expected: Revision?) {
            if (expected != null && !expected.matches(entry(location.path).revision)) throw StorageException(StorageError.CONFLICT, "changed")
            check(nodes.keys.none { it.startsWith(location.path + "/") })
            nodes.remove(location.path)
        }
    }

    @Test fun scenarioASingleDuplicateInto200Existing() = runBlocking {
        for (rtt in listOf(0L, 5L)) {
            val nas = CountingRemoteStorage("nas", rtt)
            nas.folder("out")
            nas.file("out/photo.jpg", "original")
            for (i in 1..200) nas.file("out/photo ($i).jpg", "dup $i")
            nas.statCalls = 0; nas.listCalls = 0
            val start = System.nanoTime()
            val result = OperationEngine.uniqueName(nas, StorageLocation("nas", "out/photo.jpg"))
            val ms = (System.nanoTime() - start) / 1_000_000.0
            assertEquals(StorageLocation("nas", "out/photo (201).jpg"), result)
            println("BENCH ScenarioA rtt=${rtt}ms stat=${nas.statCalls} list=${nas.listCalls} total=${nas.statCalls + nas.listCalls} ms=${"%.1f".format(ms)}")
        }
    }

    @Test fun scenarioBBatch100DuplicateRenamesThroughOperationEngine() = runBlocking {
        for (rtt in listOf(0L, 5L)) {
            val phone = CountingRemoteStorage("phone", 0)
            val nas = CountingRemoteStorage("nas", rtt)
            phone.file("report.txt", "same content")
            nas.folder("out")
            val journal = FakeJournal()
            val engine = OperationEngine(journal, { if (it == "phone") phone else nas }, recordError = { _, _, _ -> })
            val tasks = (1..100).map {
                engine.enqueue("COPY", listOf(StorageLocation("phone", "report.txt")), StorageLocation("nas", "out"), ConflictPolicy.RENAME)
            }
            nas.statCalls = 0; nas.listCalls = 0
            val start = System.nanoTime()
            engine.drain()
            val ms = (System.nanoTime() - start) / 1_000_000.0
            tasks.forEach { assertEquals("COMPLETE", journal.task(it)!!.state) }
            val copied = nas.nodes.keys.filter { it.startsWith("out/report") }
            assertEquals(100, copied.size)
            assertEquals("same content", nas.nodes.getValue("out/report (99).txt").bytes!!.toString(Charsets.UTF_8))
            assertFalse(nas.nodes.keys.any { it.endsWith(".part") })
            println("BENCH ScenarioB rtt=${rtt}ms stat=${nas.statCalls} list=${nas.listCalls} total=${nas.statCalls + nas.listCalls} ms=${"%.1f".format(ms)}")
        }
    }
}
