package com.quickfiles.app.ui

import com.quickfiles.app.storage.FileEntry

/**
 * Cached name/hidden/kind/date/size filtering for the current listing.
 *
 * The browser reads the visible list from both the header (for the count) and the folder contents, and
 * unrelated state ticks can ask again while the listing is unchanged. Remembering the last result by
 * source identity and filter values keeps those calls O(1) with no allocation.
 *
 * Date filters are time sensitive, so a listing narrowed by one is always recomputed and never served stale.
 */
internal class VisibleEntriesCache {
    private var source: List<FileEntry>? = null
    private var showHidden = false
    private var query = ""
    private var filters = SearchFilters()
    private var result: List<FileEntry>? = null

    @Synchronized
    fun get(source: List<FileEntry>, showHidden: Boolean, query: String, filters: SearchFilters, now: Long): List<FileEntry> {
        val cached = result
        if (cached != null && filters.date == null && this.source === source &&
            this.showHidden == showHidden && this.query == query && this.filters == filters) return cached
        val computed = if (showHidden && query.isEmpty() && !filters.active) source
            else filter(source, showHidden, query, filters, now)
        this.source = source
        this.showHidden = showHidden
        this.query = query
        this.filters = filters
        this.result = computed
        return computed
    }

    private fun filter(source: List<FileEntry>, showHidden: Boolean, query: String, filters: SearchFilters, now: Long): List<FileEntry> {
        val out = ArrayList<FileEntry>(minOf(source.size, 256))
        val matchQuery = query.isNotEmpty()
        val active = filters.active
        for (i in 0 until source.size) {
            val entry = source[i]
            if (!showHidden && entry.name.startsWith('.')) continue
            if (matchQuery && !entry.name.contains(query, ignoreCase = true)) continue
            if (active && !filters.matches(entry, now)) continue
            out.add(entry)
        }
        return out
    }
}
