package com.quickfiles.app.operations

import com.quickfiles.app.data.TrashItem
import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.ReadHandle
import com.quickfiles.app.storage.Revision
import com.quickfiles.app.storage.StorageError
import com.quickfiles.app.storage.StorageException
import com.quickfiles.app.storage.StorageLocation
import com.quickfiles.app.storage.WebDavProvider
import com.quickfiles.app.storage.WritableStorageProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.runBlocking

/**
 * Host benchmark for permanent deletion of a trashed tree. It is intentionally neutral about the
 * implementation so the same test produces BEFORE and AFTER measurements.
 */
class DeleteTreeBenchmarkTest {
    @Test fun recursiveProviderPurges500FileTree() = runBlocking {
        for (latencyMs in listOf(0L, 5L)) {
            val result = measureEnginePurge(deletesRecursively = true, latencyMs = latencyMs)
            val line = "BENCH recursive latency=${latencyMs}ms files=500 dirs=10 stat=${result.statCalls} " +
                "list=${result.listCalls} delete=${result.deleteCalls} openRead=${result.openReadCalls} " +
                "totalOps=${result.statCalls + result.listCalls + result.deleteCalls} wallMs=${"%.1f".format(result.wallMs)}"
            report(line)
        }
    }

    @Test fun nonRecursiveProviderPurges500FileTree() = runBlocking {
        for (latencyMs in listOf(0L, 5L)) {
            val result = measureEnginePurge(deletesRecursively = false, latencyMs = latencyMs)
            val line = "BENCH nonrecursive latency=${latencyMs}ms files=500 dirs=10 stat=${result.statCalls} " +
                "list=${result.listCalls} delete=${result.deleteCalls} openRead=${result.openReadCalls} " +
                "totalOps=${result.statCalls + result.listCalls + result.deleteCalls} wallMs=${"%.1f".format(result.wallMs)}"
            report(line)
        }
    }

