package com.quickfiles.app.viewer

import android.content.*
import android.graphics.Bitmap
import android.os.*
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import android.util.LruCache
import com.quickfiles.app.AppGraph
import com.quickfiles.app.storage.FileEntry
import kotlinx.coroutines.*
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

class PdfDocument private constructor(private val context: Context, private val connection: ServiceConnection,
    private val service: IPdfService, private val input: ParcelFileDescriptor, private val thread: HandlerThread,
    private val channel: SeekableByteChannel, val pages: Int) : Closeable {
    /** Recently rendered pages, so scrolling back to a page shows it again without rendering it again. */
    // Sized from the dimensions, which stay readable after a caller recycles a page it was given; byteCount drops to 0
    // then, and LruCache refuses a size that changes while the entry is cached.
    private val rendered = object : LruCache<Long, Bitmap>(RENDER_CACHE_BYTES) { override fun sizeOf(key: Long, value: Bitmap) = value.width * value.height * 4 }
    private val queue = PdfRenderQueue()

    suspend fun render(page: Int, width: Int): Bitmap = withContext(Dispatchers.IO) {
        val key = page.toLong() shl 32 or width.toLong()
        queue.render(cached = {
            rendered.get(key)?.let { if (!it.isRecycled) it else { rendered.remove(key); null } }
        }, store = { rendered.put(key, it) }) {
            val (read, write) = ParcelFileDescriptor.createPipe()
            coroutineScope {
                // The service writes into the pipe while this side reads, so neither waits on a full pipe buffer.
                val pixels = async { ParcelFileDescriptor.AutoCloseInputStream(read).use { readPage(java.io.DataInputStream(it.buffered(256 * 1024))) } }
                try { write.use { service.render(page, width, it) } } catch (e: Exception) { pixels.cancel(); throw e }
                pixels.await()
            }
        }
    }
    override fun close() {
        queue.close()
        rendered.evictAll()
        runCatching { service.close() }; runCatching { context.unbindService(connection) }
        runCatching { input.close() }; runCatching { channel.close() }; thread.quitSafely()
    }
    companion object {
        private val RENDER_CACHE_BYTES = (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(64L * 1024 * 1024).toInt()

        /** Reads one page the isolated service rendered. The service is untrusted, so the size is checked before allocating. */
        internal fun readPage(input: java.io.DataInputStream): Bitmap {
            val w = input.readInt(); val h = input.readInt()
            if (w !in 1..PDF_MAX_WIDTH || h !in 1..PDF_MAX_HEIGHT) throw java.io.IOException("PDF 페이지 크기가 올바르지 않습니다.")
            val bytes = ByteArray(w * h * 4); input.readFully(bytes)
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(ByteBuffer.wrap(bytes)) }
        }

        suspend fun open(context: Context, entry: FileEntry): PdfDocument = withContext(Dispatchers.IO) {
            val graph = AppGraph.get(context)
            val channel = graph.cache.channel(graph.repository.provider(entry.location.sourceId), entry)
            val thread = HandlerThread("pdf-range").apply { start() }
            var input: ParcelFileDescriptor? = null
            var bound = false
            val ready = CompletableDeferred<IPdfService>()
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) { ready.complete(IPdfService.Stub.asInterface(binder)) }
                override fun onServiceDisconnected(name: ComponentName) { ready.completeExceptionally(IllegalStateException("PDF 처리 프로세스가 종료되었습니다.")) }
                override fun onNullBinding(name: ComponentName) { ready.completeExceptionally(IllegalStateException("PDF 서비스를 시작하지 못했습니다.")) }
            }
            try {
                input = context.getSystemService(StorageManager::class.java).openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY,
                    object : ProxyFileDescriptorCallback() {
                        override fun onGetSize() = channel.size()
                        override fun onRead(offset: Long, size: Int, data: ByteArray): Int = try {
                            synchronized(channel) { readFully(channel, offset, data, size) }
                        } catch (_: Exception) { throw ErrnoException("pdf_read", OsConstants.EIO) }
                        override fun onRelease() { channel.close() }
                    }, Handler(thread.looper))
                bound = context.bindService(Intent(context, PdfService::class.java), connection, Context.BIND_AUTO_CREATE)
                check(bound)
                val service = withTimeout(20000) { ready.await() }
                val count = service.open(input)
                PdfDocument(context, connection, service, input, thread, channel, count)
            } catch (e: Exception) {
                if (bound) context.unbindService(connection)
                input?.close(); channel.close(); thread.quitSafely(); throw e
            }
        }
    }
}

