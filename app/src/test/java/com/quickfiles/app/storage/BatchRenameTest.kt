package com.quickfiles.app.storage

import org.junit.Assert.*
import org.junit.Test

class BatchRenameTest {
    private fun file(name: String, folder: String = "DCIM") = FileEntry(StorageLocation(LOCAL_SOURCE, "$folder/$name"), name, false)

    @Test fun numberedTemplateKeepsExtensionsAndPads() {
        val selected = (1..10).map { file("IMG_$it.JPG") }
        val plan = BatchRename.plan(selected, selected, "Trip {n}", "", "")
        assertEquals("Trip 01.JPG", plan.items.first().name)
        assertEquals("Trip 10.JPG", plan.items.last().name)
        assertTrue(plan.valid); assertEquals(10, plan.renames.size)
    }

    @Test fun findReplaceAndOldNameTemplate() {
        val selected = listOf(file("draft-report.txt"), file("draft notes"), FileEntry(StorageLocation(LOCAL_SOURCE, "DCIM/draft.d"), "draft.d", true))
        val plan = BatchRename.plan(selected, selected, "{name}", "draft", "final")
        assertEquals(listOf("final-report.txt", "final notes", "final.d"), plan.items.map { it.name })
        assertTrue(plan.valid)
    }

    @Test fun reportsCollisionsInsteadOfRunningThem() {
        val a = file("a.txt"); val b = file("b.txt"); val other = file("x 1.txt")
        // Two selected files would both become "same.txt".
        assertEquals(listOf("새 이름이 겹침", "새 이름이 겹침"), BatchRename.plan(listOf(a, b), listOf(a, b), "same", "", "").items.map { it.problem })
        // An unselected sibling already holds the name; comparison ignores case.
        val clash = BatchRename.plan(listOf(a, b), listOf(a, b, other), "X {n}", "", "")
        assertEquals("같은 이름의 파일이 있음", clash.items[0].problem); assertNull(clash.items[1].problem); assertFalse(clash.valid)
        // Renaming onto another selected item's current name would depend on order.
        assertEquals("다른 선택 항목의 현재 이름과 겹침", BatchRename.plan(listOf(a, b), listOf(a, b), "", "a", "b").items[0].problem)
        assertEquals("사용할 수 없는 이름", BatchRename.plan(listOf(a), listOf(a), "x/y", "", "").items.single().problem)
        assertEquals("대소문자만 바꿀 수 없음", BatchRename.plan(listOf(a), listOf(a), "A", "", "").items.single().problem)
        // The same new name in different folders (search results) is fine.
        assertTrue(BatchRename.plan(listOf(file("a.txt", "one"), file("a.txt", "two")), emptyList(), "b", "", "").valid)
    }

    @Test fun unchangedNamesAreNotRenames() {
        val a = file("a.txt")
        val plan = BatchRename.plan(listOf(a), listOf(a), "{name}", "", "")
        assertFalse(plan.items.single().changes); assertFalse(plan.valid)
    }

    private fun fileAt(path: String, name: String, isDirectory: Boolean = false) =
        FileEntry(StorageLocation(LOCAL_SOURCE, path), name, isDirectory)

    private fun rootFile(name: String) = FileEntry(StorageLocation(LOCAL_SOURCE, name), name, false)

    @Test fun rootLevelAndNestedPathsUseTheirOwnFolderForCollisions() {
        val root = rootFile("a.txt")
        val rootOther = rootFile("b.txt")
        val nested = fileAt("DCIM/a.txt", "a.txt")
        assertEquals(
            "같은 이름의 파일이 있음",
            BatchRename.plan(listOf(root), listOf(root, rootOther), "b", "", "").items.single().problem,
        )
        assertNull(BatchRename.plan(listOf(root), listOf(root, nested), "b", "", "").items.single().problem)
        val sameTargetDifferentFolders = BatchRename.plan(listOf(root, nested), listOf(root, nested), "c", "", "")
        assertTrue(sameTargetDifferentFolders.valid)
        assertEquals(listOf("c.txt", "c.txt"), sameTargetDifferentFolders.items.map { it.name })
    }

    @Test fun crossFolderSearchResultsDoNotCollideButSiblingsInEachFolderDo() {
        val one = fileAt("one/a.txt", "a.txt")
        val two = fileAt("two/a.txt", "a.txt")
        val siblingInTwo = fileAt("two/c.txt", "c.txt")
        val siblingInOne = fileAt("one/d.txt", "d.txt")

        val free = BatchRename.plan(listOf(one, two), emptyList(), "c", "", "")
        assertTrue(free.valid)
        assertEquals(listOf("c.txt", "c.txt"), free.items.map { it.name })

        val blocked = BatchRename.plan(listOf(one, two), listOf(one, two, siblingInTwo, siblingInOne), "c", "", "")
        assertEquals(listOf(null, "같은 이름의 파일이 있음"), blocked.items.map { it.problem })
        assertFalse(blocked.valid)
    }

    @Test fun invalidNamesAreReportedWithoutThrowing() {
        val dir = FileEntry(StorageLocation(LOCAL_SOURCE, "DCIM/d"), "d", true)
        for (bad in listOf(".", "..", "a/b", "a\\b", "a\u0000b", " \u0001", " a", "a ", "   ", "\u0001")) {
            val plan = BatchRename.plan(listOf(dir), listOf(dir), bad, "", "")
            assertEquals("template=[$bad]", "사용할 수 없는 이름", plan.items.single().problem)
            assertFalse(plan.valid)
        }
        val emptyResult = BatchRename.plan(listOf(dir), listOf(dir), "x", "x", "")
        assertEquals("사용할 수 없는 이름", emptyResult.items.single().problem)
        val controlResult = BatchRename.plan(listOf(dir), listOf(dir), "x", "x", "\u0000")
        assertEquals("사용할 수 없는 이름", controlResult.items.single().problem)
    }

