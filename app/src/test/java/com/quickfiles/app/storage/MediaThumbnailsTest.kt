package com.quickfiles.app.storage

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Remote thumbnails read scattered ranges; they must return the right bytes, reuse blocks and stop at the budget. */
class MediaThumbnailsTest {
    @get:Rule val temp = TemporaryFolder()

    private class Counting(val inner: StorageProvider) : StorageProvider by inner {
        val offsets = mutableListOf<Long>()
        var stats = 0
        override suspend fun stat(location: StorageLocation): FileEntry { stats++; return inner.stat(location) }
        var failures = 0
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            offsets += offset
            if (failures > 0) { failures--; throw StorageException(StorageError.NETWORK, "offline") }
            return inner.openRead(location, offset, expected)
        }
    }

    private fun media(size: Int): Triple<ByteArray, Counting, FileEntry> {
        val root = temp.newFolder("phone")
        val bytes = ByteArray(size) { (it * 31 + 7).toByte() }
        File(root, "clip.mp4").writeBytes(bytes)
        val provider = Counting(LocalStorageProvider(root) { true })
        return Triple(bytes, provider, runBlocking { provider.stat(StorageLocation(LOCAL_SOURCE, "clip.mp4")) })
    }

    @Test fun readsAcrossBlocksAndReusesCachedOnes() {
        val (bytes, provider, entry) = media(10_000)
        val reader = RangedBlocks(provider, entry, bytes.size.toLong(), budget = 100_000, block = 1024, kept = 2)
        val buffer = ByteArray(3000)
        assertEquals(3000, reader.readAt(900, buffer, 0, 3000))
        assertArrayEquals(bytes.copyOfRange(900, 3900), buffer)
        assertEquals(listOf(0L), provider.offsets)
        // The two most recent blocks stay; a read inside them fetches nothing.
        assertEquals(10, reader.readAt(3080, buffer, 5, 10))
        assertArrayEquals(bytes.copyOfRange(3080, 3090), buffer.copyOfRange(5, 15))
        assertEquals(1, provider.offsets.size)
        // The tail block is short; reads stop at the end and past it report end of stream.
        assertEquals(10_000 - 9990, reader.readAt(9990, buffer, 0, 100))
        assertEquals(-1, reader.readAt(10_000, buffer, 0, 1))
    }

    @Test fun stopsAtTheReadBudget() {
        val (bytes, provider, entry) = media(10_000)
        val reader = RangedBlocks(provider, entry, bytes.size.toLong(), budget = 2048, block = 1024)
        val buffer = ByteArray(1)
        reader.readAt(0, buffer, 0, 1); reader.readAt(5000, buffer, 0, 1)
        assertEquals(2048L, reader.fetched)
        assertThrows(IOException::class.java) { reader.readAt(9000, buffer, 0, 1) }
    }

    @Test fun rangedStreamSkipsWithoutFetchingAndReadsAcrossBlocks() {
        val (bytes, provider, entry) = media(10_000)
        val stream = RangedStream(RangedBlocks(provider, entry, bytes.size.toLong(), budget = 100_000, block = 1024), bytes.size.toLong())
        assertEquals(5000L, stream.skip(5000))
        assertTrue("skipping fetches nothing", provider.offsets.isEmpty())
        val buffer = ByteArray(1500)
        assertEquals(1500, stream.readNBytes(buffer, 0, 1500))
        assertArrayEquals(bytes.copyOfRange(5000, 6500), buffer)
        assertEquals(listOf(4096L), provider.offsets)
        stream.mark(0); assertEquals(bytes[6500].toInt() and 0xff, stream.read()); stream.reset()
        assertArrayEquals(bytes.copyOfRange(6500, 10_000), stream.readBytes())
        assertEquals(-1, stream.read())
    }

    private fun photo(size: Int): Pair<Counting, FileEntry> {
        val root = temp.newFolder("server")
        File(root, "photo.jpg").writeBytes(ByteArray(size) { it.toByte() })
        // Wrapped, the provider is a plain remote one: ranged reads, no local file.
        val provider = Counting(LocalStorageProvider(root) { true })
        return provider to runBlocking { provider.stat(StorageLocation(LOCAL_SOURCE, "photo.jpg")) }
    }

    /** Reads the stream like an EXIF reader that finds no usable preview, swallowing read errors as ExifInterface does. */
    private class NoPreview(private val bytes: Int) : (java.io.InputStream, Int) -> android.graphics.Bitmap? {
        var calls = 0
        override fun invoke(stream: java.io.InputStream, size: Int): android.graphics.Bitmap? {
            calls++; try { stream.readNBytes(bytes) } catch (_: IOException) {}; return null
        }
    }

    @Test fun aPhotoWithoutUsablePreviewIsProbedOnceAndStillDownloadedWhenAllowed() {
        val (provider, entry) = photo(200_000)
        val probe = NoPreview(1000)
        val thumbnails = MediaThumbnails(temp.newFolder("thumbs"), probe = probe)
        var originals = 0
        val original: suspend () -> ContentCache.Lease = { originals++; throw IOException("not in this test") }
        runBlocking {
            // A metered network refuses the original twice; the second view does not read the header again.
            assertNull(thumbnails.image(provider, entry, fullAllowed = { false }, original = original))
            assertNull(thumbnails.image(provider, entry, fullAllowed = { false }, original = original))
            assertEquals(listOf(0L), provider.offsets)
            assertEquals(1, probe.calls)
            // Once the original is allowed it is fetched, still without probing again.
            thumbnails.image(provider, entry, fullAllowed = { true }, original = original)
        }
        assertEquals(1, originals)
        assertEquals(listOf(0L), provider.offsets)
        assertEquals(1, probe.calls)
    }

    @Test fun aFailedProbeIsNotRemembered() {
        val (provider, entry) = photo(200_000)
        val probe = NoPreview(1000)
        val thumbnails = MediaThumbnails(temp.newFolder("thumbs"), probe = probe)
        provider.failures = 1
        runBlocking {
            assertNull(thumbnails.image(provider, entry, fullAllowed = { false }, original = { throw IOException() }))
            assertNull(thumbnails.image(provider, entry, fullAllowed = { false }, original = { throw IOException() }))
        }
        assertEquals(listOf(0L, 0L), provider.offsets)
        assertEquals(2, probe.calls)
    }

    @Test fun aProbeThatRanOutOfBudgetIsRemembered() {
        val (provider, entry) = photo(700_000)
        val probe = NoPreview(700_000)
        val thumbnails = MediaThumbnails(temp.newFolder("thumbs"), probe = probe)
        runBlocking {
            assertNull(thumbnails.image(provider, entry, fullAllowed = { false }, original = { throw IOException() }))
            assertNull(thumbnails.image(provider, entry, fullAllowed = { false }, original = { throw IOException() }))
        }
        assertEquals(listOf(0L), provider.offsets)
        assertEquals(1, probe.calls)
    }

    @Test fun embeddedPreviewMustBeSharpAndTheSameShape() {
        assertTrue(MediaThumbnails.embeddedUsable(512, 384, 4000, 3000, 320))      // typical camera preview
        assertFalse(MediaThumbnails.embeddedUsable(160, 120, 4000, 3000, 320))     // too small for a tile
        assertFalse(MediaThumbnails.embeddedUsable(512, 384, 4000, 2250, 320))     // 4:3 preview of a 16:9 photo
        assertFalse(MediaThumbnails.embeddedUsable(512, 384, 0, 0, 320))           // photo size unknown
        assertTrue(MediaThumbnails.embeddedUsable(384, 512, 3000, 4000, 320))      // portrait stored portrait
    }

    @Test fun meteredNetworksFetchOnlySmallOriginals() {
        assertTrue(MediaThumbnails.fullDownloadAllowed(local = true, unmetered = false, size = 50L * 1024 * 1024))
        assertTrue(MediaThumbnails.fullDownloadAllowed(local = false, unmetered = true, size = 50L * 1024 * 1024))
        assertTrue(MediaThumbnails.fullDownloadAllowed(local = false, unmetered = false, size = 1024L * 1024))
        assertFalse(MediaThumbnails.fullDownloadAllowed(local = false, unmetered = false, size = 5L * 1024 * 1024))
        assertFalse(MediaThumbnails.fullDownloadAllowed(local = false, unmetered = false, size = null))
    }

    @Test fun sampleSizeKeepsTheShortSideAboveTarget() {
        assertEquals(1, MediaThumbnails.sampleSize(500, 400, 320))
        assertEquals(2, MediaThumbnails.sampleSize(1280, 720, 320))
        assertEquals(8, MediaThumbnails.sampleSize(3000, 3000, 320))
        assertEquals(1, MediaThumbnails.sampleSize(100, 100, 320))
    }

    private fun server(name: String, source: String = "nas") =
        FileEntry(StorageLocation(source, "media/$name"), name, isDirectory = false, size = 50L * 1024 * 1024, modified = 1_700_000_000_000, etag = "\"v1\"")

    /** A tile whose thumbnail is kept reads it from disk with no download slot free and no provider call. */
    @Test fun keptThumbnailNeedsNoSlotAndNoNetwork() = runBlocking {
        val folder = temp.newFolder("thumbs"); val thumbs = MediaThumbnails(folder)
        val provider = Counting(LocalStorageProvider(temp.newFolder("phone")) { true })
        val video = server("clip.mp4"); val photo = server("shot.jpg")
        val kept = File(folder, MediaThumbnails.key(video, 320) + ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)); setLastModified(1_000_000_000_000) }
        File(folder, MediaThumbnails.key(photo, 320) + ".jpg").writeBytes(byteArrayOf(4))
        // Both download slots are held by long remote reads; the kept tiles must not wait for either.
        val slots = Semaphore(2); slots.acquire(); slots.acquire()
        val hit = withTimeout(1000) { thumbs.cached(video) }
        assertEquals(kept, (hit as MediaThumbnails.Saved.Hit).file)
        assertTrue("a hit keeps the file from being pruned first", kept.lastModified() > 1_000_000_000_000)
        assertEquals(kept, withTimeout(1000) { thumbs.thumbnail(provider, video) })
        assertTrue(withTimeout(1000) { thumbs.cached(photo) } is MediaThumbnails.Saved.Hit)
        assertEquals(0, slots.availablePermits)
        assertEquals(0, provider.stats); assertTrue(provider.offsets.isEmpty())
        // Another version of the same file, or another tile size, has nothing kept yet.
        assertNull(thumbs.cached(video.copy(etag = "\"v2\"")))
        assertNull(thumbs.cached(video, size = 640))
    }

    /** A remembered miss ends the tile at once too, so it never queues for a download that would fail again. */
    @Test fun rememberedMissIsKnownWithoutNetwork() = runBlocking {
        val folder = temp.newFolder("thumbs"); val thumbs = MediaThumbnails(folder)
        val provider = Counting(LocalStorageProvider(temp.newFolder("phone")) { true })
        val video = server("broken.mkv")
        File(folder, MediaThumbnails.key(video, 320) + ".none").createNewFile()
        assertEquals(MediaThumbnails.Saved.Miss, withTimeout(1000) { thumbs.cached(video) })
        assertNull(thumbs.thumbnail(provider, video))
        assertEquals(0, provider.stats); assertTrue(provider.offsets.isEmpty())
        assertNull("nothing on disk is not a miss", thumbs.cached(server("new.mp4")))
    }

    /** Vault files never use a kept thumbnail, even if one is on disk under their key. */
    @Test fun vaultFilesNeverUseKeptThumbnails() = runBlocking {
        val folder = temp.newFolder("thumbs"); val thumbs = MediaThumbnails(folder)
        val locked = server("secret.mp4", source = VAULT_SOURCE)
        File(folder, MediaThumbnails.key(locked, 320) + ".jpg").writeBytes(byteArrayOf(1))
        File(folder, MediaThumbnails.key(server("secret.jpg", source = VAULT_SOURCE), 320) + ".none").createNewFile()
        assertNull(thumbs.cached(locked))
        assertNull(thumbs.cached(server("secret.jpg", source = VAULT_SOURCE)))
    }

    @Test fun rangedBlocksRecordsTransientStorageError() {
        val entry = FileEntry(StorageLocation("nas", "clip.mp4"), "clip.mp4", false, 4096)
        val failing = object : StorageProvider {
            override val capabilities = StorageCapabilities(rangedRead = true)
            override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
            override suspend fun stat(location: StorageLocation) = entry
            override suspend fun openRead(location: StorageLocation): ReadHandle = throw StorageException(StorageError.NETWORK, "offline")
            override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle =
                throw StorageException(StorageError.NETWORK, "offline")
        }
        val blocks = RangedBlocks(failing, entry, 4096)
        assertThrows(StorageException::class.java) { blocks.readAt(0, ByteArray(16), 0, 16) }
        assertEquals(StorageError.NETWORK, blocks.transientError?.kind)
    }

    /** A connection dropped mid-read is no verdict on the file either, so it must not be remembered as "no thumbnail". */
    @Test fun rangedBlocksRecordsADroppedConnectionAsTransient() {
        val entry = FileEntry(StorageLocation("nas", "clip.mp4"), "clip.mp4", false, 4096)
        val dropping = object : StorageProvider {
            override val capabilities = StorageCapabilities(rangedRead = true)
            override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
            override suspend fun stat(location: StorageLocation) = entry
            override suspend fun openRead(location: StorageLocation): ReadHandle = openRead(location, 0, null)
            override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?) =
                ReadHandle(object : java.io.InputStream() { override fun read(): Int = throw java.io.IOException("connection reset") }, 4096)
        }
        val blocks = RangedBlocks(dropping, entry, 4096)
        assertThrows(java.io.IOException::class.java) { blocks.readAt(0, ByteArray(16), 0, 16) }
        assertEquals(StorageError.NETWORK, blocks.transientError?.kind)
        val tiny = RangedBlocks(dropping, entry, 4096, budget = 16)
        assertThrows(RangedBlocks.OverBudget::class.java) { tiny.readAt(0, ByteArray(16), 0, 16) }
        assertNull("running out of budget is final for this file", tiny.transientError)
    }
}
