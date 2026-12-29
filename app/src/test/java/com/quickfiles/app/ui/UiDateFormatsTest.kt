package com.quickfiles.app.ui

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.text.DateFormat
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class UiDateFormatsTest {
    private lateinit var originalLocale: Locale
    private lateinit var originalZone: TimeZone

    @Before
    fun saveDefaults() {
        originalLocale = Locale.getDefault()
        originalZone = TimeZone.getDefault()
    }

    @After
    fun restoreDefaults() {
        Locale.setDefault(originalLocale)
        TimeZone.setDefault(originalZone)
    }

    private fun utcMillis(year: Int, month: Int, day: Int, hour: Int = 0, minute: Int = 0, second: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute, second).toInstant(ZoneOffset.UTC).toEpochMilli()

    private val timestamps = longArrayOf(
        0L, // epoch
        -1L, // 1969-12-31
        -2_208_988_800_000L, // 1900-01-01
        -1_000_000_000_000L, // 1938
        1_700_000_000_000L, // 2023-11-14
        utcMillis(2024, 2, 29, 12, 34, 56), // leap day
        utcMillis(2024, 3, 10, 6, 59, 59), // just before US DST start
        utcMillis(2024, 3, 10, 7, 0, 0), // US DST start boundary
        utcMillis(2024, 3, 31, 0, 59, 59), // just before UK DST start
        utcMillis(2024, 3, 31, 1, 0, 0), // UK DST start boundary
        utcMillis(2024, 10, 27, 0, 59, 59), // UK DST end boundary
        utcMillis(2024, 10, 27, 1, 0, 0),
        utcMillis(2024, 11, 3, 5, 59, 59), // US DST end boundary
        utcMillis(2024, 11, 3, 6, 0, 0),
        utcMillis(2099, 12, 31, 23, 59, 59), // far future
    )

    private val locales = listOf(Locale.KOREA, Locale.US, Locale.JAPAN, Locale.GERMANY, Locale.UK)
    private val zones = listOf("Asia/Seoul", "UTC", "America/New_York", "Europe/London")

    private fun assertAllFormatsMatch(millis: Long, context: String) {
        val shortDate = DateFormat.getDateInstance(DateFormat.SHORT)
        val shortDateTime = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        val defaultDateTime = DateFormat.getDateTimeInstance()
        assertEquals("shortDate $context @ $millis", shortDate.format(Date(millis)), UiDateFormats.formatShortDate(millis))
        assertEquals("shortDateTime $context @ $millis", shortDateTime.format(Date(millis)), UiDateFormats.formatShortDateTime(millis))
        assertEquals("defaultDateTime $context @ $millis", defaultDateTime.format(Date(millis)), UiDateFormats.formatDefaultDateTime(millis))
    }

    /** Android lets the format locale differ from the display language; a fresh DateFormat follows the format one. */
    @Test
    fun followsTheFormatLocaleNotTheDisplayLanguage() {
        Locale.setDefault(Locale.KOREA)
        UiDateFormats.formatShortDateTime(timestamps[4])
        Locale.setDefault(Locale.Category.FORMAT, Locale.GERMANY)
        assertAllFormatsMatch(timestamps[4], "format=de, display=ko")
        UiDateFormats.invalidate()
        assertAllFormatsMatch(timestamps[4], "after invalidate")
    }

    @Test
    fun parityAcrossLocalesTimeZonesAndEdgeTimestamps() {
        for (locale in locales) {
            Locale.setDefault(locale)
            for (zoneId in zones) {
                TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
                for (t in timestamps) assertAllFormatsMatch(t, "$locale/$zoneId")
            }
        }
    }

    @Test
    fun changingOnlyTimeZoneInvalidatesCachedFormatsImmediately() {
        Locale.setDefault(Locale.KOREA)
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"))
        for (t in timestamps) assertAllFormatsMatch(t, "prime Seoul")
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        for (t in timestamps) assertAllFormatsMatch(t, "switched UTC")
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        for (t in timestamps) assertAllFormatsMatch(t, "switched New York")
    }

    @Test
    fun changingOnlyLocaleInvalidatesCachedFormatsImmediately() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"))
        Locale.setDefault(Locale.KOREA)
        for (t in timestamps) assertAllFormatsMatch(t, "prime Korea")
        Locale.setDefault(Locale.US)
        for (t in timestamps) assertAllFormatsMatch(t, "switched US")
        Locale.setDefault(Locale.JAPAN)
        for (t in timestamps) assertAllFormatsMatch(t, "switched Japan")
    }

    @Test
    fun concurrentFormattingOnEightThreadsMatchesPerThreadReference() {
        Locale.setDefault(Locale.KOREA)
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"))
        val threadCount = 8
        val perThread = 1_000
        val start = CountDownLatch(1)
        val failures = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(threadCount)
        try {
            val futures = (0 until threadCount).map { worker ->
                executor.submit {
                    val referenceShort = DateFormat.getDateInstance(DateFormat.SHORT)
                    val referenceShortDateTime = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                    val referenceDefault = DateFormat.getDateTimeInstance()
                    start.await()
                    for (i in 0 until perThread) {
                        val millis = timestamps[(i + worker) % timestamps.size] + worker * 86_400_000L + i * 3_600_000L
                        val date = Date(millis)
                        if (UiDateFormats.formatShortDate(millis) != referenceShort.format(date)) failures.incrementAndGet()
                        if (UiDateFormats.formatShortDateTime(millis) != referenceShortDateTime.format(date)) failures.incrementAndGet()
                        if (UiDateFormats.formatDefaultDateTime(millis) != referenceDefault.format(date)) failures.incrementAndGet()
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
        assertEquals("formatting mismatches across threads", 0, failures.get())
    }
}
