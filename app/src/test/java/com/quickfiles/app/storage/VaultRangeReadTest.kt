package com.quickfiles.app.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

class VaultRangeReadTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeGuard : Vault.KeyGuard {
        private val key = SecretKeySpec(ByteArray(32) { (it + 3).toByte() }, "AES")
        private fun cipher(mode: Int, iv: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, key, GCMParameterSpec(128, iv)) }
        override fun wrap(key: ByteArray): ByteArray {
            val iv = ByteArray(12).also(SecureRandom()::nextBytes); return iv + cipher(Cipher.ENCRYPT_MODE, iv).doFinal(key)
        }
        override fun unwrap(wrapped: ByteArray): ByteArray =
            cipher(Cipher.DECRYPT_MODE, wrapped.copyOf(12)).doFinal(wrapped, 12, wrapped.size - 12)
    }

    private class Files(private val files: Map<String, ByteArray>) : StorageProvider {
        override suspend fun list(location: StorageLocation) = emptyList<FileEntry>()
        override suspend fun stat(location: StorageLocation): FileEntry {
            val bytes = files[location.path] ?: throw StorageException(StorageError.NOT_FOUND, "없음")
            return FileEntry(location, location.path.substringAfterLast('/'), false, bytes.size.toLong(), 1000L)
        }
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            val bytes = files[location.path] ?: throw StorageException(StorageError.NOT_FOUND, "없음")
            val start = offset.coerceAtMost(bytes.size.toLong()).toInt()
            return ReadHandle(ByteArrayInputStream(bytes, start, bytes.size - start), (bytes.size - offset).coerceAtLeast(0))
        }
    }

    private fun encrypt(key: SecretKey, plain: ByteArray): ByteArray =
        ByteArrayOutputStream().also { VaultCipher.encrypt(key, plain.inputStream(), it) }.toByteArray()

    private var fileNo = 0
    private fun writeFile(bytes: ByteArray): File =
        File(temp.root, "sealed-${fileNo++}.bin").apply { writeBytes(bytes) }

    private fun assertInvalid(key: SecretKey, file: File, expected: Long?, offset: Long = 0) {
        try {
            VaultCipher.openDecryptStream(file, key, offset, expected).use { it.readBytes() }
            fail("Damaged vault data must not decrypt (expected=$expected, offset=$offset)")
        } catch (e: StorageException) {
            assertEquals(StorageError.INVALID_RESPONSE, e.kind)
        }
    }

    private fun flipped(bytes: ByteArray, index: Int): ByteArray =
        bytes.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }

    private fun bytesUnder(dir: File): Long =
        if (!dir.exists()) 0L else dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    @Test fun providerStreamsEveryRangeExactlyLikeFullDecrypt() = runBlocking {
        val chunk = VaultCipher.CHUNK
        val sizes = listOf(0, 1, chunk - 1, chunk, chunk + 1, 3 * chunk, 3 * chunk + 17)
        for (size in sizes) {
            val root = temp.newFolder("vault-$size")
            val openRoot = File(temp.root, "open-$size")
            val vault = Vault(root, openRoot, FakeGuard()).apply { unlock() }
            val plain = Random(size + 11).nextBytes(size)
            val path = "dir/file-$size.bin"
            val source = Files(mapOf(path to plain))
            val item = vault.add(source, source.stat(StorageLocation(LOCAL_SOURCE, path)))
            val location = item.location
            assertEquals("openRead must not create decrypted copies", 0L, bytesUnder(openRoot))

            val offsets = setOf(0L, 1L, chunk - 1L, chunk.toLong(), chunk + 1L, size - 1L, size.toLong(), size + 100L)
                .filter { it >= 0 }
            for (offset in offsets) {
                val expected = if (offset >= size) ByteArray(0) else plain.copyOfRange(offset.toInt(), size)
                vault.provider.openRead(location, offset, null).use { handle ->
                    assertEquals("length at size=$size offset=$offset", (size - offset).coerceAtLeast(0L), handle.length)
                    assertArrayEquals("range at size=$size offset=$offset", expected, handle.stream.readBytes())
                }
            }

            val full = vault.open(item).readBytes()
            assertArrayEquals("full decrypt at size=$size", plain, full)
            for (offset in listOf(0L, 1L, (chunk - 1).toLong(), chunk.toLong(), chunk + 1L).filter { it <= size }) {
                vault.provider.openRead(location, offset, null).use { handle ->
                    assertArrayEquals(
                        "stream parity with full decrypt at size=$size offset=$offset",
                        full.copyOfRange(offset.toInt(), size), handle.stream.readBytes())
                }
            }

            val revision = vault.provider.stat(location).revision
            vault.provider.openRead(location, 0, revision).use { handle ->
                assertArrayEquals(plain, handle.stream.readBytes())
            }
            try {
                vault.provider.openRead(location, 0, revision.copy(size = size + 1L)); fail("stale revision must conflict")
            } catch (e: StorageException) { assertEquals(StorageError.CONFLICT, e.kind) }

            vault.lock()
            try {
                vault.provider.openRead(location, 0, null); fail("a locked vault must not read")
            } catch (e: StorageException) { assertEquals(StorageError.ACCESS, e.kind) }
        }
    }

    @Test fun chunkReadsHandleTinyAndLargeBuffersAcrossChunks() {
        val chunk = VaultCipher.CHUNK
        val key = VaultCipher.newKey()
        val plain = Random(2).nextBytes(3 * chunk + 17)
        val file = writeFile(encrypt(key, plain))
        val start = chunk - 10
        val expected = plain.copyOfRange(start, plain.size)

        // Single-byte read() calls across chunk boundaries.
        VaultCipher.openDecryptStream(file, key, start.toLong(), plain.size.toLong()).use { stream ->
            val out = ByteArrayOutputStream()
            while (true) {
                val value = stream.read()
                if (value < 0) break
                out.write(value)
            }
            assertArrayEquals(expected, out.toByteArray())
        }

        // 1-byte and 7-byte read(buffer, offset, len) calls.
        for (step in listOf(1, 7)) {
            VaultCipher.openDecryptStream(file, key, start.toLong(), plain.size.toLong()).use { stream ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(step + 5)
                while (true) {
                    val n = stream.read(buffer, 3, step)
                    if (n < 0) break
                    out.write(buffer, 3, n)
                }
                assertArrayEquals("step=$step", expected, out.toByteArray())
            }
        }

        // One large 200 KiB buffer read spanning several chunks.
        VaultCipher.openDecryptStream(file, key, start.toLong(), plain.size.toLong()).use { stream ->
            val buffer = ByteArray(200 * 1024)
            val out = ByteArrayOutputStream()
            while (true) {
                val n = stream.read(buffer, 0, buffer.size)
                if (n < 0) break
                out.write(buffer, 0, n)
            }
            assertArrayEquals("large buffer", expected, out.toByteArray())
        }

        // Direct stream with unknown expected size still seeks and decrypts exactly.
        VaultCipher.openDecryptStream(file, key, start.toLong()).use { stream ->
            assertArrayEquals(expected, stream.readBytes())
        }
    }

    @Test fun tamperingEverywhereIsRejected() {
        val chunk = VaultCipher.CHUNK
        val key = VaultCipher.newKey()
        val plain = Random(3).nextBytes(3 * chunk + 5)
        val sealed = encrypt(key, plain)
        val expected = plain.size.toLong()
        val record = 4 + chunk + 16
        val lastRecordStart = 16 + 3 * record
        val lastSealedStart = lastRecordStart + 4
        val lastSealedLen = 5 + 16

        // Header magic, prefix and chunk size.
        assertInvalid(key, writeFile(flipped(sealed, 1)), expected)
        assertInvalid(key, writeFile(flipped(sealed, 6)), expected)
        assertInvalid(key, writeFile(flipped(sealed, 15)), expected)
        // Chunk length of the first chunk.
        assertInvalid(key, writeFile(flipped(sealed, 19)), expected)
        // Ciphertext in a middle chunk.
        assertInvalid(key, writeFile(flipped(sealed, 16 + record + 4 + 10)), expected)
        // Ciphertext in the last chunk.
        assertInvalid(key, writeFile(flipped(sealed, lastSealedStart)), expected)
        // GCM tag of the last chunk.
        assertInvalid(key, writeFile(flipped(sealed, lastSealedStart + lastSealedLen - 1)), expected)
        // GCM tag of the first chunk.
        assertInvalid(key, writeFile(flipped(sealed, 16 + 4 + chunk + 16 - 1)), expected)
        // Wrong key.
        assertInvalid(VaultCipher.newKey(), writeFile(sealed), expected)

        // Truncated mid-chunk and dropped last chunk, with and without the expected size.
        val midTruncated = writeFile(sealed.copyOf(sealed.size - 10))
        assertInvalid(key, midTruncated, expected)
        assertInvalid(key, midTruncated, null)
        val droppedLast = writeFile(sealed.copyOf(lastRecordStart))
        assertInvalid(key, droppedLast, expected)
        assertInvalid(key, droppedLast, null)
        // Data appended after the last chunk.
        val appended = writeFile(sealed + byteArrayOf(1, 2, 3))
        assertInvalid(key, appended, expected)
        assertInvalid(key, appended, null)

        // Truncating the header itself is rejected.
        assertInvalid(key, writeFile(sealed.copyOf(10)), expected)
    }

    @Test fun emptyFileTagIsStillChecked() {
        val key = VaultCipher.newKey()
        val sealed = encrypt(key, ByteArray(0))
        assertEquals(16 + 4 + 16, sealed.size)
        val tampered = writeFile(flipped(sealed, sealed.size - 1))
        assertInvalid(key, tampered, 0L)
        val good = writeFile(sealed)
        VaultCipher.openDecryptStream(good, key, 0L, 0L).use { assertEquals(-1, it.read()) }
    }
}