    @Test fun caseOnlyRenamesAreRejectedForNamesAndExtensions() {
        val lower = file("a.txt")
        assertEquals("대소문자만 바꿀 수 없음", BatchRename.plan(listOf(lower), listOf(lower), "A", "", "").items.single().problem)
        val upperExt = FileEntry(StorageLocation(LOCAL_SOURCE, "DCIM/a.TXT"), "a.TXT", false)
        assertEquals("대소문자만 바꿀 수 없음", BatchRename.plan(listOf(upperExt), listOf(upperExt), "A", "", "").items.single().problem)
        val viaFind = BatchRename.plan(listOf(lower), listOf(lower), "{name}", "a", "A")
        assertEquals("대소문자만 바꿀 수 없음", viaFind.items.single().problem)
        val realRename = BatchRename.plan(listOf(lower), listOf(lower), "B", "", "")
        assertNull(realRename.items.single().problem)
        assertTrue(realRename.valid)
    }

    @Test fun startNumberingAndPaddingWidthFollowsLargestNumber() {
        val files = (1..3).map { file("f$it.txt") }
        val plan = BatchRename.plan(files, files, "Photo {n}", "", "", start = 9)
        assertEquals(listOf("Photo 09.txt", "Photo 10.txt", "Photo 11.txt"), plan.items.map { it.name })
        val wide = BatchRename.plan((1..2).map { file("x$it") }, emptyList(), "{name}-{n}", "", "", start = 100)
        assertEquals(listOf("x1-100", "x2-101"), wide.items.map { it.name })
        val singleDigit = BatchRename.plan(files, files, "{n}", "", "", start = 1)
        assertEquals(listOf("1.txt", "2.txt", "3.txt"), singleDigit.items.map { it.name })
    }

    @Test fun unicodeNamesKeepCaseInsensitiveCollisionRules() {
        val photo = file("사진.jpg")
        val plan = BatchRename.plan(listOf(photo), listOf(photo), "가을 {n}", "", "", start = 1)
        assertEquals("가을 1.jpg", plan.items.single().name)
        assertTrue(plan.valid)
        val clash = BatchRename.plan(listOf(file("x.txt")), listOf(file("x.txt"), file("가을 1.txt")), "가을 {n}", "", "")
        assertEquals("같은 이름의 파일이 있음", clash.items.single().problem)
        val accented = BatchRename.plan(listOf(file("x.txt")), listOf(file("x.txt"), file("ä.txt")), "Ä", "", "")
        assertEquals("같은 이름의 파일이 있음", accented.items.single().problem)
    }

    @Test fun preparedContextMatchesOneShotPlanForRepeatedInputs() {
        val siblings = listOf(
            rootFile("root.txt"),
            file("IMG_1.JPG"),
            file("IMG_2.jpg", "DCIM/Sub"),
            file("draft-report.txt"),
            file("draft notes"),
            FileEntry(StorageLocation(LOCAL_SOURCE, "DCIM/keep.d"), "keep.d", true),
            fileAt("one/a.txt", "a.txt"),
            fileAt("two/a.txt", "a.txt"),
            fileAt("two/가을 1.txt", "가을 1.txt"),
        )
        val selected = listOf(rootFile("root.txt"), file("IMG_1.JPG"), file("IMG_2.jpg", "DCIM/Sub"), file("draft notes"), fileAt("one/a.txt", "a.txt"), fileAt("two/a.txt", "a.txt"))
        val context = BatchRename.prepare(selected, siblings)
        val inputs = listOf(
            RenameInput("{name}", "", ""),
            RenameInput("IMG_{n}", "", ""),
            RenameInput("{name}", "draft", "final"),
            RenameInput("same", "", ""),
            RenameInput("a/b", "", ""),
            RenameInput("가을 {n}", "", ""),
            RenameInput("{name}", "img", "photo"),
        )
        for (start in listOf(1, 9, 100)) {
            for (input in inputs) {
                val expected = BatchRename.plan(selected, siblings, input.template, input.find, input.replace, start)
                val actual = context.plan(input.template, input.find, input.replace, start)
                assertEquals("$input start=$start", expected.items.map { it.name to it.problem }, actual.items.map { it.name to it.problem })
                assertEquals("$input start=$start", expected.renames.map { it.entry.id to it.name }, actual.renames.map { it.entry.id to it.name })
                assertEquals("$input start=$start", expected.valid, actual.valid)
            }
        }
    }

    @Test fun preparedContextHandlesEmptySelectionAndNoSiblings() {
        val context = BatchRename.prepare(emptyList(), emptyList())
        val plan = context.plan("x {n}", "", "")
        assertTrue(plan.items.isEmpty())
        assertTrue(plan.renames.isEmpty())
        assertFalse(plan.valid)
        val a = rootFile("a")
        val rootContext = BatchRename.prepare(listOf(a), emptyList())
        val rootPlan = rootContext.plan("b", "", "")
        assertEquals("b", rootPlan.items.single().name)
        assertTrue(rootPlan.valid)
    }

    private data class RenameInput(val template: String, val find: String, val replace: String)
}
