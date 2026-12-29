package com.quickfiles.app.storage

import java.lang.reflect.Method
import java.util.Locale
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Host benchmark for batch rename planning. Prints wall-clock milliseconds and allocated bytes so before/after
 * measurements can be compared without relying on assertions. Not a correctness test (see BatchRenameTest).
 */
class BatchRenameBenchmarkTest {
    private data class RenameInput(val template: String, val find: String, val replace: String)
    private data class Measurement(val ms: Double, val bytes: Long)

    /** Host JVM allocation counter via reflection: Android's unit-test compile classpath hides java.lang.management. */
    private class AllocationMeter {
        private val bean: Any?
        private val method: Method?
        private val threadId = Thread.currentThread().id
        private val idArg: Long = threadId
        private val args = arrayOf<Any?>(idArg)

        init {
            var foundBean: Any? = null
            var foundMethod: Method? = null
            try {
                val factory = Class.forName("java.lang.management.ManagementFactory")
                foundBean = factory.getMethod("getThreadMXBean").invoke(null)
                val beanType = Class.forName("com.sun.management.ThreadMXBean")
                val supported = beanType.getMethod("isThreadAllocatedMemorySupported").invoke(foundBean) as? Boolean ?: false
                if (supported) {
                    beanType.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType!!).invoke(foundBean, true)
                    foundMethod = beanType.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType!!)
                }
            } catch (_: Throwable) {
                foundBean = null
                foundMethod = null
            }
            bean = foundBean
            method = foundMethod
        }

        fun allocatedBytes(): Long {
            val target = method ?: return -1L
            val owner = bean ?: return -1L
            return try {
                (target.invoke(owner, *args) as? Long) ?: -1L
            } catch (_: Throwable) {
                -1L
            }
        }
    }

    private val allocations = AllocationMeter()

    @Volatile private var sink: Any? = null

    private fun allocatedBytes(): Long = allocations.allocatedBytes()

    private fun median(values: List<Double>): Double = values.sorted()[values.size / 2]
    private fun medianLong(values: List<Long>): Long = values.sorted()[values.size / 2]

    private fun measureRepeated(repetitions: Int = 3, block: () -> Any?): Measurement {
        val times = ArrayList<Double>(repetitions)
        val bytes = ArrayList<Long>(repetitions)
        repeat(repetitions) {
            val measured = measure(block)
            times += measured.ms
            bytes += measured.bytes
        }
        return Measurement(median(times), medianLong(bytes))
    }

    private fun measure(block: () -> Any?): Measurement {
        val bytesBefore = allocatedBytes()
        val start = System.nanoTime()
        val result = block()
        val elapsed = System.nanoTime() - start
        val bytesAfter = allocatedBytes()
        sink = result
        val bytes = if (bytesBefore >= 0 && bytesAfter >= 0) bytesAfter - bytesBefore else -1L
        return Measurement(elapsed / 1_000_000.0, bytes)
    }

    private fun entries(count: Int, folder: String = "DCIM/Camera/2026"): List<FileEntry> =
        List(count) { index ->
            val name = "IMG_${(index + 1).toString().padStart(5, '0')}.jpg"
            FileEntry(StorageLocation(LOCAL_SOURCE, "$folder/$name"), name, false)
        }

    private fun normalKeystrokes(): List<RenameInput> {
        val out = ArrayList<RenameInput>(20)
        val findWord = "IMG_00001"
        val replaceWord = "PHOTO"
        val templateWord = "Trip {name} {n}"
        for (k in 1..7) out += RenameInput("{name}", findWord.take(k), replaceWord)
        for (k in 1..4) out += RenameInput("{name}", findWord, replaceWord.take(k))
        for (k in 1..5) out += RenameInput(templateWord.take(8 + k), findWord, replaceWord)
        for (k in 1..4) out += RenameInput("Album {n}", findWord.take(k + 2), "C".repeat(k))
        check(out.size == 20)
        return out
    }

    private fun invalidKeystrokes(): List<RenameInput> {
        val out = ArrayList<RenameInput>(20)
        for (k in 1..7) out += RenameInput("a/b", "a", "x".repeat(k))
        for (k in 1..7) out += RenameInput("a/b", "b", "y".repeat(k))
        for (k in 1..6) out += RenameInput("a/b", ".jpg", "z".repeat(k))
        check(out.size == 20)
        return out
    }

    private fun runScenario(label: String, siblings: List<FileEntry>, selected: List<FileEntry>, inputs: List<RenameInput>) {
        // Untimed warmup calls; the timed measurements below use consecutive calls with no GC loops.
        BatchRename.plan(selected, siblings, inputs[0].template, inputs[0].find, inputs[0].replace)
        BatchRename.plan(selected, siblings, inputs[1].template, inputs[1].find, inputs[1].replace)

        val singleInput = inputs[0]
        val single = measureRepeated {
            BatchRename.plan(selected, siblings, singleInput.template, singleInput.find, singleInput.replace)
        }
        val sequence = measureRepeated {
            var last: RenamePlan? = null
            for (input in inputs) {
                last = BatchRename.plan(selected, siblings, input.template, input.find, input.replace)
            }
            last
        }
        assertNotNull(sink)
        println(
            "BENCHMARK scenario=$label single_ms=${formatMs(single.ms)} single_bytes=${single.bytes} " +
                "keystrokes=${inputs.size} sequence_ms=${formatMs(sequence.ms)} sequence_bytes=${sequence.bytes}"
        )

        // Dialog workflow: build the sibling/selection context once when the dialog opens, then plan each keystroke.
        val preparedWarmup = BatchRename.prepare(selected, siblings)
        preparedWarmup.plan(inputs[0].template, inputs[0].find, inputs[0].replace)
        val prepare = measureRepeated {
            BatchRename.prepare(selected, siblings)
        }
        val preparedSequence = measureRepeated {
            val context = BatchRename.prepare(selected, siblings)
            var last: RenamePlan? = null
            for (input in inputs) {
                last = context.plan(input.template, input.find, input.replace)
            }
            last
        }
        println(
            "BENCHMARK scenario=$label prepare_ms=${formatMs(prepare.ms)} prepare_bytes=${prepare.bytes} " +
                "prepared_keystrokes=${inputs.size} prepared_sequence_ms=${formatMs(preparedSequence.ms)} " +
                "prepared_sequence_bytes=${preparedSequence.bytes}"
        )
    }

    private fun formatMs(ms: Double): String = String.format(Locale.ROOT, "%.3f", ms)

    @Test fun benchmarkBatchRename() {
        val normalSiblings = entries(10_000)
        runScenario("normal-10k-siblings-100-selected", normalSiblings, normalSiblings.take(100), normalKeystrokes())

        val adverseSiblings = entries(50_000)
        runScenario("adverse-50k-siblings-1000-selected", adverseSiblings, adverseSiblings.take(1_000), normalKeystrokes())
        runScenario(
            "adverse-invalid-50k-siblings-1000-selected",
            adverseSiblings,
            adverseSiblings.take(1_000),
            invalidKeystrokes(),
        )
    }
}
