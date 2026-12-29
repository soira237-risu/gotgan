package com.quickfiles.app.storage

import com.quickfiles.app.operations.OperationEngine
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Random

/** Exact parity checks for the zero-allocation managed-name validator and flat sort comparators. */
class FolderFilterSortParityTest {
    private val managedRegex = Regex("\\.fileexplorer-(?:trash-)?[a-f0-9-]{36}(?:\\.part)?")

    private fun refIsManaged(name: String): Boolean = managedRegex.matches(name)

    private fun assertManagedParity(name: String) {
        assertEquals("isManagedName mismatch for <$name>", refIsManaged(name), OperationEngine.isManagedName(name))
    }

    private fun hexUuid(rnd: Random): String {
        val out = StringBuilder(36)
        for (i in 0 until 36) out.append(if (i == 8 || i == 13 || i == 18 || i == 23) '-' else "0123456789abcdef"[rnd.nextInt(16)])
        return out.toString()
    }

    @Test
    fun managedNameKnownCases() {
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        val valid = listOf(
            ".fileexplorer-$uuid.part",
            ".fileexplorer-trash-$uuid",
            ".fileexplorer-trash-$uuid.part",
            ".fileexplorer-$uuid",
            ".fileexplorer-" + "-".repeat(36),
            ".fileexplorer-" + "0".repeat(36),
        )
        for (name in valid) {
            assertEquals("expected managed: $name", true, refIsManaged(name))
            assertEquals("expected managed: $name", true, OperationEngine.isManagedName(name))
        }
        val invalid = listOf(
            "",
            ".",
            ".fileexplorer-",
            ".fileexplorer-abc",
            ".fileexplorer-trash-short",
            ".fileexplorer-${uuid.uppercase()}.part",
            ".fileexplorer-trash-${uuid.uppercase()}",
            ".fileexplorer-${uuid.dropLast(1)}",
            ".fileexplorer-${uuid}0",
            ".fileexplorer-${uuid.dropLast(1)}.part",
            ".fileexplorer-${uuid}0.part",
            ".fileexplorer-$uuid.part2",
            ".fileexplorer-$uuid.tmp",
            ".fileexplorer-$uuid.part.part",
            "x.fileexplorer-$uuid",
            ".fileexplorer-trash-trash-$uuid",
            ".fileexplorer-trash-$uuid.part2",
            ".fileexplorer-${uuid.replace('a', 'g')}",
            ".fileexplorer-${uuid.replace('-', '_')}",
            ".fileexplorer-${uuid.replace('a', 'A')}",
            ".nomedia",
            ".hidden",
            "IMG_1.jpg",
            "사진_최종.pdf",
            ".fileexplorer-$uuid.PART",
        )
        for (name in invalid) {
            assertEquals("expected unmanaged: $name", false, refIsManaged(name))
            assertEquals("expected unmanaged: $name", false, OperationEngine.isManagedName(name))
        }
        // Every prefix length around the valid length must agree with the regex.
        val base = ".fileexplorer-trash-$uuid.part"
        for (len in 0..base.length) assertManagedParity(base.substring(0, len))
    }

    @Test
    fun managedNameFuzz5000() {
        val rnd = Random(1234)
        val alphabet = "0123456789abcdefABCDEFg_-tarsh.part"
        repeat(5000) { index ->
            val name = when (index % 8) {
                0 -> ".fileexplorer-${hexUuid(rnd)}.part"
                1 -> ".fileexplorer-trash-${hexUuid(rnd)}"
                2 -> ".fileexplorer-trash-${hexUuid(rnd)}.part"
                3 -> ".fileexplorer-${hexUuid(rnd)}"
                4 -> ".fileexplorer-" + (1..36).map { "0123456789abcdefABCDEFg_-"[rnd.nextInt(21)] }.joinToString("")
                5 -> ".fileexplorer-" + (1..(30 + rnd.nextInt(16))).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
                6 -> ".fileexplorer-" + (if (rnd.nextBoolean()) "trash-" else "") +
                    (1..(30 + rnd.nextInt(16))).map { "0123456789abcdefABCDEFg_-"[rnd.nextInt(21)] }.joinToString("") +
                    (if (rnd.nextBoolean()) ".part" else if (rnd.nextBoolean()) ".part2" else "")
                else -> (0..70).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
            }
            assertManagedParity(name)
        }
    }

    private fun referenceSorted(entries: List<FileEntry>, spec: SortSpec): List<FileEntry> {
        val names = Comparator<FileEntry> { a, b -> NaturalNameOrder.compare(a.name, b.name) }
        val fields = when (spec.order) {
            SortOrder.NAME -> names
            SortOrder.DATE -> compareBy<FileEntry> { it.modified ?: Long.MIN_VALUE }.then(names)
            SortOrder.SIZE -> compareBy<FileEntry> { it.size ?: Long.MIN_VALUE }.then(names)
        }
        return entries.sortedWith(
            compareByDescending<FileEntry> { it.isDirectory }
                .then(if (spec.direction == SortDirection.DESCENDING) fields.reversed() else fields)
        )
    }

