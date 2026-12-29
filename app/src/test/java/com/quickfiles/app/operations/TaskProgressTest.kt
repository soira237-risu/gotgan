package com.quickfiles.app.operations

import com.quickfiles.app.data.*
import com.quickfiles.app.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList

class TaskProgressTest {
    private val journal = FakeJournal()
    private val phone = OperationEngineTest.MemoryStorage("phone")
    private val nas = OperationEngineTest.MemoryStorage("nas")
    /** Like [nas], but the upload takes long enough for the engine to report one progress tick. */
    private val slowNas = object : WritableStorageProvider by nas {
        override suspend fun put(location: StorageLocation, length: Long?, input: () -> InputStream, expected: Revision?, createOnly: Boolean, progress: (Long) -> Unit) {
            Thread.sleep(510); progress(1); nas.put(location, length, input, expected, createOnly, progress)
        }
    }

    /** Counts how the engine touches the task row: whole-row reads and writes versus column updates. */
    private class Counting(val inner: FakeJournal) : ExplorerDao by inner {
        var reads = 0; var upserts = 0; var updates = 0; var upsertedPayload = 0L
        override suspend fun task(id: String) = inner.task(id).also { reads++ }
        override suspend fun task(task: FileTask) { upserts++; upsertedPayload += task.payload.length; inner.task(task) }
        override suspend fun progress(id: String, bytes: Long, totalBytes: Long, speed: Long, message: String, updated: Long) = inner.progress(id, bytes, totalBytes, speed, message, updated).also { updates++ }
        override suspend fun progressMessage(id: String, message: String) = inner.progressMessage(id, message).also { updates++ }
        override suspend fun counts(id: String, completed: Int, skipped: Int, failed: Int, message: String, updated: Long) = inner.counts(id, completed, skipped, failed, message, updated).also { updates++ }
    }

    @Test fun folderCopyReadsTheTaskOncePerFileAndNeverRewritesTheWholeRow() = runBlocking {
        phone.folder("album"); repeat(200) { phone.file("album/$it.txt", "photo $it") }; nas.folder("out")
        val counting = Counting(journal)
        val engine = OperationEngine(counting, { if (it == "phone") phone else nas }, recordError = { _, _, _ -> })
        val task = engine.enqueue("COPY", listOf(StorageLocation("phone", "album")), StorageLocation("nas", "out"))
        counting.reads = 0; counting.upserts = 0
        engine.drain()
        println("200 files: reads=${counting.reads} upserts=${counting.upserts} updates=${counting.updates}")
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertEquals("photo 199", nas.text("out/album/199.txt"))
        // Only the start and the finish write the whole row; each file sets its verification message and the folder its counts, each read back once.
        assertEquals(2, counting.upserts)
        assertEquals(200 + 1, counting.updates)
        assertEquals(200 + 2, counting.reads)
    }

    @Test fun progressTickUpdatesItsColumnsAndReadsOnce() = runBlocking {
        phone.file("input.txt", "verified original"); nas.folder("out")
        val counting = Counting(journal)
        val seen = CopyOnWriteArrayList<FileTask>()
        val engine = OperationEngine(counting, { if (it == "phone") phone else slowNas }, recordError = { _, _, _ -> })
        val task = engine.enqueue("COPY", listOf(StorageLocation("phone", "input.txt")), StorageLocation("nas", "out"))
        counting.reads = 0; counting.upserts = 0
        engine.drain { seen += it }
        println("1 tick + 1 file: reads=${counting.reads} upserts=${counting.upserts} updates=${counting.updates}")
        assertEquals("COMPLETE", journal.task(task)!!.state)
        val tick = seen.single { it.message == "전송 중" }
        assertEquals(1L, tick.bytes); assertEquals(17L, tick.totalBytes); assertEquals("RUNNING", tick.state)
        assertEquals("RUNNING", seen.single { it.message == "SHA-256 내용 검증 중" }.state)
        assertEquals(2, counting.upserts)
        assertEquals(3, counting.updates)
        // Start, the tick, the verification message and the file's result.
        assertEquals(4, counting.reads)
    }

