package com.quickfiles.app.operations

import com.quickfiles.app.data.TrashItem
import com.quickfiles.app.storage.LocalStorageProvider
import com.quickfiles.app.storage.StorageError
import com.quickfiles.app.storage.StorageException
import com.quickfiles.app.storage.WebDavProvider
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class DeleteTreeTest {
    @get:Rule val temp = TemporaryFolder()

    private data class Seed(val journal: FakeJournal, val directory: String, val payload: String)

    private fun ownerJson(id: String, source: String, original: String) = JSONObject()
        .put("owner", "com.quickfiles.app.trash.v1").put("id", id).put("source", source)
        .put("original", original).put("deleted", 1L).put("directory", true).toString()

    private suspend fun seedTrash(storage: CountingTreeStorage, id: String = "trash-1", original: String = "photos"): Seed {
        val directory = ".fileexplorer-trash-$id"
        val payload = "$directory/content"
        storage.folder(directory)
        storage.file("$directory/owner.json", ownerJson(id, storage.id, original))
        storage.folder(payload)
        val journal = FakeJournal()
        journal.trash(TrashItem(id, storage.id, original, directory, payload, "content", "", true, "TRASHED"))
        return Seed(journal, directory, payload)
    }

    private suspend fun purge(engine: OperationEngine, id: String) =
        engine.enqueue("PURGE", extra = JSONObject().put("trashIds", JSONArray(listOf(id))))

    @Test fun symlinkedFolderInsideTrashIsDeletedAsALinkAndNeverWalked() = runBlocking {
        val storage = CountingTreeStorage("nas", deletesRecursively = false)
        val seed = seedTrash(storage)
        storage.folder("${seed.payload}/link", link = true)
        storage.file("${seed.payload}/real.txt", "real")
        storage.folder("outside")
        storage.file("outside/keep.txt", "must survive")
        val engine = OperationEngine(seed.journal, { storage }, recordError = { _, _, _ -> })
        val task = purge(engine, "trash-1")
        engine.drain()
        assertEquals("COMPLETE", seed.journal.task(task)!!.state)
        assertNull(seed.journal.trash("trash-1"))
        assertTrue(storage.deletePaths.contains("${seed.payload}/link"))
        assertFalse("A linked folder must not be listed", storage.listPaths.contains("${seed.payload}/link"))
        assertEquals("must survive", storage.nodes.getValue("outside/keep.txt").bytes!!.toString(Charsets.UTF_8))
        assertFalse(storage.nodes.containsKey("${seed.payload}/link"))
        assertFalse(storage.nodes.containsKey(seed.payload))
    }

    @Test fun localDirectoryRevisionChangeAfterDeletingChildrenStillPurges() = runBlocking {
        val root = temp.newFolder("store")
        val id = "local-1"
        val directory = ".fileexplorer-trash-$id"
        val payload = "$directory/content"
        File(root, "$payload/sub").mkdirs()
        File(root, "$payload/sub/a.txt").writeText("a")
        File(root, "$payload/sub/b.txt").writeText("b")
        File(root, "$directory/owner.json").writeText(ownerJson(id, "phone", "photos"))
        File(root, "keep.txt").writeText("keep")
        val provider = LocalStorageProvider(root, "phone", canRead = { true })
        val journal = FakeJournal()
        journal.trash(TrashItem(id, "phone", "photos", directory, payload, "content", "", true, "TRASHED"))
        val engine = OperationEngine(journal, { provider }, recordError = { _, _, _ -> })
        val task = purge(engine, id)
        engine.drain()
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertNull(journal.trash(id))
        assertFalse(File(root, directory).exists())
        assertEquals("keep", File(root, "keep.txt").readText())
    }

    @Test fun concurrentChangeOnRootPayloadFailsCleanlyAndRetryCompletes() = runBlocking {
        for (recursive in listOf(false, true)) {
            val storage = CountingTreeStorage("nas", deletesRecursively = recursive)
            val seed = seedTrash(storage)
            storage.folder("${seed.payload}/sub")
            storage.file("${seed.payload}/sub/a.txt", "a")
            storage.file("${seed.payload}/b.txt", "b")
            var injected = false
            storage.beforeDelete = { location ->
                if (!injected && location.path == seed.payload) {
                    injected = true
                    storage.file("${seed.payload}/late.txt", "late")
                }
            }
            val engine = OperationEngine(seed.journal, { storage }, recordError = { _, _, _ -> })
            val first = purge(engine, "trash-1")
            engine.drain()
            assertEquals("recursive=$recursive", "FAILED", seed.journal.task(first)!!.state)
            assertEquals("PURGING", seed.journal.trash("trash-1")!!.state)
            assertTrue(storage.nodes.containsKey("${seed.payload}/late.txt"))
            val second = purge(engine, "trash-1")
            engine.drain()
            assertEquals("recursive=$recursive", "COMPLETE", seed.journal.task(second)!!.state)
            assertNull(seed.journal.trash("trash-1"))
            assertFalse(storage.nodes.containsKey(seed.payload))
        }
    }

    @Test fun networkFailureBeforeDeleteLeavesPurgingAndRetrySucceeds() = runBlocking {
        for (recursive in listOf(false, true)) {
            val storage = CountingTreeStorage("nas", deletesRecursively = recursive)
            val seed = seedTrash(storage)
            storage.folder("${seed.payload}/sub")
            storage.file("${seed.payload}/sub/a.txt", "a")
            storage.file("${seed.payload}/b.txt", "b")
            var fail = true
            storage.failDelete = { location ->
                if (fail && location.path == seed.payload) {
                    fail = false
                    StorageException(StorageError.NETWORK, "connection dropped")
                } else null
            }
            val engine = OperationEngine(seed.journal, { storage }, recordError = { _, _, _ -> })
            val first = purge(engine, "trash-1")
            engine.drain()
            assertEquals("recursive=$recursive", "FAILED", seed.journal.task(first)!!.state)
            assertEquals("PURGING", seed.journal.trash("trash-1")!!.state)
            assertTrue(storage.nodes.containsKey(seed.payload))
            val second = purge(engine, "trash-1")
            engine.drain()
            assertEquals("recursive=$recursive", "COMPLETE", seed.journal.task(second)!!.state)
            assertNull(seed.journal.trash("trash-1"))
            assertFalse(storage.nodes.containsKey(seed.payload))
        }
    }

    @Test fun lostDeleteAcknowledgementKeepsPurgingAndRetryCompletes() = runBlocking {
        val storage = CountingTreeStorage("nas", deletesRecursively = true)
        val seed = seedTrash(storage)
        storage.file("${seed.payload}/a.txt", "a")
        var fail = true
        storage.afterDelete = { location ->
            if (fail && location.path == seed.payload) {
                fail = false
                throw StorageException(StorageError.NETWORK, "ack lost")
            }
        }
        val engine = OperationEngine(seed.journal, { storage }, recordError = { _, _, _ -> })
        val first = purge(engine, "trash-1")
        engine.drain()
        assertEquals("FAILED", seed.journal.task(first)!!.state)
        assertEquals("PURGING", seed.journal.trash("trash-1")!!.state)
        assertFalse(storage.nodes.containsKey(seed.payload))
        val second = purge(engine, "trash-1")
        engine.drain()
        assertEquals("COMPLETE", seed.journal.task(second)!!.state)
        assertNull(seed.journal.trash("trash-1"))
        assertFalse(storage.nodes.containsKey(seed.directory))
    }

    @Test fun recursiveDeleteNotFoundLeavesPurgingAndRetryCleansContainer() = runBlocking {
        val storage = CountingTreeStorage("nas", deletesRecursively = true)
        val seed = seedTrash(storage)
        storage.file("${seed.payload}/a.txt", "a")
        var lost = true
        storage.beforeDelete = { location ->
            if (lost && location.path == seed.payload) {
                lost = false
                val prefix = "${seed.payload}/"
                storage.nodes.keys.filter { it == seed.payload || it.startsWith(prefix) }.toList().forEach { storage.nodes.remove(it) }
                throw StorageException(StorageError.NOT_FOUND, "folder disappeared")
            }
        }
        val engine = OperationEngine(seed.journal, { storage }, recordError = { _, _, _ -> })
        val first = purge(engine, "trash-1")
        engine.drain()
        assertEquals("FAILED", seed.journal.task(first)!!.state)
        assertEquals("PURGING", seed.journal.trash("trash-1")!!.state)
        assertFalse(storage.nodes.containsKey(seed.payload))
        val second = purge(engine, "trash-1")
        engine.drain()
        assertEquals("COMPLETE", seed.journal.task(second)!!.state)
        assertNull(seed.journal.trash("trash-1"))
        assertFalse(storage.nodes.containsKey(seed.directory))
    }

    @Test fun brokenWebDavConnectionDuringDeleteLeavesPurgingAndRetrySucceeds() = runBlocking {
        val fake = FakeWebDav()
        val id = "dav-net"
        val directory = ".fileexplorer-trash-$id"
        val payload = "$directory/content"
        fake.addFolder(directory)
        fake.addFile("$directory/owner.json", ownerJson(id, "nas", "photos"))
        fake.addFolder(payload)
        repeat(3) { i -> fake.addFile("$payload/f$i.txt", "x") }
        fake.failDeletePath = payload
        fake.failDeleteResponse = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val handshake = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val client = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .readTimeout(5, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
        val server = MockWebServer()
        server.useHttps(handshake.sslSocketFactory(), false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = fake.dispatch(request)
        }
        server.start()
        try {
            val provider = WebDavProvider("nas", server.url("/dav/").newBuilder().host("localhost").build().toString(), "reader", "fixture-password", client)
            val journal = FakeJournal()
            journal.trash(TrashItem(id, "nas", "photos", directory, payload, "content", "", true, "TRASHED"))
            val engine = OperationEngine(journal, { provider }, recordError = { _, _, _ -> })
            val first = purge(engine, id)
            engine.drain()
            assertEquals("FAILED", journal.task(first)!!.state)
            assertEquals("PURGING", journal.trash(id)!!.state)
            assertTrue(fake.exists(payload))
            fake.failDeletePath = null
            val second = purge(engine, id)
            engine.drain()
            assertEquals("COMPLETE", journal.task(second)!!.state)
            assertNull(journal.trash(id))
            assertFalse(fake.exists(directory))
        } finally {
            server.shutdown()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}
