package com.quickfiles.app.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Host benchmark for random-access reads of vault files. Prints wall time and bytes written to the
 * decrypted-copy folder (`openRoot`) for small (1 MiB), medium (16 MiB) and large (64 MiB) files.
 */
private fun patternByteOf(position: Long, seed: Int): Byte = ((position * 31 + seed) shr 3).toByte()

class VaultRangeBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeGuard : Vault.KeyGuard {
        private val key = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")
        private fun cipher(mode: Int, iv: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, key, GCMParameterSpec(128, iv)) }
        override fun wrap(key: ByteArray): ByteArray {
            val iv = ByteArray(12).also(SecureRandom()::nextBytes); return iv + cipher(Cipher.ENCRYPT_MODE, iv).doFinal(key)
        }
        override fun unwrap(wrapped: ByteArray): ByteArray =
            cipher(Cipher.DECRYPT_MODE, wrapped.copyOf(12)).doFinal(wrapped, 12, wrapped.size - 12)
    }

    private class PatternStream(private val size: Long, private val seed: Int, private var position: Long = 0) : InputStream() {
        override fun read(): Int {
            if (position >= size) return -1
            val value = patternByteOf(position, seed).toInt() and 0xFF
            position++
            return value
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (position >= size) return -1
            val count = minOf(len.toLong(), size - position).toInt()
            for (i in 0 until count) b[off + i] = patternByteOf(position++, seed)
            return count
        }
    }

    private class GeneratedFiles(private val sizes: Map<String, Long>) : StorageProvider {
        private fun seed(path: String) = path.hashCode()
        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation): FileEntry {
            val size = sizes[location.path] ?: throw StorageException(StorageError.NOT_FOUND, "missing")
            return FileEntry(location, location.path.substringAfterLast('/'), false, size, 1000L)
        }
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            val size = sizes[location.path] ?: throw StorageException(StorageError.NOT_FOUND, "missing")
            return ReadHandle(PatternStream(size, seed(location.path), offset), size - offset)
        }
    }

    private fun bytesUnder(dir: File): Long =
        if (!dir.exists()) 0L else dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun resetOpen(openRoot: File) {
        openRoot.deleteRecursively()
    }

    private suspend fun readRange(vault: Vault, location: StorageLocation, offset: Long, count: Int): Int {
        var total = 0
        val buffer = ByteArray(count)
        vault.provider.openRead(location, offset, null).use { handle ->
            while (total < count) {
                val n = handle.stream.read(buffer, total, count - total)
                if (n < 0) break
                total += n
            }
        }
        return total
    }

    private suspend fun timed(vault: Vault, openRoot: File, location: StorageLocation, label: String, block: suspend () -> Unit) {
        val start = System.nanoTime()
        block()
        val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
        val written = bytesUnder(openRoot)
        println(String.format(java.util.Locale.ROOT, "BENCH %-12s ms=%.2f bytesWrittenToOpenRoot=%d", label, elapsedMs, written))
    }

    @Test fun measureRangeRead() = runBlocking {
        val sizes = linkedMapOf("1 MiB" to 1L * 1024 * 1024, "16 MiB" to 16L * 1024 * 1024, "64 MiB" to 64L * 1024 * 1024)
        val source = GeneratedFiles(sizes.mapKeys { "video/${it.key}.bin" })
        val root = temp.newFolder("vault")
        val openRoot = File(temp.root, "vault-open")
        val vault = Vault(root, openRoot, FakeGuard())
        vault.unlock()

        // Seed once, outside all timed regions.
        val items = sizes.map { (name, size) ->
            val location = StorageLocation(LOCAL_SOURCE, "video/$name.bin")
            name to vault.add(source, source.stat(location))
        }.toMap()

        for ((name, item) in items) {
            val size = item.size
            val location = item.location

            resetOpen(openRoot)
            var read = 0
            timed(vault, openRoot, location, "head $name") { read = readRange(vault, location, 0, 4096) }
            assertEquals(4096, read)

            resetOpen(openRoot)
            timed(vault, openRoot, location, "tail $name") { read = readRange(vault, location, size - 4096, 4096) }
            assertEquals(4096, read)

            resetOpen(openRoot)
            val offsets = listOf(0L, size / 4, size / 2, size - 4096)
            timed(vault, openRoot, location, "seek $name") {
                for (offset in offsets) read = readRange(vault, location, offset, 4096)
            }
            assertEquals(4096, read)
        }
    }
}
