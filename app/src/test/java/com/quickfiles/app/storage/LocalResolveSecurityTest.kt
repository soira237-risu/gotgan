package com.quickfiles.app.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

class LocalResolveSecurityTest {
    @get:Rule val temp = TemporaryFolder()

    private fun referenceValidPath(path: String): Boolean =
        path.isEmpty() || path.split('/').all {
            it.isNotEmpty() && it != "." && it != ".." && !it.contains('\u0000') && !it.contains('\\')
        }

    private fun assertPathValidity(path: String) {
        val expected = referenceValidPath(path)
        assertEquals("validator mismatch for '$path'", expected, isValidStoragePath(path))
        val constructed = try {
            StorageLocation(LOCAL_SOURCE, path)
            true
        } catch (_: IllegalArgumentException) { false }
        assertEquals("constructor mismatch for '$path'", expected, constructed)
    }

    @Test fun storageLocationPathValidationParity() {
        val paths = listOf(
            "", "a", "a/b", "a/b/c", "a/b/c/d/e/f/g/h/file.jpg",
            "/", "//", "/a", "a/", "a//b", "a/b/", "a///b",
            ".", "..", "a/./b", "a/../b", "a/.", "a/..", "./a", "../a",
            "...", ".hidden", "a..b", "v1.0", "a/.hidden/b", "a/.../b",
            "한글/사진 모음/사진.jpg", "emoji😀/x", "space name/a",
            "\u0000", "a\u0000b", "a/b\u0000c", "\\", "a\\b", "a\\\\b", "C:/x",
            "a/b/c/./d", "a/b/c/../d", "a/b//c", "a/b\u0000/c",
        )
        paths.forEach(::assertPathValidity)

        // Deterministic fuzz across separators, dots, NUL and unicode.
        val alphabet = charArrayOf('a', 'b', '.', '/', '\\', '\u0000', '한', '0')
        val random = Random(0x10)
        repeat(2_000) {
            val length = random.nextInt(0, 12)
            val value = buildString(length) {
                repeat(length) { append(alphabet[random.nextInt(alphabet.size)]) }
            }
            assertPathValidity(value)
        }

        // child() must keep the same combined-path validation as before.
        val parents = listOf("", "a/b/c", "x")
        val names = listOf("", "f.jpg", ".", "..", "a/b", "a//b", "a/", "/a", "a\\b", "a\u0000b", "한글.txt")
        for (parent in parents) {
            for (name in names) {
                val base = StorageLocation(LOCAL_SOURCE, parent)
                val combined = if (parent.isEmpty()) name else "$parent/$name"
                val expected = referenceValidPath(combined)
                val ok = try { base.child(name); true } catch (_: IllegalArgumentException) { false }
                assertEquals("child mismatch for '$parent' + '$name'", expected, ok)
            }
        }
    }

    @Test fun protectedAndroidPathsAndAllowedSiblings() = runBlocking {
        val root = temp.newFolder("phone")
        File(root, "Android/data2").apply { parentFile.mkdirs(); writeText("ok") }
        File(root, "Android/obb2").apply { parentFile.mkdirs(); writeText("ok") }
        File(root, "Android").mkdirs()
        val provider = LocalStorageProvider(root) { true }

        listOf(
            "Android/data", "Android/data/foo", "Android/data/foo/bar",
            "Android/obb", "Android/obb/bar",
        ).forEach { path ->
            try {
                provider.stat(StorageLocation(LOCAL_SOURCE, path))
                fail("Protected path allowed: $path")
            } catch (e: StorageException) {
                assertEquals(StorageError.ACCESS, e.kind)
                assertTrue(e.message!!.contains("Android"))
            }
            try {
                provider.list(StorageLocation(LOCAL_SOURCE, path))
                fail("Protected folder allowed: $path")
            } catch (e: StorageException) {
                assertEquals(StorageError.ACCESS, e.kind)
            }
        }

        assertEquals("Android", provider.stat(StorageLocation(LOCAL_SOURCE, "Android")).name)
        assertEquals(2L, provider.stat(StorageLocation(LOCAL_SOURCE, "Android/data2")).size)
        assertEquals(2L, provider.stat(StorageLocation(LOCAL_SOURCE, "Android/obb2")).size)
    }

    @Test fun statAndListMissingRootAndFileParity() = runBlocking {
        val root = temp.newFolder("phone")
        val provider = LocalStorageProvider(root, sourceId = "usb-1", rootName = "USB", canRead = { true })
        val rootEntry = provider.stat(StorageLocation("usb-1"))
        assertEquals("USB", rootEntry.name)
        assertEquals("", rootEntry.location.path)
        assertTrue(rootEntry.isDirectory)
        assertEquals(null, rootEntry.size)

        File(root, "a.txt").writeText("hello")
        File(root, "dir").mkdir()
        val fileEntry = provider.stat(StorageLocation("usb-1", "a.txt"))
        assertEquals("a.txt", fileEntry.name)
        assertFalse(fileEntry.isDirectory)
        assertEquals(5L, fileEntry.size)
        assertTrue(fileEntry.modified!! > 0)

        try {
            provider.stat(StorageLocation("usb-1", "missing.txt"))
            fail("Missing file must fail")
        } catch (e: StorageException) { assertEquals(StorageError.NOT_FOUND, e.kind) }

        try {
            provider.list(StorageLocation("usb-1", "missing-dir"))
            fail("Missing folder must fail")
        } catch (e: StorageException) { assertEquals(StorageError.NOT_FOUND, e.kind) }

        try {
            provider.list(StorageLocation("usb-1", "a.txt"))
            fail("Listing a regular file must fail with ACCESS")
        } catch (e: StorageException) { assertEquals(StorageError.ACCESS, e.kind) }

        // Permission revocation still wins over path checks.
        val revoked = LocalStorageProvider(root) { false }
        try {
            revoked.stat(StorageLocation(LOCAL_SOURCE, "a.txt"))
            fail("Revoked permission must fail")
        } catch (e: StorageException) { assertEquals(StorageError.ACCESS, e.kind) }
    }

