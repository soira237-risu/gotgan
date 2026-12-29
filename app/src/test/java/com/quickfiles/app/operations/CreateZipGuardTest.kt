package com.quickfiles.app.operations

import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.LocalStorageProvider
import com.quickfiles.app.storage.ReadHandle
import com.quickfiles.app.storage.Revision
import com.quickfiles.app.storage.StorageError
import com.quickfiles.app.storage.StorageException
import com.quickfiles.app.storage.StorageLocation
import com.quickfiles.app.storage.WritableStorageProvider
import com.quickfiles.app.storage.LOCAL_SOURCE
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.OutputStream
import java.util.zip.ZipFile

class CreateZipGuardTest {
    @get:Rule val temp = TemporaryFolder()

    private fun engine(provider: WritableStorageProvider, journal: FakeJournal = FakeJournal(), work: File = temp.newFolder()) =
        OperationEngine(journal, { provider }, workRoot = work, recordError = { _, _, _ -> })

    @Test fun zipOf1500FilesNestedFoldersAndEmptyFilesIsValidAndByteIdentical() = runBlocking {
        val storage = OperationEngineTest.MemoryStorage(LOCAL_SOURCE)
        val expectedFiles = linkedMapOf<String, ByteArray>()
        val expectedDirs = linkedSetOf("tree", "tree/dir0/sub")
        storage.folder("tree")
        storage.folder("tree/dir0/sub")
        for (d in 0 until 10) {
            storage.folder("tree/dir$d")
            expectedDirs += "tree/dir$d"
            for (i in 0 until 150) {
                val path = if (d == 0 && i < 50) "tree/dir0/sub/f$i.bin" else "tree/dir$d/f$i.bin"
                val bytes = if (i % 10 == 0) ByteArray(0) else ByteArray((i * 13 + d * 7) % 97 + 1) { ((it + i + d) % 251).toByte() }
                storage.file(path, "")
                val version = storage.nodes.getValue(path).version
                storage.nodes[path] = OperationEngineTest.MemoryStorage.Node(bytes, version)
                expectedFiles[path] = bytes
            }
        }
        assertEquals(1500, expectedFiles.size)

        val journal = FakeJournal()
        val engine = engine(storage, journal)
        val task = engine.enqueue("ZIP", listOf(StorageLocation(LOCAL_SOURCE, "tree")), StorageLocation(LOCAL_SOURCE, "out.zip"))
        engine.drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        val zipBytes = storage.nodes.getValue("out.zip").bytes!!
        val file = temp.newFile("out.zip").apply { writeBytes(zipBytes) }
        ZipFile(file).use { zip ->
            val names = zip.entries().toList().map { it.name }.sorted()
            val expectedNames = (expectedFiles.keys + expectedDirs.map { "$it/" }).sorted()
            assertEquals(expectedNames.size, names.size)
            assertEquals(expectedNames, names)
            for ((path, bytes) in expectedFiles) {
                val entry = zip.getEntry(path)
                assertTrue("missing $path", entry != null)
                val actual = zip.getInputStream(entry!!).use { it.readBytes() }
                assertArrayEquals("content changed for $path", bytes, actual)
            }
        }
    }

    @Test fun maxOutputGuardAppliesToByteArrayAndSingleByteWrites() {
        val raw = ByteArrayOutputStream()
        val bytesStream = GuardedZipOutputStream(raw, { 10L * 1024 * 1024 * 1024 }, maxOutput = 16)
        bytesStream.write(ByteArray(16) { it.toByte() })
        val bytesError = assertThrows(StorageException::class.java) { bytesStream.write(ByteArray(1)) }
        assertEquals(StorageError.NO_SPACE, bytesError.kind)
        bytesStream.close()
        assertEquals(16, raw.size())

        val intRaw = ByteArrayOutputStream()
        val intStream = GuardedZipOutputStream(intRaw, { 10L * 1024 * 1024 * 1024 }, maxOutput = 4)
        repeat(4) { intStream.write(it) }
        val intError = assertThrows(StorageException::class.java) { intStream.write(9) }
        assertEquals(StorageError.NO_SPACE, intError.kind)
        intStream.close()
        assertArrayEquals(byteArrayOf(0, 1, 2, 3), intRaw.toByteArray())
    }

