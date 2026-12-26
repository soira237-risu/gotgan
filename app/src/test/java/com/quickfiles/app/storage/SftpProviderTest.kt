package com.quickfiles.app.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.common.SftpConstants
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import com.quickfiles.app.operations.FakeJournal
import com.quickfiles.app.operations.OperationEngine
import org.json.JSONArray
import org.json.JSONObject

/** Runs the provider against a real SFTP server (Apache MINA SSHD) serving a temporary folder. */
class SftpProviderTest {
    @get:Rule val temp = TemporaryFolder()
    private val servers = mutableListOf<SshServer>()
    private class MemoryKeys : HostKeys {
        val keys = HashMap<String, String>()
        override suspend fun known(host: String) = keys[host]
        override suspend fun trust(host: String, key: String) { keys.putIfAbsent(host, key) }
    }

    /** Every password a test server was sent, so tests can check that an unverified server never gets one. */
    private val passwordsSent = mutableListOf<String>()

    private fun server(root: File, keyFile: File, port: Int = 0, listener: SftpEventListener? = null): SshServer = SshServer.setUpDefaultServer().apply {
        this.port = port; host = "127.0.0.1"
        keyPairProvider = SimpleGeneratorHostKeyProvider(keyFile.toPath()).apply { algorithm = "EC" }
        setPasswordAuthenticator { user, password, _ -> synchronized(passwordsSent) { passwordsSent += password }; user == "dj" && password == "secret" }
        fileSystemFactory = VirtualFileSystemFactory(root.toPath())
        subsystemFactories = listOf(SftpSubsystemFactory().apply { listener?.let { addSftpEventListener(it) } })
        start()
    }.also { servers += it }

    @After fun stop() { servers.forEach { it.stop(true) } }

    /** Holds the server's reply to the next request of [type] once armed, so the client gives up while it is still on the way. */
    private class Stall(private val type: Int, private val millis: Long = 600) : SftpEventListener {
        val armed = AtomicInteger(0); val holding = CountDownLatch(1)
        override fun received(session: ServerSession, type: Int, id: Int) {
            if (type == this.type && armed.compareAndSet(1, 0)) { holding.countDown(); Thread.sleep(millis) }
        }
    }

    /** First connection: stops before signing in, and the user accepts the key it reports. */
    private fun firstConnect(sftp: SftpProvider, keys: MemoryKeys, sourceId: String = "nas"): UnverifiedHostKeyException = runBlocking {
        val sent = synchronized(passwordsSent) { passwordsSent.size }
        val unverified = runCatching { sftp.list(StorageLocation(sourceId)) }.exceptionOrNull() as UnverifiedHostKeyException
        assertEquals(StorageError.TLS, unverified.kind)
        assertTrue(unverified.fingerprint.startsWith("SHA256:"))
        assertTrue("an unknown server key must not be trusted on its own", keys.keys.isEmpty())
        assertEquals("no password may reach a server whose key is unverified", sent, synchronized(passwordsSent) { passwordsSent.size })
        keys.trust(unverified.host, unverified.key)
        unverified
    }

