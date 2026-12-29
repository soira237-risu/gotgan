package com.quickfiles.app.storage

import java.util.Locale

/** How many selected items get which new name, and why any of them cannot be renamed. */
data class RenamePlan(val items: List<Item>) {
    data class Item(val entry: FileEntry, val name: String, val problem: String?) {
        val changes: Boolean get() = name != entry.name
    }
    val renames: List<Item> = items.filter { it.changes && it.problem == null }
    val valid: Boolean = items.none { it.problem != null } && renames.isNotEmpty()
}

/**
 * Precomputed selection and sibling index. Building this once lets every template/find/replace/start change
 * recompute only the selected items instead of rebuilding the whole folder's key set on each keystroke.
 */
class BatchRenameContext internal constructor(
    val selected: List<FileEntry>,
    private val entries: List<SelectedEntry>,
    private val untouched: Set<String>,
    private val currentOfSelected: Map<String, String>,
) {
    internal class SelectedEntry(
        val entry: FileEntry,
        val id: String,
        val prefix: String,
        val currentKey: String,
        val stem: String,
        val extension: String,
    )

    fun plan(template: String, find: String, replace: String, start: Int = 1): RenamePlan {
        val count = entries.size
        val width = (start + count - 1).coerceAtLeast(0).toString().length
        val names = ArrayList<String>(count)
        val keys = arrayOfNulls<String>(count)
        val counts = HashMap<String, Int>(count * 2)
        var index = 0
        while (index < count) {
            val info = entries[index]
            val base = if (template.isEmpty()) info.entry.name else template
                .replace("{name}", info.stem).replace("{n}", (start + index).toString().padStart(width, '0')) + info.extension
            val name = if (find.isEmpty()) base else base.replace(find, replace)
            names.add(name)
            if (name != info.entry.name) {
                val key = info.prefix + name.lowercase(Locale.ROOT)
                keys[index] = key
                counts[key] = (counts[key] ?: 0) + 1
            }
            index++
        }
        val items = ArrayList<RenamePlan.Item>(count)
        index = 0
        while (index < count) {
            val info = entries[index]
            val name = names[index]
            val key = keys[index]
            val problem = if (key == null) null else when {
                !isValidName(name) -> "사용할 수 없는 이름"
                key == info.currentKey -> "대소문자만 바꿀 수 없음"
                counts.getValue(key) > 1 -> "새 이름이 겹침"
                key in untouched -> "같은 이름의 파일이 있음"
                currentOfSelected[key]?.let { it != info.id } == true -> "다른 선택 항목의 현재 이름과 겹침"
                else -> null
            }
            items.add(RenamePlan.Item(info.entry, name, problem))
            index++
        }
        return RenamePlan(items)
    }
}

/**
 * Batch renaming rules. A template rewrites each name's stem: `{name}` is the old stem and `{n}` a counter
 * padded to the width of the largest number; the extension of a file is kept. Find and replace then applies
 * to the whole resulting name. Names are compared case-insensitively because shared storage is.
 */
object BatchRename {
    fun prepare(selected: List<FileEntry>, siblings: List<FileEntry>): BatchRenameContext {
        val selectedIds = HashSet<String>(selected.size * 2)
        for (entry in selected) selectedIds.add(entry.id)

        val currentOfSelected = HashMap<String, String>(selected.size * 2)
        val entries = ArrayList<BatchRenameContext.SelectedEntry>(selected.size)
        for (entry in selected) {
            val prefix = keyPrefix(entry.location)
            val currentKey = prefix + entry.name.lowercase(Locale.ROOT)
            currentOfSelected[currentKey] = entry.id
            val (stem, ext) = split(entry)
            entries.add(BatchRenameContext.SelectedEntry(entry, entry.id, prefix, currentKey, stem, ext))
        }

        val untouched = HashSet<String>((siblings.size * 4 / 3 + 1).coerceAtLeast(16))
        for (entry in siblings) {
            if (entry.id in selectedIds) continue
            untouched.add(keyPrefix(entry.location) + entry.name.lowercase(Locale.ROOT))
        }
        return BatchRenameContext(selected, entries, untouched, currentOfSelected)
    }

    fun plan(selected: List<FileEntry>, siblings: List<FileEntry>, template: String, find: String, replace: String, start: Int = 1): RenamePlan =
        prepare(selected, siblings).plan(template, find, replace, start)

    private fun split(entry: FileEntry): Pair<String, String> {
        if (entry.isDirectory) return entry.name to ""
        val dot = entry.name.lastIndexOf('.')
        return if (dot <= 0) entry.name to "" else entry.name.substring(0, dot) to entry.name.substring(dot)
    }

    /** Names only collide within one folder; search results can span several. Avoids StorageLocation.parent() and its path split. */
    private fun keyPrefix(location: StorageLocation): String {
        val path = location.path
        val slash = path.lastIndexOf('/')
        val parent = if (slash < 0) "" else path.substring(0, slash)
        return location.sourceId + ":" + parent + "/"
    }
}

private fun isValidName(name: String): Boolean =
    name.trim() == name && name.isNotBlank() && name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it == '\u0000' || it.code < 32 }