    @Test fun lowDiskSpaceFailsImmediatelyAndWhenSpaceDropsMidZip() {
        // Initially usable space is below the write size + 16 MiB reserve.
        val low = GuardedZipOutputStream(OutputStream.nullOutputStream(), { 20L * 1024 * 1024 })
        val byteError = assertThrows(StorageException::class.java) { low.write(ByteArray(5 * 1024 * 1024)) }
        assertEquals(StorageError.NO_SPACE, byteError.kind)

        val tiny = GuardedZipOutputStream(OutputStream.nullOutputStream(), { 16L * 1024 * 1024 })
        val intError = assertThrows(StorageException::class.java) { tiny.write(1) }
        assertEquals(StorageError.NO_SPACE, intError.kind)

        // Ample space first; then free space collapses after the 8 MiB SpaceGuard recheck interval.
        var free = 256L * 1024 * 1024
        val mid = GuardedZipOutputStream(OutputStream.nullOutputStream(), { free })
        mid.write(ByteArray(8 * 1024 * 1024))
        free = 16L * 1024 * 1024 + 1024
        val dropError = assertThrows(StorageException::class.java) { mid.write(ByteArray(1024 * 1024)) }
        assertEquals(StorageError.NO_SPACE, dropError.kind)

        // A low-space guard rechecks every block and catches a drop on the single-byte write path too.
        var dropping = 40L * 1024 * 1024
        val lowDrop = GuardedZipOutputStream(OutputStream.nullOutputStream(), { dropping })
        lowDrop.write(ByteArray(1024 * 1024))
        dropping = 16L * 1024 * 1024
        val lowDropError = assertThrows(StorageException::class.java) { lowDrop.write(7) }
        assertEquals(StorageError.NO_SPACE, lowDropError.kind)
    }

    @Test fun flushAndClosePushBufferedBytesToTheUnderlyingStream() {
        val raw = ByteArrayOutputStream()
        val stream = GuardedZipOutputStream(raw, { 10L * 1024 * 1024 * 1024 })
        stream.write(byteArrayOf(1, 2, 3, 4, 5))
        assertEquals(0, raw.size())
        stream.write(byteArrayOf(99, 98, 104, 105, 106), 2, 3)
        stream.flush()
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 104, 105, 106), raw.toByteArray())
        stream.write(6)
        stream.write(byteArrayOf(7, 8))
        stream.close()
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 104, 105, 106, 6, 7, 8), raw.toByteArray())
    }

    @Test fun sourceModifiedMidZipStillFailsWithConflict() = runBlocking {
        val root = temp.newFolder("phone-mod")
        File(root, "src").mkdirs()
        val sourceFile = File(root, "src/a.txt").apply { writeText("original") }
        val local = LocalStorageProvider(root) { true }
        var mutated = false
        val changing = object : WritableStorageProvider by local {
            override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
                val handle = local.openRead(location, offset, expected)
                if (location.path == "src/a.txt" && !mutated) {
                    val wrapped = object : FilterInputStream(handle.stream) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            val n = super.read(b, off, len)
                            if (n < 0 && !mutated) {
                                mutated = true
                                sourceFile.writeText("changed content after zip read started")
                            }
                            return n
                        }
                    }
                    return ReadHandle(wrapped, handle.length)
                }
                return handle
            }
        }
        val journal = FakeJournal()
        val engine = engine(changing, journal)
        val task = engine.enqueue("ZIP", listOf(StorageLocation(LOCAL_SOURCE, "src")), StorageLocation(LOCAL_SOURCE, "out.zip"))
        engine.drain()
        assertTrue(mutated)
        assertEquals("FAILED", journal.task(task)!!.state)
        assertEquals("압축하는 동안 원본이 변경되었습니다.", journal.task(task)!!.message)
        assertFalse(File(root, "out.zip").exists())
    }

    @Test fun folderLinkInsideZippedTreeIsNeverFollowed() = runBlocking {
        val root = temp.newFolder("phone-link")
        File(root, "tree/keep.txt").apply { parentFile!!.mkdirs(); writeText("keep") }
        File(root, "tree/link/secret.txt").apply { parentFile!!.mkdirs(); writeText("must not be included") }
        val local = LocalStorageProvider(root) { true }
        val touched = mutableListOf<String>()
        val linked = object : WritableStorageProvider by local {
            override suspend fun list(location: StorageLocation): List<FileEntry> {
                if (location.path.startsWith("tree/link")) touched += "list:${location.path}"
                return local.list(location).map { entry ->
                    if (location.path == "tree" && entry.name == "link") {
                        entry.copy(isDirectory = true, isLink = true, size = null)
                    } else entry
                }
            }
            override suspend fun stat(location: StorageLocation): FileEntry {
                if (location.path.startsWith("tree/link")) touched += "stat:${location.path}"
                return local.stat(location)
            }
            override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
                if (location.path.startsWith("tree/link")) touched += "read:${location.path}"
                return local.openRead(location, offset, expected)
            }
        }
        val journal = FakeJournal()
        val engine = engine(linked, journal)
        val task = engine.enqueue("ZIP", listOf(StorageLocation(LOCAL_SOURCE, "tree")), StorageLocation(LOCAL_SOURCE, "out.zip"))
        engine.drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        ZipFile(File(root, "out.zip")).use { zip ->
            val names = zip.entries().toList().map { it.name }.sorted()
            assertEquals(listOf("tree/", "tree/keep.txt"), names)
        }
        assertTrue("link was touched: $touched", touched.isEmpty())
        assertEquals("must not be included", File(root, "tree/link/secret.txt").readText())
    }
}