    @Test fun browsesReadsAndWritesLikeTheOtherProviders() = runBlocking {
        val root = temp.newFolder("srv"); File(root, "Music").mkdirs()
        File(root, "Music/song*?.mp3").writeBytes(ByteArray(5000) { it.toByte() })
        val server = server(root, File(temp.root, "host.key"))
        val keys = MemoryKeys()
        val sftp = SftpProvider("nas", "sftp://127.0.0.1:${server.port}/", "dj", "secret", keys)
        try {
            val accepted = firstConnect(sftp, keys)
            assertEquals("[127.0.0.1]:${server.port}", accepted.host)
            assertEquals(listOf("Music"), sftp.list(StorageLocation("nas")).map { it.name })
            assertEquals(1, keys.keys.size)
            val song = sftp.list(StorageLocation("nas", "Music")).single()
            assertEquals("song*?.mp3", song.name); assertEquals(5000L, song.size)
            assertNotNull("SFTP revisions must allow verified edits", song.revision.strongEtag)
            // Ranged reads start where asked, and names with glob characters are taken literally.
            val tail = sftp.openRead(song.location, 4990, song.revision).use { it.stream.readBytes() }
            assertArrayEquals(ByteArray(10) { (4990 + it).toByte() }, tail)

            val folder = StorageLocation("nas", "Docs")
            sftp.createDirectory(folder)
            assertThrows(StorageException::class.java) { runBlocking { sftp.createDirectory(folder) } }
            val stage = folder.child(".part")
            var progress = 0L
            sftp.put(stage, 11, { ByteArrayInputStream("hello there".toByteArray()) }, progress = { progress = it })
            assertEquals(11L, progress)
            val e = runCatching { sftp.put(stage, 1, { ByteArrayInputStream(byteArrayOf(1)) }) }.exceptionOrNull() as StorageException
            assertEquals(StorageError.CONFLICT, e.kind)
            sftp.move(stage, folder.child("note.txt"), sftp.stat(stage).revision)
            assertEquals("hello there", File(root, "Docs/note.txt").readText())
            // Moving onto an existing name is refused, never overwritten.
            sftp.put(stage, 1, { ByteArrayInputStream(byteArrayOf(1)) })
            assertEquals(StorageError.CONFLICT, (runCatching { sftp.move(stage, folder.child("note.txt"), null) }.exceptionOrNull() as StorageException).kind)
            sftp.delete(stage, sftp.stat(stage).revision)
            // Directory delete is not recursive.
            assertTrue(runCatching { sftp.delete(folder, sftp.stat(folder).revision) }.isFailure)
            assertTrue(File(root, "Docs/note.txt").exists())
            val stale = sftp.stat(folder.child("note.txt")).revision.copy(etag = "\"other\"")
            assertEquals(StorageError.CONFLICT, (runCatching { sftp.delete(folder.child("note.txt"), stale) }.exceptionOrNull() as StorageException).kind)
            sftp.delete(folder.child("note.txt"), sftp.stat(folder.child("note.txt")).revision)
            sftp.delete(folder, sftp.stat(folder).revision)
            assertFalse(File(root, "Docs").exists())
            assertEquals(StorageError.NOT_FOUND, (runCatching { sftp.stat(folder) }.exceptionOrNull() as StorageException).kind)
        } finally { sftp.close() }
    }

    @Test fun folderLinksAreNeverWalkedByEmptyTrashCopyOrZip() = runBlocking {
        val root = temp.newFolder("links")
        File(root, "docs").mkdirs(); File(root, "docs/keep.txt").writeText("must survive")
        File(root, "photos").mkdirs(); File(root, "photos/a.jpg").writeText("photo")
        // One link reaches outside the folder, one loops back up the tree.
        Files.createSymbolicLink(File(root, "photos/backup").toPath(), Paths.get("../docs"))
        Files.createSymbolicLink(File(root, "photos/up").toPath(), Paths.get(".."))
        File(root, "copies").mkdirs()
        val server = server(root, File(temp.root, "links.key"))
        val keys = MemoryKeys()
        val sftp = SftpProvider("nas", "sftp://127.0.0.1:${server.port}/", "dj", "secret", keys)
        val journal = FakeJournal()
        val engine = OperationEngine(journal, { sftp }, workRoot = temp.newFolder("work"), recordError = { _, _, _ -> })
        try {
            firstConnect(sftp, keys)
            val listed = sftp.list(StorageLocation("nas", "photos")).associateBy { it.name }
            assertTrue(listed.getValue("backup").isLinkedDirectory); assertTrue(listed.getValue("up").isLinkedDirectory)
            assertFalse(listed.getValue("a.jpg").isLink)
            assertTrue(sftp.stat(StorageLocation("nas", "photos/backup")).isLinkedDirectory)

            // Copying the folder copies its own files and leaves the links out instead of looping.
            val copy = engine.enqueue("COPY", listOf(StorageLocation("nas", "photos")), StorageLocation("nas", "copies"))
            engine.drain()
            assertEquals("photo", File(root, "copies/photos/a.jpg").readText())
            assertFalse(File(root, "copies/photos/backup").exists()); assertFalse(File(root, "copies/photos/up").exists())
            assertEquals("PARTIAL", journal.task(copy)!!.state)

            val zip = engine.enqueue("ZIP", listOf(StorageLocation("nas", "photos")), StorageLocation("nas", "photos.zip"))
            engine.drain()
            assertEquals("COMPLETE", journal.task(zip)!!.state)
            val names = java.util.zip.ZipFile(File(root, "photos.zip")).use { z -> z.entries().toList().map { it.name } }
            assertEquals(listOf("photos/", "photos/a.jpg"), names.sorted())

            // Emptying the trash removes the links themselves and nothing they point to.
            engine.enqueue("TRASH", listOf(StorageLocation("nas", "photos"))); engine.drain()
            val trash = journal.trashRows.values.single()
            val purge = engine.enqueue("PURGE", extra = JSONObject().put("trashIds", JSONArray(listOf(trash.id))))
            engine.drain()
            assertEquals("COMPLETE", journal.task(purge)!!.state)
            assertEquals("must survive", File(root, "docs/keep.txt").readText())
            assertFalse(File(root, trash.directory).exists())
            assertTrue(File(root, "copies/photos/a.jpg").exists())
        } finally { sftp.close() }
    }

