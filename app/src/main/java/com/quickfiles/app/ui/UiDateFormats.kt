package com.quickfiles.app.ui

import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Cached UI date formats with the same output as creating a fresh [DateFormat] on every call.
 *
 * The cache lives in a [ThreadLocal] because [DateFormat] is not thread-safe. Each holder checks the
 * current default locale and time zone before formatting and rebuilds its formatters when either changes,
 * so a locale or time-zone switch mid-session is picked up immediately. The 12/24-hour setting is read only when a
 * formatter is built, so [invalidate] must be called when it may have changed. A single [Date] instance per
 * thread is reused as the formatter input.
 */
internal object UiDateFormats {
    private const val SHORT_DATE = 0
    private const val SHORT_DATE_TIME = 1
    private const val DEFAULT_DATE_TIME = 2

    @Volatile private var generation = 0

    /** Drops every thread's formatters; the activity calls it on resume, after the user may have changed 12/24-hour time. */
    fun invalidate() { synchronized(this) { generation++ } }

    private val holders = ThreadLocal.withInitial { Holder() }

    /** Same output as `DateFormat.getDateInstance(DateFormat.SHORT).format(Date(millis))`. */
    fun formatShortDate(millis: Long): String = holders.get()!!.format(millis, SHORT_DATE)

    /** Same output as `DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(millis))`. */
    fun formatShortDateTime(millis: Long): String = holders.get()!!.format(millis, SHORT_DATE_TIME)

    /** Same output as `DateFormat.getDateTimeInstance().format(Date(millis))`. */
    fun formatDefaultDateTime(millis: Long): String = holders.get()!!.format(millis, DEFAULT_DATE_TIME)

    private class Holder {
        private var builtFor = -1
        private var locale: Locale? = null
        private var timeZoneId: String? = null
        private var timeZoneRules: TimeZone? = null
        private var shortDate: DateFormat? = null
        private var shortDateTime: DateFormat? = null
        private var defaultDateTime: DateFormat? = null
        private val date = Date()

        fun format(millis: Long, kind: Int): String {
            val currentLocale = Locale.getDefault(Locale.Category.FORMAT)
            val current = generation
            val currentZone = TimeZone.getDefault()
            val cachedRules = timeZoneRules
            if (current != builtFor || currentLocale != locale || cachedRules == null || currentZone.id != timeZoneId || !currentZone.hasSameRules(cachedRules)) {
                builtFor = current
                locale = currentLocale
                timeZoneId = currentZone.id
                timeZoneRules = currentZone
                shortDate = null
                shortDateTime = null
                defaultDateTime = null
            }
            date.time = millis
            val format = when (kind) {
                SHORT_DATE -> shortDate ?: DateFormat.getDateInstance(DateFormat.SHORT, currentLocale).also {
                    it.timeZone = currentZone
                    shortDate = it
                }
                SHORT_DATE_TIME -> shortDateTime ?: DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, currentLocale).also {
                    it.timeZone = currentZone
                    shortDateTime = it
                }
                else -> defaultDateTime ?: DateFormat.getDateTimeInstance(DateFormat.DEFAULT, DateFormat.DEFAULT, currentLocale).also {
                    it.timeZone = currentZone
                    defaultDateTime = it
                }
            }
            return format.format(date)
        }
    }
}
