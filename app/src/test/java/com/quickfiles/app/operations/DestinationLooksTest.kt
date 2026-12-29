package com.quickfiles.app.operations

import com.quickfiles.app.operations.OperationEngineTest.MemoryStorage
import com.quickfiles.app.data.decodeLocation
import com.quickfiles.app.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.InputStream

/** How often a copy to the server looks the target up; each look is one request on a NAS. */
class DestinationLooksTest {
    private val journal = FakeJournal()
    private val phone = MemoryStorage("phone").apply { file("input.txt", "verified original") }
    private val nas = MemoryStorage("nas").apply { folder("out") }
    private val looks = mutableMapOf<String, Int>()
    /** Set to edit the server copy while the new file is uploading, after planning recorded its version. */
    private var duringUpload: (() -> Unit)? = null
    private val counting = object : WritableStorageProvider by nas {
        override suspend fun stat(location: StorageLocation): FileEntry { looks.merge(location.path, 1, Int::plus); return nas.stat(location) }
        override suspend fun put(location: StorageLocation, length: Long?, input: () -> InputStream, expected: Revision?, createOnly: Boolean, progress: (Long) -> Unit) {
            duringUpload?.invoke(); nas.put(location, length, input, expected, createOnly, progress)
        }
    }
    private fun copy(policy: ConflictPolicy) = runBlocking {
        val engine = OperationEngine(journal, { if (it == "phone") phone else counting }, recordError = { _, _, _ -> })
        val task = engine.enqueue("COPY", listOf(StorageLocation("phone", "input.txt")), StorageLocation("nas", "out"), policy); engine.drain()
        journal.task(task)!!.state
    }

    @Test fun aFreshCopyLooksTheTargetUpOnceToPlanAndOnceBeforeCommitting() {
        assertEquals("COMPLETE", copy(ConflictPolicy.SKIP))
        assertEquals("verified original", nas.text("out/input.txt"))
        // Planning used to look it up a second time just to record that it was still absent.
        assertEquals(2, looks["out/input.txt"])
    }
    @Test fun aReplacementRecordsTheVersionFromItsFirstLook() {
        nas.file("out/input.txt", "old")
        assertEquals("COMPLETE", copy(ConflictPolicy.REPLACE))
        assertEquals("verified original", nas.text("out/input.txt"))
        assertEquals("old", nas.text(journal.trashRows.values.single().payloadPath))
        // Once to plan, once before committing and once as it goes to the trash (it used to be four).
        assertEquals(3, looks["out/input.txt"])
    }
    @Test fun aReplacementStillRefusesATargetEditedAfterPlanning() {
        nas.file("out/input.txt", "old")
        duringUpload = { nas.file("out/input.txt", "edited elsewhere"); duringUpload = null }
        assertEquals("FAILED", copy(ConflictPolicy.REPLACE))
        assertEquals("edited elsewhere", nas.text("out/input.txt"))
        assertTrue(journal.trashRows.isEmpty())
    }
    @Test fun aNewNameIsLookedUpOnceToPickItAndOnceBeforeCommitting() {
        nas.file("out/input.txt", "old")
        assertEquals("COMPLETE", copy(ConflictPolicy.RENAME))
        assertEquals("old", nas.text("out/input.txt")); assertEquals("verified original", nas.text("out/input (1).txt"))
        // Picking the name already found it free, so planning no longer asks again (it used to be three).
        assertEquals(2, looks["out/input (1).txt"])
    }
    private fun stageLooks() = looks.filterKeys { it.startsWith("out/.fileexplorer-") }.values.sum()
    @Test fun aFreshCopyDoesNotLookForAStageItHasNotMadeYet() {
        assertEquals("COMPLETE", copy(ConflictPolicy.SKIP))
        // Only the look before the stage is renamed into place; the stage name was new to this run (it used to be two).
        assertEquals(1, stageLooks())
    }
    @Test fun aResumedCopyStillClearsTheStageItLeftBehind() = runBlocking {
        nas.corrupt = true
        val engine = OperationEngine(journal, { if (it == "phone") phone else counting }, recordError = { _, _, _ -> })
        val task = engine.enqueue("COPY", listOf(StorageLocation("phone", "input.txt")), StorageLocation("nas", "out"), ConflictPolicy.SKIP); engine.drain()
        assertEquals("FAILED", journal.task(task)!!.state)
        val item = journal.items(task).single { it.stage.isNotEmpty() }
        assertEquals("STAGING", item.phase); assertTrue(decodeLocation(item.stage).path in nas.nodes)
        nas.corrupt = false; looks.clear()
        engine.resume(task); engine.drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertEquals("verified original", nas.text("out/input.txt"))
        // The resumed run looks for the old stage, deletes it and uploads afresh.
        assertEquals(1, nas.deletes); assertFalse(decodeLocation(item.stage).path in nas.nodes)
        assertEquals(2, stageLooks())
    }
}
