package com.quickfiles.app.operations

import com.quickfiles.app.storage.*
import com.quickfiles.app.data.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class OperationEngineTest {
    private val journal = FakeJournal()
    private val phone = MemoryStorage("phone")
    private val nas = MemoryStorage("nas")
    private fun engine() = OperationEngine(journal, { if (it == "phone") phone else nas }, recordError = { _, _, _ -> })
    private fun source() = StorageLocation("phone", "input.txt")
    private fun destination() = StorageLocation("nas", "out")
    private fun seed() { phone.file("input.txt", "verified original"); nas.folder("out") }

    @Test fun crossStorageMoveVerifiesThenTrashesSourceAndRestores() = runBlocking {
        seed(); val engine = engine()
        val task = engine.enqueue("MOVE", listOf(source()), destination())
        engine.drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertEquals("verified original", nas.text("out/input.txt"))
        assertFalse(phone.nodes.containsKey("input.txt"))
        val trash = journal.trashRows.values.single()
        assertEquals("TRASHED", trash.state)
        assertEquals("verified original", phone.text(trash.payloadPath))
        engine.enqueue("RESTORE", extra = JSONObject().put("trashIds", JSONArray(listOf(trash.id))))
        engine.drain()
        assertEquals("verified original", phone.text("input.txt"))
        assertEquals("RESTORED", journal.trash(trash.id)!!.state)
    }
    @Test fun backupUploadsOnlyNewFilesAndCountsExistingOnesAsDone() = runBlocking {
        phone.folder("DCIM"); phone.folder("DCIM/Camera"); phone.file("DCIM/Camera/1.jpg", "one"); nas.folder("backup")
        val engine = engine()
        val rules = BackupRules(journal)
        val rule = BackupRule(source = StorageLocation("phone", "DCIM/Camera"), destination = StorageLocation("nas", "backup"))
        rules.save(rule)
        val first = rules.run(engine, rules.rules.value.single())!!
        assertNull("A queued pass is not queued twice", rules.run(engine, rules.rules.value.single()))
        engine.drain()
        assertEquals("COMPLETE", journal.task(first)!!.state)
        assertEquals("one", nas.text("backup/Camera/1.jpg"))
        nas.file("backup/Camera/1.jpg", "edited on the server")
        phone.file("DCIM/Camera/2.jpg", "two")
        val second = rules.run(engine, rules.rules.value.single())!!
        engine.drain()
        assertEquals("Existing files are success, not a partial failure", "COMPLETE", journal.task(second)!!.state)
        assertEquals("two", nas.text("backup/Camera/2.jpg"))
        assertEquals("A backup never overwrites the server copy", "edited on the server", nas.text("backup/Camera/1.jpg"))
        assertEquals("one", phone.text("DCIM/Camera/1.jpg"))
        assertEquals(second, rules.load().single().lastTask)
    }
    /** The NAS as the engine sees it, counting stats (and so finds) per path and listings under the backup folder. */
    private class Counted(val inner: MemoryStorage, val failList: Boolean = false, val afterList: () -> Unit = {}) : WritableStorageProvider by inner {
        val stats = mutableMapOf<String, Int>(); var lists = 0
        override suspend fun stat(location: StorageLocation): FileEntry { stats.merge(location.path, 1, Int::plus); return inner.stat(location) }
        override suspend fun list(location: StorageLocation): List<FileEntry> {
            lists++
            if (failList) throw StorageException(StorageError.NETWORK, "listing dropped")
            return inner.list(location).also { afterList() }
        }
        fun reset() { stats.clear(); lists = 0 }
    }
    private fun backup(engine: OperationEngine) = runBlocking {
        engine.enqueue("BACKUP", listOf(StorageLocation("phone", "DCIM/Camera")), StorageLocation("nas", "backup"), ConflictPolicy.MERGE).also { engine.drain() }
    }
    private fun camera(vararg names: String) { phone.folder("DCIM"); phone.folder("DCIM/Camera"); names.forEach { phone.file("DCIM/Camera/$it", "phone $it") } }

    @Test fun aBackupPassListsTheServerFolderOnceInsteadOfAskingAboutEveryFile() = runBlocking {
        camera(*Array(50) { "$it.jpg" }); nas.folder("backup")
        val counted = Counted(nas)
        val engine = OperationEngine(journal, { if (it == "phone") phone else counted }, recordError = { _, _, _ -> })
        assertEquals("COMPLETE", journal.task(backup(engine))!!.state)
        println("first pass (50 new): stats=${counted.stats.values.sum()} lists=${counted.lists}")
        counted.reset(); phone.file("DCIM/Camera/new.jpg", "phone new")
        val second = backup(engine)
        val existing = (0 until 50).sumOf { counted.stats["backup/Camera/$it.jpg"] ?: 0 }
        println("second pass (50 held + 1 new): stats=${counted.stats.values.sum()} on held files=$existing lists=${counted.lists}")
        assertEquals("COMPLETE", journal.task(second)!!.state)
        assertEquals("phone new", nas.text("backup/Camera/new.jpg"))
        assertEquals("Files already on the server are not asked about one by one", 0, existing)
        assertEquals(1, counted.lists)
        // The folder itself (2) and the new file's stage and commit checks (3), whatever the number of files already held.
        assertEquals(5, counted.stats.values.sum())
    }
    @Test fun aBackupStillAsksTheServerAboutANameThatDiffersOnlyInCase() = runBlocking {
        nas.ignoreCase = true; nas.folder("backup"); nas.folder("backup/Camera"); nas.file("backup/Camera/IMG.JPG", "server")
        camera("img.jpg", "other.jpg")
        val task = backup(engine())
        assertEquals("The server already holds it under another case, which is a skip, not a failure", "COMPLETE", journal.task(task)!!.state)
        assertEquals("server", nas.text("backup/Camera/IMG.JPG"))
        assertEquals(setOf("backup/Camera/IMG.JPG", "backup/Camera/other.jpg"), nas.nodes.keys.filter { it.startsWith("backup/Camera/") }.toSet())
    }
    @Test fun aBackupStillAsksTheServerAboutANameInAnotherUnicodeForm() = runBlocking {
        val nfc = java.text.Normalizer.normalize("사진.jpg", java.text.Normalizer.Form.NFC)
        val nfd = java.text.Normalizer.normalize(nfc, java.text.Normalizer.Form.NFD)
        assertNotEquals(nfc, nfd)
        nas.ignoreForm = true; nas.folder("backup"); nas.folder("backup/Camera"); nas.file("backup/Camera/$nfd", "server")
        camera(nfc)
        val task = backup(engine())
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertEquals("server", nas.text("backup/Camera/$nfd"))
        assertEquals(listOf("backup/Camera/$nfd"), nas.nodes.keys.filter { it.startsWith("backup/Camera/") })
    }
    @Test fun aResumedBackupAsksTheServerPerFileAndAFailedListingFallsBackToIt() = runBlocking {
        camera("held.jpg", "new.jpg"); nas.folder("backup"); nas.folder("backup/Camera"); nas.file("backup/Camera/held.jpg", "server")
        val counted = Counted(nas)
        val engine = OperationEngine(journal, { if (it == "phone") phone else counted }, recordError = { _, _, _ -> })
        nas.noSpace = true
        val task = backup(engine)
        assertEquals("FAILED", journal.task(task)!!.state)
        nas.noSpace = false; counted.reset()
        engine.resume(task); engine.drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertEquals("A folder planned by an earlier run is not trusted to a listing", 0, counted.lists)
        assertTrue((counted.stats["backup/Camera/held.jpg"] ?: 0) >= 1)
        assertEquals("server", nas.text("backup/Camera/held.jpg")); assertEquals("phone new.jpg", nas.text("backup/Camera/new.jpg"))
        val failing = Counted(nas, failList = true)
        phone.file("DCIM/Camera/third.jpg", "phone third.jpg")
        val again = OperationEngine(journal, { if (it == "phone") phone else failing }, recordError = { _, _, _ -> })
        assertEquals("COMPLETE", journal.task(backup(again))!!.state)
        assertEquals(1, failing.lists); assertTrue((failing.stats["backup/Camera/held.jpg"] ?: 0) >= 1)
        assertEquals("server", nas.text("backup/Camera/held.jpg")); assertEquals("phone third.jpg", nas.text("backup/Camera/third.jpg"))
    }
    @Test fun aFileThatAppearsOnTheServerAfterTheListingIsNeverOverwritten() = runBlocking {
        camera("late.jpg"); nas.folder("backup"); nas.folder("backup/Camera")
        val counted = Counted(nas) { nas.file("backup/Camera/late.jpg", "server") }
        val engine = OperationEngine(journal, { if (it == "phone") phone else counted }, recordError = { _, _, _ -> })
        val task = backup(engine)
        assertEquals("FAILED", journal.task(task)!!.state)
        assertEquals("server", nas.text("backup/Camera/late.jpg"))
    }
    @Test fun backupRulesRoundTripAndRejectWrongDirections() {
        val rule = BackupRule(source = StorageLocation("phone", "DCIM/Camera"), destination = StorageLocation("nas", "backup"), enabled = false, lastRun = 5, lastTask = "t")
        assertEquals(rule, BackupRule.decode(rule.encode()))
        assertThrows(IllegalArgumentException::class.java) { BackupRule(source = StorageLocation("nas", "a"), destination = StorageLocation("nas", "b")) }
        assertThrows(IllegalArgumentException::class.java) { BackupRule(source = StorageLocation("phone", "a"), destination = StorageLocation("phone", "b")) }
        assertThrows(IllegalArgumentException::class.java) { BackupRule(source = StorageLocation("phone"), destination = StorageLocation("nas", "b")) }
        assertNull(BackupRule.decode("{not json"))
    }
    @Test fun batchRenameGivesEachSourceItsOwnNameAndNewFileIsEmpty() = runBlocking {
        phone.file("a.txt", "first"); phone.file("b.txt", "second"); phone.file("taken.txt", "keep")
        val engine = engine()
        val names = JSONObject().put(StorageLocation("phone", "a.txt").encode(), "Trip 1.txt")
            .put(StorageLocation("phone", "b.txt").encode(), "taken.txt")
        val rename = engine.enqueue("RENAME", listOf(StorageLocation("phone", "a.txt"), StorageLocation("phone", "b.txt")), StorageLocation("phone"), extra = JSONObject().put("names", names))
        engine.drain()
        assertEquals("first", phone.text("Trip 1.txt"))
        // A name already in use is skipped, never overwritten.
        assertEquals("keep", phone.text("taken.txt")); assertEquals("second", phone.text("b.txt"))
        assertEquals("PARTIAL", journal.task(rename)!!.state)
        val created = engine.enqueue("NEWFILE", emptyList(), StorageLocation("phone", "empty.md"))
        engine.drain()
        assertEquals("COMPLETE", journal.task(created)!!.state)
        assertEquals("", phone.text("empty.md"))
        val again = engine.enqueue("NEWFILE", emptyList(), StorageLocation("phone", "taken.txt"))
        engine.drain()
        assertEquals("FAILED", journal.task(again)!!.state); assertEquals("keep", phone.text("taken.txt"))
    }
    @Test fun corruptionAndNoSpaceNeverRemoveSource() = runBlocking {
        for (error in listOf("corrupt", "space")) {
            seed(); nas.corrupt = error == "corrupt"; nas.noSpace = error == "space"
            val engine = engine(); val task = engine.enqueue("MOVE", listOf(source()), destination())
            engine.drain()
            assertEquals("FAILED", journal.task(task)!!.state)
            assertEquals("verified original", phone.text("input.txt"))
            assertFalse(nas.nodes.containsKey("out/input.txt"))
            assertTrue(journal.trashRows.isEmpty())
        }
    }
    @Test fun skipIsDefaultAndExplicitReplacePreservesPreviousFile() = runBlocking {
        seed(); nas.file("out/input.txt", "old")
        val engine = engine()
        val skip = engine.enqueue("COPY", listOf(source()), destination())
        engine.drain(); assertEquals("PARTIAL", journal.task(skip)!!.state); assertEquals("old", nas.text("out/input.txt"))
        val replace = engine.enqueue("COPY", listOf(source()), destination(), ConflictPolicy.REPLACE)
        engine.drain(); assertEquals("COMPLETE", journal.task(replace)!!.state)
        assertEquals("verified original", nas.text("out/input.txt"))
        val backup = journal.trashRows.values.single(); assertEquals("old", nas.text(backup.payloadPath))
    }
    @Test fun requeueDoesNotUploadCompletedItemsAgain() = runBlocking {
        seed(); val engine = engine(); val task = engine.enqueue("COPY", listOf(source()), destination())
        engine.drain(); val puts = nas.puts
        journal.task(journal.task(task)!!.copy(state = "QUEUED"))
        engine().drain()
        assertEquals(puts, nas.puts); assertEquals("COMPLETE", journal.task(task)!!.state)
    }
    @Test fun interruptedCommitIsReconciledByHashBeforeSourceTrash() = runBlocking {
        seed(); nas.failAfterMove = true
        val task = engine().enqueue("MOVE", listOf(source()), destination())
        engine().drain()
        assertEquals("FAILED", journal.task(task)!!.state)
        assertEquals("verified original", phone.text("input.txt"))
        val puts = nas.puts
        nas.failAfterMove = false; engine().resume(task); engine().drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertEquals(puts, nas.puts); assertFalse(phone.nodes.containsKey("input.txt"))
    }
    @Test fun failedTrashKeepsOriginalAndReportsFailure() = runBlocking {
        seed(); phone.denyMove = true
        val task = engine().enqueue("TRASH", listOf(source()))
        engine().drain()
        assertEquals("FAILED", journal.task(task)!!.state)
        assertEquals("verified original", phone.text("input.txt"))
        assertTrue(journal.trashRows.values.none { it.state == "TRASHED" })
    }
    @Test fun changedSourceOnResumeIsNeverRemoved() = runBlocking {
        seed(); nas.noSpace = true
        val task = engine().enqueue("MOVE", listOf(source()), destination()); engine().drain()
        phone.file("input.txt", "new external content")
        nas.noSpace = false; engine().resume(task); engine().drain()
        assertEquals("FAILED", journal.task(task)!!.state)
        assertEquals("new external content", phone.text("input.txt"))
    }
    @Test fun restoreConflictDoesNotOverwriteAndPurgeRequiresOwnershipMarker() = runBlocking {
        seed(); engine().enqueue("TRASH", listOf(source())); engine().drain()
        val trash = journal.trashRows.values.single()
        phone.file("input.txt", "external")
        val restore = engine().enqueue("RESTORE", extra = JSONObject().put("trashIds", JSONArray(listOf(trash.id))))
        engine().drain(); assertEquals("FAILED", journal.task(restore)!!.state); assertEquals("external", phone.text("input.txt"))
        phone.file(trash.directory + "/owner.json", "{}")
        val purge = engine().enqueue("PURGE", extra = JSONObject().put("trashIds", JSONArray(listOf(trash.id))))
        engine().drain(); assertEquals("FAILED", journal.task(purge)!!.state)
        assertEquals("verified original", phone.text(trash.payloadPath))
    }
    @Test fun mergeCopiesUniqueFilesButPreservesCollidingFilesAndMoveSource() = runBlocking {
        phone.folder("tree"); phone.file("tree/a.txt", "a"); phone.file("tree/b.txt", "b")
        nas.folder("out"); nas.folder("out/tree"); nas.file("out/tree/a.txt", "existing")
        val task = engine().enqueue("MOVE", listOf(StorageLocation("phone", "tree")), destination(), ConflictPolicy.MERGE)
        engine().drain()
        assertEquals("PARTIAL", journal.task(task)!!.state)
        assertEquals("existing", nas.text("out/tree/a.txt")); assertEquals("b", nas.text("out/tree/b.txt"))
        assertEquals("a", phone.text("tree/a.txt")); assertEquals("b", phone.text("tree/b.txt"))
    }
    @Test fun nativeMoveDoesNotUploadOrDeleteAndDescendantsAreRejected() = runBlocking {
        seed(); phone.folder("out")
        val task = engine().enqueue("MOVE", listOf(source()), StorageLocation("phone", "out")); engine().drain()
        assertEquals("COMPLETE", journal.task(task)!!.state); assertEquals(0, phone.puts); assertEquals(0, phone.deletes)
        assertEquals("verified original", phone.text("out/input.txt"))
        assertThrows(IllegalArgumentException::class.java) { OperationEngine.requireDestination(StorageLocation("phone", "out"), StorageLocation("phone", "out/sub")) }
        Unit
    }

    @Test fun conflictingStageIsNeverDeletedOnRetry() = runBlocking {
        seed()
        val colliding = object : WritableStorageProvider by nas {
            override suspend fun put(location: StorageLocation, length: Long?, input: () -> InputStream, expected: Revision?, createOnly: Boolean, progress: (Long) -> Unit) {
                nas.file(location.path, "foreign file")
                throw StorageException(StorageError.CONFLICT, "exists")
            }
        }
        val engine = OperationEngine(journal, { if (it == "phone") phone else colliding }, recordError = { _, _, _ -> })
        val task = engine.enqueue("COPY", listOf(source()), destination()); engine.drain()
        val stage = decodeLocation(journal.items(task).single { it.stage.isNotEmpty() }.stage)
        engine.resume(task); engine.drain()
        assertEquals("FAILED", journal.task(task)!!.state)
        assertEquals("foreign file", nas.text(stage.path)); assertEquals(0, nas.deletes)
    }
    @Test fun resumedCommittedMoveRehashesSourceEvenIfMetadataWasPreserved() = runBlocking {
        seed(); nas.failAfterMove = true
        val task = engine().enqueue("MOVE", listOf(source()), destination()); engine().drain()
        val item = journal.items(task).single { it.phase == "COMMITTING" }
        journal.item(item.copy(phase = "COMMITTED"))
        val old = phone.nodes.getValue("input.txt")
        phone.nodes["input.txt"] = old.copy(bytes = "different source!".toByteArray())
        nas.failAfterMove = false; engine().resume(task); engine().drain()
        assertEquals("FAILED", journal.task(task)!!.state)
        assertEquals("different source!", phone.text("input.txt"))
    }

    @Test fun moveFromNasReadsTheSourceOnceToCopyAndOnceBeforeTrash() = runBlocking {
        nas.file("in.bin", "remote original"); phone.folder("down")
        val task = engine().enqueue("MOVE", listOf(StorageLocation("nas", "in.bin")), StorageLocation("phone", "down")); engine().drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertEquals("remote original", phone.text("down/in.bin")); assertFalse(nas.nodes.containsKey("in.bin"))
        // One read to copy and one to confirm the source before it goes to the trash; the stage is read back once.
        assertEquals(2, nas.reads["in.bin"])
        assertEquals(1, phone.reads.filterKeys { it.startsWith("down/.fileexplorer-") }.values.single())
    }
    @Test fun copyToNasReadsTheUploadBackOnce() = runBlocking {
        seed()
        val task = engine().enqueue("COPY", listOf(source()), destination()); engine().drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertEquals(1, nas.reads.filterKeys { it.startsWith("out/.fileexplorer-") }.values.single())
        assertEquals(1, phone.reads["input.txt"])
    }
    @Test fun sourceChangedAfterCopyWithSameMetadataIsNotTrashed() = runBlocking {
        seed()
        val mutating = object : WritableStorageProvider by nas {
            override suspend fun put(location: StorageLocation, length: Long?, input: () -> InputStream, expected: Revision?, createOnly: Boolean, progress: (Long) -> Unit) {
                nas.put(location, length, input, expected, createOnly, progress)
                val old = phone.nodes.getValue("input.txt")
                phone.nodes["input.txt"] = old.copy(bytes = "edited after copy".toByteArray())
            }
        }
        val engine = OperationEngine(journal, { if (it == "phone") phone else mutating }, recordError = { _, _, _ -> })
        val task = engine.enqueue("MOVE", listOf(source()), destination()); engine.drain()
        assertEquals("FAILED", journal.task(task)!!.state)
        assertEquals("edited after copy", phone.text("input.txt"))
        assertTrue(journal.trashRows.values.none { it.state == "TRASHED" })
    }
    @Test fun folderMoveVerifiesNestedTreeBeforeTrashing() = runBlocking {
        phone.folder("tree"); phone.file("tree/a.txt", "a"); phone.folder("tree/sub"); phone.file("tree/sub/b.txt", "b"); phone.file("tree/sub/c.txt", "c")
        nas.folder("out")
        val task = engine().enqueue("MOVE", listOf(StorageLocation("phone", "tree")), destination()); engine().drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertEquals("b", nas.text("out/tree/sub/b.txt")); assertEquals("c", nas.text("out/tree/sub/c.txt"))
        assertFalse(phone.nodes.containsKey("tree"))
        assertEquals("TRASHED", journal.trashRows.values.single().state)
    }
    @Test fun folderChangedDuringFinalVerificationIsNotTrashed() = runBlocking {
        for (removeChild in listOf(false, true)) {
            val journal = FakeJournal(); val phone = MemoryStorage("phone"); val nas = MemoryStorage("nas")
            phone.folder("tree"); phone.file("tree/a.txt", "a"); nas.folder("out")
            var lists = 0
            val changing = object : WritableStorageProvider by phone {
                override suspend fun list(location: StorageLocation): List<FileEntry> {
                    if (location.path == "tree" && ++lists == 3) {
                        if (removeChild) phone.nodes.remove("tree/a.txt") else phone.folder("tree")
                    }
                    return phone.list(location)
                }
            }
            val engine = OperationEngine(journal, { if (it == "phone") changing else nas }, recordError = { _, _, _ -> })
            val task = engine.enqueue("MOVE", listOf(StorageLocation("phone", "tree")), StorageLocation("nas", "out")); engine.drain()
            assertEquals("FAILED", journal.task(task)!!.state)
            assertTrue(phone.nodes.containsKey("tree")); assertTrue(journal.trashRows.isEmpty())
            assertEquals("a", nas.text("out/tree/a.txt"))
        }
    }

    @Test fun copyIntoItsOwnFolderMakesACopyOnlyWhenAskedForANewName() = runBlocking {
        phone.file("docs/report.txt", "original"); phone.folder("docs")
        val engine = engine()
        val copy = engine.enqueue("COPY", listOf(StorageLocation("phone", "docs/report.txt")), StorageLocation("phone", "docs"), ConflictPolicy.RENAME)
        engine.drain()
        assertEquals("COMPLETE", journal.task(copy)!!.state)
        assertEquals("original", phone.text("docs/report (1).txt")); assertEquals("original", phone.text("docs/report.txt"))
        // Any other choice says why nothing happened instead of reporting a silent skip.
        val skip = engine.enqueue("COPY", listOf(StorageLocation("phone", "docs/report.txt")), StorageLocation("phone", "docs"), ConflictPolicy.SKIP)
        engine.drain()
        assertEquals("FAILED", journal.task(skip)!!.state)
        assertTrue(journal.task(skip)!!.message.contains("새 이름으로 보관"))
        assertEquals(setOf("docs", "docs/report.txt", "docs/report (1).txt"), phone.nodes.keys - "")
    }
    @Test fun renamingOnlyTheLetterCaseWorksOnCaseInsensitiveStorage() = runBlocking {
        phone.ignoreCase = true
        phone.file("photo.JPG", "pixels"); phone.folder("trip"); phone.file("trip/a.txt", "inside")
        val engine = engine()
        val file = engine.enqueue("RENAME", listOf(StorageLocation("phone", "photo.JPG")), StorageLocation("phone"), extra = JSONObject().put("name", "photo.jpg"))
        val folder = engine.enqueue("RENAME", listOf(StorageLocation("phone", "trip")), StorageLocation("phone"), extra = JSONObject().put("name", "Trip"))
        engine.drain()
        assertEquals("COMPLETE", journal.task(file)!!.state); assertEquals("COMPLETE", journal.task(folder)!!.state)
        assertEquals(setOf("photo.jpg", "Trip", "Trip/a.txt"), phone.nodes.keys - "")
        assertEquals("pixels", phone.text("photo.jpg")); assertEquals("inside", phone.text("Trip/a.txt"))
    }
    @Test fun aDifferentFileWithTheNewCaseIsNeverReplaced() = runBlocking {
        // Storage that keeps case apart (SFTP) can hold both names; the rename is skipped, nothing overwritten.
        nas.file("a.txt", "lower"); nas.file("A.txt", "upper")
        val engine = engine()
        val task = engine.enqueue("RENAME", listOf(StorageLocation("nas", "a.txt")), StorageLocation("nas"), extra = JSONObject().put("name", "A.txt"))
        engine.drain()
        assertEquals("PARTIAL", journal.task(task)!!.state)
        assertEquals("lower", nas.text("a.txt")); assertEquals("upper", nas.text("A.txt"))
    }
    @Test fun aTaskPausedBeforeItStartsStaysPaused() = runBlocking {
        seed()
        // Paused in the moment between being picked from the queue and starting.
        val racing = object : ExplorerDao by journal {
            override suspend fun nextTask() = journal.nextTask()?.also { journal.task(it.copy(state = "PAUSED", message = "일시정지됨")) }
        }
        val engine = OperationEngine(racing, { if (it == "phone") phone else nas }, recordError = { _, _, _ -> })
        val task = engine.enqueue("COPY", listOf(source()), destination())
        engine.drain()
        assertEquals("PAUSED", journal.task(task)!!.state)
        assertFalse(nas.nodes.containsKey("out/input.txt"))
    }
    @Test fun crossStorageMoveReadsSourceTwiceAndStageOnce() = runBlocking {
        seed()
        val task = engine().enqueue("MOVE", listOf(source()), destination()); engine().drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertEquals("verified original", nas.text("out/input.txt"))
        // Once streamed with its hash, once hashed again before it goes to the trash (it used to be read three times).
        assertEquals(2, phone.reads["input.txt"])
        val stage = decodeLocation(journal.items(task).single { it.stage.isNotEmpty() }.stage)
        // The stage is hashed once after upload, not again before it is renamed into place.
        assertEquals(1, nas.reads[stage.path])
    }
    @Test fun sourceChangedAfterCommitIsStillNotTrashed() = runBlocking {
        seed()
        var changed = false
        val changing = object : WritableStorageProvider by nas {
            override suspend fun move(source: StorageLocation, destination: StorageLocation, expected: Revision?) {
                nas.move(source, destination, expected)
                // Same size and version, different bytes: only the hash can tell.
                if (!changed) { changed = true; val old = phone.nodes.getValue("input.txt"); phone.nodes["input.txt"] = old.copy(bytes = "VERIFIED ORIGINAL".toByteArray()) }
            }
        }
        val engine = OperationEngine(journal, { if (it == "phone") phone else changing }, recordError = { _, _, _ -> })
        val task = engine.enqueue("MOVE", listOf(source()), destination()); engine.drain()
        assertEquals("FAILED", journal.task(task)!!.state)
        assertEquals("VERIFIED ORIGINAL", phone.text("input.txt"))
        assertTrue(journal.trashRows.isEmpty())
    }
    @Test fun sameStorageMergeMovesChildrenByNameAndRemovesEmptiedFolder() = runBlocking {
        phone.folder("tree"); phone.file("tree/a.txt", "a"); phone.folder("tree/sub"); phone.file("tree/sub/c.txt", "c")
        phone.folder("out"); phone.folder("out/tree"); phone.folder("out/tree/sub"); phone.file("out/tree/old.txt", "old")
        val task = engine().enqueue("MOVE", listOf(StorageLocation("phone", "tree")), StorageLocation("phone", "out"), ConflictPolicy.MERGE)
        engine().drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertEquals("a", phone.text("out/tree/a.txt")); assertEquals("c", phone.text("out/tree/sub/c.txt")); assertEquals("old", phone.text("out/tree/old.txt"))
        assertTrue(phone.nodes.keys.none { it == "tree" || it.startsWith("tree/") })
        // Renamed in place: nothing uploaded, nothing hashed, nothing left in the trash.
        assertEquals(0, phone.puts); assertTrue(phone.reads.isEmpty()); assertTrue(journal.trashRows.isEmpty())
    }
    @Test fun sameStorageMergeLeavesCollidingFilesInTheSource() = runBlocking {
        phone.folder("tree"); phone.file("tree/a.txt", "new a"); phone.file("tree/b.txt", "b")
        phone.folder("out"); phone.folder("out/tree"); phone.file("out/tree/a.txt", "existing")
        val task = engine().enqueue("MOVE", listOf(StorageLocation("phone", "tree")), StorageLocation("phone", "out"), ConflictPolicy.MERGE)
        engine().drain()
        assertEquals("PARTIAL", journal.task(task)!!.state)
        assertEquals("existing", phone.text("out/tree/a.txt")); assertEquals("b", phone.text("out/tree/b.txt"))
        assertEquals("new a", phone.text("tree/a.txt")); assertFalse(phone.nodes.containsKey("tree/b.txt"))
        assertEquals(0, phone.puts); assertEquals(0, phone.deletes)
    }
    @Test fun sameStorageMergeKeepsFolderThatGainedFilesMidway() = runBlocking {
        phone.folder("tree"); phone.file("tree/a.txt", "a"); phone.folder("out"); phone.folder("out/tree")
        val sneaky = object : WritableStorageProvider by phone {
            override suspend fun move(source: StorageLocation, destination: StorageLocation, expected: Revision?) {
                phone.move(source, destination, expected)
                if (source.path == "tree/a.txt") phone.file("tree/late.txt", "late")
            }
        }
        val engine = OperationEngine(journal, { if (it == "phone") sneaky else nas }, recordError = { _, _, _ -> })
        val task = engine.enqueue("MOVE", listOf(StorageLocation("phone", "tree")), StorageLocation("phone", "out"), ConflictPolicy.MERGE); engine.drain()
        assertEquals("FAILED", journal.task(task)!!.state)
        assertEquals("late", phone.text("tree/late.txt")); assertEquals("a", phone.text("out/tree/a.txt"))
        assertEquals(0, phone.deletes)
    }
    @Test fun sameStorageReplaceKeepsOldFileInTrashWithoutCopying() = runBlocking {
        seed(); phone.folder("out"); phone.file("out/input.txt", "old")
        val task = engine().enqueue("MOVE", listOf(source()), StorageLocation("phone", "out"), ConflictPolicy.REPLACE); engine().drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertEquals("verified original", phone.text("out/input.txt")); assertFalse(phone.nodes.containsKey("input.txt"))
        // The only write is the trash's own owner.json; the moved file is never staged or read.
        assertEquals(1, phone.puts); assertNull(phone.reads["input.txt"])
        assertTrue(phone.nodes.keys.none { it.endsWith(".part") })
        val backup = journal.trashRows.values.single(); assertEquals("TRASHED", backup.state); assertEquals("old", phone.text(backup.payloadPath))
    }
    @Test fun sameStorageReplaceRefusesTargetChangedAfterPlanning() = runBlocking {
        seed(); phone.folder("out"); phone.file("out/input.txt", "old")
        var looks = 0
        // Planning looks at the target once (conflict and recorded version); the replacement's own check is the second look.
        val racing = object : WritableStorageProvider by phone {
            override suspend fun stat(location: StorageLocation): FileEntry {
                if (location.path == "out/input.txt" && ++looks == 2) phone.file("out/input.txt", "edited elsewhere")
                return phone.stat(location)
            }
        }
        val engine = OperationEngine(journal, { if (it == "phone") racing else nas }, recordError = { _, _, _ -> })
        val task = engine.enqueue("MOVE", listOf(source()), StorageLocation("phone", "out"), ConflictPolicy.REPLACE); engine.drain()
        assertEquals("FAILED", journal.task(task)!!.state)
        assertEquals("edited elsewhere", phone.text("out/input.txt")); assertEquals("verified original", phone.text("input.txt"))
        assertTrue(journal.trashRows.isEmpty())
    }

    class MemoryStorage(private val id: String) : WritableStorageProvider {
        data class Node(val bytes: ByteArray? = null, val version: Long)
        val nodes = linkedMapOf("" to Node(version = 0))
        private var version = 0L
        var corrupt = false; var noSpace = false; var denyMove = false; var failAfterMove = false
        var puts = 0; var deletes = 0
        /** Like shared phone storage: names are found regardless of letter case, but kept as written. */
        var ignoreCase = false
        /** Like a Mac share: a name in NFD and the same name in NFC are one file. */
        var ignoreForm = false
        private fun form(path: String) = if (ignoreForm) java.text.Normalizer.normalize(path, java.text.Normalizer.Form.NFC) else path
        private fun stored(path: String) = if (!ignoreCase && !ignoreForm) path else nodes.keys.firstOrNull { form(it).equals(form(path), ignoreCase) } ?: path
        /** Full or ranged opens per path, to see how often a file is read back. */
        val reads = mutableMapOf<String, Int>()
        override val capabilities = StorageCapabilities(true, true, true)
        fun file(path: String, text: String) { nodes[path] = Node(text.toByteArray(), ++version) }
        fun folder(path: String) { nodes[path] = Node(version = ++version) }
        fun text(path: String) = nodes[path]!!.bytes!!.toString(Charsets.UTF_8)
        private fun location(path: String) = StorageLocation(id, path)
        override suspend fun stat(location: StorageLocation): FileEntry {
            val node = nodes[stored(location.path)] ?: throw StorageException(StorageError.NOT_FOUND, "missing")
            return FileEntry(location, location.path.substringAfterLast('/'), node.bytes == null, node.bytes?.size?.toLong(), node.version, "\"${node.version}\"")
        }
        override suspend fun list(location: StorageLocation) = nodes.keys.filter { it.isNotEmpty() && this.location(it).parent() == location }.map { stat(this.location(it)) }
        override suspend fun openRead(location: StorageLocation) = reads.merge(location.path, 1, Int::plus).let { ReadHandle(ByteArrayInputStream(nodes[location.path]!!.bytes!!), nodes[location.path]!!.bytes!!.size.toLong()) }
        override suspend fun createDirectory(location: StorageLocation) { if (location.path in nodes) throw StorageException(StorageError.CONFLICT, "exists"); folder(location.path) }
        override suspend fun put(location: StorageLocation, length: Long?, input: () -> InputStream, expected: Revision?, createOnly: Boolean, progress: (Long) -> Unit) {
            if (noSpace) throw StorageException(StorageError.NO_SPACE, "full")
            if (createOnly && location.path in nodes) throw StorageException(StorageError.CONFLICT, "exists")
            puts++
            val bytes = input().use { it.readBytes() }
            nodes[location.path] = Node(if (corrupt) bytes + byteArrayOf(0) else bytes, ++version)
            progress(bytes.size.toLong())
        }
        override suspend fun move(source: StorageLocation, destination: StorageLocation, expected: Revision?) {
            if (denyMove) throw StorageException(StorageError.ACCESS, "denied")
            if (expected != null && !expected.matches(stat(source).revision)) throw StorageException(StorageError.CONFLICT, "changed")
            if (stored(destination.path) in nodes) throw StorageException(StorageError.CONFLICT, "exists")
            val from = stored(source.path)
            val moving = nodes.filterKeys { it == from || it.startsWith("$from/") }
            moving.forEach { (path, node) -> nodes.remove(path); nodes[destination.path + path.removePrefix(from)] = node }
            if (failAfterMove) throw StorageException(StorageError.NETWORK, "ack lost")
        }
        override suspend fun delete(location: StorageLocation, expected: Revision?) {
            if (expected != null && !expected.matches(stat(location).revision)) throw StorageException(StorageError.CONFLICT, "changed")
            check(nodes.keys.none { it.startsWith(location.path + "/") })
            deletes++; nodes.remove(location.path)
        }
    }
}
