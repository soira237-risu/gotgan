package com.quickfiles.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.quickfiles.app.storage.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import com.quickfiles.app.AppGraph
import com.quickfiles.app.data.*
import com.quickfiles.app.operations.*
import com.quickfiles.app.viewer.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import org.json.JSONArray

data class PreviewState(
    val entry: FileEntry, val loading: Boolean = true, val read: Long = 0, val total: Long? = null,
    val bitmap: Bitmap? = null, val text: TextPreview? = null, val error: String? = null,
    val cp949: Boolean = false, val decodedText: String = "", val previous: FileEntry? = null, val next: FileEntry? = null,
    val gallery: List<FileEntry> = emptyList(),
    val asset: File? = null, val document: TextDocument? = null, val pdf: PdfDocument? = null, val archive: ArchiveDocument? = null,
    val draft: String? = null, val unsupported: Boolean = false,
    val archiveSelected: Set<String> = emptySet(), val archiveCurrent: String? = null,
    val token: String = UUID.randomUUID().toString(),
)

/** A passing confirmation shown as a snackbar; [id] lets the same text show again. [action] labels the one thing it offers. */
data class Toast(val message: String, val id: Long = System.nanoTime(), val action: String? = null, val run: (() -> Unit)? = null)

data class Handoff(val name: String, val read: Long = 0, val total: Long? = null, val title: String = "다른 앱으로 열기")

/** An app asked Gotgan to pick files (ACTION_GET_CONTENT); tapping a matching file returns it instead of opening it. */
class PickRequest(val mimeTypes: List<String>, val multiple: Boolean, val deliver: (List<android.net.Uri>) -> Unit, val cancel: () -> Unit) {
    fun accepts(entry: FileEntry) = !entry.isDirectory && MimeTypes.accepts(mimeTypes, MimeTypes.forName(entry.name).let { if (it == MimeTypes.ANY) "application/octet-stream" else it })
    val label: String get() = when {
        mimeTypes.isEmpty() || mimeTypes.any { it == "*/*" } -> "파일"
        mimeTypes.all { it.startsWith("image/") } -> "사진"
        mimeTypes.all { it.startsWith("video/") } -> "영상"
        mimeTypes.all { it.startsWith("audio/") } -> "음악"
        else -> "파일"
    }
}

/** A storage analysis of one folder tree; [report] is null while it runs. */
data class AnalysisState(val root: StorageLocation, val running: Boolean = true, val progress: ScanProgress = ScanProgress(0, 0),
    val report: StorageReport? = null, val error: String? = null)

data class ConnectionEditor(
    val token: String = UUID.randomUUID().toString(), val existing: ConnectionProfile? = null,
    val name: String = "", val url: String = "", val username: String = "", val password: String = "",
    val busy: Boolean = false, val result: String? = null,
    /** An SFTP server key the user is asked to compare with the server before Gotgan signs in. */
    val hostKey: PendingHostKey? = null,
)

data class PendingHostKey(val host: String, val key: String, val fingerprint: String)

data class ExplorerState(
    val profiles: List<ConnectionProfile> = emptyList(), val profilesReady: Boolean = false,
    val location: StorageLocation? = null, val entries: List<FileEntry> = emptyList(),
    val sort: SortOrder = SortOrder.NAME, val index: Int = 0, val offset: Int = 0,
    val loading: Boolean = false, val error: String? = null,
    val hasPermission: Boolean = Environment.isExternalStorageManager(),
    val preview: PreviewState? = null, val editor: ConnectionEditor? = null,
    val selected: Set<String> = emptySet(), val query: String = "", val searching: Boolean = false,
    val searchOpen: Boolean = false, val anchor: ViewportAnchor = ViewportAnchor(),
    val direction: SortDirection = SortDirection.ASCENDING, val viewportEpoch: Int = 0,
    val searchResults: List<FileEntry>? = null, val writable: Boolean = false, val notice: String? = null,
    /** Search type filter; null shows every kind. */
    val kind: FileKind? = null,
    /** Search date and size conditions. */
    val date: DateFilter? = null, val size: SizeFilter? = null,
    /** This folder's remembered list/grid choice; null follows the global default. */
    val gridOverride: Boolean? = null,
    /** A file being fetched so another app can open it; null when idle. */
    val handoff: Handoff? = null,
    /** A confirmation that needs no answer; errors and questions use [notice] instead. */
    val toast: Toast? = null,
)

private data class FolderSnapshot(val entries: List<FileEntry>, val sort: SortOrder, val index: Int, val offset: Int, val direction: SortDirection, val anchor: ViewportAnchor)

/** How often a running recursive search shows what it has found so far. */
private const val SEARCH_PUBLISH_MS = 250L

class ExplorerViewModel(application: Application, private val saved: SavedStateHandle, val tabId: String = "A") : AndroidViewModel(application) {
    /** Image tiles now on screen, so the viewer can grow from the tapped one and fly back into the current one. */
    internal val tiles = mutableMapOf<String, TileRef>()
    /** The image whose tile is in flight; that tile stays empty until the flight lands. */
    internal var flightEntryId by mutableStateOf<String?>(null)
    /** Last image shown in this viewer session; the viewer is rebuilt per image, so it cannot remember this itself. */
    internal var lastViewedImageId: String? = null
    val graph = AppGraph.get(application)
    val settings = graph.settings.settings.stateIn(viewModelScope, SharingStarted.Eagerly, ExplorerSettings())
    val places = MutableStateFlow<List<SavedValue>>(emptyList())
    /** Mounted USB drives and SD cards; they appear and vanish as the user plugs them in. */
    val volumes = graph.repository.volumes.volumes
    private val store = ConnectionStore(application)
    private val cache = PreviewCache(File(application.cacheDir, "previews"))
    private val mutableState = MutableStateFlow(ExplorerState())
    val state = mutableState.asStateFlow()
    private var selectionResolver: SelectionResolver? = null
    private val folders = LinkedHashMap<String, FolderSnapshot>()
    /** Cached image positions for the open viewer's gallery; rebuilt only when the list changes. */
    private val entryGallery = ImageGalleryIndex.Cache()
    internal fun imageGallery(source: List<FileEntry>): ImageGalleryIndex = entryGallery.of(source)
    private var browsing: Job? = null
    private var viewing: Job? = null
    private var editing: Job? = null
    private var browseGeneration = 0
    private var viewGeneration = 0
    private var restored = false
    private var searching: Job? = null
    private var searchGeneration = 0
    private var persisting: Job? = null
    // Pixel offsets are restoration data, not screen content. Keep them out of the
    // observed ExplorerState until scrolling settles or the browser changes context.
    private var pendingViewport: ViewportAnchor? = null
    private var imageLease: ContentCache.Lease? = null
    private var textSession: TextDocument.Session? = null
    private val sharing = mutableListOf<ContentCache.Lease>()
    private val handoffs = mutableListOf<ContentCache.Lease>()
    private var handing: Job? = null
    private var handoffGeneration = 0
    private val textHistory = mutableListOf<Long>()
    /** [fromChange]: asked for by a finished file operation, so paced by [changePacer]; other relists go at once. */
    private class Relist(val location: StorageLocation, val quiet: Boolean, val ifChanged: Boolean = false, val fromChange: Boolean = false)
    /** A copy announces the folder once per file; re-reading it per file costs O(N²) stats, so these start at most every 750 ms. */
    private val changePacer = ChangePacer(750)
    /** The same for removable volumes' free space, re-read on Main at most once a second, the last after the burst. */
    private val volumePacer = ChangePacer(1_000)
    private var volumeRefresh: Job? = null
    /** A phone folder's own modified time when its cached listing was read; a folder that still shows it needs no relist. */
    private val folderStamps = HashMap<String, Long>()
    private val visibleCache = VisibleEntriesCache()
    private suspend fun folderStamp(source: StorageProvider, location: StorageLocation): Long? =
        if (!isLocalSource(location.sourceId)) null
        else try { source.stat(location).modified } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    private fun keepStamp(location: StorageLocation, stamp: Long?) { if (stamp == null) folderStamps.remove(location.key) else folderStamps[location.key] = stamp }
    /** Re-reads of the open folder; only the latest request matters. */
    private val relists = kotlinx.coroutines.channels.Channel<Relist>(kotlinx.coroutines.channels.Channel.CONFLATED)

    /**
     * Shows outside changes (downloads, camera, other apps) in an open phone or memory card folder, e.g. when
     * returning to the app. Remote folders keep their cached listing until refreshed, to spare the network.
     */
    fun revalidate() = revalidate(ifChanged = false)

    /** With [ifChanged], a folder whose own modified time is unchanged since it was listed is not read again. */
    private fun revalidate(ifChanged: Boolean) {
        val current = state.value
        val location = current.location ?: return
        if (current.loading || !isLocalSource(location.sourceId) || !current.hasPermission) return
        relists.trySend(Relist(location, quiet = true, ifChanged = ifChanged))
    }

