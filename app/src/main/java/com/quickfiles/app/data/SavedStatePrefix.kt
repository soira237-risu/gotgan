package com.quickfiles.app.data

/** SQLite statements for `saved_state` lookups, shared with the host benchmark so it measures the exact queries. */
object SavedStateSql {
    const val SELECT_LIKE = "SELECT * FROM saved_state WHERE `key` LIKE :prefix ORDER BY updated DESC LIMIT :limit"
    const val SELECT_RANGE = "SELECT * FROM saved_state WHERE `key` >= :start AND `key` < :end ORDER BY updated DESC LIMIT :limit"
    const val PRUNE_RANGE = "DELETE FROM saved_state WHERE `key` IN (SELECT `key` FROM saved_state WHERE `key` >= :start AND `key` < :end ORDER BY updated DESC LIMIT -1 OFFSET :keep)"
}

/**
 * Turns the app's LIKE prefixes ("favorite:%", "opened:%") into a half-open primary-key range that SQLite can seek
 * through the BINARY primary-key index instead of scanning the whole table. Anything that cannot be expressed as
 * that exact range keeps the original LIKE query as a safe fallback.
 */
object SavedStatePrefix {
    /** Number of recently visited folders remembered; the home screen shows 12 of them. */
    const val RECENT_PLACES_KEEP = 200

    /**
     * Returns `start to end` for an ASCII prefix ending in a single trailing `%`, or null when the pattern needs
     * LIKE semantics (missing trailing `%`, wildcards inside the prefix, empty prefix, or a last character that
     * cannot be incremented). Only characters before the trailing `%` are bounded, so any suffix (including
     * Unicode and SQL wildcard characters) still matches.
     */
    fun rangeForLike(pattern: String): Pair<String, String>? {
        if (!pattern.endsWith("%")) return null
        val prefix = pattern.dropLast(1)
        if (prefix.isEmpty() || prefix.any { it == '%' || it == '_' }) return null
        val last = prefix.last()
        // Restrict the last character to printable ASCII so incrementing it stays in the same UTF-8 order.
        if (last !in ' '..'~') return null
        return prefix to (prefix.dropLast(1) + (last + 1))
    }
}
