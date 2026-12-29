package com.quickfiles.app.storage

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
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

    /** Like okhttp's body stream behind a DigestInputStream: never more than [cap] bytes per read. */
    private class Trickle(data: ByteArray, private val cap: Int = 8192) : ByteArrayInputStream(data) {
        var reads = 0
        override fun read(b: ByteArray, off: Int, len: Int): Int { reads++; return super.read(b, off, minOf(len, cap)) }
    }

    @Test fun uploadsFillAWholeChunkBeforeEachWrite() {
        val data = ByteArray(5 * 1024 * 1024 + 321) { (it * 31 + it / 7).toByte() }
        // Writes as put issues them: each call lands at the running offset.
        fun upload(write: (InputStream, ByteArray) -> Int, buffer: ByteArray): Pair<Int, ByteArray> {
            val out = ByteArrayOutputStream(); var writes = 0; val source = Trickle(data)
            while (true) { val n = write(source, buffer); if (n < 0) break; out.write(buffer, 0, n); writes++ }
            return writes to out.toByteArray()
        }
        // The previous loop wrote whatever one read returned into a 256 KiB buffer.
        val (before, beforeBytes) = upload({ source, buffer -> source.read(buffer) }, ByteArray(256 * 1024))
        val (after, afterBytes) = upload({ source, buffer -> SmbProvider.fillFrom(source, buffer) }, ByteArray(SmbProvider.UPLOAD_CHUNK))
        assertEquals(641, before); assertEquals(6, after)
        assertArrayEquals(data, beforeBytes); assertArrayEquals(data, afterBytes)

        // A short final chunk is returned, then the end; an empty source ends at once.
        val buffer = ByteArray(SmbProvider.UPLOAD_CHUNK)
        val tail = Trickle(ByteArray(SmbProvider.UPLOAD_CHUNK + 5) { it.toByte() })
        assertEquals(SmbProvider.UPLOAD_CHUNK, SmbProvider.fillFrom(tail, buffer))
        assertEquals(5, SmbProvider.fillFrom(tail, buffer)); assertEquals(-1, SmbProvider.fillFrom(tail, buffer))
        assertEquals(-1, SmbProvider.fillFrom(ByteArrayInputStream(ByteArray(0)), buffer))

        // The cancellation check runs before every read, so a slow source can be cancelled mid-chunk.
        val slow = Trickle(data); var checks = 0
        SmbProvider.fillFrom(slow, buffer) { checks++ }
        assertEquals(128, slow.reads); assertEquals(slow.reads, checks)
        val cancelled = Trickle(data)
        val stop = runCatching { SmbProvider.fillFrom(cancelled, buffer) { if (cancelled.reads == 3) throw java.util.concurrent.CancellationException("stop") } }.exceptionOrNull()
        assertTrue(stop is java.util.concurrent.CancellationException); assertEquals(3, cancelled.reads)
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
            // A network source handing out 8 KiB per read is gathered into whole chunks at the right offsets.
            val trickled = folder.child("trickled.bin"); var sent = 0L
            smb.put(trickled, large.size.toLong(), { Trickle(large) }, progress = { sent = it })
            assertEquals(large.size.toLong(), sent)
            assertArrayEquals(large, smb.openRead(trickled).use { it.stream.readBytes() })
            smb.delete(trickled, smb.stat(trickled).revision)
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
}