    init {
        viewModelScope.launch {
            // Collect quickly so a burst of changes never fills the engine's buffer; the listing itself is conflated below.
            graph.operations.changed.collect { location ->
                folders.remove(location.key)
                if (isVolumeSource(location.sourceId) && volumeRefresh?.isActive != true)
                    volumeRefresh = viewModelScope.launch { delay(volumePacer.wait()); graph.repository.volumes.refresh() }
                if (state.value.location == location) relists.trySend(Relist(location, quiet = false, fromChange = true))
            }
        }
        viewModelScope.launch {
            for (next in relists) {
                var request = next
                if (state.value.location != request.location) continue
                // Whatever arrived while waiting is newer and replaces this request, as the conflated channel would.
                if (request.fromChange) { val wait = changePacer.wait(); if (wait > 0) { delay(wait); relists.tryReceive().getOrNull()?.let { request = it } } }
                if (state.value.location != request.location) continue
                val generation = browseGeneration
                try {
                    val source = provider(request.location.sourceId)
                    // Read before the listing, so a change made while listing still shows as a newer time next check.
                    val stamp = folderStamp(source, request.location)
                    if (request.ifChanged && stamp != null && folderStamps[request.location.key] == stamp) continue
                    val entries = source.list(request.location).filterNot { OperationEngine.isManagedName(it.name) }
                    val order = SortSpec(state.value.sort, state.value.direction)
                    val sorted = withContext(Dispatchers.Default) { sortedEntries(entries, order) }
                    val presentIds = sorted.mapTo(HashSet()) { it.id }
                    if (generation == browseGeneration && state.value.location == request.location) {
                        keepStamp(request.location, stamp)
                        mutableState.update { current ->
                            val removedIds = current.entries.filterNot { it.id in presentIds }.mapTo(HashSet()) { it.id }
                            current.copy(entries = sorted, selected = current.selected - removedIds)
                        }
                        rememberFolder()
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (!request.quiet && generation == browseGeneration) notice(readableError(e)) }
            }
        }
        refreshPlaces()
        viewModelScope.launch {
            // Locking (by hand, or after the app has been away) closes whatever was open from the vault.
            vault.items.collect { items ->
                if (items != null) return@collect
                folders.keys.filter { it.substringBefore(':') == VAULT_SOURCE }.forEach { folders.remove(it) }
                if (state.value.location?.sourceId == VAULT_SOURCE || state.value.preview?.entry?.location?.sourceId == VAULT_SOURCE) {
                    home(); inform("잠금 보관함을 잠갔습니다.")
                }
            }
        }
        viewModelScope.launch {
            volumes.collect { mounted ->
                val ids = mounted.mapTo(HashSet()) { it.sourceId }
                folders.keys.filter { isVolumeSource(it.substringBefore(':')) && it.substringBefore(':') !in ids }.forEach { folders.remove(it) }
                val location = state.value.location
                if (location != null && isVolumeSource(location.sourceId) && location.sourceId !in ids) {
                    home(); inform("이동식 저장소가 분리되어 저장소 목록으로 돌아왔습니다.")
                }
            }
        }
        viewModelScope.launch {
            val persisted = graph.dao.saved("tab:$tabId")?.value?.let { runCatching { JSONObject(it) }.getOrNull() }
            store.profiles.catch { mutableState.update { it.copy(profilesReady = true, error = "저장소 설정을 읽지 못했습니다. 앱을 다시 실행해 주세요.") } }
                .collect { profiles ->
                    mutableState.update { it.copy(profiles = profiles, profilesReady = true) }
                    if (!restored) {
                        restored = true
                        val source = saved.get<String>("source") ?: persisted?.optString("source")
                        if (!source.isNullOrBlank()) {
                            val location = runCatching { StorageLocation(source!!, saved["path"] ?: persisted?.optString("path").orEmpty()) }.getOrNull()
                            // A tab left in the vault comes back at home rather than asking for a fingerprint at launch.
                            if (location != null && location.sourceId != VAULT_SOURCE) {
                                val sort = runCatching { SortOrder.valueOf(saved["sort"] ?: persisted?.optString("sort", "NAME") ?: "NAME") }.getOrDefault(SortOrder.NAME)
                                val index = saved.get<Int>("index") ?: persisted?.optInt("index") ?: 0
                                val offset = saved.get<Int>("offset") ?: persisted?.optInt("offset") ?: 0
                                val direction = runCatching { SortDirection.valueOf(saved["direction"] ?: persisted?.optString("direction").orEmpty()) }.getOrDefault(legacyDirection(sort))
                                val anchor = ViewportAnchor(saved["anchorId"] ?: persisted?.optString("anchorId")?.takeIf { it.isNotEmpty() }, index, offset, saved["layout"] ?: persisted?.optString("layout", "list") ?: "list")
                                navigate(location, restoredSort = sort, restoredIndex = index, restoredOffset = offset, restoredDirection = direction, restoredAnchor = anchor)
                            }
                        }
                    }
                }
        }
    }

    suspend fun provider(sourceId: String): StorageProvider = graph.repository.provider(sourceId)

    /** A home-screen shortcut opened this folder; it wins over the folder this tab would otherwise restore. */
    fun openShortcut(location: StorageLocation) {
        restored = true
        closePreview()
        navigate(location)
    }
    /** Pins the current folder to the launcher. */
    fun pinShortcut() {
        val location = state.value.location ?: return
        val label = location.path.substringAfterLast('/').ifEmpty { sourceName(location.sourceId) }
        if (!FolderShortcuts.pin(getApplication(), location, label)) notice("이 홈 화면 앱은 바로가기 추가를 지원하지 않습니다.")
    }

    fun sourceName(sourceId: String) = if (sourceId == LOCAL_SOURCE) "휴대폰 저장소"
        else if (sourceId == INBOX_SOURCE) "받은 파일"
        else if (sourceId == OFFLINE_SOURCE) "기기에 보관한 파일"
        else if (sourceId == VAULT_SOURCE) "잠금 보관함"
        else if (isVolumeSource(sourceId)) graph.repository.volumes.volume(sourceId)?.name ?: "이동식 저장소 (분리됨)"
        else state.value.profiles.firstOrNull { it.id == sourceId }?.name ?: "서버"

    fun navigate(location: StorageLocation, refresh: Boolean = false, restoredSort: SortOrder? = null, restoredIndex: Int = 0, restoredOffset: Int = 0, restoredDirection: SortDirection? = null, restoredAnchor: ViewportAnchor? = null) {
        // Every way into the vault (home, favorites, shortcuts) asks for the fingerprint or screen lock first.
        if (location.sourceId == VAULT_SOURCE && !vault.isUnlocked) { openVault(location); return }
        rememberFolder()
        searching?.cancel(); searchGeneration++; searchReturn = null
        closePreview()
        entryGallery.clear()
        textHistory.clear()
        browsing?.cancel()
        val generation = ++browseGeneration
        val old = folders[location.key]
        val order = restoredSort ?: old?.sort ?: SortOrder.NAME
        val direction = restoredDirection ?: old?.direction ?: legacyDirection(order)
        val anchor = old?.anchor ?: restoredAnchor ?: ViewportAnchor(index = restoredIndex, offset = restoredOffset)
        val index = old?.index ?: restoredIndex
        val offset = old?.offset ?: restoredOffset
        val canUseCache = old != null && !refresh && (!isLocalSource(location.sourceId) || state.value.hasPermission)
        mutableState.update { it.copy(location = location, entries = if (canUseCache) old!!.entries else emptyList(), sort = order,
            index = index, offset = offset, direction = direction, anchor = anchor, searchOpen = false, viewportEpoch = it.viewportEpoch + 1, loading = !canUseCache, error = null, selected = emptySet(), query = "", searchResults = null, searching = false, kind = null, date = null, size = null,
            gridOverride = if (it.location == location) it.gridOverride else null, writable = !isLocalSource(location.sourceId) || it.hasPermission) }
        savePosition()
        if (location.sourceId != VAULT_SOURCE) viewModelScope.launch {
            graph.dao.save(SavedValue("recent:${location.key}", location.encode()))
            graph.dao.pruneSavedPrefix("recent:%", SavedStatePrefix.RECENT_PLACES_KEEP)
            refreshPlaces()
        }
        viewModelScope.launch {
            val remembered = graph.dao.saved(viewKey(location))?.value?.let { it == "grid" }
            if (state.value.location == location) mutableState.update { it.copy(gridOverride = remembered) }
        }
        // Going back to a cached phone folder reads it again only if its contents changed meanwhile, so back stays instant.
        if (canUseCache) { revalidate(ifChanged = true); return }
        browsing = viewModelScope.launch {
            try {
                val source = provider(location.sourceId)
                val stamp = folderStamp(source, location)
                val entries = source.list(location).filterNot { OperationEngine.isManagedName(it.name) }
                val sorted = withContext(Dispatchers.Default) { sortedEntries(entries, SortSpec(state.value.sort, state.value.direction)) }
                if (generation == browseGeneration) {
                    keepStamp(location, stamp)
                    mutableState.update { it.copy(entries = sorted, loading = false, error = null, writable = source.capabilities.writable) }
                    rememberFolder()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == browseGeneration) mutableState.update { it.copy(entries = emptyList(), loading = false, error = readableError(e)) } }
        }
    }

    fun home() {
        rememberFolder()
        searching?.cancel(); searchGeneration++; persisting?.cancel(); searchReturn = null
        browsing?.cancel(); browseGeneration++
        closePreview()
        entryGallery.clear()
        mutableState.update { it.copy(location = null, entries = emptyList(), loading = false, error = null, selected = emptySet(), query = "", searchOpen = false, searchResults = null, kind = null, date = null, size = null, gridOverride = null) }
        saved["source"] = null
        viewModelScope.launch { graph.dao.removeSaved("tab:$tabId") }
    }

    fun back() {
        if (state.value.editor != null) { closeEditor(); return }
        if (state.value.preview != null) { closePreview(); return }
        if (state.value.selected.isNotEmpty()) { clearSelection(); return }
        if (state.value.searchOpen) { showSearch(false); return }
        val parent = state.value.location?.parent()
        if (parent == null) home() else navigate(parent)
    }

    fun scroll(index: Int, offset: Int) = viewport(ViewportAnchor(visibleEntries().getOrNull(index)?.id, index, offset))

    fun currentViewportAnchor(): ViewportAnchor = pendingViewport ?: state.value.anchor

    fun trackViewport(anchor: ViewportAnchor, settled: Boolean, origin: ExplorerState) {
        val current = state.value
        // The old Lazy layout may finish a callback while a new folder, sort or
        // search is being composed. It must not overwrite that context's anchor.
        if (current.loading || current.location == null || current.location != origin.location ||
            current.viewportEpoch != origin.viewportEpoch || current.query != origin.query ||
            (current.searchResults != null) != (origin.searchResults != null)) return
        if (currentViewportAnchor() != anchor) {
            if (pendingViewport == null) { persisting?.cancel(); persisting = null }
            pendingViewport = anchor
            // SavedStateHandle stays current even if the Activity stops mid-fling.
            saveViewport(anchor)
        }
        if (settled) flushViewport()
    }

    fun flushViewport() {
        val anchor = pendingViewport ?: return
        viewport(anchor)
    }

    fun viewport(anchor: ViewportAnchor) {
        val hadPendingViewport = pendingViewport != null
        pendingViewport = null
        if (state.value.loading) return
        if (state.value.anchor == anchor) {
            // A drag can return to its starting position after cancelling that
            // position's queued Room write. Restore the write without a UI emission.
            if (hadPendingViewport) savePosition()
            return
        }
        mutableState.update { it.copy(index = anchor.index, offset = anchor.offset, anchor = anchor) }
        rememberFolder(); savePosition()
    }

    private var sorting: Job? = null
    fun sort(order: SortOrder) = sort(SortSpec(order))
    fun sort(spec: SortSpec) {
        if (state.value.loading) return
        flushViewport()
        sorting?.cancel()
        val generation = browseGeneration
        val entries = state.value.entries
        val results = state.value.searchResults
        sorting = viewModelScope.launch {
            val sorted = withContext(Dispatchers.Default) { sortedEntries(entries, spec) }
            val searched = withContext(Dispatchers.Default) { results?.let { sortedEntries(it, spec) } }
            if (generation != browseGeneration) return@launch
            pendingViewport = null
            mutableState.update { it.copy(sort = spec.order, direction = spec.direction, entries = sorted, searchResults = searched,
                index = 0, offset = 0, anchor = ViewportAnchor(), viewportEpoch = it.viewportEpoch + 1) }
            rememberFolder(); savePosition()
        }
    }

    fun showSearch(open: Boolean) {
        if (!open) { mutableState.update { it.copy(kind = null, date = null, size = null) }; query("") }
        mutableState.update { if (open) it.copy(searchOpen = true) else it.copy(searchOpen = false, kind = null, date = null, size = null) }
    }

    fun kind(value: FileKind?) = filters(filters().copy(kind = value))
    fun date(value: DateFilter?) = filters(filters().copy(date = value))
    fun size(value: SizeFilter?) = filters(filters().copy(size = value))
    fun filters() = state.value.let { SearchFilters(it.kind, it.date, it.size) }
    private fun filters(value: SearchFilters) {
        flushViewport()
        val current = state.value
        if (value == filters()) return
        val anchor = if (!value.active && current.query.isEmpty()) searchReturn.also { searchReturn = null } ?: current.anchor
            else { if (searchReturn == null) searchReturn = current.anchor; ViewportAnchor(layout = current.anchor.layout) }
        // Subfolder results found without a name were narrowed by the old conditions, so they no longer apply.
        if (current.query.isBlank() && current.searchResults != null) { searching?.cancel(); searchGeneration++ }
        mutableState.update { it.copy(kind = value.kind, date = value.date, size = value.size, selected = emptySet(), index = anchor.index, offset = anchor.offset, anchor = anchor,
            searchResults = if (it.query.isBlank()) null else it.searchResults, searching = if (it.query.isBlank()) false else it.searching) }
    }

    /** Effective list/grid for the current location. */
    fun grid(settings: ExplorerSettings = this.settings.value) = state.value.gridOverride ?: settings.grid

    /** In a folder the choice is remembered for that folder only; at the storage home it changes the default. */
    fun setGrid(grid: Boolean) {
        val location = state.value.location
        if (location == null) { updateSettings { it.copy(grid = grid) }; return }
        mutableState.update { it.copy(gridOverride = grid) }
        viewModelScope.launch { graph.dao.save(SavedValue(viewKey(location), if (grid) "grid" else "list")) }
    }

    private fun viewKey(location: StorageLocation) = "view:${location.key}"

    private fun rememberFolder() {
        flushViewport()
        val current = state.value
        if (current.location != null && !current.loading && current.error == null) {
            folders[current.location.key] = FolderSnapshot(current.entries, current.sort, current.index, current.offset, current.direction, current.anchor)
            // Bound in-memory listings; process restoration stores only a tiny navigation record.
            while (folders.size > 12) folders.remove(folders.keys.first())
        }
    }

    private fun savePosition() {
        val current = state.value
        saved["source"] = current.location?.sourceId
        saved["path"] = current.location?.path
        saved["sort"] = current.sort.name
        saved["direction"] = current.direction.name
        saveViewport(current.anchor)
        persisting?.cancel()
        persisting = viewModelScope.launch {
            delay(200)
            if (current.location != null) graph.dao.save(SavedValue("tab:$tabId", JSONObject().put("source", current.location.sourceId).put("path", current.location.path).put("sort", current.sort.name).put("index", current.index).put("offset", current.offset).put("direction", current.direction.name).put("anchorId", current.anchor.fileId.orEmpty()).put("layout", current.anchor.layout).toString()))
        }
    }

    private fun saveViewport(anchor: ViewportAnchor) {
        saved["index"] = anchor.index
        saved["offset"] = anchor.offset
        saved["anchorId"] = anchor.fileId
        saved["layout"] = anchor.layout
    }

    fun permissionChanged(granted: Boolean) {
        val changed = granted != state.value.hasPermission
        mutableState.update { it.copy(hasPermission = granted) }
        if (changed) {
            folders.keys.filter { isLocalSource(it.substringBefore(':')) }.forEach { folders.remove(it) }
            val location = state.value.location
            if (location != null && isLocalSource(location.sourceId)) navigate(location, refresh = true)
        }
    }

    /** Set by the Activity while another app is waiting for a picked file. */
    var picker: PickRequest? by mutableStateOf(null)

    /** Returns a direct on-disk file for safe local/USB/offline-kept images without main-thread I/O, or null for remote/vault/link files. */
    internal fun localImageFile(entry: FileEntry): File? {
        if (entry.isLink || entry.accessError != null || entry.location.path.isEmpty()) return null
        val path = entry.location.path
        val segments = path.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        val protected = path == "Android/data" || path.startsWith("Android/data/") || path == "Android/obb" || path.startsWith("Android/obb/")
        return when (entry.location.sourceId) {
            LOCAL_SOURCE -> if (!protected && state.value.hasPermission) File(Environment.getExternalStorageDirectory(), path) else null
            VAULT_SOURCE, INBOX_SOURCE, OFFLINE_SOURCE -> null
            else -> if (isVolumeSource(entry.location.sourceId)) {
                if (!protected && state.value.hasPermission) graph.repository.volumes.volume(entry.location.sourceId)?.let { File(it.directory, path) } else null
            } else {
                // A kept copy stands in for the listed file only while it is still that version, as in ContentCache.
                graph.repository.offline.copyOf(entry.location)?.takeIf { it.revision.matches(entry.revision) }?.file
            }
        }
    }

    private var recentJob: Job? = null
    private var prefetchJob: Job? = null
    /** Pinned on-disk files for the active image and its prefetched NAS neighbors; released on viewer close. */
    private val galleryLeases = LinkedHashMap<String, ContentCache.Lease>(12, .75f, true)
    internal val galleryAssets = MutableStateFlow<Map<String, File>>(emptyMap())

    private fun rememberGalleryLease(entryId: String, lease: ContentCache.Lease, keepIds: Set<String>) {
        synchronized(galleryLeases) {
            val existing = galleryLeases[entryId]
            if (existing != null) {
                if (existing.file.absolutePath == lease.file.absolutePath) {
                    lease.close()
                    return
                }
                existing.close()
            }
            galleryLeases[entryId] = lease
            while (galleryLeases.size > 9) {
                val victim = galleryLeases.keys.firstOrNull { it != entryId && it !in keepIds } ?: break
                galleryLeases.remove(victim)?.close()
            }
            galleryAssets.value = galleryLeases.mapValues { it.value.file }
        }
    }

    private fun clearGalleryLeases() {
        prefetchJob?.cancel(); prefetchJob = null
        synchronized(galleryLeases) {
            galleryLeases.values.forEach { runCatching { it.close() } }
            galleryLeases.clear()
            galleryAssets.value = emptyMap()
        }
    }

    private fun prefetchGalleryNeighbors(gallery: List<FileEntry>, position: Int, sessionToken: String) {
        prefetchJob?.cancel()
        if (position !in gallery.indices || gallery.size <= 1) return
        val keepIds = ((position - 2).coerceAtLeast(0)..(position + 3).coerceAtMost(gallery.lastIndex))
            .map { gallery[it].id }.toSet()
        prefetchJob = viewModelScope.launch(Dispatchers.IO) {
            val offsets = if (graph.unmetered()) listOf(1, -1, 2, -2, 3) else listOf(1, -1)
            val candidates = offsets.mapNotNull { gallery.getOrNull(position + it) }
                .filter { it.isImage && it.accessError == null && it.location.sourceId != VAULT_SOURCE && localImageFile(it) == null }
            if (candidates.isEmpty()) return@launch
            // First: surface any already-cached disk copies immediately with zero network traffic.
            val missing = mutableListOf<FileEntry>()
            for (neighbor in candidates) {
                ensureActive()
                if (state.value.preview?.token != sessionToken) return@launch
                if (neighbor.id in galleryAssets.value) continue
                val disk = runCatching { graph.cache.cached(neighbor) }.getOrNull()
                if (disk != null) {
                    if (state.value.preview?.token == sessionToken) rememberGalleryLease(neighbor.id, disk, keepIds)
                    else disk.close()
                } else {
                    missing += neighbor
                }
            }
            if (missing.isEmpty()) return@launch
            // Second: fetch up to 2 uncached neighbors concurrently so swiping next/previous is seamless.
            val gate = kotlinx.coroutines.sync.Semaphore(2)
            kotlinx.coroutines.coroutineScope {
                missing.forEach { neighbor ->
                    launch {
                        gate.acquire()
                        try {
                            ensureActive()
                            if (state.value.preview?.token != sessionToken) return@launch
                            if (neighbor.id in galleryAssets.value) return@launch
                            val source = provider(neighbor.location.sourceId)
                            val lease = graph.cache.full(source, neighbor, IMAGE_LIMIT, trustEntry = true)
                            if (state.value.preview?.token == sessionToken) rememberGalleryLease(neighbor.id, lease, keepIds)
                            else lease.close()
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { /* Prefetch failures are silent; active open reports real errors. */ }
                        finally { gate.release() }
                    }
                }
            }
        }
    }

    /** Switches the active image inside an already-open image viewer session without recreating the viewer or flashing spinners. */
    internal fun selectGalleryImage(entry: FileEntry) {
        val current = state.value.preview ?: return
        // The selected image is loaded again only when its last load failed ("다시 시도").
        if (!current.entry.isImage || !entry.isImage || (current.entry.id == entry.id && current.error == null)) return
        val gallery = current.gallery.ifEmpty { listOf(entry) }
        val position = imageGallery(gallery).indexOf(entry.id)
        val sessionToken = current.token
        val keepIds = ((position - 2).coerceAtLeast(0)..(position + 3).coerceAtMost(gallery.lastIndex))
            .mapNotNull { gallery.getOrNull(it)?.id }.toSet() + entry.id
        val readyFile = localImageFile(entry) ?: galleryAssets.value[entry.id]
        lastViewedImageId = entry.id
        viewing?.cancel()
        val generation = ++viewGeneration
        mutableState.update {
            it.copy(preview = current.copy(
                entry = entry,
                previous = if (position > 0) gallery[position - 1] else null,
                next = if (position >= 0 && position + 1 < gallery.size) gallery[position + 1] else null,
                loading = readyFile == null,
                read = 0, total = null, error = null,
                asset = readyFile, bitmap = null,
            ))
        }
        recentJob?.cancel()
        recentJob = viewModelScope.launch {
            delay(500)
            runCatching { com.quickfiles.app.data.RecentFiles.record(graph.dao, entry) }
        }
        if (readyFile != null) {
            prefetchGalleryNeighbors(gallery, position, sessionToken)
            return
        }
        viewing = viewModelScope.launch {
            try {
                val source = provider(entry.location.sourceId)
                var lastProgress = 0L
                val progress: (Long, Long?) -> Unit = { bytes, total ->
                    val now = System.nanoTime()
                    if (now - lastProgress >= 100_000_000 || bytes == total) {
                        lastProgress = now
                        if (generation == viewGeneration) mutableState.update { it.copy(preview = it.preview?.copy(read = bytes, total = total)) }
                    }
                }
                val lease = graph.cache.full(source, entry, if (isLocalSource(entry.location.sourceId)) Long.MAX_VALUE else IMAGE_LIMIT, trustEntry = true, progress = progress)
                if (state.value.preview?.token != sessionToken) { lease.close(); return@launch }
                rememberGalleryLease(entry.id, lease, keepIds)
                if (generation == viewGeneration) {
                    mutableState.update { it.copy(preview = it.preview?.copy(loading = false, asset = lease.file)) }
                    prefetchGalleryNeighbors(gallery, position, sessionToken)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                DiagnosticLog.record("PREVIEW", "read", e)
                if (generation == viewGeneration) mutableState.update { it.copy(preview = it.preview?.copy(loading = false, error = readableError(e))) }
            }
        }
    }

    /** Shares a single non-directory file (used directly by viewers). */
    fun shareEntry(entry: FileEntry) {
        if (!entry.isDirectory) shareEntries(listOf(entry))
    }

    fun open(entry: FileEntry) {
        flushViewport()
        if (entry.accessError != null) { notice(entry.accessError); return }
        picker?.let { request -> if (!entry.isDirectory) { pick(listOf(entry), request); return } }
        if (!entry.isDirectory) viewModelScope.launch { runCatching { com.quickfiles.app.data.RecentFiles.record(graph.dao, entry) } }
        if (entry.isDirectory) { navigate(entry.location); return }
        if (entry.isVideo || entry.isAudio) {
            viewModelScope.launch {
                try {
                    // A file from elsewhere (e.g. another app) must not start this folder's playlist instead.
                    val visible = visibleEntries()
                    graph.playback.play(entry, visible.takeIf { list -> list.any { it.id == entry.id } } ?: listOf(entry))
                    com.quickfiles.app.playback.openPlayer(getApplication(), music = entry.isAudio)
                } catch (e: Exception) { if (e is CancellationException) throw e; notice(readableError(e)) }
            }
            return
        }
        // Moving to another image within the same open gallery keeps the pager & filmstrip alive.
        val existingPreview = state.value.preview
        if (entry.isImage && existingPreview?.entry?.isImage == true && existingPreview.gallery.any { it.id == entry.id }) {
            selectGalleryImage(entry)
            return
        }
        // Moving between images keeps the viewer session; a fresh open starts a new one.
        val viewedImage = if (existingPreview?.entry?.isImage == true) lastViewedImageId else null
        closePreview()
        lastViewedImageId = viewedImage
        textHistory.clear()
        viewing?.cancel()
        val generation = ++viewGeneration
        val visibleImages = if (entry.isImage) visibleEntries().filter { it.isImage } else emptyList()
        val gallery = if (entry.isImage) (visibleImages.takeIf { list -> list.any { it.id == entry.id } } ?: listOf(entry)) else emptyList()
        val position = imageGallery(gallery).indexOf(entry.id)
        val instantAsset = if (entry.isImage) localImageFile(entry) else null
        val newPreview = PreviewState(
            entry,
            loading = instantAsset == null,
            previous = if (position > 0) gallery[position - 1] else null,
            next = if (position >= 0 && position + 1 < gallery.size) gallery[position + 1] else null,
            gallery = gallery,
            asset = instantAsset,
        )
        mutableState.update { it.copy(preview = newPreview) }
        if (instantAsset != null) {
            if (entry.isImage) prefetchGalleryNeighbors(gallery, position, newPreview.token)
            return
        }
        if (!entry.isImage && !entry.isText && !entry.isPdf && !entry.isArchive) {
            mutableState.update { it.copy(preview = it.preview?.copy(loading = false, error = "이 파일 형식은 내장 뷰어에서 지원하지 않습니다. 다른 앱으로 열어 주세요.", unsupported = true)) }
            return
        }
        viewing = viewModelScope.launch {
            try {
                val source = provider(entry.location.sourceId)
                var lastProgress = 0L
                val progress: (Long, Long?) -> Unit = { bytes, total ->
                    val now = System.nanoTime()
                    if (now - lastProgress >= 100_000_000 || bytes == total) {
                        lastProgress = now
                        if (generation == viewGeneration) mutableState.update { it.copy(preview = it.preview?.copy(read = bytes, total = total)) }
                    }
                }
                val lease = if (entry.isImage) graph.cache.full(source, entry, if (isLocalSource(entry.location.sourceId)) Long.MAX_VALUE else IMAGE_LIMIT, trustEntry = true, progress = progress) else null
                if (generation != viewGeneration) { lease?.close(); return@launch }
                if (lease != null) {
                    if (entry.isImage) {
                        val keepIds = ((position - 2).coerceAtLeast(0)..(position + 3).coerceAtMost(gallery.lastIndex))
                            .mapNotNull { gallery.getOrNull(it)?.id }.toSet() + entry.id
                        rememberGalleryLease(entry.id, lease, keepIds)
                    } else {
                        imageLease = lease
                    }
                }
                var pendingSession: TextDocument.Session? = null
                val document = if (entry.isText) {
                    val session = TextDocument.Session(source, entry)
                    pendingSession = session
                    try { session.read() } catch (e: Exception) { pendingSession = null; runCatching { session.close() }; throw e }
                } else null
                val text = document?.let { TextPreview(it.bytes, !it.complete) }
                // Opened documents belong to this load until the preview state takes them; a cancelled or
                // superseded load closes them, or the PDF process binding and cache pins would leak.
                var pdf: PdfDocument? = null; var archive: ArchiveDocument? = null; var handedOver = false
                try {
                    pdf = if (entry.isPdf) PdfDocument.open(getApplication(), entry) else null
                    archive = if (entry.isArchive) ArchiveDocument.open(graph.cache.channel(source, entry), ArchiveFormat.detect(entry.name) ?: ArchiveFormat.Zip) else null
                    val decoded = withContext(Dispatchers.Default) { document?.decode().orEmpty() }
                    if (generation == viewGeneration) {
                        textSession = pendingSession
                        pendingSession = null
                        mutableState.update { it.copy(preview = it.preview?.copy(loading = false, asset = lease?.file, text = text, document = document, decodedText = decoded, pdf = pdf, archive = archive)) }
                        handedOver = true
                        if (entry.isImage) prefetchGalleryNeighbors(gallery, position, newPreview.token)
                    }
                } finally {
                    pendingSession?.let { s -> graph.scope.launch { runCatching { s.close() } } }
                    if (!handedOver && (pdf != null || archive != null)) { val p = pdf; val a = archive; graph.scope.launch { p?.close(); a?.close() } }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { DiagnosticLog.record("PREVIEW", "read", e); if (generation == viewGeneration) mutableState.update { it.copy(preview = it.preview?.copy(loading = false, error = readableError(e))) } }
        }
    }

    fun closePreview() {
        lastViewedImageId = null
        recentJob?.cancel(); recentJob = null
        viewing?.cancel(); viewGeneration++
        imageLease?.close(); imageLease = null
        val s = textSession
        textSession = null
        if (s != null) graph.scope.launch { runCatching { s.close() } }
        clearGalleryLeases()
        val old = state.value.preview
        if (old?.pdf != null || old?.archive != null) graph.scope.launch { old.pdf?.close(); old.archive?.close() }
        mutableState.update { it.copy(preview = null) }
    }

    fun encoding(cp949: Boolean) {
        val preview = state.value.preview ?: return
        val document = preview.document ?: return
        viewing?.cancel()
        val generation = ++viewGeneration
        // A previous encoding's byte boundary is not necessarily valid for this encoding.
        textHistory.clear()
        mutableState.update { it.copy(preview = preview.copy(loading = true)) }
        viewing = viewModelScope.launch {
            try {
                val maximum = if (document.complete && document.start == 0L) TextDocument.EDIT_LIMIT else TextDocument.CHUNK
                val doc = textSession?.read(maximum, cp949, 0, document.revision)
                    ?: TextDocument.read(provider(preview.entry.location.sourceId), preview.entry, maximum, cp949, expected = document.revision)
                val decoded = withContext(Dispatchers.Default) { doc.decode() }
                if (generation == viewGeneration) mutableState.update { it.copy(preview = preview.copy(loading = false, cp949 = cp949, decodedText = decoded, document = doc, text = TextPreview(doc.bytes, !doc.complete))) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == viewGeneration) mutableState.update { it.copy(preview = preview.copy(loading = false, error = readableError(e))) } }
        }
    }

    fun editConnection(profile: ConnectionProfile? = null) {
        editing?.cancel()
        mutableState.update { it.copy(editor = ConnectionEditor(existing = profile, name = profile?.name.orEmpty(), url = profile?.url.orEmpty(), username = profile?.username.orEmpty())) }
    }
    fun updateEditor(edit: ConnectionEditor) { mutableState.update { it.copy(editor = edit.copy(result = null, hostKey = null)) } }

    /** The user compared the fingerprint with the server and accepted it; check the connection again with it. */
    fun trustHostKey() {
        val edit = state.value.editor ?: return
        val pending = edit.hostKey ?: return
        if (edit.busy) return
        mutableState.update { it.copy(editor = edit.copy(busy = true, hostKey = null, result = null)) }
        editing = viewModelScope.launch {
            try { store.trust(pending.host, pending.key) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (state.value.editor?.token == edit.token) mutableState.update { it.copy(editor = it.editor?.copy(busy = false, result = readableError(e))) }
                return@launch
            }
            if (state.value.editor?.token == edit.token) {
                mutableState.update { it.copy(editor = it.editor?.copy(busy = false)) }
                checkOrSaveConnection(false)
            }
        }
    }
    fun closeEditor() { editing?.cancel(); mutableState.update { it.copy(editor = null) } }

    fun checkOrSaveConnection(save: Boolean) {
        val edit = state.value.editor ?: return
        if (edit.busy) return
        mutableState.update { it.copy(editor = edit.copy(busy = true, result = null, hostKey = null)) }
        editing = viewModelScope.launch {
            try {
                require(edit.name.isNotBlank()) { "연결 이름을 입력해 주세요." }
                require(edit.username.isNotBlank() && ':' !in edit.username && '\r' !in edit.username && '\n' !in edit.username) { "올바른 사용자 이름을 입력해 주세요." }
                validatedAddress(edit.url)
                val password = if (edit.existing != null && edit.password.isEmpty()) store.password(edit.existing) else edit.password
                if (save) {
                    edit.existing?.let { previous ->
                        val pending = graph.dao.tasks().first().any { it.state !in listOf("COMPLETE", "CANCELLED") && it.payload.contains(previous.id) }
                        if (pending) throw StorageException(StorageError.BUSY, "이 연결의 파일 작업을 완료하거나 취소한 뒤 수정해 주세요.")
                        if ((previous.url != edit.url || previous.username != edit.username) && graph.dao.hasActiveTrashForSource(previous.id)) throw StorageException(StorageError.BUSY, "이 연결의 휴지통 항목을 복원하거나 비운 뒤 주소·계정을 변경해 주세요. 새 연결을 추가할 수도 있습니다.")
                    }
                    // An SFTP server whose key the user has not accepted asks for that first, so saving never skips it.
                    val address = validatedAddress(edit.url)
                    if (Protocol.of(address) == Protocol.SFTP && store.known(RemoteAddress.parse(address).hostKey) == null) {
                        val probe = graph.repository.connect(edit.existing?.id ?: "connection-test", address, edit.username, password)
                        try { probe.list(StorageLocation(edit.existing?.id ?: "connection-test")) } finally { (probe as? java.io.Closeable)?.close() }
                    }
                    // Purge before committing credentials, even if the saving job is cancelled later.
                    edit.existing?.id?.let { sourceId ->
                        cache.clearSource(sourceId)
                        graph.cache.clearSource(sourceId)
                        folders.keys.filter { it.startsWith("$sourceId:") }.forEach { folders.remove(it) }
                    }
                    store.save(edit.existing?.id, edit.name, edit.url, edit.username, password)
                    if (state.value.editor?.token == edit.token) closeEditor()
                } else {
                    val sourceId = edit.existing?.id ?: "connection-test"
                    val provider = graph.repository.connect(sourceId, validatedAddress(edit.url), edit.username, password)
                    val entries = try { provider.list(StorageLocation(sourceId)) } finally { (provider as? java.io.Closeable)?.close() }
                    if (state.value.editor?.token == edit.token) mutableState.update { it.copy(editor = it.editor?.copy(busy = false, result = "연결 성공 · 항목 ${entries.size}개")) }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: UnverifiedHostKeyException) {
                val message = "처음 연결하는 서버입니다. 아래 서버 키 지문이 서버에서 확인한 값과 같을 때만 신뢰해 주세요. 신뢰하기 전에는 비밀번호를 보내지 않습니다.\n${e.fingerprint}"
                if (state.value.editor?.token == edit.token) mutableState.update { it.copy(editor = it.editor?.copy(busy = false, result = message, hostKey = PendingHostKey(e.host, e.key, e.fingerprint))) }
            }
            catch (e: Exception) {
                val message = if (e is IllegalArgumentException) e.message else readableError(e)
                if (state.value.editor?.token == edit.token) mutableState.update { it.copy(editor = it.editor?.copy(busy = false, result = message)) }
            }
        }
    }

    fun removeConnection(profile: ConnectionProfile) {
        viewModelScope.launch {
            try {
                if (graph.dao.tasks().first().any { it.state !in listOf("COMPLETE", "CANCELLED") && it.payload.contains(profile.id) } || graph.dao.hasActiveTrashForSource(profile.id)) throw StorageException(StorageError.BUSY, "진행 중 작업과 휴지통을 먼저 정리해 주세요.")
                cache.clearSource(profile.id)
                graph.cache.clearSource(profile.id)
                graph.repository.evict(profile.id)
                graph.backups.rules.value.filter { it.destination.sourceId == profile.id }.forEach { graph.backups.remove(it.id) }
                syncBackups()
                store.remove(profile.id)
                folders.keys.filter { it.startsWith("${profile.id}:") }.forEach { folders.remove(it) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                notice(readableError(e))
            }
        }
    }

    private fun whenFinished(taskId: String, then: suspend (FileTask) -> Unit) {
        viewModelScope.launch {
            then(graph.dao.tasks().mapNotNull { tasks -> tasks.firstOrNull { it.id == taskId } }
                .first { it.state in listOf("COMPLETE", "PARTIAL", "FAILED", "CANCELLED") })
        }
    }
    /** Moving to the trash asks nothing beforehand; once it finishes, the snackbar offers to bring the files back. */
    private fun offerUndo(taskId: String) = whenFinished(taskId) { task ->
        val trashed = graph.operations.trashedBy(taskId)
        val failed = if (task.failed > 0) " ${task.failed}개는 옮기지 못했습니다. ‘작업’에서 확인해 주세요." else ""
        if (trashed.isEmpty()) { if (task.failed > 0) inform("휴지통으로 옮기지 못했습니다. ‘작업’에서 확인해 주세요."); return@whenFinished }
        val name = graph.dao.trash(trashed.first())?.name
        val moved = if (trashed.size == 1 && name != null) "‘$name’ 항목을 휴지통으로 옮겼습니다." else "${trashed.size}개 항목을 휴지통으로 옮겼습니다."
        inform(moved + failed, "실행 취소") { restoreTrashed(trashed) }
    }
    private fun restoreTrashed(ids: List<String>) {
        enqueue("RESTORE", emptyList(), null, extra = JSONObject().put("trashIds", JSONArray(ids)), preserveSelection = true, onTask = { taskId ->
            whenFinished(taskId) { task ->
                inform(if (task.state == "COMPLETE") "${ids.size}개 항목을 되돌렸습니다." else "되돌리지 못한 항목이 있습니다. ‘휴지통’과 ‘작업’을 확인해 주세요.")
            }
        })
    }

    /** A problem or instruction the user must acknowledge: shown as a dialog. */
    fun notice(message: String?) { mutableState.update { it.copy(notice = message) } }
    /** A confirmation that something worked: shown briefly as a snackbar above the dock. */
    fun inform(message: String, action: String? = null, run: (() -> Unit)? = null) { mutableState.update { it.copy(toast = Toast(message, action = action, run = run)) } }
    fun toastShown(id: Long) { mutableState.update { if (it.toast?.id == id) it.copy(toast = null) else it } }
    fun visibleEntries(): List<FileEntry> {
        val current = state.value
        val entries = current.searchResults ?: current.entries
        return visibleCache.get(entries, settings.value.showHidden, current.query,
            SearchFilters(current.kind, current.date, current.size), System.currentTimeMillis())
    }
    fun select(entry: FileEntry) { mutableState.update { it.copy(selected = if (entry.id in it.selected) it.selected - entry.id else it.selected + entry.id) } }
    internal fun paintSelection(ids: Set<String>, selecting: Boolean, origin: ExplorerState) {
        if (ids.isEmpty()) return
        mutableState.update { current ->
            if (current.location != origin.location || current.viewportEpoch != origin.viewportEpoch ||
                current.query != origin.query || current.kind != origin.kind || current.date != origin.date || current.size != origin.size || current.preview != null) current
            else if (selecting) if (current.selected.containsAll(ids)) current else current.copy(selected = current.selected + ids)
            else if (ids.none { it in current.selected }) current else current.copy(selected = current.selected - ids)
        }
    }
    fun selectAll() {
        val ids = visibleEntries().mapTo(HashSet()) { e -> e.id }
        mutableState.update { if (it.selected == ids) it else it.copy(selected = ids) }
    }
    fun clearSelection() { mutableState.update { if (it.selected.isEmpty()) it else it.copy(selected = emptySet()) } }
    fun selection(): List<FileEntry> {
        val current = state.value
        val entries = current.searchResults ?: current.entries
        val resolver = selectionResolver ?: SelectionResolver().also { selectionResolver = it }
        return resolver.resolve(entries, current.selected)
    }
    /** Folder position from before the search; a changed query or type starts results at the top, clearing the query returns here. */
    private var searchReturn: ViewportAnchor? = null
    fun query(value: String) {
        flushViewport()
        searching?.cancel(); searchGeneration++
        val current = state.value
        val anchor = if (value.isEmpty() && !filters().active) searchReturn.also { searchReturn = null } ?: current.anchor
            else { if (searchReturn == null) searchReturn = current.anchor; if (value == current.query) current.anchor else ViewportAnchor(layout = current.anchor.layout) }
        mutableState.update { it.copy(query = value, searchResults = null, searching = false, index = anchor.index, offset = anchor.offset, anchor = anchor) }
    }
    fun recursiveSearch(cancel: Boolean = false) {
        flushViewport()
        searching?.cancel()
        val generation = ++searchGeneration
        if (cancel) { mutableState.update { it.copy(searching = false) }; return }
        val root = state.value.location ?: return
        val term = state.value.query
        val filters = filters()
        if (term.isBlank() && !filters.active) { notice("검색할 이름을 입력하거나 종류·날짜·크기 조건을 골라 주세요."); return }
        mutableState.update { it.copy(searching = true, searchResults = emptyList()) }
        searching = viewModelScope.launch(Dispatchers.IO) {
            try {
                val source = provider(root.sourceId)
                val showHidden = settings.value.showHidden
                val startedAt = System.currentTimeMillis()
                val spec = SortSpec(state.value.sort, state.value.direction)
                var published = 0
                suspend fun publish(snapshot: List<FileEntry>) {
                    if (snapshot.size == published) return
                    // Sort off the state-update path so a concurrent UI update never re-runs the whole sort.
                    val sorted = withContext(Dispatchers.Default) { sortedEntries(snapshot, spec) }
                    published = snapshot.size
                    if (generation == searchGeneration) mutableState.update { current ->
                        current.copy(searchResults = if (current.sort == spec.order && current.direction == spec.direction) sorted
                            else sortedEntries(snapshot, SortSpec(current.sort, current.direction)))
                    }
                }
                val result = RecursiveSearch.search(
                    provider = source,
                    root = root,
                    showHidden = showHidden,
                    matches = { entry -> entry.name.contains(term, true) && (term.isNotBlank() || filters.matches(entry, startedAt)) },
                    publishIntervalNs = SEARCH_PUBLISH_MS * 1_000_000,
                ) { snapshot -> publish(snapshot) }
                publish(result)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == searchGeneration) notice("일부 폴더를 검색하지 못했습니다. ${readableError(e)}") }
            finally { if (generation == searchGeneration) mutableState.update { it.copy(searching = false) } }
        }
    }
    fun updateSettings(transform: (ExplorerSettings) -> ExplorerSettings) {
        flushViewport()
        viewModelScope.launch { graph.settings.update(transform) }
    }
    fun saveSettings(value: ExplorerSettings) { viewModelScope.launch { graph.settings.save(value) } }
    fun refreshPlaces() { viewModelScope.launch { places.value = graph.dao.savedValues("favorite:%") + graph.dao.savedValues("recent:%", 12) } }
    fun isFavorite(location: StorageLocation?) = location != null && places.value.any { it.key == "favorite:${location.key}" }
    /** Drops a favorite or a recent location from the home screen; the folder itself is untouched. */
    fun forgetPlace(key: String) {
        viewModelScope.launch {
            graph.dao.removeSaved(key)
            refreshPlaces()
            inform(if (key.startsWith("favorite:")) "즐겨찾기에서 뺐습니다." else "최근 위치에서 지웠습니다.")
        }
    }
    fun favorite() {
        val location = state.value.location ?: return
        viewModelScope.launch {
            val key = "favorite:${location.key}"
            if (graph.dao.saved(key) != null) { graph.dao.removeSaved(key); inform("즐겨찾기에서 뺐습니다.") }
            else { graph.dao.save(SavedValue(key, location.encode())); inform("즐겨찾기에 추가했습니다.") }
            refreshPlaces()
        }
    }
    fun enqueue(kind: String, sources: List<StorageLocation> = selection().map { it.location }, destination: StorageLocation? = state.value.location, policy: ConflictPolicy = ConflictPolicy.SKIP, extra: JSONObject = JSONObject(), onQueued: () -> Unit = {}, onFinished: () -> Unit = {}, preserveSelection: Boolean = false, onTask: (String) -> Unit = {}) {
        viewModelScope.launch {
            try {
                graph.ready.await()
                val taskId = graph.operations.enqueue(kind, sources, destination, policy, extra)
                if (sources.any { it.sourceId == INBOX_SOURCE }) withContext(Dispatchers.IO) { graph.repository.inbox.attach(sources, taskId) }
                onQueued()
                if (!preserveSelection) clearSelection()
                TransferScheduler.schedule(getApplication(), graph.operations.needsNetwork(taskId))
                if (kind == "TRASH") offerUndo(taskId)
                onTask(taskId)
                // The header and task journal already expose progress. Do not interrupt
                // each file operation with an acknowledgement dialog.
            } catch (e: Exception) { if (e is CancellationException) throw e; notice(readableError(e)) }
            finally { onFinished() }
        }
    }
    fun readMoreText(forEdit: Boolean = false, previous: Boolean = false) {
        val current = state.value.preview ?: return
        if (forEdit && !current.entry.isEditableText) { notice("이 형식은 읽기 전용입니다."); return }
        viewing?.cancel()
        val generation = ++viewGeneration
        mutableState.update { it.copy(preview = current.copy(loading = true)) }
        viewing = viewModelScope.launch {
            try {
                val old = current.document ?: return@launch
                // History changes only once the chunk is shown, so a failed or cancelled read leaves '이전' where it was.
                val offset = if (forEdit) 0 else if (previous) textHistory.lastOrNull() ?: 0 else old.start + old.bytes.size
                val maximum = if (forEdit) TextDocument.EDIT_LIMIT else TextDocument.CHUNK
                val doc = textSession?.read(maximum, current.cp949, offset, old.revision, old.charset.name())
                    ?: TextDocument.read(provider(current.entry.location.sourceId), current.entry, maximum, current.cp949, offset, old.revision, old.charset.name())
                val decoded = withContext(Dispatchers.Default) { doc.decode() }
                if (generation == viewGeneration) {
                    mutableState.update { it.copy(preview = current.copy(loading = false, document = doc, text = TextPreview(doc.bytes, !doc.complete), decodedText = decoded)) }
                    if (!forEdit) { if (previous) textHistory.removeLastOrNull() else textHistory.add(old.start) }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == viewGeneration) mutableState.update { it.copy(preview = current.copy(loading = false, error = readableError(e))) } }
        }
    }
    fun saveText(text: String, utf8: Boolean = false, newName: String? = null) {
        val current = state.value.preview ?: return
        if (!current.entry.isEditableText) { notice("이 형식은 읽기 전용입니다."); return }
        val doc = current.document ?: return
        viewModelScope.launch { try {
            val bytes = withContext(Dispatchers.Default) { doc.encode(text, utf8) }
            newName?.let(::requireFileName)
            val destination = newName?.let { current.entry.location.parent()!!.child(it) } ?: current.entry.location
            graph.operations.enqueueText(bytes, destination, doc.revision, newName != null)
            TransferScheduler.schedule(getApplication(), !isLocalSource(destination.sourceId))
            inform("저장 작업을 추가했습니다. ‘작업’에서 결과를 확인할 수 있습니다.")
            closePreview()
        } catch (e: CancellationException) { throw e }
        catch (e: java.nio.charset.CharacterCodingException) { notice("현재 인코딩으로 저장할 수 없는 문자가 있습니다. UTF-8 저장을 선택해 주세요.") }
        catch (e: Exception) { notice(e.message ?: "저장할 수 없습니다.") } }
    }
    /** Keeps the editor's unsaved text with the preview of [entryId]; a late push for a file no longer shown is dropped. */
    fun draft(value: String?, entryId: String) {
        mutableState.update { state -> state.preview?.takeIf { it.entry.id == entryId && it.draft !== value }?.let { state.copy(preview = it.copy(draft = value)) } ?: state }
    }
    fun archiveSelection(value: Set<String>) { mutableState.update { it.copy(preview = it.preview?.copy(archiveSelected = value)) } }
    fun archivePage(value: String?) { mutableState.update { it.copy(preview = it.preview?.copy(archiveCurrent = value)) } }
    suspend fun textUnchanged(): Boolean {
        val preview = state.value.preview ?: return false
        return preview.document?.revision?.matches(provider(preview.entry.location.sourceId).stat(preview.entry.location).revision) == true
    }
    /** Where a file lives, as text another app or a person can use: a filesystem path on the phone, a URL on a server. */
    fun pathText(entry: FileEntry): String = when (entry.location.sourceId) {
        LOCAL_SOURCE -> File(Environment.getExternalStorageDirectory(), entry.location.path).path
        INBOX_SOURCE -> "받은 파일/" + entry.location.path
        else -> graph.repository.volumes.volume(entry.location.sourceId)?.let { File(it.directory, entry.location.path).path } ?: state.value.profiles.firstOrNull { it.id == entry.location.sourceId }?.url?.trimEnd('/')
            ?.let { base -> if (entry.location.path.isEmpty()) base else base + "/" + entry.location.path.split('/').joinToString("/") { android.net.Uri.encode(it) } }
            ?: (sourceName(entry.location.sourceId) + "/" + entry.location.path)
    }
    fun copyPaths(entries: List<FileEntry> = selection()) {
        if (entries.isEmpty()) return
        copyText("경로", entries.joinToString("\n", transform = ::pathText))
        inform(if (entries.size == 1) "경로를 복사했습니다." else "경로 ${entries.size}개를 복사했습니다.")
    }
    fun copyText(label: String, text: String) {
        getApplication<Application>().getSystemService(android.content.ClipboardManager::class.java)
            ?.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
    }
    suspend fun checksums(entry: FileEntry, progress: (Long) -> Unit): Map<ChecksumKind, String> =
        Checksums.compute(provider(entry.location.sourceId), entry, progress)
    fun newFile(name: String) {
        val folder = state.value.location ?: return
        runCatching { requireFileName(name) }.onFailure { notice(it.message); return }
        if (state.value.entries.any { it.name.equals(name, ignoreCase = true) }) { notice("같은 이름의 항목이 이미 있습니다."); return }
        enqueue("NEWFILE", emptyList(), folder.child(name))
    }
    fun renameContext(): BatchRenameContext =
        BatchRename.prepare(selection(), state.value.searchResults ?: state.value.entries)
    fun renamePlan(template: String, find: String, replace: String, start: Int): RenamePlan =
        renameContext().plan(template, find, replace, start)
    fun batchRename(plan: RenamePlan) {
        if (!plan.valid) return
        val names = JSONObject().apply { plan.renames.forEach { put(it.entry.location.encode(), it.name) } }
        enqueue("RENAME", plan.renames.map { it.entry.location }, extra = JSONObject().put("names", names))
    }
    /** Shares the selected files. Server files are fetched first under the same cancellable progress dialog as "open with". */
    fun shareSelected() = shareEntries(selection())

    private fun shareEntries(entries: List<FileEntry>) {
        val selected = entries.filterNot { it.isDirectory }
        if (selected.isEmpty()) return
        selected.firstOrNull { it.accessError != null }?.let { notice(it.accessError); return }
        handing?.cancel()
        val generation = ++handoffGeneration
        val remote = selected.any { !isDeviceSource(it.location.sourceId) }
        val sizes = selected.map { it.size }
        val total = if (sizes.all { it != null }) sizes.sumOf { it ?: 0L } else null
        val label = selected.singleOrNull()?.name ?: "${selected.first().name} 외 ${selected.size - 1}개"
        if (remote) mutableState.update { it.copy(handoff = Handoff(label, total = total, title = "공유 준비")) }
        handing = viewModelScope.launch {
            val leases = mutableListOf<ContentCache.Lease>()
            try {
                val context = getApplication<Application>()
                val uris = ArrayList<android.net.Uri>()
                var done = 0L; var lastProgress = 0L
                for (entry in selected) {
                    val lease = graph.cache.full(provider(entry.location.sourceId), entry) { bytes, _ ->
                        val now = System.nanoTime()
                        if (remote && now - lastProgress >= 100_000_000) {
                            lastProgress = now
                            mutableState.update { if (generation == handoffGeneration) it.copy(handoff = it.handoff?.copy(read = done + bytes)) else it }
                        }
                    }
                    leases += lease
                    done += lease.file.length()
                    uris += androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.files", lease.file, entry.name)
                }
                if (generation != handoffGeneration) return@launch
                // The previous share's copies stay pinned until now, in case its receiver was still reading them.
                sharing.forEach { it.close() }; sharing.clear(); sharing += leases; leases.clear()
                val type = MimeTypes.common(selected.map { MimeTypes.forName(it.name) })
                val intent = if (uris.size == 1) android.content.Intent(android.content.Intent.ACTION_SEND).setType(type).putExtra(android.content.Intent.EXTRA_STREAM, uris.single())
                    else android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).setType(type).putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, uris)
                intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.clipData = android.content.ClipData.newUri(context.contentResolver, "선택한 파일", uris.first()).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
                // Gotgan's own "save to Gotgan" target refuses its own files, so it is not offered here.
                val chooser = android.content.Intent.createChooser(intent, "파일 공유").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(android.content.Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(android.content.ComponentName(context, com.quickfiles.app.MainActivity::class.java)))
                context.startActivity(chooser)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { DiagnosticLog.record("HANDOFF", "share", e); notice(readableError(e)) }
            finally {
                leases.forEach { it.close() }
                if (generation == handoffGeneration) mutableState.update { it.copy(handoff = null) }
            }
        }
    }
    val backups = graph.backups.rules
    private fun syncBackups() = com.quickfiles.app.operations.BackupScheduler.sync(getApplication(), graph.backups.rules.value)
    /** Mirrors a phone folder into a server folder on Wi-Fi from now on, starting with a first pass now. */
    fun addBackup(source: StorageLocation, destination: StorageLocation) {
        viewModelScope.launch {
            try {
                if (graph.backups.rules.value.any { it.source == source && it.destination == destination }) { notice("이미 같은 자동 백업이 있습니다."); return@launch }
                val rule = com.quickfiles.app.operations.BackupRule(source = source, destination = destination)
                graph.backups.save(rule); syncBackups()
                backupNow(rule)
                inform("‘${source.path.substringAfterLast('/')}’ 폴더를 와이파이에서 자동 백업합니다.")
            } catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) { notice(e.message ?: "자동 백업을 만들 수 없습니다.") }
            catch (e: Exception) { notice(readableError(e)) }
        }
    }
    fun setBackupEnabled(rule: com.quickfiles.app.operations.BackupRule, enabled: Boolean) {
        viewModelScope.launch { graph.backups.save(rule.copy(enabled = enabled)); syncBackups() }
    }
    fun removeBackup(rule: com.quickfiles.app.operations.BackupRule) {
        viewModelScope.launch { graph.backups.remove(rule.id); syncBackups(); inform("자동 백업을 삭제했습니다. 이미 올린 파일은 서버에 남아 있습니다.") }
    }
    /** Runs one pass now, whatever the network; the scheduled passes still wait for Wi-Fi. */
    fun backupNow(rule: com.quickfiles.app.operations.BackupRule) {
        viewModelScope.launch {
            try {
                graph.ready.await()
                val current = graph.backups.rules.value.firstOrNull { it.id == rule.id } ?: rule
                if (graph.backups.run(graph.operations, current) == null) { inform("이전 백업이 아직 진행 중입니다."); return@launch }
                TransferScheduler.schedule(getApplication(), true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { notice(readableError(e)) }
        }
    }
    /** Server files kept on the phone, by server location key. */
    val kept = graph.repository.offline.kept
    /** Total bytes the kept copies take, cached so the home row never stats every file. */
    val offlineBytes = graph.repository.offline.usedBytesFlow
    /** The server location a file stands for: itself, or the original of a kept copy. */
    fun origin(entry: FileEntry): StorageLocation? = if (entry.location.sourceId == OFFLINE_SOURCE) graph.repository.offline.byLocation(entry.location)?.origin
        else entry.location.takeUnless { isDeviceSource(it.sourceId) }
    /** Downloads server files to keep on the phone, under the same cancellable progress dialog as "open with". */
    fun keepOffline(entries: List<FileEntry> = selection()) {
        val files = entries.filter { !it.isDirectory && !isDeviceSource(it.location.sourceId) }
        if (files.isEmpty()) return
        files.firstOrNull { it.accessError != null }?.let { notice(it.accessError); return }
        handing?.cancel()
        val generation = ++handoffGeneration
        val sizes = files.map { it.size }
        val total = if (sizes.all { it != null }) sizes.sumOf { it ?: 0L } else null
        val label = files.singleOrNull()?.name ?: "${files.first().name} 외 ${files.size - 1}개"
        mutableState.update { it.copy(handoff = Handoff(label, total = total, title = "기기에 보관")) }
        handing = viewModelScope.launch {
            try {
                var lastProgress = 0L
                graph.repository.offline.keepAll(files, providerFor = { location -> provider(location.sourceId) }) { bytes, _ ->
                    val now = System.nanoTime()
                    if (now - lastProgress >= 100_000_000) {
                        lastProgress = now
                        mutableState.update { if (generation == handoffGeneration) it.copy(handoff = it.handoff?.copy(read = bytes)) else it }
                    }
                }
                clearSelection()
                inform(if (files.size == 1) "‘${files.single().name}’을 기기에 보관했습니다. 연결 없이도 열 수 있습니다." else "${files.size}개 파일을 기기에 보관했습니다.")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { DiagnosticLog.record("OFFLINE", "keep", e); notice(readableError(e)) }
            finally { if (generation == handoffGeneration) mutableState.update { it.copy(handoff = null) } }
        }
    }
    /** Removes kept copies of the given files (server files or the kept copies themselves); the server files stay. */
    fun forgetOffline(entries: List<FileEntry> = selection()) {
        val origins = entries.mapNotNull(::origin).filter { graph.repository.offline.copyOf(it) != null }
        if (origins.isEmpty()) return
        viewModelScope.launch {
            graph.repository.offline.remove(origins)
            clearSelection()
            inform(if (origins.size == 1) "기기 보관을 해제했습니다." else "${origins.size}개 파일의 기기 보관을 해제했습니다.")
            state.value.location?.takeIf { it.sourceId == OFFLINE_SOURCE }?.let { navigate(it, refresh = true) }
        }
    }
    val vault get() = graph.repository.vault
    /** Set by the Activity: shows the fingerprint / screen-lock prompt and runs the callback once the user passes it. */
    var unlocker: ((onPassed: () -> Unit) -> Unit)? = null
    private var unlocking: Job? = null

    /** Runs [block] with the vault unlocked, asking the user to prove who they are first if it is locked. */
    private fun withVault(block: suspend () -> Unit) {
        if (vault.isUnlocked) { viewModelScope.launch { block() }; return }
        val ask = unlocker ?: run { notice("잠금 보관함은 곳간 화면에서만 열 수 있습니다."); return }
        ask {
            unlocking?.cancel()
            unlocking = viewModelScope.launch {
                try { vault.unlock() } catch (e: CancellationException) { throw e }
                catch (e: Exception) { DiagnosticLog.record("VAULT", "unlock", e); notice(readableError(e)); return@launch }
                block()
            }
        }
    }
    /** Opens the vault, asking for the fingerprint or screen lock when it is locked. */
    fun openVault(location: StorageLocation = StorageLocation(VAULT_SOURCE)) = withVault { navigate(location) }
    fun lockVault() { vault.lock() }

    /** Shows a vault operation under the cancellable progress dialog and returns its job. */
    private fun vaultTask(title: String, files: List<FileEntry>, work: suspend (report: (Long) -> Unit) -> Unit) {
        handing?.cancel()
        val generation = ++handoffGeneration
        val sizes = files.map { it.size }
        val total = if (sizes.all { it != null }) sizes.sumOf { it ?: 0L } else null
        val label = files.singleOrNull()?.name ?: "${files.first().name} 외 ${files.size - 1}개"
        mutableState.update { it.copy(handoff = Handoff(label, total = total, title = title)) }
        handing = viewModelScope.launch {
            var lastProgress = 0L
            try {
                work { bytes ->
                    val now = System.nanoTime()
                    if (now - lastProgress >= 100_000_000) {
                        lastProgress = now
                        mutableState.update { if (generation == handoffGeneration) it.copy(handoff = it.handoff?.copy(read = bytes)) else it }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { DiagnosticLog.record("VAULT", title, e); notice(readableError(e)) }
            finally {
                if (generation == handoffGeneration) mutableState.update { it.copy(handoff = null) }
                state.value.location?.let { navigate(it, refresh = true) }
            }
        }
    }

    /**
     * Encrypts phone files into the vault, then deletes each original. An original is removed only after its
     * encrypted copy has been read back and verified, and only if it has not changed since it was listed.
     */
    fun moveToVault(entries: List<FileEntry> = selection()) {
        val files = entries.filter { !it.isDirectory && isLocalSource(it.location.sourceId) && it.accessError == null }
        if (files.isEmpty()) return
        withVault {
            vaultTask("잠금 보관함으로 이동", files) { report ->
                var done = 0L; var moved = 0
                for (entry in files) {
                    val source = provider(entry.location.sourceId) as? WritableStorageProvider
                        ?: throw StorageException(StorageError.UNSUPPORTED, "이 위치의 파일은 옮길 수 없습니다.")
                    val item = vault.add(source, entry) { report(done + it) }
                    try { source.delete(entry.location, entry.revision) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        throw StorageException(StorageError.CONFLICT, "‘${entry.name}’을 보관함에 넣었지만 원본을 지우지 못했습니다. 원본을 확인해 주세요. (${readableError(e)})", e)
                    }
                    done += item.size; moved++
                }
                clearSelection()
                inform(if (moved == 1) "‘${files.single().name}’을 잠금 보관함으로 옮겼습니다." else "${moved}개 파일을 잠금 보관함으로 옮겼습니다.")
            }
        }
    }

    /** Decrypts vault files back to their original folder (or Download when it is gone) and removes them from the vault. */
    fun takeOutOfVault(entries: List<FileEntry> = selection()) {
        val files = entries.filter { it.location.sourceId == VAULT_SOURCE && !it.isDirectory }
        if (files.isEmpty()) return
        withVault {
            vaultTask("보관함에서 꺼내기", files) { report ->
                var done = 0L; val places = mutableSetOf<String>()
                val phone = provider(LOCAL_SOURCE) as WritableStorageProvider
                for (entry in files) {
                    val item = vault.item(entry.location) ?: throw StorageException(StorageError.NOT_FOUND, "보관함에서 ‘${entry.name}’을 찾을 수 없습니다.")
                    val origin = item.origin?.parent()?.takeIf { isLocalSource(it.sourceId) }
                    val originWriter = origin?.let { runCatching { provider(it.sourceId) as? WritableStorageProvider }.getOrNull()?.takeIf { w -> w.capabilities.writable } }
                    val canRestoreOrigin = origin != null && originWriter != null && runCatching { originWriter.find(origin)?.isDirectory == true }.getOrDefault(false)
                    val destinationWriter = if (canRestoreOrigin) originWriter!! else phone
                    val folder = if (canRestoreOrigin) origin!! else StorageLocation(LOCAL_SOURCE, Environment.DIRECTORY_DOWNLOADS)
                    var target = folder.child(item.name)
                    if (destinationWriter.find(target) != null) target = OperationEngine.uniqueName(destinationWriter, target)
                    val plain = vault.open(item)
                    destinationWriter.put(target, plain.length(), { plain.inputStream() }, createOnly = true) { report(done + it) }
                    vault.delete(listOf(item))
                    done += item.size; places += folder.path.ifEmpty { sourceName(folder.sourceId) }
                }
                clearSelection()
                inform("${if (files.size == 1) "‘${files.single().name}’을" else "${files.size}개 파일을"} ${places.singleOrNull()?.let { "‘$it’ 폴더로" } ?: "원래 폴더로"} 꺼냈습니다.")
            }
        }
    }

    /** Deletes vault files for good; there is no trash for them. */
    fun deleteFromVault(entries: List<FileEntry> = selection()) {
        val files = entries.filter { it.location.sourceId == VAULT_SOURCE }
        if (files.isEmpty()) return
        withVault {
            try {
                vault.delete(files.mapNotNull { vault.item(it.location) })
                clearSelection()
                inform(if (files.size == 1) "‘${files.single().name}’을 영구 삭제했습니다." else "${files.size}개 파일을 영구 삭제했습니다.")
                state.value.location?.let { navigate(it, refresh = true) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { notice(readableError(e)) }
        }
    }

    /**
     * Opens one file in another app through ACTION_VIEW. Remote files are fetched into the cache first;
     * the lease stays pinned until the next hand-off so the receiving app can keep reading it.
     */
    fun openWith(entry: FileEntry) {
        if (entry.isDirectory) return
        if (entry.accessError != null) { notice(entry.accessError); return }
        handing?.cancel()
        val generation = ++handoffGeneration
        mutableState.update { it.copy(handoff = Handoff(entry.name, total = entry.size)) }
        handing = viewModelScope.launch {
            try {
                val context = getApplication<Application>()
                var lastProgress = 0L
                val lease = graph.cache.full(provider(entry.location.sourceId), entry) { bytes, total ->
                    val now = System.nanoTime()
                    if (now - lastProgress >= 100_000_000 || bytes == total) {
                        lastProgress = now
                        mutableState.update { if (generation == handoffGeneration) it.copy(handoff = it.handoff?.copy(read = bytes, total = total ?: it.handoff.total)) else it }
                    }
                }
                if (generation != handoffGeneration) { lease.close(); return@launch }
                handoffs.forEach { it.close() }; handoffs.clear(); handoffs += lease
                val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.files", lease.file, entry.name)
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                    .setDataAndType(uri, MimeTypes.forName(entry.name))
                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                intent.clipData = android.content.ClipData.newUri(context.contentResolver, entry.name, uri)
                context.startActivity(intent)
            } catch (e: CancellationException) { throw e }
            catch (_: android.content.ActivityNotFoundException) { notice("이 파일을 열 수 있는 앱이 없습니다.") }
            catch (e: Exception) { DiagnosticLog.record("HANDOFF", "open", e); notice(readableError(e)) }
            finally { if (generation == handoffGeneration) mutableState.update { it.copy(handoff = null) } }
        }
    }
    /** Hands [entries] to the app that asked for a file. Remote files are fetched first, under the same progress dialog. */
    fun pick(entries: List<FileEntry>, requested: PickRequest? = null) {
        val request = requested ?: picker ?: return
        val files = entries.filter { !it.isDirectory }
        if (files.isEmpty()) return
        files.firstOrNull { !request.accepts(it) }?.let { notice("‘${it.name}’은 요청한 형식이 아닙니다. ${request.label}을 골라 주세요."); return }
        files.firstOrNull { it.accessError != null }?.let { notice(it.accessError); return }
        handing?.cancel()
        val generation = ++handoffGeneration
        mutableState.update { it.copy(handoff = Handoff(if (files.size == 1) files.single().name else "${files.size}개 파일", total = files.mapNotNull { f -> f.size }.takeIf { s -> s.size == files.size }?.sum(), title = "파일 보내기")) }
        handing = viewModelScope.launch {
            try {
                val context = getApplication<Application>()
                val uris = ArrayList<android.net.Uri>()
                var done = 0L
                var lastProgress = 0L
                for (entry in files) {
                    val lease = graph.cache.full(provider(entry.location.sourceId), entry) { bytes, total ->
                        // Same 100 ms pace as the preview's progress; every 128 KiB would recompose the workspace thousands of times.
                        val now = System.nanoTime()
                        if (now - lastProgress >= 100_000_000 || bytes == total) {
                            lastProgress = now
                            mutableState.update { if (generation == handoffGeneration) it.copy(handoff = it.handoff?.copy(read = done + bytes)) else it }
                        }
                    }
                    graph.keepPicked(lease)
                    done += lease.file.length()
                    uris += androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.files", lease.file, entry.name)
                }
                // The Activity that asked may have been recreated (rotation) while files downloaded; answer through the current one.
                if (generation == handoffGeneration) picker?.deliver(uris)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { DiagnosticLog.record("HANDOFF", "pick", e); notice(readableError(e)) }
            finally { if (generation == handoffGeneration) mutableState.update { it.copy(handoff = null) } }
        }
    }

    /**
     * Copies what another app sent into the inbox, then calls [ready] with the received locations.
     * Used for "save to Gotgan" (share) and for opening another app's file in the built-in viewers.
     */
    fun receive(items: List<Incoming>, title: String, ready: (List<StorageLocation>) -> Unit) {
        if (items.isEmpty()) return
        handing?.cancel()
        val generation = ++handoffGeneration
        mutableState.update { it.copy(handoff = Handoff(if (items.size == 1) "받은 파일" else "받은 파일 ${items.size}개", title = title)) }
        handing = viewModelScope.launch {
            try {
                val pacer = ProgressPacer()
                val locations = graph.repository.inbox.receive(getApplication<Application>().contentResolver, items) { bytes, total ->
                    // Same 100 ms pace as the other hand-off dialogs; every chunk would recompose the workspace thousands of times.
                    if (pacer.shouldEmit(bytes, total)) mutableState.update { if (generation == handoffGeneration) it.copy(handoff = it.handoff?.copy(read = bytes, total = total)) else it }
                }
                if (generation == handoffGeneration) ready(locations) else graph.repository.inbox.discard(locations)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { DiagnosticLog.record("HANDOFF", "receive", e); notice(readableError(e)) }
            finally { if (generation == handoffGeneration) mutableState.update { it.copy(handoff = null) } }
        }
    }

    /** Opens a received file in the matching built-in viewer or the player. */
    fun openReceived(location: StorageLocation) {
        viewModelScope.launch {
            try { open(provider(location.sourceId).stat(location)) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { notice(readableError(e)) }
        }
    }

    /** Recently opened files and files that recently appeared on the phone; null while loading. */
    val recents = MutableStateFlow<Pair<List<FileEntry>, List<FileEntry>>?>(null)
    fun loadRecents() {
        viewModelScope.launch {
            val opened = runCatching { com.quickfiles.app.data.RecentFiles.list(graph.dao) }.getOrDefault(emptyList())
            val added = if (state.value.hasPermission) runCatching { MediaRecents.recentlyAdded(getApplication()) }.getOrDefault(emptyList()) else emptyList()
            recents.value = opened to added
        }
    }
    /** Opens a recent file, or explains and forgets it when it was moved or deleted since. */
    fun openRecent(entry: FileEntry) {
        viewModelScope.launch {
            try { open(provider(entry.location.sourceId).stat(entry.location)) }
            catch (e: CancellationException) { throw e }
            catch (e: StorageException) {
                if (e.kind == StorageError.NOT_FOUND) { com.quickfiles.app.data.RecentFiles.forget(graph.dao, entry); recents.update { it?.let { (o, a) -> o.filter { x -> x.id != entry.id } to a.filter { x -> x.id != entry.id } } } }
                notice(readableError(e))
            } catch (e: Exception) { notice(readableError(e)) }
        }
    }

    val analysis = MutableStateFlow<AnalysisState?>(null)
    private var analyzing: Job? = null

    /** Measures [location]'s tree. Duplicates are hashed only on writable local sources, avoiding remote downloads, vault decryption, or unusable trash actions. */
    fun analyze(location: StorageLocation? = state.value.location) {
        location ?: return
        analyzing?.cancel()
        analysis.value = AnalysisState(location)
        analyzing = viewModelScope.launch(Dispatchers.IO) {
            try {
                val source = provider(location.sourceId)
                val findDuplicates = isLocalSource(location.sourceId) && source.capabilities.writable
                val report = StorageAnalyzer(isManagedName = OperationEngine::isManagedName)
                    .analyze(source, location, settings.value.showHidden, findDuplicates = findDuplicates) { p ->
                        analysis.update { if (it?.root == location) it.copy(progress = p) else it }
                    }
                analysis.update { if (it?.root == location) it.copy(running = false, report = report) else it }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { analysis.update { if (it?.root == location) it.copy(running = false, error = readableError(e)) else it } }
        }
    }
    fun clearFinishedTasks() {
        viewModelScope.launch {
            val finished = graph.dao.finishedTasks().map { it.id }
            if (finished.isEmpty()) return@launch
            graph.dao.forgetTaskItems(finished)
            graph.dao.forgetTasks(finished)
            inform("완료된 작업 기록 ${finished.size}건을 정리했습니다.")
        }
    }
    fun cancelAnalysis() { analyzing?.cancel(); analysis.update { it?.copy(running = false) } }
    fun closeAnalysis() { analyzing?.cancel(); analysis.value = null }

    /** Moves every copy but the first of each group to the trash, then drops them from the report. */
    fun trashDuplicates(groups: List<DuplicateGroup>) {
        val extra = groups.flatMap { it.files.drop(1) }
        if (extra.isEmpty()) return
        enqueue("TRASH", extra.map { it.location }, destination = null, preserveSelection = true, onQueued = {
            val removed = extra.map { it.id }.toSet()
            analysis.update { current -> current?.copy(report = current.report?.let { r -> r.copy(duplicates = r.duplicates.filter { g -> g.files.none { it.id in removed } },
                largest = r.largest.filter { it.id !in removed }) }) }
        })
    }

    /** Total size and file count beneath a folder, for the file information dialog. */
    suspend fun folderSize(entry: FileEntry): Pair<Long, Int> = withContext(Dispatchers.IO) {
        val report = StorageAnalyzer(largestCount = 0, isManagedName = OperationEngine::isManagedName).analyze(provider(entry.location.sourceId), entry.location, settings.value.showHidden, findDuplicates = false)
        report.totalBytes to report.files
    }

    fun cancelOpenWith() { handoffGeneration++; handing?.cancel(); handing = null; mutableState.update { it.copy(handoff = null) } }
    override fun onCleared() {
        closePreview()
        val s = textSession
        textSession = null
        if (s != null) graph.scope.launch { runCatching { s.close() } }
        sharing.forEach { it.close() }; handoffs.forEach { it.close() }; super.onCleared()
    }
}