    @Test fun aCancelledRequestNeverHandsItsLateReplyToTheNextOne() = runBlocking {
        val root = temp.newFolder("stall")
        File(root, "a.bin").writeBytes(ByteArray(1)); File(root, "b.bin").writeBytes(ByteArray(2222))
        val stall = Stall(SftpConstants.SSH_FXP_LSTAT)
        val server = server(root, File(temp.root, "stall.key"), listener = stall)
        val keys = MemoryKeys()
        val sftp = SftpProvider("nas", "sftp://127.0.0.1:${server.port}/", "dj", "secret", keys)
        val a = StorageLocation("nas", "a.bin"); val b = StorageLocation("nas", "b.bin")
        try {
            firstConnect(sftp, keys)
            assertEquals(listOf("a.bin", "b.bin"), sftp.list(StorageLocation("nas")).map { it.name }.sorted()) // leaves one idle channel
            stall.armed.set(1)
            val cancelled = launch(Dispatchers.IO) { runCatching { sftp.stat(a) } }
            assertTrue(stall.holding.await(5, TimeUnit.SECONDS)); Thread.sleep(100)
            cancelled.cancelAndJoin()
            Thread.sleep(700) // the reply to the cancelled lstat has arrived by now
            // Every later answer belongs to its own request: the channel that lost track was not reused.
            repeat(3) { assertEquals(2222L, sftp.stat(b).size); assertEquals(1L, sftp.stat(a).size) }
            assertEquals(mapOf("a.bin" to 1L, "b.bin" to 2222L), sftp.list(StorageLocation("nas")).associate { it.name to it.size })
        } finally { sftp.close() }
    }

    @Test fun refusesWrongPasswordAndChangedServerKey() = runBlocking {
        val root = temp.newFolder("srv")
        val first = server(root, File(temp.root, "a.key"))
        val keys = MemoryKeys()
        val wrong = SftpProvider("nas", "sftp://127.0.0.1:${first.port}/", "dj", "nope", keys)
        firstConnect(wrong, keys)
        assertEquals(StorageError.AUTH, (runCatching { wrong.list(StorageLocation("nas")) }.exceptionOrNull() as StorageException).kind)
        wrong.close()
        SftpProvider("nas", "sftp://127.0.0.1:${first.port}/", "dj", "secret", keys).apply { list(StorageLocation("nas")); close() }
        val port = first.port
        first.stop(true)
        // Same address, different key: an impostor must not get the password.
        server(root, File(temp.root, "b.key"), port)
        val again = SftpProvider("nas", "sftp://127.0.0.1:$port/", "dj", "secret", keys)
        val sent = synchronized(passwordsSent) { passwordsSent.size }
        val refused = runCatching { again.list(StorageLocation("nas")) }.exceptionOrNull() as StorageException
        assertEquals(StorageError.TLS, refused.kind)
        assertFalse("a changed key is refused, not offered for trust again", refused is UnverifiedHostKeyException)
        assertTrue(refused.message!!.contains("SHA256:"))
        assertEquals(sent, synchronized(passwordsSent) { passwordsSent.size })
        again.close()
    }

    @Test fun addressesAreValidatedAndCanonical() {
        assertEquals("sftp://host:2222/home/dj/", RemoteAddress.parse("sftp://host:2222/home/dj").toString())
        val share = RemoteAddress.parse("smb://nas.local/%EA%B3%B5%EC%9C%A0/a%20b")
        assertEquals(listOf("공유", "a b"), share.segments)
        assertEquals(share, RemoteAddress.parse(share.toString()))
        assertEquals("[h]:2222", RemoteAddress.parse("sftp://h:2222/").hostKey)
        assertEquals("h", RemoteAddress.parse("sftp://h/").hostKey)
        assertThrows(IllegalArgumentException::class.java) { RemoteAddress.parse("smb://nas.local/") }
        assertThrows(IllegalArgumentException::class.java) { RemoteAddress.parse("sftp://user:pw@host/") }
        assertThrows(IllegalArgumentException::class.java) { RemoteAddress.parse("sftp://host/a/../b") }
        assertEquals(Protocol.WEBDAV, Protocol.of("https://x/")); assertEquals(Protocol.SMB, Protocol.of("SMB://x/s"))
    }
}
