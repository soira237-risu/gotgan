package com.quickfiles.app.storage

import java.io.File

/**
 * Keeps the thumbnail folder under [maximum] bytes, deleting the least recently used files first. A full folder is
 * trimmed to [target], so the listing and sort run once per few MiB of new thumbnails rather than on every one.
 * Kept apart from [MediaThumbnails] so it runs without Android.
 */
internal class ThumbnailPrune(private val dir: File, private val maximum: Long, private val target: Long = maximum - maximum / 4,
    private val modified: (File) -> Long = File::lastModified) {
    /** Running total of the folder, measured from disk only when it first matters or the folder is full; -1 until then. */
    private var total = -1L

    @Synchronized fun added(bytes: Long) {
        if (total < 0) total = dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0 else total += bytes
        if (total > maximum) total = prune()
    }

    /** Deletes the oldest files until the rest total at most [target]; each file's time is read once, not per comparison. */
    private fun prune(): Long {
        val files = dir.listFiles()?.filter { it.isFile }?.map { Triple(it, it.length(), modified(it)) } ?: return -1
        var total = files.sumOf { it.second }
        for ((file, length, _) in files.sortedBy { it.third }) { if (total <= target) break; if (file.delete()) total -= length }
        return total
    }
}
