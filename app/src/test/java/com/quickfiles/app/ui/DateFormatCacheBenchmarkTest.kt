package com.quickfiles.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Method
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/**
 * Host benchmark for per-row date formatting in the UI.
 *
 * Scenario A: folder scroll, 10,000 file rows with SHORT date.
 * Scenario B: recent/trash rows, 10,000 timestamps with SHORT date+time and with default date+time.
 * Scenario C: locale and timezone switches mid-session; the cache must notice each switch.
 *
 * Reports wall time (System.nanoTime) and thread allocations (ThreadMXBean.getThreadAllocatedBytes via reflection).
 */
class DateFormatCacheBenchmarkTest {
    private val folderTimestamps = LongArray(10_000) { i -> 1_577_836_800_000L + i * 9_999_991L }
    private val recentTimestamps = LongArray(10_000) { i -> 1_700_000_000_000L + i * 3_333_331L }

    // Reflected so the test compiles against android.jar (which has no java.lang.management) while reading real JVM allocations on host.
    private val allocBean: Any? = runCatching {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        factory.getMethod("getThreadMXBean").invoke(null)
    }.getOrNull()
    private val allocMethod: Method? = runCatching {
        Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", java.lang.Long.TYPE)
    }.getOrNull()

    private var sink = 0L

    private fun allocatedBytes(): Long {
        val bean = allocBean ?: return -1L
        val method = allocMethod ?: return -1L
        return runCatching { (method.invoke(bean, Thread.currentThread().id) as Long) }.getOrDefault(-1L)
    }

    private data class Measurement(val medianNs: Long, val medianAllocBytes: Long, val runsNs: List<Long>)

    private fun measure(warmupRuns: Int, runs: Int, block: () -> Unit): Measurement {
        repeat(warmupRuns) { block() }
        val times = LongArray(runs)
        val allocs = LongArray(runs)
        repeat(runs) { i ->
            val a = allocatedBytes()
            val start = System.nanoTime()
            block()
            val end = System.nanoTime()
            val b = allocatedBytes()
            times[i] = end - start
            allocs[i] = if (a >= 0 && b >= 0) b - a else -1L
        }
        val sortedTimes = times.sorted()
        val sortedAllocs = allocs.filter { it >= 0 }.sorted()
        return Measurement(
            medianNs = sortedTimes[sortedTimes.size / 2],
            medianAllocBytes = if (sortedAllocs.isEmpty()) -1L else sortedAllocs[sortedAllocs.size / 2],
            runsNs = times.toList(),
        )
    }

    private fun label(prefix: String, m: Measurement, calls: Int): String {
        val perCallNs = m.medianNs.toDouble() / calls
        val perCallAlloc = if (m.medianAllocBytes >= 0) m.medianAllocBytes.toDouble() / calls else -1.0
        return "$prefix: medianMs=${"%.2f".format(Locale.ROOT, m.medianNs / 1_000_000.0)} " +
            "perCallNs=${"%.1f".format(Locale.ROOT, perCallNs)} " +
            "allocBytes=${m.medianAllocBytes} perCallAllocBytes=${"%.1f".format(Locale.ROOT, perCallAlloc)} " +
            "runsMs=${m.runsNs.joinToString(",") { "%.1f".format(Locale.ROOT, it / 1_000_000.0) }}"
    }

    // Unmodified UI logic: a fresh DateFormat and Date on every row.
    private fun baselineShortDate(millis: Long): String =
        DateFormat.getDateInstance(DateFormat.SHORT).format(Date(millis))