    private fun symlinkOrSkip(link: File, target: File) {
        try { Files.createSymbolicLink(link.toPath(), target.toPath()) }
        catch (e: Exception) { assumeNoException("Symbolic links unavailable on this host", e) }
    }

    private fun assertSymlinkRejected(provider: LocalStorageProvider, path: String) = runBlocking {
        try {
            provider.stat(StorageLocation(LOCAL_SOURCE, path))
            fail("Symlink allowed: $path")
        } catch (e: StorageException) {
            assertEquals(StorageError.ACCESS, e.kind)
            assertTrue("Expected symlink error for $path, got ${e.message}", e.message!!.contains("심볼릭 링크"))
        }
        try {
            provider.list(StorageLocation(LOCAL_SOURCE, path))
            fail("Symlink listing allowed: $path")
        } catch (e: StorageException) {
            assertEquals(StorageError.ACCESS, e.kind)
            assertTrue("Expected symlink error for $path, got ${e.message}", e.message!!.contains("심볼릭 링크"))
        }
        try {
            provider.openRead(StorageLocation(LOCAL_SOURCE, path))
            fail("Symlink read allowed: $path")
        } catch (e: StorageException) {
            assertEquals(StorageError.ACCESS, e.kind)
            assertTrue("Expected symlink error for $path, got ${e.message}", e.message!!.contains("심볼릭 링크"))
        }
        try {
            provider.fileForRead(StorageLocation(LOCAL_SOURCE, path))
            fail("Symlink fileForRead allowed: $path")
        } catch (e: StorageException) {
            assertEquals(StorageError.ACCESS, e.kind)
            assertTrue("Expected symlink error for $path, got ${e.message}", e.message!!.contains("심볼릭 링크"))
        }
    }

    @Test fun symlinksInsideOutsideBrokenAndChainedAreRejected() = runBlocking {
        val root = temp.newFolder("phone")
        val outside = temp.newFolder("outside")
        File(outside, "secret.txt").writeText("secret")
        File(root, "real").mkdirs()
        File(root, "real/inside.txt").writeText("inside")

        val outsideLink = File(root, "out")
        symlinkOrSkip(outsideLink, outside)
        val insideLink = File(root, "in")
        symlinkOrSkip(insideLink, File(root, "real"))
        val brokenLink = File(root, "broken")
        symlinkOrSkip(brokenLink, File(root, "does-not-exist"))
        val chainLink = File(root, "chain")
        symlinkOrSkip(chainLink, insideLink)
        val loopA = File(root, "loopA")
        val loopB = File(root, "loopB")
        symlinkOrSkip(loopA, loopB)
        symlinkOrSkip(loopB, loopA)

        val provider = LocalStorageProvider(root) { true }
        assertSymlinkRejected(provider, "out")
        assertSymlinkRejected(provider, "out/secret.txt")
        assertSymlinkRejected(provider, "in")
        assertSymlinkRejected(provider, "in/inside.txt")
        assertSymlinkRejected(provider, "broken")
        assertSymlinkRejected(provider, "broken/child")
        assertSymlinkRejected(provider, "chain")
        assertSymlinkRejected(provider, "chain/inside.txt")
        assertSymlinkRejected(provider, "loopA")
        assertSymlinkRejected(provider, "loopA/child")

        // The real non-link path still works.
        assertEquals(6L, provider.stat(StorageLocation(LOCAL_SOURCE, "real/inside.txt")).size)
    }

    @Test fun caseOnlyLookupUsesFilesystemSemantics() = runBlocking {
        val root = temp.newFolder("phone")
        File(root, "Photo.JPG").writeText("pic")
        val provider = LocalStorageProvider(root) { true }
        val caseInsensitive = File(root, "PHOTO.JPG").exists()
        if (caseInsensitive) {
            val entry = provider.stat(StorageLocation(LOCAL_SOURCE, "photo.jpg"))
            assertNotNull(entry)
            assertEquals(3L, entry.size)
            assertFalse(entry.isDirectory)
        } else {
            try {
                provider.stat(StorageLocation(LOCAL_SOURCE, "photo.jpg"))
                fail("Case mismatch must be NOT_FOUND on a case-sensitive filesystem")
            } catch (e: StorageException) { assertEquals(StorageError.NOT_FOUND, e.kind) }
        }
    }
}
