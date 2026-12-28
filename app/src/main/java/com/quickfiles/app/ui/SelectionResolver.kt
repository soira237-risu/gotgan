package com.quickfiles.app.ui

import com.quickfiles.app.storage.FileEntry

/**
 * Resolves selected ids against the visible entry list while keeping that list's order.
 *
 * The id index is built once per list instance, so unrelated state updates and selection
 * drags do not scan a large folder or allocate every entry id again. Small selections are
 * resolved by id lookup and sorted by their original positions; large selections take a
 * single linear pass over the cached ids.
 */
internal class SelectionResolver {
    private var indexedList: List<FileEntry>? = null
    private var indexedIds: Array<String>? = null
    private var indexById: HashMap<String, Int>? = null
    private var duplicateIds = false

    private var resolvedList: List<FileEntry>? = null
    private var resolvedSelected: Set<String>? = null
    private var resolvedResult: List<FileEntry> = emptyList()

    @Synchronized
    fun resolve(entries: List<FileEntry>, selected: Set<String>): List<FileEntry> {
        if (selected.isEmpty()) {
            if (indexedList != null && indexedList !== entries) clearIndex()
            if (resolvedResult.isNotEmpty()) {
                resolvedList = null
                resolvedSelected = null
                resolvedResult = emptyList()
            }
            return emptyList()
        }
        if (entries === resolvedList && selected === resolvedSelected) return resolvedResult
        ensureIndex(entries)
        val result = if (duplicateIds || selected.size * 4 >= entries.size) {
            val ids = indexedIds!!
            val out = ArrayList<FileEntry>(minOf(entries.size, selected.size))
            for (i in entries.indices) if (ids[i] in selected) out.add(entries[i])
            out
        } else {
            val map = indexById!!
            val positions = ArrayList<Int>(selected.size)
            for (id in selected) map[id]?.let { positions.add(it) }
            if (positions.isEmpty()) emptyList()
            else {
                positions.sort()
                val out = ArrayList<FileEntry>(positions.size)
                for (i in positions) out.add(entries[i])
                out
            }
        }
        resolvedList = entries
        resolvedSelected = selected
        resolvedResult = result
        return result
    }

    private fun ensureIndex(entries: List<FileEntry>) {
        if (entries === indexedList) return
        val size = entries.size
        val ids = Array(size) { "" }
        val map = HashMap<String, Int>((size * 4 / 3) + 1)
        var duplicate = false
        for (i in entries.indices) {
            val id = entries[i].id
            ids[i] = id
            if (map.put(id, i) != null) duplicate = true
        }
        indexedList = entries
        indexedIds = ids
        indexById = map
        duplicateIds = duplicate
    }

    private fun clearIndex() {
        indexedList = null
        indexedIds = null
        indexById = null
        duplicateIds = false
    }
}
