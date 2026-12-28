package com.quickfiles.app.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/**
 * Measures the cache-eviction path once the cache is full.
 *
 * Run alone and read the `BENCH` lines from the JUnit XML system-out:
 * `./gradlew :app:testDebugUnitTest --tests '*ContentCacheEvictionBenchmarkTest'`
 */
class ContentCacheEvictionBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()

    /** A cache root that counts how many times the folder itself is listed (one per disk scan). */
    private class CountingFolder(path: String) : File(path) {
        val rootListings = AtomicInteger()
        private val normalizedRoot = File(path).absolutePath
        override fun listFiles(): Array<File>? {
            if (absolutePath == normalizedRoot) rootListings.incrementAndGet()
            return super.listFiles()
        }
    }

    private fun populate(folder: File, n: Int) {
        val base = 1_600_000_000_000L
        for (i in 0 until n) {
            val file = File(folder, "seed-$i.bin")
            file.writeBytes(ByteArray(4096) { i.toByte() })
            check(file.setLastModified(base + i)) { "Could not set seed timestamp" }
        }
    }

    @Test fun fullInsertsAtCapacity() = runBlocking {
        for (n in listOf(2000, 4000)) {
            val root = CountingFolder(temp.newFolder().absolutePath)
            populate(root, n)
            val limit = n * 4096L
            val cache = ContentCache(root) { limit }
            val provider = BenchProvider(ByteArray(4096) { 5 })
            val k = 200
            val start = System.nanoTime()
            repeat(k) { i ->
                cache.full(provider, provider.stat(StorageLocation("bench", "f$i"))).use { lease ->
                    assertTrue(lease.file.exists())
                }
            }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            val scans = root.rootListings.get()
            val onDisk = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            assertTrue("disk usage $onDisk exceeds limit $limit", onDisk <= limit)
            println("BENCH full n=$n k=$k elapsedMs=$elapsedMs rootScans=$scans onDiskBytes=$onDisk")
        }
    }

    @Test fun blockLoadsAtCapacity() = runBlocking {
        for (n in listOf(2000, 4000)) {
            val root = CountingFolder(temp.newFolder().absolutePath)
            populate(root, n)
            val limit = n * 4096L
            val cache = ContentCache(root) { limit }
            val provider = BenchBlockProvider(blocks = 100)
            val k = 100
            val entry = provider.stat(StorageLocation("nas", "big.bin"))
            val start = System.nanoTime()
            cache.channel(provider, entry).use { channel ->
                val buffer = ByteBuffer.allocate(1024 * 1024)
                repeat(k) { i ->
                    channel.position(i * 1024L * 1024L)
                    buffer.clear()
                    assertEquals(1024 * 1024, channel.read(buffer))
                }
            }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            val scans = root.rootListings.get()
            val onDisk = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            assertTrue("disk usage $onDisk exceeds limit $limit", onDisk <= limit)
            println("BENCH block n=$n k=$k elapsedMs=$elapsedMs rootScans=$scans onDiskBytes=$onDisk")
        }
    }

    private class BenchProvider(val bytes: ByteArray) : StorageProvider {
        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation) = FileEntry(location, location.path.substringAfterLast('/'), false, bytes.size.toLong(), 1L, "\"1\"")
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            val from = offset.toInt().coerceAtMost(bytes.size)
            return ReadHandle(ByteArrayInputStream(bytes, from, bytes.size - from), bytes.size - offset.toLong())
        }
    }

    private class BenchBlockProvider(private val blocks: Int, private val block: Int = 1024 * 1024) : StorageProvider {
        private val zeroBlock = ByteArray(block)
        private val total = blocks.toLong() * block
        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation) = FileEntry(location, location.path.substringAfterLast('/'), false, total, 1L, "\"1\"")
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            val length = minOf(block.toLong(), total - offset).toInt()
            return ReadHandle(ByteArrayInputStream(zeroBlock, 0, length), total - offset)
        }
    }
}