/**
 * Client-side gate in front of the remote `@Synchronized` [IPdfService.render].
 *
 * Compose cancels a page's render coroutine as soon as it leaves the viewport, but a cancelled
 * coroutine already inside the synchronous Binder call stays queued on the remote lock. Waiting
 * for the single permit before entering Binder removes cancelled requests from the queue without
 * ever crossing IPC, lets only one render be in flight instead of dozens, and re-checks the page
 * cache after acquiring it so duplicate requests for the same page and width render once.
 */
internal class PdfRenderQueue : Closeable {
    private val lock = Any()
    private var busy = false
    @Volatile private var closed = false
    private val waiters = ArrayDeque<Waiter>()

    private class Waiter {
        lateinit var cont: CancellableContinuation<Unit>
        // Both flags are guarded by lock.
        var owned = false
        var queued = false
    }

    suspend fun <T> render(cached: () -> T?, store: (T) -> Unit, block: suspend () -> T): T {
        cached()?.let { return it }
        val permit = acquire()
        try {
            currentCoroutineContext().ensureActive()
            if (closed) throw IOException("PDF 문서가 닫혔습니다.")
            cached()?.let { return it }
            currentCoroutineContext().ensureActive()
            val result = block()
            store(result)
            return result
        } finally {
            release(permit)
        }
    }

    private suspend fun acquire(): Waiter {
        val waiter = Waiter()
        suspendCancellableCoroutine<Unit> { cont ->
            waiter.cont = cont
            var closedNow = false
            // Only the immediate grant resumes here. A queued waiter may already have been handed the permit, and resumed,
            // by release() on another thread before this block ends.
            var granted = false
            synchronized(lock) {
                when {
                    closed -> closedNow = true
                    !busy -> { busy = true; waiter.owned = true; granted = true }
                    else -> { waiter.queued = true; waiters.addLast(waiter) }
                }
            }
            if (closedNow) {
                cont.resumeWith(Result.failure(IOException("PDF 문서가 닫혔습니다.")))
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation {
                var next: Waiter? = null
                synchronized(lock) {
                    if (waiter.owned) {
                        waiter.owned = false
                        busy = false
                        next = takeNextLocked()
                    } else if (waiter.queued) {
                        waiters.remove(waiter)
                        waiter.queued = false
                    }
                }
                next?.cont?.resumeWith(Result.success(Unit))
            }
            if (granted) cont.resumeWith(Result.success(Unit))
        }
        return waiter
    }

    /** Must be called while holding [lock]. */
    private fun takeNextLocked(): Waiter? {
        if (closed) return null
        val next = waiters.removeFirstOrNull() ?: return null
        next.queued = false
        next.owned = true
        busy = true
        return next
    }

    private fun release(waiter: Waiter) {
        var next: Waiter? = null
        synchronized(lock) {
            if (!waiter.owned) return
            waiter.owned = false
            busy = false
            next = takeNextLocked()
        }
        next?.cont?.resumeWith(Result.success(Unit))
    }

    override fun close() {
        val pending = ArrayList<Waiter>()
        synchronized(lock) {
            if (closed) return
            closed = true
            pending.addAll(waiters)
            waiters.clear()
            pending.forEach { it.queued = false }
        }
        pending.forEach { it.cont.resumeWith(Result.failure(IOException("PDF 문서가 닫혔습니다."))) }
    }
}
