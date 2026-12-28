package com.quickfiles.app.ui

import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.StorageLocation
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host benchmark for image neighbour lookup in a large photo folder.
 * Measures real wall-clock ms and thread-allocated bytes for 50 consecutive photo swipes
 * with the per-swipe scan used before the gallery index and with the cached index after it.
 */
class ImageGalleryIndexBenchmarkTest {
    // Android unit tests compile against android.jar, so the JDK management API is reached by reflection.
    private val allocationBean: Any? = runCatching {
        Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
    }.getOrNull()

    private fun allocatedBytes(): Long {
        val bean = allocationBean ?: return -1L
        return runCatching {
            val api = Class.forName("com.sun.management.ThreadMXBean")
            if (api.getMethod("isThreadAllocatedMemorySupported").invoke(bean) != true) return -1L
            if (api.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) != true) {
                api.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType).invoke(bean, true)
            }
            api.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType).invoke(bean, Thread.currentThread().id) as Long
        }.getOrDefault(-1L)
    }

    private data class Measurement(val wallMs: Double, val allocatedBytes: Long)

    private fun measure(block: () -> Int): Measurement {
        val beforeBytes = allocatedBytes()
        val start = System.nanoTime()
        val checksum = block()
        val elapsed = System.nanoTime() - start
        val afterBytes = allocatedBytes()
        // Keep the result live so JIT cannot drop the work.
        assertTrue(checksum != Int.MIN_VALUE)
        return Measurement(elapsed / 1_000_000.0, if (beforeBytes < 0) -1L else afterBytes - beforeBytes)
    }

    private fun folder(count: Int): List<FileEntry> {
        val extensions = listOf("jpg", "jpg", "jpg", "png", "heic", "mp4", "jpg", "txt")
        return List(count) { i ->
            val isDirectory = i % 53 == 0
            val extension = extensions[i % extensions.size]
            val name = if (isDirectory) "Album_${i / 53}" else "IMG_${i.toString().padStart(6, '0')}.$extension"
            FileEntry(StorageLocation("phone", "DCIM/Camera/$name"), name, isDirectory = isDirectory)
        }
    }

    /** 50 swipes starting at a middle image, with the exact scans ExplorerViewModel.open() and ImageViewer run today. */
    private fun swipeBefore(entries: List<FileEntry>, targets: List<FileEntry>): Int {
        var checksum = 0
        var lastViewedImageId: String? = null
        for (target in targets) {
            // ExplorerViewModel.open()
            val images = entries.filter { it.isImage }
            val position = images.indexOfFirst { it.id == target.id }
            val previous = images.getOrNull(position - 1)
            val next = if (position >= 0) images.getOrNull(position + 1) else null
            checksum += position + (previous?.id?.length ?: 0) + (next?.id?.length ?: 0)

            // ImageViewer ThumbnailStrip: remembered image list, rescanned by indexOfFirst on each composition.
            checksum += images.indexOfFirst { it.id == target.id }

            // ImageViewer enterFrom: rebuilt and scanned twice on every swipe.
            val stripImages = entries.filter { it.isImage }
            val from = stripImages.indexOfFirst { it.id == lastViewedImageId }
            val to = stripImages.indexOfFirst { it.id == target.id }
            if (from >= 0 && to >= 0 && from != to) checksum += if (to > from) 1 else -1
            lastViewedImageId = target.id
        }
        return checksum
    }

    /** 50 swipes with the cached gallery: one identity-checked lookup, O(1) position and neighbours. */
    private fun swipeAfter(
        entries: List<FileEntry>,
        targets: List<FileEntry>,
        cache: ImageGalleryIndex.Cache,
        stripGallery: ImageGalleryIndex,
    ): Int {
        var checksum = 0
        var lastViewedImageId: String? = null
        for (target in targets) {
            // ExplorerViewModel.open()
            val gallery = cache.of(entries)
            val position = gallery.indexOf(target.id)
            val (previous, next) = gallery.neighbors(target.id)
            checksum += position + (previous?.id?.length ?: 0) + (next?.id?.length ?: 0)

            // ImageViewer ThumbnailStrip
            checksum += stripGallery.indexOf(target.id)

            // ImageViewer enterFrom
            val from = gallery.indexOf(lastViewedImageId)
            val to = gallery.indexOf(target.id)
            if (from >= 0 && to >= 0 && from != to) checksum += if (to > from) 1 else -1
            lastViewedImageId = target.id
        }
        return checksum
    }

    private fun report(label: String, runs: List<Measurement>) {
        val bestWall = runs.minOf { it.wallMs }
        val bestBytes = runs.minOf { it.allocatedBytes }.takeIf { it >= 0 } ?: runs.first().allocatedBytes
        println("BENCH $label wallMs=${"%.2f".format(bestWall)} allocatedBytes=$bestBytes runs=${runs.joinToString { "%.2fms/${it.allocatedBytes}B".format(it.wallMs) }}")
    }

    @Test fun benchmarkBefore() {
        for ((count, reps) in listOf(10_000 to 3, 50_000 to 2)) {
            val entries = folder(count)
            val images = entries.filter { it.isImage }
            val startIndex = images.size / 2
            val targets = (0 until 50).map { images[(startIndex + it) % images.size] }

            // Warm up JIT on a smaller slice of the same code path.
            swipeBefore(entries.take(2_000), listOf(entries[100], entries[200]))
            val runs = List(reps) { measure { swipeBefore(entries, targets) } }
            report("before-$count", runs)
        }
    }

    @Test fun benchmarkAfter() {
        for ((count, reps) in listOf(10_000 to 3, 50_000 to 2)) {
            val entries = folder(count)
            val images = entries.filter { it.isImage }
            val startIndex = images.size / 2
            val targets = (0 until 50).map { images[(startIndex + it) % images.size] }

            // Cold cost: one index build for the ViewModel cache plus one for the remembered strip, then 50 swipes.
            val coldRuns = List(reps) { measure {
                val cache = ImageGalleryIndex.Cache()
                val stripGallery = ImageGalleryIndex.from(entries)
                swipeAfter(entries, targets, cache, stripGallery)
            } }
            report("after-$count-cold", coldRuns)

            // Steady state: the folder's list identity is unchanged, so all 50 swipes reuse both galleries.
            val cache = ImageGalleryIndex.Cache()
            val stripGallery = ImageGalleryIndex.from(entries)
            cache.of(entries)
            val warmRuns = List(reps) { measure { swipeAfter(entries, targets, cache, stripGallery) } }
            report("after-$count", warmRuns)
        }
    }
}