    @Test fun manySelectedFilesWriteTheirCountsWithoutRewritingTheRow() = runBlocking {
        repeat(100) { phone.file("photo$it.jpg", "photo $it") }; nas.folder("out")
        val counting = Counting(journal)
        val seen = CopyOnWriteArrayList<FileTask>()
        val engine = OperationEngine(counting, { if (it == "phone") phone else nas }, recordError = { _, _, _ -> })
        val task = engine.enqueue("COPY", (0 until 100).map { StorageLocation("phone", "photo$it.jpg") }, StorageLocation("nas", "out"))
        val payload = journal.task(task)!!.payload.length
        counting.reads = 0; counting.upserts = 0; counting.upsertedPayload = 0
        engine.drain { seen += it }
        println("100 selected files: reads=${counting.reads} upserts=${counting.upserts} updates=${counting.updates} upsertedPayload=${counting.upsertedPayload} (payload $payload chars)")
        val row = journal.task(task)!!
        assertEquals("COMPLETE", row.state); assertEquals(100, row.completed)
        assertEquals("photo 99", nas.text("out/photo99.jpg"))
        // The notification still sees every count, on a row that is still running.
        assertEquals((1..100).toList(), seen.filter { it.state == "RUNNING" }.map { it.completed }.filter { it > 0 }.distinct())
        // Start and finish write the whole row; each file sets its verification message and its count.
        assertEquals(2, counting.upserts)
        assertEquals(2L * payload, counting.upsertedPayload)
        assertEquals(100 + 100, counting.updates)
        assertEquals(1 + 100 + 100, counting.reads)
    }

    @Test fun cancelLandingDuringTheVerificationWriteStaysCancelled() = cancelLandsDuring({ it.message == "SHA-256 내용 검증 중" }, nas)
    @Test fun cancelLandingDuringAProgressTickStaysCancelled() = cancelLandsDuring({ it.message == "전송 중" }, slowNas)
    /** Two files selected: the user cancels while the first file's count is written, and the second file never starts. */
    @Test fun cancelLandingDuringAFileCountStaysCancelled() = cancelLandsDuring({ it.completed == 1 && it.state == "RUNNING" }, nas, listOf("input.txt", "second.txt"))

    /**
     * The user presses Cancel at the moment the engine writes a row that [trigger] matches: pause() stores CANCELLED and cancels the job
     * after the engine has decided to write but before its write reaches the row. The user's choice must survive.
     */
    private fun cancelLandsDuring(trigger: (FileTask) -> Boolean, destination: WritableStorageProvider, files: List<String> = listOf("input.txt")) = runBlocking {
        phone.file("input.txt", "verified original"); phone.file("second.txt", "second original"); nas.folder("out")
        lateinit var engine: OperationEngine
        var job: Job? = null; var pausing: Job? = null
        val racing = object : ExplorerDao by journal {
            override suspend fun task(id: String): FileTask? { if (job == null) job = currentCoroutineContext().job; return journal.task(id) }
            override suspend fun task(task: FileTask) { if (trigger(task)) cancelNow(task.id); journal.task(task) }
            override suspend fun progress(id: String, bytes: Long, totalBytes: Long, speed: Long, message: String, updated: Long): Int { if (trigger(journal.task(id)!!.copy(bytes = bytes, totalBytes = totalBytes, speed = speed, message = message))) cancelNow(id); return journal.progress(id, bytes, totalBytes, speed, message, updated) }
            override suspend fun progressMessage(id: String, message: String): Int { if (trigger(journal.task(id)!!.copy(message = message, speed = 0))) cancelNow(id); return journal.progressMessage(id, message) }
            override suspend fun counts(id: String, completed: Int, skipped: Int, failed: Int, message: String, updated: Long): Int { if (trigger(journal.task(id)!!.copy(completed = completed, skipped = skipped, failed = failed, message = message))) cancelNow(id); return journal.counts(id, completed, skipped, failed, message, updated) }
            fun cancelNow(id: String) {
                if (pausing != null) return
                pausing = CoroutineScope(Dispatchers.Default).launch { engine.pause(id, cancel = true) }
                val started = System.currentTimeMillis()
                while (job?.isCancelled != true) { check(System.currentTimeMillis() - started < 5000) { "pause never cancelled the job" }; Thread.sleep(1) }
            }
        }
        engine = OperationEngine(racing, { if (it == "phone") phone else destination }, recordError = { _, _, _ -> })
        val task = engine.enqueue("COPY", files.map { StorageLocation("phone", it) }, StorageLocation("nas", "out"))
        val running = launch(Dispatchers.Default) { engine.drain() }
        withTimeout(10000) { running.join(); assertNotNull("the race never happened", pausing); pausing!!.join() }
        val row = journal.task(task)!!
        assertEquals("CANCELLED", row.state)
        assertTrue(row.message, row.message.startsWith("취소됨"))
        assertFalse("The cancelled file is never committed", nas.nodes.containsKey("out/${files.last()}"))
    }
}