    private fun baselineShortDateTime(millis: Long): String =
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(millis))

    private fun baselineDefaultDateTime(millis: Long): String =
        DateFormat.getDateTimeInstance().format(Date(millis))

    @Test
    fun benchmarkAndRecordResults() {
        val originalLocale = Locale.getDefault()
        val originalZone = TimeZone.getDefault()
        try {
            // Scenario A: 10,000 file rows, SHORT date.
            val aBefore = measure(warmupRuns = 1, runs = 5) {
                var sum = 0L
                for (t in folderTimestamps) sum += baselineShortDate(t).length
                sink += sum
            }
            println("BENCH A BEFORE ${label("folder-10k-shortDate", aBefore, folderTimestamps.size)}")

            // Scenario B: 10,000 timestamp formats for recent/trash rows.
            val b1Before = measure(warmupRuns = 1, runs = 5) {
                var sum = 0L
                for (t in recentTimestamps) sum += baselineShortDateTime(t).length
                sink += sum
            }
            println("BENCH B1 BEFORE ${label("recent-10k-shortDateTime", b1Before, recentTimestamps.size)}")

            val b2Before = measure(warmupRuns = 1, runs = 5) {
                var sum = 0L
                for (t in recentTimestamps) sum += baselineDefaultDateTime(t).length
                sink += sum
            }
            println("BENCH B2 BEFORE ${label("recent-10k-defaultDateTime", b2Before, recentTimestamps.size)}")

            // Scenario C: locale/timezone switching mid-session.
            val switches = listOf(
                Locale.KOREA to "Asia/Seoul",
                Locale.US to "UTC",
                Locale.JAPAN to "America/New_York",
                Locale.KOREA to "UTC",
                Locale.US to "Asia/Seoul",
                Locale.JAPAN to "UTC",
                Locale.GERMANY to "Europe/London",
                Locale.UK to "America/New_York",
                Locale.US to "America/New_York",
            )
            val switchTimestamps = folderTimestamps.copyOfRange(0, 500)

            fun runSwitchPass(formatShortDate: (Long) -> String, formatShortDateTime: (Long) -> String, formatDefaultDateTime: (Long) -> String) {
                var sum = 0L
                for ((locale, zoneId) in switches) {
                    Locale.setDefault(locale)
                    TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
                    for (t in switchTimestamps) sum += formatShortDate(t).length
                    for (t in switchTimestamps) sum += formatShortDateTime(t).length
                    for (t in switchTimestamps) sum += formatDefaultDateTime(t).length
                }
                sink += sum
            }

            runSwitchPass(::baselineShortDate, ::baselineShortDateTime, ::baselineDefaultDateTime)
            val cBefore = measure(warmupRuns = 1, runs = 5) {
                runSwitchPass(::baselineShortDate, ::baselineShortDateTime, ::baselineDefaultDateTime)
            }
            val cCalls = switches.size * switchTimestamps.size * 3
            println("BENCH C BEFORE ${label("switch-9x1500", cBefore, cCalls)}")

            // Baseline parity is trivially true but verifies the reference strings stay stable.
            var mismatches = 0
            for ((locale, zoneId) in switches) {
                Locale.setDefault(locale)
                TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
                val referenceShort = DateFormat.getDateInstance(DateFormat.SHORT)
                val referenceShortDateTime = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                val referenceDefault = DateFormat.getDateTimeInstance()
                for (t in switchTimestamps.take(20)) {
                    if (baselineShortDate(t) != referenceShort.format(Date(t))) mismatches++
                    if (baselineShortDateTime(t) != referenceShortDateTime.format(Date(t))) mismatches++
                    if (baselineDefaultDateTime(t) != referenceDefault.format(Date(t))) mismatches++
                }
            }
            println("BENCH C BEFORE parityMismatches=$mismatches")
            assertEquals(0, mismatches)

            // Restore the starting defaults before measuring the cached implementation.
            Locale.setDefault(originalLocale)
            TimeZone.setDefault(originalZone)

            // Scenario A AFTER.
            val aAfter = measure(warmupRuns = 1, runs = 5) {
                var sum = 0L
                for (t in folderTimestamps) sum += UiDateFormats.formatShortDate(t).length
                sink += sum
            }
            println("BENCH A AFTER ${label("folder-10k-shortDate", aAfter, folderTimestamps.size)}")

            // Scenario B AFTER.
            val b1After = measure(warmupRuns = 1, runs = 5) {
                var sum = 0L
                for (t in recentTimestamps) sum += UiDateFormats.formatShortDateTime(t).length
                sink += sum
            }
            println("BENCH B1 AFTER ${label("recent-10k-shortDateTime", b1After, recentTimestamps.size)}")

            val b2After = measure(warmupRuns = 1, runs = 5) {
                var sum = 0L
                for (t in recentTimestamps) sum += UiDateFormats.formatDefaultDateTime(t).length
                sink += sum
            }
            println("BENCH B2 AFTER ${label("recent-10k-defaultDateTime", b2After, recentTimestamps.size)}")

            // Scenario C AFTER: each switch must produce reference-equal strings and stay fast.
            runSwitchPass(UiDateFormats::formatShortDate, UiDateFormats::formatShortDateTime, UiDateFormats::formatDefaultDateTime)
            val cAfter = measure(warmupRuns = 1, runs = 5) {
                runSwitchPass(UiDateFormats::formatShortDate, UiDateFormats::formatShortDateTime, UiDateFormats::formatDefaultDateTime)
            }
            println("BENCH C AFTER ${label("switch-9x1500", cAfter, cCalls)}")

            val afterMismatches = AtomicInteger(0)
            val perRoundMs = mutableListOf<String>()
            for ((locale, zoneId) in switches) {
                Locale.setDefault(locale)
                TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
                val referenceShort = DateFormat.getDateInstance(DateFormat.SHORT)
                val referenceShortDateTime = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                val referenceDefault = DateFormat.getDateTimeInstance()
                val start = System.nanoTime()
                for (t in switchTimestamps) {
                    if (UiDateFormats.formatShortDate(t) != referenceShort.format(Date(t))) afterMismatches.incrementAndGet()
                    if (UiDateFormats.formatShortDateTime(t) != referenceShortDateTime.format(Date(t))) afterMismatches.incrementAndGet()
                    if (UiDateFormats.formatDefaultDateTime(t) != referenceDefault.format(Date(t))) afterMismatches.incrementAndGet()
                }
                val end = System.nanoTime()
                perRoundMs += "%.3f".format(Locale.ROOT, (end - start) / 1_000_000.0)
            }
            println("BENCH C AFTER parityMismatches=${afterMismatches.get()} perSwitchRoundMs=${perRoundMs.joinToString(",")}")
            assertEquals(0, afterMismatches.get())

            println("BENCH sink=$sink")
        } finally {
            Locale.setDefault(originalLocale)
            TimeZone.setDefault(originalZone)
        }
    }
}
