package com.quickfiles.app.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Host micro-benchmark for StorageLocation validation and LocalStorageProvider path resolution.
 * Prints BENCH lines with wall-clock milliseconds and thread-allocated bytes.
 */
class LocalResolveBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()

    // Reflection keeps this host benchmark compilable against android.jar (which hides java.lang.management).
    private val threadBean: Any? = runCatching {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        val comSunBean = Class.forName("com.sun.management.ThreadMXBean")
        if (comSunBean.isInstance(bean)) bean else null
    }.getOrNull()
    private val sunBeanClass: Class<*>? = runCatching { Class.forName("com.sun.management.ThreadMXBean") }.getOrNull()

    private val mxBeanClass: Class<*>? = runCatching { Class.forName("java.lang.management.ThreadMXBean") }.getOrNull()

    private fun allocatedBytes(): Long {
        return try {
            val bean = threadBean ?: return -1L
            val iface = sunBeanClass ?: return -1L
            val mx = mxBeanClass ?: return -1L
            val supported = iface.getMethod("isThreadAllocatedMemorySupported").invoke(bean) as Boolean
            if (!supported) return -1L
            val enabled = iface.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) as Boolean
            if (!enabled) iface.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType).invoke(bean, true)
            val ids = mx.getMethod("getAllThreadIds").invoke(bean) as LongArray
            val perThread = iface.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
            var total = 0L
            for (id in ids) {
                val bytes = perThread.invoke(bean, id) as Long
                if (bytes > 0) total += bytes
            }
            total
        } catch (e: Throwable) {
            if (!allocationErrorPrinted) { allocationErrorPrinted = true; println("BENCH allocationError=$e") }
            -1L
        }
    }
    private var allocationErrorPrinted = false

    private data class Measurement(val label: String, val wallMs: Double, val bytes: Long)

    private suspend fun measure(label: String, block: suspend () -> Unit): Measurement {
        val bytesBefore = allocatedBytes()
        val start = System.nanoTime()
        block()
        val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
        val bytesAfter = allocatedBytes()
        val allocated = if (bytesBefore >= 0 && bytesAfter >= 0) bytesAfter - bytesBefore else -1L
        val result = Measurement(label, elapsedMs, allocated)
        println("BENCH $label wallMs=%.3f allocatedBytes=%d".format(elapsedMs, allocated))
        return result
    }

    private fun median(values: List<Double>): Double = values.sorted()[values.size / 2]

    @Test fun benchmark() = runBlocking {
        println("BENCH os=${System.getProperty("os.name")} java=${System.getProperty("java.version")}")

        // Scenario A: StorageLocation construction x50,000 at depth 8 via child().
        val parent = StorageLocation(LOCAL_SOURCE, "d1/d2/d3/d4/d5/d6/d7/d8")
        // Warm up JIT.
        var warm = 0
        repeat(2_000) {
            val child = parent.child("file-$it.jpg")
            if (child.path.isNotEmpty()) warm++
        }
        var sink = warm
        val scenarioA = median((1..3).map { round ->
            measure("A_storage_location_x50000_round$round") {
                var local = 0
                var i = 0
                while (i < 50_000) {
                    val location = parent.child("file-$i.jpg")
                    local += location.path.length
                    i++
                }
                sink += local
            }.wallMs
        })
        println("BENCH SUMMARY A_storage_location_x50000 medianWallMs=%.3f sink=%d".format(scenarioA, sink))

        // Scenario B: LocalStorageProvider.stat x2,000 at depth 25 and depth 50.
        val root = temp.newFolder("bench-root")
        fun deepPath(depth: Int, fileName: String): String = (1..depth).joinToString("/") { "d$it" } + "/$fileName"
        val provider = LocalStorageProvider(root) { true }
        val depth25 = deepPath(25, "target25.txt")
        File(root, depth25).apply { parentFile.mkdirs(); writeText("25") }
        val depth50 = deepPath(50, "target50.txt")
        File(root, depth50).apply { parentFile.mkdirs(); writeText("50") }
        val loc25 = StorageLocation(LOCAL_SOURCE, depth25)
        val loc50 = StorageLocation(LOCAL_SOURCE, depth50)
        repeat(50) { provider.stat(loc25); provider.stat(loc50) }

        val b25 = median((1..3).map { round ->
            measure("B_stat_depth25_x2000_round$round") {
                var total = 0L
                repeat(2_000) { total += provider.stat(loc25).size ?: 0L }
                check(total == 2_000L * 2) { "unexpected stat total $total" }
            }.wallMs
        })
        println("BENCH SUMMARY B_stat_depth25_x2000 medianWallMs=%.3f".format(b25))
        val b50 = median((1..3).map { round ->
            measure("B_stat_depth50_x2000_round$round") {
                var total = 0L
                repeat(2_000) { total += provider.stat(loc50).size ?: 0L }
                check(total == 2_000L * 2) { "unexpected stat total $total" }
            }.wallMs
        })
        println("BENCH SUMMARY B_stat_depth50_x2000 medianWallMs=%.3f".format(b50))

        // Scenario C: LocalStorageProvider.list on a 5,000-file folder at depth 10.
        val folderPath = (1..10).joinToString("/") { "c$it" }
        val listFolder = File(root, folderPath).apply { mkdirs() }
        for (i in 0 until 5_000) {
            File(listFolder, "file-$i.jpg").writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val listLocation = StorageLocation(LOCAL_SOURCE, folderPath)
        repeat(2) { check(provider.list(listLocation).size == 5_000) }
        val listMeasurements = (1..3).map { round ->
            measure("C_list_5000_round$round") {
                val entries = provider.list(listLocation)
                check(entries.size == 5_000)
            }
        }
        val cMedianMs = median(listMeasurements.map { it.wallMs })
        val cMedianBytes = listMeasurements.map { it.bytes }.sorted()[1]
        println("BENCH SUMMARY C_list_5000 medianWallMs=%.3f medianAllocatedBytes=%d".format(cMedianMs, cMedianBytes))

        // Scenario D: StorageAnalyzer deep chain of depth 40, 1 file per directory.
        val chainRoot = temp.newFolder("bench-chain")
        val chainProvider = LocalStorageProvider(chainRoot) { true }
        var cursor = chainRoot
        val chainLocation = StorageLocation(LOCAL_SOURCE)
        val analyzer = StorageAnalyzer()
        repeat(40) { index ->
            val next = File(cursor, "level${index + 1}").apply { mkdirs() }
            File(cursor, "file-${index + 1}.txt").writeText("x$index")
            cursor = next
        }
        File(cursor, "leaf.txt").writeText("leaf")
        repeat(2) { analyzer.analyze(chainProvider, chainLocation, includeHidden = true, findDuplicates = false) }
        val dMeasurements = (1..5).map { round ->
            measure("D_analyzer_depth40_round$round") {
                val report = analyzer.analyze(chainProvider, chainLocation, includeHidden = true, findDuplicates = false)
                assertEquals(41, report.files)
            }
        }
        val dMedianMs = median(dMeasurements.map { it.wallMs })
        println("BENCH SUMMARY D_analyzer_depth40 medianWallMs=%.3f".format(dMedianMs))
        assertTrue(sink > 0)
    }
}
