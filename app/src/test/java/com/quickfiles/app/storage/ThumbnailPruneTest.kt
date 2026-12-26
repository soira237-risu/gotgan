package com.quickfiles.app.storage

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** A full thumbnail folder must be trimmed rarely, oldest first, reading each file's time once per trim. */
class ThumbnailPruneTest {
    @get:Rule val temp = TemporaryFolder()

    private val size = 4096
    private val files = 4000
    private val maximum = files.toLong() * size
    private val start = 1_700_000_000_000L

    /** A folder filled to exactly [maximum] with thumbnails one second apart in age, plus a few zero-byte misses. */
    private fun full(): File = temp.newFolder("thumbs").also { dir ->
        val bytes = ByteArray(size)
        for (i in 0 until files) File(dir, "t%05d.jpg".format(i)).apply { writeBytes(bytes); setLastModified(start + i * 1000L) }
        for (i in 0 until 5) File(dir, "m$i.none").apply { createNewFile(); setLastModified(start + i * 1000L + 500) }
    }

    private fun add(dir: File, i: Int): Long {
        File(dir, "n%05d.jpg".format(i)).apply { writeBytes(ByteArray(size)); setLastModified(start + (files + i) * 1000L) }
        return size.toLong()
    }

    @Test fun trimsAFullFolderOncePerQuarterAndOldestFirst() {
        val dir = full()
        var reads = 0
        val prune = ThumbnailPrune(dir, maximum) { reads++; it.lastModified() }
        val perPrune = mutableListOf<Int>()
        var afterPrune = 0L
        repeat(100) { i ->
            val before = reads; prune.added(add(dir, i))
            if (reads > before) { perPrune += reads - before; afterPrune = dir.listFiles()!!.sumOf { it.length() } }
        }
        val left = dir.listFiles()!!
        println("after: prunes per 100 additions=${perPrune.size}, lastModified calls per prune=$perPrune")
        assertEquals(1, perPrune.size)
        assertEquals(files + 5 + 1, perPrune.single()) // once per file present, misses included
        assertTrue(afterPrune <= maximum * 3 / 4 && afterPrune > maximum * 3 / 4 - size)
        // The oldest thumbnails and misses went; everything newer than the oldest kept file stayed.
        val kept = left.map { it.lastModified() }.toSet()
        val oldestKept = kept.min()
        assertTrue(left.none { it.name.endsWith(".none") })
        assertTrue((0 until files).all { i -> (start + i * 1000L >= oldestKept) == (start + i * 1000L in kept) })
        assertTrue((0 until 100).all { i -> File(dir, "n%05d.jpg".format(i)).isFile })
        // The next additions fit under the low mark and need no listing at all.
        repeat(100) { i -> prune.added(add(dir, 100 + i)) }
        assertEquals(files + 6, reads)
    }

    @Test fun measuresTheFolderOnFirstUseAndTrimsWhenItStartsOverFull() {
        val dir = full()
        File(dir, "extra.jpg").apply { writeBytes(ByteArray(size)); setLastModified(start + files * 1000L) }
        ThumbnailPrune(dir, maximum).added(size.toLong())
        assertTrue(dir.listFiles()!!.sumOf { it.length() } <= maximum * 3 / 4)
        assertTrue(File(dir, "extra.jpg").isFile); assertFalse(File(dir, "t00000.jpg").exists())
    }

    /** The trim that ran before: down to [maximum] only, sorting with a time read inside each comparison. */
    private class OldPrune(val dir: File, val maximum: Long, val modified: (File) -> Long) {
        var total = -1L
        fun added(bytes: Long) {
            if (total < 0) total = dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0 else total += bytes
            if (total > maximum) prune()
        }
        fun prune() {
            val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { modified(it) } ?: return
            var total = files.sumOf { it.length() }
            for (file in files) { if (total <= maximum) break; val n = file.length(); if (file.delete()) total -= n }
            this.total = total
        }
    }

    /** Kept as the measure of the change: the old trim listed and sorted the whole folder for every new thumbnail. */
    @Test fun oldTrimRanOnEveryThumbnailOnceFull() {
        val dir = full()
        var reads = 0
        val prune = OldPrune(dir, maximum) { reads++; it.lastModified() }
        val perPrune = mutableListOf<Int>()
        repeat(10) { i -> val before = reads; prune.added(add(dir, i)); if (reads > before) perPrune += reads - before }
        println("before: prunes per 10 additions=${perPrune.size}, lastModified calls per prune min=${perPrune.min()} max=${perPrune.max()} total=$reads")
        assertEquals(10, perPrune.size)
        assertTrue(perPrune.min() > files * 10)
    }
}