    private fun entry(
        index: Int,
        name: String,
        directory: Boolean = false,
        size: Long? = null,
        modified: Long? = null,
    ) = FileEntry(
        location = StorageLocation(LOCAL_SOURCE, "parity/$index/$name"),
        name = name,
        isDirectory = directory,
        size = size,
        modified = modified,
    )

    private fun assertSortParity(label: String, entries: List<FileEntry>) {
        for (order in SortOrder.values()) {
            for (direction in SortDirection.values()) {
                val spec = SortSpec(order, direction)
                val expected = referenceSorted(entries, spec).map { it.id }
                val actual = sortedEntries(entries, spec).map { it.id }
                assertEquals("sort mismatch for $label $order $direction", expected, actual)
                // Single-arg overload uses the legacy direction for that order.
                val legacy = referenceSorted(entries, SortSpec(order)).map { it.id }
                assertEquals("legacy sort mismatch for $label $order", legacy, sortedEntries(entries, order).map { it.id })
            }
        }
    }

    @Test
    fun sortEdgeCases() {
        assertSortParity("empty", emptyList())
        assertSortParity("single", listOf(entry(0, "a.txt", size = 1, modified = 1)))

        val allDirs = (0 until 10).map { entry(it, "dir_${10 - it}", directory = true, modified = it.toLong(), size = null) }
        assertSortParity("all dirs", allDirs)
        val allFiles = (0 until 10).map { entry(it, "file_${it}", modified = (it % 3).toLong(), size = (it % 2).toLong()) }
        assertSortParity("all files", allFiles)

        val mixed = buildList {
            add(entry(0, "folder_b", directory = true, modified = 5, size = null))
            add(entry(1, "folder_a", directory = true, modified = null, size = 99))
            add(entry(2, "IMG_10.jpg", modified = Long.MIN_VALUE, size = Long.MAX_VALUE))
            add(entry(3, "IMG_2.jpg", modified = Long.MIN_VALUE, size = Long.MAX_VALUE))
            add(entry(4, "IMG_1.jpg", modified = Long.MIN_VALUE, size = Long.MIN_VALUE))
            add(entry(5, "IMG_01.jpg", modified = 0L, size = 0L))
            add(entry(6, "a", modified = Long.MAX_VALUE, size = null))
            add(entry(7, "A", modified = Long.MAX_VALUE, size = null))
            add(entry(8, "사진_10.png", modified = 1L, size = 1L))
            add(entry(9, "사진_2.png", modified = 1L, size = 1L))
            add(entry(10, "document.pdf", modified = null, size = Long.MIN_VALUE))
            add(entry(11, "document.pdf", modified = null, size = Long.MIN_VALUE))
        }
        assertSortParity("mixed edge values", mixed)

        // Dense ties specifically exercise DESCENDING tie-break reversal (fields.reversed()).
        val ties = (0 until 200).map { i ->
            entry(i, "IMG_${i}", directory = i % 7 == 0,
                modified = (i % 3).toLong(), size = (i % 2).toLong())
        }
        assertSortParity("dense ties", ties)

        val natural = listOf("IMG_1", "IMG_2", "IMG_10", "IMG_01", "img_1", "a", "A", "한글_2", "한글_10", "file_0001", "file_1")
            .mapIndexed { i, name -> entry(i, name, modified = 42L, size = 42L) }
        assertSortParity("natural/case/unicode", natural)
    }

    @Test
    fun sortRandom5000Parity() {
        val rnd = Random(999)
        val names = listOf("IMG_", "사진_", "file_", "A_", "a_", ".hidden_", "archive_")
        val entries = (0 until 5000).map { i ->
            val directory = rnd.nextInt(8) == 0
            val name = names[rnd.nextInt(names.size)] + rnd.nextInt(300) + if (directory) "" else if (rnd.nextBoolean()) ".jpg" else ""
            val modified = when (rnd.nextInt(10)) {
                0 -> null
                1 -> Long.MIN_VALUE
                2 -> Long.MAX_VALUE
                else -> rnd.nextInt(8).toLong()
            }
            val size = when {
                directory -> null
                rnd.nextInt(10) == 0 -> null
                rnd.nextInt(12) == 0 -> Long.MIN_VALUE
                else -> rnd.nextInt(6).toLong()
            }
            entry(i, "$name#$i", directory = directory, size = size, modified = modified)
        }
        assertSortParity("random 5000", entries)
    }
}
