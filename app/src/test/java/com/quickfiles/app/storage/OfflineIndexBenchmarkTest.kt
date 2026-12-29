package com.quickfiles.app.storage

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile

/**
 * Host benchmark for the offline index. It prints measured timings with a "BENCH" prefix; tests only assert
 * correctness of every measured operation (never wall-clock timing, so shared CI machines stay reliable).
 */
class OfflineIndexBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()

    private data class Seeded(
        val store: OfflineStore,
        val originByOffline: Map<StorageLocation, StorageLocation>,
        val offlineLocations: List<StorageLocation>,
        val tailLocation: StorageLocation,
        val tailOrigin: StorageLocation,
    )

    private fun seed(name: String, count: Int, size: Long = 256): Seeded {
        val root = temp.newFolder(name)
        val pairs = ArrayList<Pair<StorageLocation, StorageLocation>>(count)
        for (i in 0 until count) {
            val origin = StorageLocation("nas", "bench/file_$i.bin")
            val fileName = "file_$i.bin"
            val folder = File(root, OfflineStore.id(origin)).apply { mkdirs() }
            RandomAccessFile(File(folder, fileName), "rw").use { it.setLength(size) }
            File(folder, ".origin").writeText(JSONObject()
                .put("source", origin.sourceId).put("path", origin.path)
                .put("size", size).put("modified", 1_700_000_000_000L + i)
                .put("etag", JSONObject.NULL).put("saved", 1_700_000_000_000L + i)
                .toString())
            pairs += StorageLocation(OFFLINE_SOURCE, "${OfflineStore.id(origin)}/$fileName") to origin
        }
        val store = OfflineStore(root)
        // The map order follows the directory listing, so pick the last kept key as the worst-case tail.
        val tailOrigin = store.kept.value.getValue(store.kept.value.keys.last()).origin
        val tailLocation = pairs.first { it.second == tailOrigin }.first
        return Seeded(store, pairs.toMap(), pairs.map { it.first }, tailLocation, tailOrigin)
    }

    private fun ms(nanos: Long) = if (nanos < 1_000_000) "%.1f us".format(nanos / 1_000.0) else "%.1f ms".format(nanos / 1_000_000.0)

    private fun benchLookup(seeded: Seeded, count: Int) {
        // Warm up JIT without touching the timed loops.
        repeat(minOf(16, count)) { if (seeded.store.byLocation(seeded.offlineLocations[it]) == null) error("warmup miss") }

        val startAll = System.nanoTime()
        var hits = 0
        for ((index, location) in seeded.offlineLocations.withIndex()) {
            if (seeded.store.byLocation(location)?.origin == seeded.originByOffline.getValue(location)) hits++
        }
        val allNanos = System.nanoTime() - startAll
        assertEquals(count, hits)

        val tailRepeats = 1_000
        val startTail = System.nanoTime()
        var tailHits = 0
        repeat(tailRepeats) { if (seeded.store.byLocation(seeded.tailLocation)?.origin == seeded.tailOrigin) tailHits++ }
        val tailNanos = System.nanoTime() - startTail
        assertEquals(tailRepeats, tailHits)

        val statStart = System.nanoTime()
        var statHits = 0
        runBlocking {
            for (location in seeded.offlineLocations) {
                if (seeded.store.provider.stat(location).name == seeded.originByOffline.getValue(location).path.substringAfterLast('/')) statHits++
            }
        }
        val statNanos = System.nanoTime() - statStart
        assertEquals(count, statHits)

        val tailStatRepeats = 200
        val tailStatStart = System.nanoTime()
        runBlocking {
            repeat(tailStatRepeats) {
                if (seeded.store.provider.stat(seeded.tailLocation).size == 256L) Unit else error("tail stat miss")
            }
        }
        val tailStatNanos = System.nanoTime() - tailStatStart

        println("BENCH lookup N=$count byLocation:all=${ms(allNanos)} tail1000=${ms(tailNanos)} " +
            "provider.stat:all=${ms(statNanos)} tail200=${ms(tailStatNanos)}")
    }

    private fun benchHomeBytes(seeded: Seeded, count: Int) {
        // 50 recompositions of the storage home total-bytes row.
        repeat(2) { seeded.store.usedBytes() }
        val start = System.nanoTime()
        var total = 0L
        repeat(50) { total += seeded.store.usedBytes() }
        val nanos = System.nanoTime() - start
        assertEquals(count * 256L * 50L, total)

        val startFlow = System.nanoTime()
        var flowTotal = 0L
        repeat(50) { flowTotal += seeded.store.usedBytesFlow.value }
        val flowNanos = System.nanoTime() - startFlow
        assertEquals(count * 256L * 50L, flowTotal)

        val startLegacy = System.nanoTime()
        var legacy = 0L
        repeat(50) { legacy += seeded.store.kept.value.values.sumOf { it.file.length() } }
        val legacyNanos = System.nanoTime() - startLegacy
        assertEquals(count * 256L * 50L, legacy)

        println("BENCH home N=$count 50x usedBytes=${ms(nanos)} 50x flow=${ms(flowNanos)} 50x legacySum=${ms(legacyNanos)}")
    }

    private class MemoryProvider(private val size: Int = 128) : StorageProvider {
        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation) = FileEntry(location, location.path.substringAfterLast('/'), false, size.toLong(), 1L, "\"v1\"")
        override suspend fun openRead(location: StorageLocation) = ReadHandle(ByteArrayInputStream(ByteArray(size)), size.toLong())
    }

    private fun batchEntries(prefix: String, count: Int) = List(count) { i ->
        FileEntry(StorageLocation("nas", "$prefix/item_$i.bin"), "item_$i.bin", false, 128L, 1L, "\"v1\"")
    }

    @Test fun benchmarkLookupAndHomeBytes() {
        for (count in listOf(500, 2_000, 5_000)) {
            val seeded = seed("lookup-$count", count)
            benchLookup(seeded, count)
            benchHomeBytes(seeded, count)
        }
    }

    @Test fun benchmarkBatchKeep() {
        val entries = batchEntries("batch", 500)
        val provider = MemoryProvider()

        val single = seed("batch-keep-single", 500)
        val startSingle = System.nanoTime()
        val keptSingle = runBlocking { entries.map { single.store.keep(provider, it) } }
        val singleNanos = System.nanoTime() - startSingle
        assertEquals(500, keptSingle.size)
        assertEquals(1_000, single.store.kept.value.size)
        assertEquals(500 * 256L + 500 * 128L, single.store.usedBytes())
        println("BENCH batchKeep seeded=500 batch=500 singleLoop=${ms(singleNanos)}")

        val batch = seed("batch-keep-all", 500)
        val startBatch = System.nanoTime()
        val keptBatch = runBlocking { batch.store.keepAll(entries, providerFor = { provider }) }
        val batchNanos = System.nanoTime() - startBatch
        assertEquals(500, keptBatch.size)
        assertEquals(1_000, batch.store.kept.value.size)
        assertEquals(500 * 256L + 500 * 128L, batch.store.usedBytes())
        println("BENCH batchKeep seeded=500 batch=500 keepAll=${ms(batchNanos)}")
    }
}
