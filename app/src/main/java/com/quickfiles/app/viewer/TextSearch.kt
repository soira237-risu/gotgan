package com.quickfiles.app.viewer

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Longest line the text viewer shows as one row; longer lines are cut into rows of this many chars. */
const val TEXT_ROW_CHARS = 4096

/** Pause after the last key before the viewer searches, so a burst of keys (or IME composition steps) costs one scan. */
const val TEXT_SEARCH_DEBOUNCE_MS = 200L

private const val CHECK_EVERY = 1024

/** The rows the text viewer shows for [text]: each line, with lines over [TEXT_ROW_CHARS] cut into pieces. Stops early when cancelled. */
suspend fun textRows(text: String): List<String> {
    val context = currentCoroutineContext()
    val rows = ArrayList<String>()
    text.lineSequence().forEachIndexed { i, line -> if (i % CHECK_EVERY == 0) context.ensureActive(); if (line.length > TEXT_ROW_CHARS) rows += line.chunked(TEXT_ROW_CHARS) else rows += line }
    return rows
}

/** The [rows] that contain [query], ignoring case, in order; all of them for an empty query. Stops early when cancelled. */
suspend fun searchTextRows(rows: List<String>, query: String): List<String> {
    if (query.isEmpty()) return rows
    val context = currentCoroutineContext()
    return rows.filterIndexed { i, row -> if (i % CHECK_EVERY == 0) context.ensureActive(); row.contains(query, true) }
}
