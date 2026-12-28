package com.quickfiles.app.ui

import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.LOCAL_SOURCE
import com.quickfiles.app.storage.StorageLocation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Test

/**
 * Host benchmark for selection resolution on large folders. It calls the real
 * [ExplorerViewModel.selection] / [ExplorerViewModel.paintSelection] methods through a
 * constructor-free instance so no Android framework calls are needed.
 */
class SelectionFastPathBenchmarkTest {
    private val threadMxBeanClass: Class<*> = runCatching { Class.forName("com.sun.management.ThreadMXBean") }
        .getOrElse { Class.forName("java.lang.management.ThreadMXBean") }
    private val allocationBean: Any = Class.forName("java.lang.management.ManagementFactory")
        .getMethod("getThreadMXBean").invoke(null)!!
    private val allocationsSupported: Boolean = run {
        val supported = threadMxBeanClass.getMethod("isThreadAllocatedMemorySupported").invoke(allocationBean) as Boolean
        if (supported) threadMxBeanClass.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType).invoke(allocationBean, true)
        supported
    }
    private val allocatedBytesMethod = runCatching { threadMxBeanClass.getMethod("getCurrentThreadAllocatedBytes") }.getOrNull()
        ?: threadMxBeanClass.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
    @Suppress("DEPRECATION")
    private val currentThreadId = Thread.currentThread().id

    private fun allocatedBytes(): Long = if (!allocationsSupported) -1L else if (allocatedBytesMethod.parameterCount == 0)
        allocatedBytesMethod.invoke(allocationBean) as Long
    else allocatedBytesMethod.invoke(allocationBean, currentThreadId) as Long

    private fun entry(index: Int) = FileEntry(
        StorageLocation(LOCAL_SOURCE, "Download/very-long-folder-name/sample-file-$index.txt"),
        "sample-file-$index.txt",
        false,
        1_000L + index,
        1_700_000_000_000L + index,
    )

    private fun entries(count: Int) = List(count) { entry(it) }

    private fun newViewModel(entries: List<FileEntry>, selected: Set<String>): ExplorerViewModel {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val vm = unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, ExplorerViewModel::class.java) as ExplorerViewModel
        val state = ExplorerState(hasPermission = false, entries = entries, selected = selected)
        val flow = MutableStateFlow(state)
        ExplorerViewModel::class.java.getDeclaredField("mutableState").apply { isAccessible = true }.set(vm, flow)
        ExplorerViewModel::class.java.getDeclaredField("state").apply { isAccessible = true }.set(vm, flow as StateFlow<ExplorerState>)
        return vm
    }

    private data class Result(val medianMs: Double, val allocatedBytes: Long, val runs: Int)

    private fun measure(warmups: Int, runs: Int, block: () -> Unit): Result {
        repeat(warmups) { block() }
        val times = ArrayList<Double>(runs)
        var bytes = 0L
        repeat(runs) {
            val beforeBytes = allocatedBytes()
            val start = System.nanoTime()
            block()
            val elapsed = System.nanoTime() - start
            val allocated = allocatedBytes() - beforeBytes
            times += elapsed / 1_000_000.0
            bytes += allocated
        }
        times.sort()
        return Result(times[times.size / 2], bytes / runs, runs)
    }

    private fun report(name: String, result: Result) {
        println("BENCH|$name|medianMs=${"%.3f".format(java.util.Locale.US, result.medianMs)}|allocatedBytes=${result.allocatedBytes}|runs=${result.runs}")
    }

    @Test fun measureSelectionFastPath() {
        val list10k = entries(10_000)
        val list50k = entries(50_000)
        val selected10kSmall = (0 until 10).map { list10k[it * 999].id }.toSet()
        val selected50kSmall = (0 until 10).map { list50k[it * 4_999].id }.toSet()
        val selected50kLarge = (0 until 1_000).map { list50k[it * 49].id }.toSet()

        // Empty selection on every state tick (10k and 50k folders).
        val empty10k = newViewModel(list10k, emptySet())
        report("empty-0-of-10k", measure(2, 5) { empty10k.selection() })

        val empty50k = newViewModel(list50k, emptySet())
        report("empty-0-of-50k", measure(2, 5) { empty50k.selection() })

        // Small selection (10 entries).
        val small10k = newViewModel(list10k, selected10kSmall)
        report("small-10-of-10k", measure(2, 5) { small10k.selection() })

        val small50k = newViewModel(list50k, selected50kSmall)
        report("small-10-of-50k", measure(2, 5) { small50k.selection() })

        // Adverse large selection (1,000 entries).
        val large50k = newViewModel(list50k, selected50kLarge)
        report("large-1000-of-50k", measure(2, 5) { large50k.selection() })

        // 200 pointer ticks adding 5 items each on a 50k folder.
        val ticks = (0 until 200).map { tick ->
            (0 until 5).map { offset -> list50k[(tick * 5 + offset) * 49].id }.toSet()
        }
        val burst = newViewModel(list50k, emptySet())
        report("drag-burst-200x5-of-50k", measure(1, 3) {
            for (ids in ticks) {
                burst.paintSelection(ids, selecting = true, origin = burst.state.value)
                burst.selection()
            }
        })

        // Duplicate pointer ticks over rows that are already selected.
        val repeated = (0 until 5).map { list50k[it * 49].id }.toSet()
        val duplicateBurst = newViewModel(list50k, emptySet())
        report("drag-duplicate-burst-200x5-of-50k", measure(1, 3) {
            for (tick in 0 until 200) {
                duplicateBurst.paintSelection(repeated, selecting = true, origin = duplicateBurst.state.value)
                duplicateBurst.selection()
            }
        })
    }
}
