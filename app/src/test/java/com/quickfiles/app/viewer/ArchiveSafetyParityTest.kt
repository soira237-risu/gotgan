package com.quickfiles.app.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Random

/** Exact behavioral parity between the optimized [ArchiveSafety] and the original implementations. */
class ArchiveSafetyParityTest {
    private data class Outcome(val value: String?, val error: String?)

    private fun item(name: String, isDirectory: Boolean = false, size: Long = -1, link: Boolean = false, encrypted: Boolean = false) =
        ArchiveItem(name, isDirectory, size, -1, link, encrypted)

    private fun legacyPath(name: String): String {
        require(name.isNotBlank() && !name.startsWith('/') && '\\' !in name && ':' !in name && '\u0000' !in name) { "압축파일에 안전하지 않은 경로가 있습니다." }
        val path = name.trimEnd('/')
        require(path.split('/').all { it.isNotBlank() && it != "." && it != ".." && it.none { c -> c.code < 32 } }) { "압축파일 경로가 대상 폴더를 벗어납니다." }
        return path
    }

    private fun legacyValidate(entries: List<ArchiveItem>) {
        require(entries.size <= ArchiveSafety.MAX_ENTRIES) { "압축파일 항목은 최대 10만 개까지 지원합니다." }
        val seen = HashSet<String>(); var bytes = 0L
        for (entry in entries) {
            val path = legacyPath(entry.name)
            require(seen.add(path)) { "중복 경로가 있는 압축파일입니다." }
            require(!entry.link && !entry.encrypted) { "심볼릭 링크와 암호화 압축파일은 지원하지 않습니다." }
            if (entry.size > 0) { require(entry.size <= ArchiveSafety.MAX_OUTPUT - bytes) { "압축 해제 총량이 20GiB를 초과합니다." }; bytes += entry.size }
        }
        val files = entries.filterNot { it.isDirectory }.map { legacyPath(it.name) }.toSet()
        for (entry in entries) {
            val segments = legacyPath(entry.name).split('/')
            for (i in 1 until segments.size) require(segments.take(i).joinToString("/") !in files) { "파일과 폴더 경로가 충돌하는 압축파일입니다." }
        }
    }

    private fun pathOutcome(impl: (String) -> String, name: String): Outcome = try {
        Outcome(impl(name), null)
    } catch (e: IllegalArgumentException) {
        Outcome(null, e.message)
    } catch (e: Throwable) {
        Outcome(null, "OTHER:${e::class.java.name}:${e.message}")
    }

    private fun validateOutcome(impl: (List<ArchiveItem>) -> Unit, entries: List<ArchiveItem>): Outcome = try {
        impl(entries)
        Outcome("ok", null)
    } catch (e: IllegalArgumentException) {
        Outcome(null, e.message)
    } catch (e: Throwable) {
        Outcome(null, "OTHER:${e::class.java.name}:${e.message}")
    }

    private fun assertPathParity(name: String) {
        assertEquals("path parity for [${name.replace("\u0000", "\\0")}]",
            pathOutcome(::legacyPath, name), pathOutcome(ArchiveSafety::path, name))
    }

    private fun assertValidateParity(label: String, entries: List<ArchiveItem>) {
        assertEquals(label, validateOutcome(::legacyValidate, entries), validateOutcome(ArchiveSafety::validate, entries))
    }

    @Test fun pathKnownCasesAndMessages() {
        val valid = listOf("a", "dir/", "dir///", "a/b/c", "한글 폴더/a.txt", "a b/c d", ".hidden", "a..b", "...", "a//")
        for (name in valid) assertPathParity(name)
        // Exact message contract for each failure class.
        assertEquals("압축파일에 안전하지 않은 경로가 있습니다.", pathOutcome(ArchiveSafety::path, "").error)
        assertEquals("압축파일에 안전하지 않은 경로가 있습니다.", pathOutcome(ArchiveSafety::path, "   ").error)
        assertEquals("압축파일에 안전하지 않은 경로가 있습니다.", pathOutcome(ArchiveSafety::path, "/abs").error)
        assertEquals("압축파일에 안전하지 않은 경로가 있습니다.", pathOutcome(ArchiveSafety::path, "a\\b").error)
        assertEquals("압축파일에 안전하지 않은 경로가 있습니다.", pathOutcome(ArchiveSafety::path, "C:foo").error)
        assertEquals("압축파일에 안전하지 않은 경로가 있습니다.", pathOutcome(ArchiveSafety::path, "a\u0000b").error)
        assertEquals("압축파일 경로가 대상 폴더를 벗어납니다.", pathOutcome(ArchiveSafety::path, ".").error)
        assertEquals("압축파일 경로가 대상 폴더를 벗어납니다.", pathOutcome(ArchiveSafety::path, "..").error)
        assertEquals("압축파일 경로가 대상 폴더를 벗어납니다.", pathOutcome(ArchiveSafety::path, "a/./b").error)
        assertEquals("압축파일 경로가 대상 폴더를 벗어납니다.", pathOutcome(ArchiveSafety::path, "a/../b").error)
        assertEquals("압축파일 경로가 대상 폴더를 벗어납니다.", pathOutcome(ArchiveSafety::path, "a//b").error)
        assertEquals("압축파일 경로가 대상 폴더를 벗어납니다.", pathOutcome(ArchiveSafety::path, "a/   /b").error)
        assertEquals("압축파일 경로가 대상 폴더를 벗어납니다.", pathOutcome(ArchiveSafety::path, "a/\tb").error)
        assertEquals("압축파일 경로가 대상 폴더를 벗어납니다.", pathOutcome(ArchiveSafety::path, "a/\nb").error)
        assertEquals("압축파일 경로가 대상 폴더를 벗어납니다.", pathOutcome(ArchiveSafety::path, "a/\u001fb").error)
        assertEquals("압축파일 경로가 대상 폴더를 벗어납니다.", pathOutcome(ArchiveSafety::path, "a/.").error)
        assertEquals("압축파일 경로가 대상 폴더를 벗어납니다.", pathOutcome(ArchiveSafety::path, "a/..").error)
        // Return value preserves trailing-slash trimming.
        assertEquals("dir", ArchiveSafety.path("dir///"))
        assertEquals("a/b", ArchiveSafety.path("a/b/"))
    }

