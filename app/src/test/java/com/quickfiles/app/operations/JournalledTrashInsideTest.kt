package com.quickfiles.app.operations

import com.quickfiles.app.data.TrashItem
import com.quickfiles.app.storage.StorageError
import com.quickfiles.app.storage.StorageException
import com.quickfiles.app.storage.StorageLocation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Engine-level check that journalledTrashInside rejects only active trash belonging to the folder's descendants. */
class JournalledTrashInsideTest {
    private val journal = FakeJournal()
    private val phone = OperationEngineTest.MemoryStorage("phone")
    private fun engine() = OperationEngine(journal, { phone }, recordError = { _, _, _ -> })

    private fun trashRow(id: String, directory: String, state: String = "TRASHED") =
        TrashItem(id, "phone", "orig/$id", directory, "$directory/content", "$id.txt", "rev-$id", false, state)

    private suspend fun trashError(path: String, id: String): StorageException? =
        try {
            engine().trash(StorageLocation("phone", path), id)
            null
        } catch (e: StorageException) {
            e
        }

    @Test fun everyActiveStateBlocksDirectoryTrash() = runBlocking {
        val states = listOf("TRASHED", "READY", "PREPARING", "RESTORING", "PURGING", "RESTORED_CLEANING")
        for ((index, state) in states.withIndex()) {
            phone.folder("blocked$index")
            phone.folder("blocked$index/child")
            phone.folder("blocked$index/.fileexplorer-trash-old")
            journal.trash(trashRow("old$index", "blocked$index/.fileexplorer-trash-old", state))
            val error = trashError("blocked$index", "new$index")
            assertNotNull("state $state should block trash", error)
            assertEquals(state, StorageError.BUSY, error!!.kind)
        }
    }

    @Test fun restoredTrashInsideDoesNotBlockDirectoryTrash() = runBlocking {
        phone.folder("restored-folder")
        phone.folder("restored-folder/.fileexplorer-trash-old")
        journal.trash(trashRow("old", "restored-folder/.fileexplorer-trash-old", "RESTORED"))
        assertNull(trashError("restored-folder", "new"))
        assertEquals("TRASHED", journal.trashRows.getValue("new").state)
    }

    @Test fun siblingPrefixTrashDoesNotBlockDirectoryTrash() = runBlocking {
        phone.folder("folder")
        phone.folder("folder2")
        phone.folder("folder2/.fileexplorer-trash-old")
        journal.trash(trashRow("old", "folder2/.fileexplorer-trash-old", "TRASHED"))
        assertNull(trashError("folder", "new"))
        assertEquals("TRASHED", journal.trashRows.getValue("new").state)
    }
}
