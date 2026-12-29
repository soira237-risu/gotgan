package com.quickfiles.app.viewer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext

/** How long the PDF viewer waits for scrolling to settle before writing the visible page to SQLite. */
internal const val PDF_PAGE_SAVE_DEBOUNCE_MS = 400L

/**
 * Persists PDF page changes without a write per scrolled page.
 *
 * Only the page where scrolling settles is saved, and the already-saved page is never written again.
 * When the collector is cancelled (the viewer closing) mid-debounce, the pending page is flushed under
 * [NonCancellable] so jumping into a document and leaving right away still restores the same page.
 */
internal suspend fun persistPdfPages(
    pages: Flow<Int>,
    initialSaved: Int?,
    debounceMs: Long = PDF_PAGE_SAVE_DEBOUNCE_MS,
    save: suspend (Int) -> Unit,
) {
    var lastSaved = initialSaved
    var pending: Int? = null
    try {
        pages.distinctUntilChanged().collectLatest { page ->
            if (page == lastSaved) {
                pending = null
                return@collectLatest
            }
            pending = page
            delay(debounceMs)
            try {
                save(page)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                pending = null
                throw error
            }
            lastSaved = page
            if (pending == page) pending = null
        }
    } finally {
        withContext(NonCancellable) {
            val page = pending
            if (page != null && page != lastSaved) {
                pending = null
                save(page)
                lastSaved = page
            }
        }
    }
}