    @Test fun realWebDavPurges100FileTree() = runBlocking {
        val fake = FakeWebDav()
        val id = "dav-1"
        val directory = ".fileexplorer-trash-$id"
        val payload = "$directory/content"
        fake.addFolder(directory)
        fake.addFile("$directory/owner.json", ownerJson(id, "nas", "photos"))
        fake.addFolder(payload)
        repeat(5) { d ->
            val sub = "$payload/sub$d"
            fake.addFolder(sub)
            repeat(20) { f -> fake.addFile("$sub/f$f.txt", "data-$d-$f") }
        }
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val server = MockWebServer()
        val client = OkHttpClient.Builder().sslSocketFactory(
            HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build().sslSocketFactory(),
            HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build().trustManager,
        ).readTimeout(5, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = fake.dispatch(request)
        }
        server.start()
        try {
            val provider = WebDavProvider("nas", server.url("/dav/").newBuilder().host("localhost").build().toString(), "reader", "fixture-password", client)
            val journal = FakeJournal()
            journal.trash(TrashItem(id, "nas", "photos", directory, payload, "content", "", true, "TRASHED"))
            val engine = OperationEngine(journal, { provider }, recordError = { _, _, _ -> })
            val task = engine.enqueue("PURGE", extra = JSONObject().put("trashIds", JSONArray(listOf(id))))
            val start = System.nanoTime()
            engine.drain()
            val wallMs = (System.nanoTime() - start) / 1_000_000.0
            assertEquals("COMPLETE", journal.task(task)!!.state)
            assertNull(journal.trash(id))
            assertFalse(fake.exists(directory))
            val counts = fake.methodCounts()
            val line = "BENCH webdav-http files=100 dirs=5 propfind=${counts["PROPFIND"] ?: 0} get=${counts["GET"] ?: 0} " +
                "delete=${counts["DELETE"] ?: 0} totalRequests=${counts.values.sum()} wallMs=${"%.1f".format(wallMs)}"
            report(line)
        } finally {
            server.shutdown()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private suspend fun measureEnginePurge(deletesRecursively: Boolean, latencyMs: Long): Result {
        val storage = CountingTreeStorage("nas", deletesRecursively, latencyMs)
        val id = "trash-1"
        val directory = ".fileexplorer-trash-$id"
        val payload = "$directory/content"
        storage.folder(directory)
        storage.file("$directory/owner.json", ownerJson(id, "nas", "photos"))
        storage.folder(payload)
        var current = payload
        repeat(10) { d ->
            current = "$current/d${d + 1}"
            storage.folder(current)
            repeat(50) { f -> storage.file("$current/f$f.txt", "data-$d-$f") }
        }
        val journal = FakeJournal()
        journal.trash(TrashItem(id, "nas", "photos", directory, payload, "content", "", true, "TRASHED"))
        val engine = OperationEngine(journal, { storage }, recordError = { _, _, _ -> })
        val task = engine.enqueue("PURGE", extra = JSONObject().put("trashIds", JSONArray(listOf(id))))
        val start = System.nanoTime()
        engine.drain()
        val wallMs = (System.nanoTime() - start) / 1_000_000.0
        assertEquals("COMPLETE", journal.task(task)!!.state)
        assertNull(journal.trash(id))
        assertFalse(storage.nodes.keys.any { it == payload || it.startsWith("$payload/") })
        assertFalse(storage.nodes.containsKey(directory))
        return Result(storage.statCalls, storage.listCalls, storage.deleteCalls, storage.openReadCalls, wallMs)
    }

    private fun ownerJson(id: String, source: String, original: String): String =
        JSONObject().put("owner", "com.quickfiles.app.trash.v1").put("id", id).put("source", source)
            .put("original", original).put("deleted", 1L).put("directory", true).toString()

    private fun report(line: String) {
        println(line)
        File("build/delete-tree-benchmark.txt").appendText(line + "\n")
    }

    private data class Result(val statCalls: Int, val listCalls: Int, val deleteCalls: Int, val openReadCalls: Int, val wallMs: Double)
}

/** In-memory writable provider with real revision changes (deleting children bumps the folder) and per-call RTT. */
internal class CountingTreeStorage(
    val id: String,
    override val deletesRecursively: Boolean = false,
    var latencyMs: Long = 0,
) : WritableStorageProvider {
    class Node(var bytes: ByteArray?, var isLink: Boolean = false, var version: Long) {
        val isDirectory: Boolean get() = bytes == null
    }

    val nodes = linkedMapOf("" to Node(null, version = 0))
    private var clock = 0L
    var statCalls = 0
    var listCalls = 0
    var deleteCalls = 0
    var openReadCalls = 0
    val listPaths = mutableListOf<String>()
    val deletePaths = mutableListOf<String>()
    var beforeDelete: (suspend (StorageLocation) -> Unit)? = null
    var failDelete: ((StorageLocation) -> Exception?)? = null
    var afterDelete: (suspend (StorageLocation) -> Unit)? = null

    fun folder(path: String, link: Boolean = false) {
        nodes[path] = Node(null, link, ++clock)
        bumpParent(path)
    }
    fun file(path: String, text: String) { nodes[path] = Node(text.toByteArray(Charsets.UTF_8), false, ++clock); bumpParent(path) }
    fun file(path: String, bytes: ByteArray) { nodes[path] = Node(bytes, false, ++clock); bumpParent(path) }
    private fun bumpParent(path: String) {
        val parent = if (path.isEmpty()) null else path.substringBeforeLast('/', "")
        if (parent != null) nodes[parent]?.let { it.version = ++clock }
    }

    private fun loc(path: String) = StorageLocation(id, path)
    private fun entry(path: String, node: Node): FileEntry {
        val location = loc(path)
        return FileEntry(
            location, if (path.isEmpty()) "root" else path.substringAfterLast('/'),
            node.isDirectory, if (node.isDirectory) null else node.bytes!!.size.toLong(),
            node.version, "\"v${node.version}\"", isLink = node.isLink,
        )
    }
    private fun children(path: String) = nodes.keys.filter { it.isNotEmpty() && loc(it).parent() == loc(path) }

    private suspend fun roundTrip() {
        if (latencyMs > 0) delay(latencyMs)
        coroutineContext.ensureActive()
    }

    override suspend fun stat(location: StorageLocation): FileEntry {
        statCalls++; roundTrip()
        val node = nodes[location.path] ?: throw StorageException(StorageError.NOT_FOUND, "missing ${location.path}")
        return entry(location.path, node)
    }

    override suspend fun list(location: StorageLocation): List<FileEntry> {
        listCalls++; listPaths += location.path; roundTrip()
        val node = nodes[location.path] ?: throw StorageException(StorageError.NOT_FOUND, "missing ${location.path}")
        if (!node.isDirectory) throw StorageException(StorageError.UNSUPPORTED, "not a folder")
        return children(location.path).map { entry(it, nodes.getValue(it)) }
    }

    override suspend fun openRead(location: StorageLocation): ReadHandle {
        openReadCalls++; roundTrip()
        val node = nodes[location.path] ?: throw StorageException(StorageError.NOT_FOUND, "missing ${location.path}")
        val bytes = node.bytes ?: throw StorageException(StorageError.READ, "folder")
        return ReadHandle(ByteArrayInputStream(bytes), bytes.size.toLong())
    }

    override suspend fun createDirectory(location: StorageLocation) {
        roundTrip()
        if (nodes.containsKey(location.path)) throw StorageException(StorageError.CONFLICT, "exists")
        folder(location.path)
    }

    override suspend fun put(location: StorageLocation, length: Long?, input: () -> InputStream, expected: Revision?, createOnly: Boolean, progress: (Long) -> Unit) {
        roundTrip()
        if (createOnly && nodes.containsKey(location.path)) throw StorageException(StorageError.CONFLICT, "exists")
        val bytes = input().use { it.readBytes() }
        nodes[location.path] = Node(bytes, false, ++clock)
        progress(bytes.size.toLong())
    }

    override suspend fun move(source: StorageLocation, destination: StorageLocation, expected: Revision?) {
        roundTrip()
        val sourceNode = nodes[source.path] ?: throw StorageException(StorageError.NOT_FOUND, "missing")
        if (expected != null && !expected.matches(entry(source.path, sourceNode).revision)) throw StorageException(StorageError.CONFLICT, "changed")
        if (nodes.containsKey(destination.path)) throw StorageException(StorageError.CONFLICT, "exists")
        val prefix = source.path + "/"
        val moving = nodes.filterKeys { it == source.path || it.startsWith(prefix) }.toList()
        moving.forEach { (path, node) ->
            nodes.remove(path)
            nodes[destination.path + path.removePrefix(source.path)] = Node(node.bytes, node.isLink, ++clock)
        }
    }

    override suspend fun delete(location: StorageLocation, expected: Revision?) {
        deleteCalls++; deletePaths += location.path
        beforeDelete?.invoke(location)
        roundTrip()
        failDelete?.invoke(location)?.let { throw it }
        val node = nodes[location.path] ?: throw StorageException(StorageError.NOT_FOUND, "missing ${location.path}")
        if (expected != null && !expected.matches(entry(location.path, node).revision)) throw StorageException(StorageError.CONFLICT, "changed ${location.path}")
        if (node.isDirectory && !node.isLink) {
            val hasChildren = children(location.path).isNotEmpty()
            if (deletesRecursively) {
                val prefix = location.path + "/"
                nodes.keys.filter { it.startsWith(prefix) }.toList().forEach { nodes.remove(it) }
            } else if (hasChildren) {
                throw StorageException(StorageError.CONFLICT, "folder is not empty: ${location.path}")
            }
        }
        nodes.remove(location.path)
        location.parent()?.path?.let { parent -> nodes[parent]?.let { it.version = ++clock } }
        afterDelete?.invoke(location)
    }
}

/** Minimal stateful WebDAV/HTTP fixture for measuring real request counts from [WebDavProvider]. */
internal class FakeWebDav {
    private class Node(val directory: Boolean, val bytes: ByteArray, var version: Long)
    private val nodes = linkedMapOf("" to Node(true, ByteArray(0), 0))
    private val requests = mutableListOf<String>()
    var failDeletePath: String? = null
    var failDeleteResponse: (() -> MockResponse)? = null
    private var clock = 0L

    private fun parent(path: String): String? = if (path.isEmpty()) null else path.substringBeforeLast('/', "")
    private fun children(path: String) = nodes.keys.filter { it.isNotEmpty() && parent(it) == path }
    private fun etag(node: Node) = "\"v${node.version}\""

    fun addFolder(path: String) {
        require(path.isNotEmpty())
        nodes[path] = Node(true, ByteArray(0), ++clock)
        parent(path)?.let { p -> nodes[p]?.let { it.version = ++clock } }
    }

    fun addFile(path: String, text: String) {
        require(path.isNotEmpty())
        nodes[path] = Node(false, text.toByteArray(Charsets.UTF_8), ++clock)
        parent(path)?.let { p -> nodes[p]?.let { it.version = ++clock } }
    }

    fun exists(path: String) = nodes.containsKey(path)
    fun methodCounts() = requests.groupingBy { it }.eachCount()

    fun dispatch(request: RecordedRequest): MockResponse {
        requests += request.method.orEmpty()
        val segments = request.requestUrl!!.pathSegments
        val path = segments.drop(1).dropLastWhile { it.isEmpty() }.joinToString("/")
        return when (request.method) {
            "PROPFIND" -> propfind(request, path)
            "DELETE" -> delete(request, path)
            "GET" -> get(path)
            else -> MockResponse().setResponseCode(405)
        }
    }

    private fun propfind(request: RecordedRequest, path: String): MockResponse {
        val node = nodes[path] ?: return MockResponse().setResponseCode(404)
        val depth = request.getHeader("Depth") ?: "0"
        val entries = mutableListOf(entryXml(path, node))
        if (depth == "1") for (child in children(path)) entries += entryXml(child, nodes.getValue(child))
        return MockResponse().setResponseCode(207).setBody("<d:multistatus xmlns:d=\"DAV:\">${entries.joinToString("")}</d:multistatus>")
    }

    private fun entryXml(path: String, node: Node): String {
        val encoded = if (path.isEmpty()) "" else path.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val href = "/dav/$encoded" + if (node.directory && path.isNotEmpty()) "/" else ""
        val size = if (node.directory) 0 else node.bytes.size
        return "<d:response><d:href>$href</d:href><d:propstat><d:prop><d:resourcetype>${if (node.directory) "<d:collection/>" else ""}</d:resourcetype><d:getcontentlength>$size</d:getcontentlength><d:getetag>${etag(node)}</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
    }

    private fun delete(request: RecordedRequest, path: String): MockResponse {
        if (path.isEmpty()) return MockResponse().setResponseCode(403)
        if (path == failDeletePath) return failDeleteResponse?.invoke() ?: MockResponse().setResponseCode(503)
        val node = nodes[path] ?: return MockResponse().setResponseCode(404)
        val expected = request.getHeader("If-Match")
        if (expected != null && expected != etag(node)) return MockResponse().setResponseCode(412)
        val prefix = "$path/"
        nodes.keys.filter { it == path || it.startsWith(prefix) }.toList().forEach { nodes.remove(it) }
        parent(path)?.let { p -> nodes[p]?.let { it.version = ++clock } }
        return MockResponse().setResponseCode(204)
    }

    private fun get(path: String): MockResponse {
        val node = nodes[path] ?: return MockResponse().setResponseCode(404)
        if (node.directory) return MockResponse().setResponseCode(405)
        return MockResponse().setResponseCode(200).setBody(String(node.bytes, Charsets.UTF_8))
    }
}
