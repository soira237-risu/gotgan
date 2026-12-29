package com.quickfiles.app.playback

import com.quickfiles.app.storage.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

/**
 * Opens one data source's file at a byte offset. ExoPlayer reopens the same URI for every load and seek, and every
 * provider's ranged read already checks the revision it is given, so the first stat is remembered and reused. When the
 * remembered revision no longer matches, the file is stat'ed afresh and opened once more, exactly as a first open.
 */
internal class RemoteOpener {
    @Volatile private var known: FileEntry? = null

    suspend fun open(provider: StorageProvider, location: StorageLocation, position: Long): ReadHandle {
        known?.takeIf { it.location == location }?.let { entry ->
            try { return open(provider, location, position, entry, remembered = true) }
            catch (e: StorageException) { if (e.kind != StorageError.CONFLICT) throw e }
        }
        known = null
        val entry = provider.stat(location)
        return open(provider, location, position, entry, remembered = false).also { known = entry }
    }

    private suspend fun open(provider: StorageProvider, location: StorageLocation, position: Long, entry: FileEntry, remembered: Boolean): ReadHandle =
        try { provider.openRead(location, position, entry.revision) }
        catch (e: StorageException) {
            if (e.kind != StorageError.UNSUPPORTED) throw e
            val full = provider.openRead(location, 0, entry.revision)
            try {
                // Servers without a strong tag cannot check the revision themselves; a remembered size must still match the fresh response.
                if (remembered && full.length != null && entry.size != null && full.length != entry.size) throw StorageException(StorageError.CONFLICT, "파일이 변경되었습니다. 다시 열어 주세요.")
                var left = position; val buffer = ByteArray(128 * 1024)
                while (left > 0) { currentCoroutineContext().ensureActive(); val n = full.stream.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt()); if (n < 0) throw IOException("Media offset unavailable"); left -= n }
                ReadHandle(full.stream, entry.size?.minus(position)) { full.close() }
            } catch (failure: Exception) { full.close(); throw failure }
        }
}
