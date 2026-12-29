package com.quickfiles.app.viewer

import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit

/**
 * Measures channel reads and wall time for sequential 7z / cb7 extraction.
 * Uses the 7z CLI when present to build a real solid (`-ms=on`) archive; non-solid archives come from
 * SevenZOutputFile and always run, so correctness coverage never depends on an external binary.
 */
class SevenZSequentialBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()

    private class CountingChannel(private val inner: SeekableByteChannel) : SeekableByteChannel {
        var readCalls = 0L
        var bytesRead = 0L
        @Synchronized override fun read(dst: ByteBuffer): Int {
            val n = inner.read(dst)
            readCalls++
            if (n > 0) bytesRead += n
            return n
        }
        override fun write(src: ByteBuffer): Int = inner.write(src)
        override fun position(): Long = inner.position()
        override fun position(newPosition: Long): SeekableByteChannel = inner.position(newPosition)
        override fun size(): Long = inner.size()
        override fun truncate(size: Long): SeekableByteChannel = inner.truncate(size)
        override fun isOpen(): Boolean = inner.isOpen()
        override fun close() = inner.close()
    }

    private fun sevenZipBinary(): File? {
        val candidates = listOfNotNull(
            System.getenv("SEVEN_ZIP"),
            "7z", "7zz", "7za",
            "C:\\Program Files\\7-Zip\\7z.exe",
            "C:\\Program Files (x86)\\7-Zip\\7z.exe",
        )
        for (c in candidates) {
            if (c.contains('/') || c.contains('\\')) {
                val f = File(c)
                if (f.isFile) return f
            } else {
                val path = System.getenv("PATH") ?: continue
                for (dir in path.split(File.pathSeparator)) {
                    val f = File(dir, c)
                    if (f.isFile) return f
                    val exe = File(dir, "$c.exe")
                    if (exe.isFile) return exe
                }
            }
        }
        return null
    }

    private fun content(index: Int, size: Int): ByteArray = when (index) {
        // Empty member plus deterministic, effectively incompressible bytes so archive reads track decoding work.
        0 -> ByteArray(0)
        else -> {
            val out = ByteArray(size)
            var s = 0x9E3779B97F4A7C15UL xor index.toULong() * 0xBF58476D1CE4E5B9UL
            for (i in out.indices) {
                s = s xor (s shl 13); s = s xor (s shr 7); s = s xor (s shl 17)
                out[i] = (s shr 24).toByte()
            }
            out
        }
    }

    private fun createSolidArchive(cli: File, count: Int, eachSize: Int): File {
        val src = temp.newFolder("solid-src")
        val archive = File(temp.root, "solid.7z")
        val expected = arrayOfNulls<ByteArray>(count)
        for (i in 0 until count) {
            val bytes = content(i, if (i == 0) 0 else eachSize)
            expected[i] = bytes
            val f = File(src, "file%03d.bin".format(i))
            f.writeBytes(bytes)
        }
        val process = ProcessBuilder(cli.absolutePath, "a", "-t7z", "-ms=on", "-mx=1", "-y", archive.absolutePath, ".")
            .directory(src)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw IllegalStateException("7z failed (${process.exitValue()}): $output")
        }
        return archive
    }

    private fun createNonSolidArchive(count: Int, eachSize: Int): Pair<File, List<ByteArray>> {
        val file = File(temp.root, "entries.7z")
        val expected = mutableListOf<ByteArray>()
        SevenZOutputFile(file).use { out ->
            for (i in 0 until count) {
                val bytes = content(i, if (i % 17 == 0) 0 else eachSize - (i % 5) * 13)
                expected += bytes
                val entry = out.createArchiveEntry(File("file%03d.bin".format(i)), "파일/file%03d.bin".format(i))
                out.putArchiveEntry(entry)
                out.write(bytes)
                out.closeArchiveEntry()
            }
        }
        return file to expected
    }

    private data class Result(val label: String, val ms: Long, val channelBytes: Long, val channelReads: Long)

    private fun measure(label: String, file: File, readIndices: List<Int>, expected: Map<String, ByteArray>): Result {
        val channel = CountingChannel(Files.newByteChannel(file.toPath(), StandardOpenOption.READ))
        val doc = runBlocking { ArchiveDocument.open(channel, ArchiveFormat.SevenZ) }
        try {
            val files = doc.entries.filterNot { it.isDirectory }
            channel.readCalls = 0; channel.bytesRead = 0
            val start = System.nanoTime()
            if (readIndices.isEmpty()) {
                // Full forward extraction in archive order.
                for (item in files) {
                    val bytes = doc.open(item).use { it.readBytes() }
                    assertArrayEquals(label + " " + item.name, expected.getValue(item.name), bytes)
                }
            } else {
                for (idx in readIndices) {
                    val item = files[idx]
                    val bytes = doc.open(item).use { it.readBytes() }
                    assertArrayEquals(label + " " + item.name, expected.getValue(item.name), bytes)
                }
            }
            val ms = (System.nanoTime() - start) / 1_000_000
            return Result(label, ms, channel.bytesRead, channel.readCalls)
        } finally {
            doc.close()
        }
    }

    private fun report(r: Result) {
        println("BENCH ${r.label}: ${r.ms} ms, ${r.channelBytes} channel bytes, ${r.channelReads} channel reads")
    }

    @Test fun solidSevenZipSequentialAndSparse() {
        val cli = sevenZipBinary()
        assumeTrue("7z command not available; skipping solid archive benchmark", cli != null)
        val count = 150
        val archive = createSolidArchive(cli!!, count, 16 * 1024)
        val expected = LinkedHashMap<String, ByteArray>()
        for (i in 0 until count) expected["file%03d.bin".format(i)] = content(i, if (i == 0) 0 else 16 * 1024)

        report(measure("solid-full-150x16KiB", archive, emptyList(), expected))
        report(measure("solid-every5th-30of150", archive, (0 until count step 5).toList(), expected))
    }

    @Test fun nonSolidSevenZipSequentialAndRandom() {
        val count = 100
        val (archive, expectedList) = createNonSolidArchive(count, 12 * 1024)
        val expected = LinkedHashMap<String, ByteArray>()
        for (i in 0 until count) expected["파일/file%03d.bin".format(i)] = expectedList[i]

        report(measure("nonsolid-full-100", archive, emptyList(), expected))
        val random = listOf(99, 0, 50, 49, 10, 10, 75, 3, 98, 1)
        report(measure("nonsolid-random-10", archive, random, expected))
        report(measure("nonsolid-reverse-100", archive, (count - 1 downTo 0).toList(), expected))
    }
}