    @Test fun pathDeterministicFuzz() {
        val rng = Random(20261229L)
        val alphabet = charArrayOf('a', 'b', 'Z', '0', '/', '/', '.', '.', ' ', '\t', '\n', '\u0001', '\u001f', '\\', ':', '\u0000', '한', '글', '\u00a0', '-', '_')
        repeat(3_000) { i ->
            val length = rng.nextInt(25)
            val chars = CharArray(length) { alphabet[rng.nextInt(alphabet.size)] }
            val name = String(chars)
            assertPathParity(name)
            if (name.isNotEmpty()) {
                // Also exercise the trailing-slash path and prefix variants deterministically.
                assertPathParity(name + "/")
                assertPathParity(name + "//")
                assertPathParity("d/$name")
            }
        }
    }

    @Test fun validateLimitsDuplicatesLinksEncryptionAndEmpty() {
        assertValidateParity("empty", emptyList())
        assertValidateParity("valid", listOf(
            item("사진/", isDirectory = true),
            item("사진/a.jpg", isDirectory = false, size = 10),
            item("readme.txt", isDirectory = false, size = 3),
        ))
        assertValidateParity("max entries + 1", List(ArchiveSafety.MAX_ENTRIES + 1) { item("f$it") })
        assertValidateParity("output overflow", listOf(
            item("a", size = ArchiveSafety.MAX_OUTPUT),
            item("b", size = 1),
        ))
        assertValidateParity("output exactly limit", listOf(
            item("a", size = ArchiveSafety.MAX_OUTPUT),
        ))
        assertValidateParity("negative size ignored", listOf(item("a", size = -1)))
        assertValidateParity("duplicate exact", listOf(item("a"), item("a")))
        assertValidateParity("duplicate dir slash", listOf(item("dir", isDirectory = true), item("dir/", isDirectory = true)))
        assertValidateParity("duplicate file slash dir", listOf(item("a"), item("a/", isDirectory = true)))
        assertValidateParity("symlink", listOf(item("link", link = true)))
        assertValidateParity("encrypted", listOf(item("secret", encrypted = true)))
    }

    @Test fun validateFolderFileConflictsAndSiblings() {
        assertValidateParity("file then child", listOf(item("a"), item("a/b")))
        assertValidateParity("child then file", listOf(item("a/b"), item("a")))
        assertValidateParity("deep both orders", listOf(
            item("a/b/c/d"),
            item("a/b/c/d/e/f/g"),
        ))
        assertValidateParity("deep both orders reversed", listOf(
            item("a/b/c/d/e/f/g"),
            item("a/b/c/d"),
        ))
        assertValidateParity("deep conflict depth20", buildList {
            add(item((0 until 20).joinToString("/") { "d$it" }))
            add(item((0 until 21).joinToString("/") { "d$it" }))
        })
        assertValidateParity("sibling prefix boundary valid", listOf(
            item("a/b"),
            item("a/bc/d"),
            item("a/bcde"),
        ))
        assertValidateParity("directory parent valid", listOf(
            item("a", isDirectory = true),
            item("a/b"),
        ))
        assertValidateParity("file parent directory child conflict", listOf(
            item("a"),
            item("a/b", isDirectory = true),
        ))
        assertValidateParity("sibling shared parent valid", listOf(
            item("root/x/one.bin"),
            item("root/x/two.bin"),
            item("root/y/three.bin"),
        ))
        assertValidateParity("duplicate before conflict precedence", listOf(
            item("root/a"),
            item("root/b"),
            item("root/a"),
            item("root/a/c"),
        ))
        assertValidateParity("link before conflict precedence", listOf(
            item("root/a"),
            item("root/b/c", link = true),
            item("root/b"),
        ))
    }

    @Test fun validateHundredThousandValidArchive() {
        val entries = List(ArchiveSafety.MAX_ENTRIES) { i -> item("folder_${i % 100}/file_$i.jpg", size = 1) }
        assertValidateParity("100k valid", entries)
        assertNull(validateOutcome(ArchiveSafety::validate, entries).error)
    }
}
