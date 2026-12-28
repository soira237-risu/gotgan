package com.quickfiles.app.ui

import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.StorageLocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageGalleryIndexTest {
    private fun file(name: String, directory: Boolean = false) =
        FileEntry(StorageLocation("phone", "DCIM/Camera/$name"), name, isDirectory = directory)

    private fun names(entries: List<FileEntry>) = entries.map { it.name }

    @Test fun emptyFolderHasNoImages() {
        val gallery = ImageGalleryIndex.from(emptyList())
        assertEquals(0, gallery.size)
        assertTrue(gallery.images.isEmpty())
        assertEquals(-1, gallery.indexOf("phone:DCIM/Camera/IMG_1.jpg"))
        assertEquals(null to null, gallery.neighbors("phone:DCIM/Camera/IMG_1.jpg"))
        assertNull(gallery.window("phone:DCIM/Camera/IMG_1.jpg", 4))
    }

    @Test fun folderWithNoImagesIgnoresVideosFoldersAndText() {
        val entries = listOf(file("clip.mp4"), file("Album", directory = true), file("notes.txt"))
        val gallery = ImageGalleryIndex.from(entries)
        assertTrue(gallery.images.isEmpty())
        entries.forEach { entry ->
            val id = entry.id
            assertEquals(-1, gallery.indexOf(id))
            assertEquals(null to null, gallery.neighbors(id))
            assertNull(gallery.window(id, 4))
        }
    }

    @Test fun singleImageHasNoNeighbours() {
        val only = file("IMG_1.jpg")
        val gallery = ImageGalleryIndex.from(listOf(file("clip.mp4"), only, file("notes.txt")))
        assertEquals(listOf(only), gallery.images)
        assertEquals(0, gallery.indexOf(only.id))
        assertEquals(null to null, gallery.neighbors(only.id))
        assertEquals(listOf(only), gallery.window(only.id, 4))
    }

    @Test fun firstMiddleAndLastImageNeighbours() {
        val a = file("IMG_1.jpg")
        val b = file("IMG_2.png")
        val c = file("IMG_3.webp")
        val entries = listOf(file("Album", directory = true), a, file("clip.mp4"), b, file("notes.txt"), c, file("song.mp3"))
        val gallery = ImageGalleryIndex.from(entries)
        assertEquals(listOf("IMG_1.jpg", "IMG_2.png", "IMG_3.webp"), names(gallery.images))
        assertEquals(null to b, gallery.neighbors(a.id))
        assertEquals(a to c, gallery.neighbors(b.id))
        assertEquals(b to null, gallery.neighbors(c.id))
    }

    @Test fun missingExternalAndNullIdsAreNotInGallery() {
        val a = file("IMG_1.jpg")
        val gallery = ImageGalleryIndex.from(listOf(a, file("IMG_2.jpg")))
        for (id in listOf("phone:DCIM/Camera/missing.jpg", "smb:share/IMG_1.jpg", "", null)) {
            assertEquals(-1, gallery.indexOf(id))
            assertEquals(null to null, gallery.neighbors(id))
            assertNull(gallery.window(id, 4))
        }
    }

    @Test fun duplicateIdsMatchIndexOfFirstSemantics() {
        val first = file("IMG_1.jpg")
        val duplicate = FileEntry(StorageLocation("phone", "DCIM/Camera/IMG_1.jpg"), "copy.jpg", isDirectory = false)
        val other = file("IMG_2.jpg")
        val entries = listOf(first, duplicate, other)
        val gallery = ImageGalleryIndex.from(entries)

        val expected = entries.filter { it.isImage }
        val position = expected.indexOfFirst { it.id == first.id }
        assertEquals(0, position)
        assertEquals(position, gallery.indexOf(first.id))
        assertEquals(expected.getOrNull(position - 1), gallery.neighbors(first.id).first)
        assertEquals(expected.getOrNull(position + 1), gallery.neighbors(first.id).second)
        assertEquals(listOf(first), gallery.window(first.id, 0))
        assertEquals(3, gallery.size)
    }

    @Test fun everyLookupMatchesTheOriginalLinearScan() {
        val entries = buildList {
            add(file("Album", directory = true))
            for (i in 0 until 120) {
                val extension = when (i % 7) {
                    0 -> "mp4"
                    1 -> "txt"
                    2 -> "heic"
                    3 -> "jpg"
                    4 -> "png"
                    5 -> "mp3"
                    else -> "jpeg"
                }
                add(file("IMG_${i.toString().padStart(3, '0')}.$extension"))
            }
            add(file("Nested", directory = true))
        }
        val original = entries.filter { it.isImage }
        val gallery = ImageGalleryIndex.from(entries)

        assertEquals(original, gallery.images)
        val ids = entries.map { it.id } + listOf("phone:DCIM/Camera/not-there.jpg", "other:IMG_000.jpg", null)
        for (id in ids) {
            val position = original.indexOfFirst { it.id == id }
            assertEquals("indexOf($id)", position, gallery.indexOf(id))
            val previous = original.getOrNull(position - 1)
            val next = if (position >= 0) original.getOrNull(position + 1) else null
            assertEquals("neighbors($id)", previous to next, gallery.neighbors(id))
            if (position < 0) {
                assertNull(gallery.window(id, 4))
            } else {
                val expectedWindow = original.subList((position - 4).coerceAtLeast(0), (position + 5).coerceAtMost(original.size))
                assertEquals("window($id)", expectedWindow, gallery.window(id, 4))
            }
        }
    }

    @Test fun windowClampsAtBothEnds() {
        val entries = List(10) { file("IMG_$it.jpg") }
        val gallery = ImageGalleryIndex.from(entries)
        assertEquals(names(entries).take(5), names(gallery.window(entries.first().id, 4)!!))
        assertEquals(names(entries).takeLast(5), names(gallery.window(entries.last().id, 4)!!))
        assertEquals(names(entries).subList(1, 10), names(gallery.window(entries[5].id, 4)!!))
        assertEquals(names(entries).subList(0, 1), names(gallery.window(entries.first().id, 0)!!))
    }

    @Test fun cacheReusesSameListIdentityAndRebuildsOnReplacement() {
        val cache = ImageGalleryIndex.Cache()
        val first = listOf(file("IMG_1.jpg"), file("IMG_2.jpg"))
        val second = listOf(file("IMG_3.jpg"))

        val firstGallery = cache.of(first)
        assertSame(firstGallery, cache.of(first))
        assertTrue(firstGallery.matches(first))

        val secondGallery = cache.of(second)
        assertNotSame(firstGallery, secondGallery)
        assertEquals(listOf("IMG_3.jpg"), names(secondGallery.images))
        assertTrue(secondGallery.matches(second))
        assertFalse(firstGallery.matches(second))

        // An equal but newly allocated list must rebuild, never keep serving the old entries.
        val replacement = listOf(file("IMG_4.jpg"))
        val replacementGallery = cache.of(replacement)
        assertNotSame(secondGallery, replacementGallery)
        assertEquals(listOf("IMG_4.jpg"), names(replacementGallery.images))
    }

    @Test fun clearDropsTheCachedSnapshotWithoutChangingResults() {
        val cache = ImageGalleryIndex.Cache()
        val entries = listOf(file("IMG_1.jpg"), file("IMG_2.jpg"))
        val first = cache.of(entries)
        cache.clear()
        val rebuilt = cache.of(entries)
        assertNotSame(first, rebuilt)
        assertEquals(first.images, rebuilt.images)
        assertEquals(0, rebuilt.indexOf(entries[0].id))
        assertEquals(null to entries[1], rebuilt.neighbors(entries[0].id))
    }
}
