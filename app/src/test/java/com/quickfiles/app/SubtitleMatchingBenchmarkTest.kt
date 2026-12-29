package com.quickfiles.app

import com.quickfiles.app.playback.playlistFor
import com.quickfiles.app.playback.subtitleFoldersByParent
import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.FileFormats
import com.quickfiles.app.storage.LOCAL_SOURCE
import com.quickfiles.app.storage.StorageLocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host benchmark for the subtitle index built in PlaybackConnection.play().
 * Keeps the pre-optimization inline block as a parity oracle and reports warm timings.
 */
class SubtitleMatchingBenchmarkTest {
    private fun entries(subtitleCount: Int): List<FileEntry> {
        val folder = StorageLocation(LOCAL_SOURCE, "Movies/Season1")
        val subtitles = (0 until subtitleCount).map { i ->
            val name = when (i % 4) {
                0 -> "episode-$i.srt"
                1 -> "episode-$i.vtt"
                2 -> "episode-$i.SRT"
                else -> "episode-$i.txt"
            }
            FileEntry(folder.child(name), name, isDirectory = false, size = 1200L, modified = 1000L + i)
        }
        val media = listOf(
            FileEntry(folder.child("episode-1.mp4"), "episode-1.mp4", isDirectory = false, size = 10_000_000L, modified = 2000L),
            FileEntry(folder.child("episode-2.mkv"), "episode-2.mkv", isDirectory = false, size = 20_000_000L, modified = 2001L),
            FileEntry(folder.child("soundtrack.mp3"), "soundtrack.mp3", isDirectory = false, size = 4_000_000L, modified = 2002L),
        )
        return subtitles + media
    }

    /** Pre-optimization FileFormats.isSubtitle: allocated a fresh set on every call. */
    private fun legacyIsSubtitle(name: String) = FileFormats.extension(name) in setOf("srt", "vtt")

    /** Exact pre-optimization block from PlaybackConnection.play(). */
    private fun legacyIndex(entry: FileEntry, siblings: List<FileEntry>): Map<String, List<FileEntry>> {
        val list = siblings.filter { if (entry.isVideo) it.isVideo else it.isAudio }.ifEmpty { listOf(entry) }
        val subtitleFolders = siblings.filter { !it.isDirectory && legacyIsSubtitle(it.name) }.groupBy { it.location.parent() }
        val subtitles = mutableMapOf<String, List<FileEntry>>()
        list.forEach { item -> subtitles[item.id] = subtitleFolders[item.location.parent()].orEmpty() }
        val retained = list.map { it.id }.toSet()
        subtitles.keys.retainAll(retained)
        return subtitles
    }

    /** Current production path: pure helpers used by PlaybackConnection.play(). */
    private fun productionIndex(entry: FileEntry, siblings: List<FileEntry>): Map<String, List<FileEntry>> {
        val list = playlistFor(entry, siblings)
        val subtitleFolders = subtitleFoldersByParent(siblings)
        val subtitles = mutableMapOf<String, List<FileEntry>>()
        list.forEach { item -> subtitles[item.id] = subtitleFolders[item.location.parent()].orEmpty() }
        val retained = list.map { it.id }.toSet()
        subtitles.keys.retainAll(retained)
        return subtitles
    }

    private fun warmMedianMs(warmups: Int = 5, runs: Int = 15, block: () -> Unit): Double {
        repeat(warmups) { block() }
        val samples = LongArray(runs) {
            val started = System.nanoTime()
            block()
            System.nanoTime() - started
        }
        samples.sort()
        return samples[samples.size / 2] / 1_000_000.0
    }

    @Test fun subtitleIndexMatchesLegacyBehaviourAndStaysLinear() {
        val sizes = listOf(1_000, 5_000)
        val legacyMs = mutableMapOf<Int, Double>()
        val productionMs = mutableMapOf<Int, Double>()
        for (size in sizes) {
            val siblings = entries(size)
            val video = siblings.first { it.name == "episode-1.mp4" }
            val audio = siblings.first { it.name == "soundtrack.mp3" }
            val legacy = legacyIndex(video, siblings)
            val production = productionIndex(video, siblings)
            assertEquals(legacy, production)
            assertEquals(2, production.size)
            val expectedSubtitles = siblings.filter { !it.isDirectory && FileFormats.isSubtitle(it.name) }
            production.values.forEach { assertEquals(expectedSubtitles, it) }
            assertEquals(1, legacyIndex(audio, siblings).size)
            assertEquals(legacyIndex(audio, siblings), productionIndex(audio, siblings))
            val otherFolder = StorageLocation(LOCAL_SOURCE, "Movies/Season2/Extra")
            val other = FileEntry(otherFolder.child("clip.mp4"), "clip.mp4", isDirectory = false)
            assertEquals(emptyList<FileEntry>(), productionIndex(other, listOf(other))[other.id])
            assertEquals(listOf(other), playlistFor(other, listOf(other)))

            legacyMs[size] = warmMedianMs { legacyIndex(video, siblings) }
            productionMs[size] = warmMedianMs { productionIndex(video, siblings) }
            println("SUBTITLE_INDEX_BENCH size=$size legacyMs=${"%.3f".format(legacyMs[size])} productionMs=${"%.3f".format(productionMs[size])}")
        }
        val legacyRatio = legacyMs.getValue(5_000) / legacyMs.getValue(1_000).coerceAtLeast(0.001)
        val productionRatio = productionMs.getValue(5_000) / productionMs.getValue(1_000).coerceAtLeast(0.001)
        assertTrue("legacy scaling looked quadratic: $legacyRatio", legacyRatio < 15.0)
        assertTrue("production scaling looked quadratic: $productionRatio", productionRatio < 15.0)
    }
}
