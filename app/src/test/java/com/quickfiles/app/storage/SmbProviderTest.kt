package com.quickfiles.app.storage

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.UUID

/**
 * Exercises the SMB provider against a real server. There is no embeddable SMB server for the JVM, so this
 * runs only when GOTGAN_SMB_URL (for example smb://127.0.0.1:4455/share), GOTGAN_SMB_USER and GOTGAN_SMB_PASSWORD
 * point at a writable share, such as a local Samba.
 */
class SmbProviderTest {
    private val url = System.getenv("GOTGAN_SMB_URL")

    @Test fun listingAFileIsUnsupportedWithoutChangingOtherMappings() {
        fun failure(status: NtStatus) = SmbProvider.listFailure(SMBApiException(status.value, SMB2MessageCommandCode.SMB2_CREATE, null)) as StorageException
        assertEquals(StorageError.UNSUPPORTED, failure(NtStatus.STATUS_NOT_A_DIRECTORY).kind)
        assertEquals("폴더가 아닙니다.", failure(NtStatus.STATUS_NOT_A_DIRECTORY).message)
        assertEquals(StorageError.NOT_FOUND, failure(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND).kind)
        assertEquals(StorageError.ACCESS, failure(NtStatus.STATUS_ACCESS_DENIED).kind)
        // Reads keep the shared mapping: callers read UNSUPPORTED from openRead as "no range support".
        assertEquals(StorageError.INVALID_RESPONSE, (SmbProvider.mapped(SMBApiException(NtStatus.STATUS_NOT_A_DIRECTORY.value, SMB2MessageCommandCode.SMB2_CREATE, null)) as StorageException).kind)
    }

    @Test fun browsesReadsAndWritesAgainstARealShare() = runBlocking {
        assumeTrue("GOTGAN_SMB_URL not set", url != null)
        val smb = SmbProvider("nas", url!!, System.getenv("GOTGAN_SMB_USER").orEmpty(), System.getenv("GOTGAN_SMB_PASSWORD").orEmpty())
        val folder = StorageLocation("nas", "gotgan-test-" + UUID.randomUUID())
        try {
            smb.createDirectory(folder)
            assertEquals(StorageError.CONFLICT, (runCatching { smb.createDirectory(folder) }.exceptionOrNull() as StorageException).kind)
            val bytes = ByteArray(700_000) { (it * 7).toByte() }
            val stage = folder.child(".fileexplorer-x.part")
            var progress = 0L
            smb.put(stage, bytes.size.toLong(), { ByteArrayInputStream(bytes) }, progress = { progress = it })
            assertEquals(bytes.size.toLong(), progress)
            assertEquals(StorageError.CONFLICT, (runCatching { smb.put(stage, 1, { ByteArrayInputStream(byteArrayOf(1)) }) }.exceptionOrNull() as StorageException).kind)
            val target = folder.child("영상 1.bin")
            smb.move(stage, target, smb.stat(stage).revision)
            val entry = smb.list(folder).single()
            assertEquals("영상 1.bin", entry.name); assertEquals(bytes.size.toLong(), entry.size)
            assertEquals("Listing and stat must agree on the version", entry.revision, smb.stat(target).revision)
            // Listing a file or a missing folder is refused by the directory open itself, with no stat first.
            assertEquals(StorageError.UNSUPPORTED, (runCatching { smb.list(target) }.exceptionOrNull() as StorageException).kind)
            assertEquals(StorageError.NOT_FOUND, (runCatching { smb.list(folder.child("없음")) }.exceptionOrNull() as StorageException).kind)
            assertNotNull(entry.revision.strongEtag)
            assertArrayEquals(bytes, smb.openRead(target).use { it.stream.readBytes() })
            assertArrayEquals(bytes.copyOfRange(650_000, bytes.size), smb.openRead(target, 650_000, entry.revision).use { it.stream.readBytes() })
            // Moving onto an existing name is refused.
            // Reads span several of smbj's read buffers, from the start and from an offset, with small and odd-sized reads.
            val large = ByteArray(5 * 1024 * 1024 + 321) { (it * 31 + it / 7).toByte() }
            val big = folder.child("big.bin")
            smb.put(big, large.size.toLong(), { ByteArrayInputStream(large) })
            assertArrayEquals(large, smb.openRead(big).use { it.stream.readBytes() })
            val from = 1_234_567
            val tail = smb.openRead(big, from.toLong(), smb.stat(big).revision).use { handle ->
                val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(77_777)
                while (true) { val n = handle.stream.read(buffer); if (n < 0) break; out.write(buffer, 0, n) }
                out.toByteArray()
            }
            assertArrayEquals(large.copyOfRange(from, large.size), tail)
            smb.delete(big, smb.stat(big).revision)
            smb.put(stage, 1, { ByteArrayInputStream(byteArrayOf(1)) })
            assertEquals(StorageError.CONFLICT, (runCatching { smb.move(stage, target, null) }.exceptionOrNull() as StorageException).kind)
            smb.delete(stage, smb.stat(stage).revision)
            // A changed file is not deleted with a stale version, and folders are not deleted recursively.
            val old = smb.stat(target).revision
            smb.put(target, 3, { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }, expected = old, createOnly = false)
            assertEquals(StorageError.CONFLICT, (runCatching { smb.delete(target, old) }.exceptionOrNull() as StorageException).kind)
            assertTrue(runCatching { smb.delete(folder, smb.stat(folder).revision) }.isFailure)
            assertNotNull(smb.availableBytes(folder))
            smb.delete(target, smb.stat(target).revision)
            smb.delete(folder, smb.stat(folder).revision)
            assertEquals(StorageError.NOT_FOUND, (runCatching { smb.stat(folder) }.exceptionOrNull() as StorageException).kind)
        } finally { smb.close() }
        val wrong = SmbProvider("nas", url, System.getenv("GOTGAN_SMB_USER").orEmpty(), "wrong-password")
        assertEquals(StorageError.AUTH, (runCatching { wrong.list(StorageLocation("nas")) }.exceptionOrNull() as StorageException).kind)
        wrong.close()
    }

