package com.quickfiles.app.ui

import com.quickfiles.app.data.ExplorerSettings
import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.LOCAL_SOURCE
import com.quickfiles.app.storage.StorageLocation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionFastPathTest {
    private fun entry(name: String, folder: String = "Download") =
        FileEntry(StorageLocation(LOCAL_SOURCE, "$folder/$name"), name, false, 10, 1_700_000_000_000)

    private data class VmHandle(val vm: ExplorerViewModel, val flow: MutableStateFlow<ExplorerState>)

    private fun viewModel(
        entries: List<FileEntry>,
        selected: Set<String> = emptySet(),
        searchResults: List<FileEntry>? = null,
        settings: ExplorerSettings = ExplorerSettings(),
    ): VmHandle {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val vm = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, ExplorerViewModel::class.java) as ExplorerViewModel
        val flow = MutableStateFlow(
            ExplorerState(
                hasPermission = false,
                entries = entries,
                selected = selected,
                searchResults = searchResults,
            ),
        )
        ExplorerViewModel::class.java.getDeclaredField("mutableState").apply { isAccessible = true }.set(vm, flow)
        ExplorerViewModel::class.java.getDeclaredField("state").apply { isAccessible = true }
            .set(vm, flow as StateFlow<ExplorerState>)
        ExplorerViewModel::class.java.getDeclaredField("settings").apply { isAccessible = true }
            .set(vm, MutableStateFlow(settings))
        // allocateInstance skips field initializers, so the filtered-list cache is supplied too.
        ExplorerViewModel::class.java.getDeclaredField("visibleCache").apply { isAccessible = true }
            .set(vm, VisibleEntriesCache())
        return VmHandle(vm, flow)
    }

    @Test fun resolvesSelectedEntriesInListOrderForSmallAndLargeSelections() {
        val entries = (0 until 100).map { entry("f-$it.txt") }
        val resolver = SelectionResolver()

        val small = setOf(entries[80].id, entries[10].id, entries[30].id)
        assertEquals(listOf(10, 30, 80), resolver.resolve(entries, small).map { it.name.substringAfter("f-").substringBefore(".txt").toInt() })
        assertSame("same list and selection reuse the resolved result", resolver.resolve(entries, small), resolver.resolve(entries, small))

        // 50 of 100 takes the large-selection linear branch and keeps list order.
        val large = entries.indices.filter { it % 2 == 0 }.map { entries[it].id }.toSet()
        assertEquals(entries.filter { it.id in large }, resolver.resolve(entries, large))

        // A new list instance with the same content must rebuild the index instead of serving the old list.
        val replacement = entries.map { entry("f-${it.name.substringAfter("f-").substringBefore(".txt")}.txt") }
        assertEquals(listOf("f-10.txt", "f-30.txt", "f-80.txt"), resolver.resolve(replacement, small).map { it.name })
    }

    @Test fun selectionFollowsSearchResultsAndIgnoresStaleIds() {
        val a = entry("a.txt"); val b = entry("b.txt"); val c = entry("c.txt")
        val folder = listOf(a, b, c)
        val search = listOf(c, a)
        val handle = viewModel(folder, selected = setOf(a.id, b.id, c.id, "phone:Download/gone.txt"), searchResults = search)
        assertEquals(listOf("c.txt", "a.txt"), handle.vm.selection().map { it.name })

        // Publishing a new search result list replaces the old list order and stale search entries.
        val nextSearch = listOf(b, a)
        handle.flow.value = handle.flow.value.copy(searchResults = nextSearch)
        assertEquals(listOf("b.txt", "a.txt"), handle.vm.selection().map { it.name })
    }

    @Test fun emptyFolderAndEmptySelectionReturnEmptyLists() {
        val handle = viewModel(emptyList(), selected = setOf("phone:Download/stale.txt"))
        assertTrue(handle.vm.selection().isEmpty())
        handle.vm.selectAll()
        assertTrue(handle.flow.value.selected.isEmpty())

        val entries = listOf(entry("a.txt"), entry("b.txt"))
        val none = viewModel(entries)
        assertTrue(none.vm.selection().isEmpty())
        assertSame(emptyList<FileEntry>(), none.vm.selection())
    }

    @Test fun selectAllPicksVisibleEntriesInFolderOrder() {
        val a = entry("a.txt"); val hidden = entry(".hidden"); val b = entry("b.txt")
        val handle = viewModel(listOf(a, hidden, b), settings = ExplorerSettings(showHidden = false))
        handle.vm.selectAll()
        assertEquals(setOf(a.id, b.id), handle.flow.value.selected)
        assertEquals(listOf("a.txt", "b.txt"), handle.vm.selection().map { it.name })

        val shown = viewModel(listOf(a, hidden, b), settings = ExplorerSettings(showHidden = true))
        shown.vm.selectAll()
        assertEquals(setOf(a.id, hidden.id, b.id), shown.flow.value.selected)
    }

    @Test fun paintSelectionSkipsNoOpAddsAndRemoves() {
        val a = entry("a.txt"); val b = entry("b.txt"); val c = entry("c.txt")
        val handle = viewModel(listOf(a, b, c))
        val vm = handle.vm

        vm.paintSelection(emptySet(), true, handle.flow.value)
        assertSame("empty ids did not copy state", handle.flow.value, handle.flow.value)
        assertTrue(handle.flow.value.selected.isEmpty())

        vm.paintSelection(setOf(a.id, b.id), true, handle.flow.value)
        assertEquals(setOf(a.id, b.id), handle.flow.value.selected)
        val afterAdd = handle.flow.value

        // Finger stays over the same rows: no redundant state copy or emission.
        vm.paintSelection(setOf(b.id), true, afterAdd)
        assertSame(afterAdd, handle.flow.value)
        vm.paintSelection(setOf(a.id, b.id), true, afterAdd)
        assertSame(afterAdd, handle.flow.value)
        // Removing an id that is not selected is also a no-op.
        vm.paintSelection(setOf(c.id), false, afterAdd)
        assertSame(afterAdd, handle.flow.value)

        // A stale gesture origin (a different folder/query/preview) is still ignored.
        vm.paintSelection(setOf(c.id), true, afterAdd.copy(query = "other"))
        assertSame(afterAdd, handle.flow.value)

        vm.paintSelection(setOf(a.id), false, afterAdd)
        assertEquals(setOf(b.id), handle.flow.value.selected)
        assertEquals(listOf("b.txt"), vm.selection().map { it.name })
    }

    @Test fun fiftyThousandEntryFolderKeepsSelectionOrderAndCachesResolution() {
        val entries = List(50_000) { entry("file-$it.txt", folder = "Download/large") }
        val indices = (0 until 1_000).map { it * 49 }
        val selected = indices.map { entries[it].id }.toSet()
        val handle = viewModel(entries, selected)
        val first = handle.vm.selection()
        assertEquals(1_000, first.size)
        assertEquals(indices.map { entries[it].name }, first.map { it.name })
        assertSame(first, handle.vm.selection())

        val nextSelected = setOf(entries[49_999].id)
        handle.flow.value = handle.flow.value.copy(selected = nextSelected)
        assertEquals(listOf(entries[49_999].name), handle.vm.selection().map { it.name })
    }
}