    @Test fun boundedReadsReturnJustTheAskedBytesOfTheExpectedVersion() = runBlocking {
        assumeTrue("GOTGAN_SMB_URL not set", url != null)
        val smb = SmbProvider("nas", url!!, System.getenv("GOTGAN_SMB_USER").orEmpty(), System.getenv("GOTGAN_SMB_PASSWORD").orEmpty())
        val folder = StorageLocation("nas", "gotgan-test-" + UUID.randomUUID())
        try {
            smb.createDirectory(folder)
            val bytes = ByteArray(3 * 1024 * 1024 + 17) { (it * 13 + it / 5).toByte() }
            val file = folder.child("blocks.bin")
            smb.put(file, bytes.size.toLong(), { ByteArrayInputStream(bytes) })
            val revision = smb.stat(file).revision
            fun read(offset: Long, length: Long) = runBlocking { smb.openRead(file, offset, revision, length).use { h -> h.stream.readBytes().also { assertEquals(it.size.toLong(), h.length) } } }
            assertArrayEquals(bytes.copyOfRange(0, 64 * 1024), read(0, 64 * 1024L))
            assertArrayEquals(bytes.copyOfRange(1024 * 1024, 2 * 1024 * 1024 + 1), read(1024 * 1024L, 1024 * 1024 + 1L))
            // The last block stops at the end of the file, and a read from the end is empty.
            assertArrayEquals(bytes.copyOfRange(3 * 1024 * 1024, bytes.size), read(3 * 1024 * 1024L, 1024 * 1024L))
            assertEquals(0, read(bytes.size.toLong(), 10L).size)
            // Larger reads stream as before; the stream may hold more than asked.
            assertArrayEquals(bytes.copyOfRange(5, bytes.size), read(5L, 8L * 1024 * 1024))
            assertEquals(StorageError.READ, (runCatching { smb.openRead(folder, 0, null, 10) }.exceptionOrNull() as StorageException).kind)
            smb.put(file, 3, { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }, expected = revision, createOnly = false)
            assertEquals(StorageError.CONFLICT, (runCatching { smb.openRead(file, 0, revision, 10) }.exceptionOrNull() as StorageException).kind)
            smb.delete(file, smb.stat(file).revision)
            smb.delete(folder, smb.stat(folder).revision)
        } finally { smb.close() }
    }
}
