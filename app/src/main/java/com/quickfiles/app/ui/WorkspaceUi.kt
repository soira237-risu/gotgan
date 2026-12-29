package com.quickfiles.app.ui

import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import com.quickfiles.app.ui.icons.Symbols
import androidx.compose.animation.*

import android.content.Intent
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.quickfiles.app.data.*
import com.quickfiles.app.operations.ConflictPolicy
import com.quickfiles.app.operations.OperationEngine
import com.quickfiles.app.playback.PlayerActivity
import com.quickfiles.app.storage.*
import com.quickfiles.app.ui.theme.LocalBackdrop
import com.quickfiles.app.ui.theme.LocalGlass
import com.quickfiles.app.ui.theme.LocalThemeExtras
import com.quickfiles.app.ui.theme.backdropBlur
import com.quickfiles.app.ui.theme.backdropSource
import com.quickfiles.app.ui.theme.glass
import com.quickfiles.app.ui.theme.rememberBackdrop
import kotlinx.coroutines.*

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun WorkspaceScreen(first: ExplorerViewModel, second: ExplorerViewModel, hasPermission: Boolean, settingsUnavailable: Boolean, onSettings: () -> Unit) {
    val controller = first.graph.workspace
    val workspace by controller.state.collectAsStateWithLifecycle()
    val firstState by first.state.collectAsStateWithLifecycle(); val secondState by second.state.collectAsStateWithLifecycle()
    val models = listOf(first, second); val states = listOf(firstState, secondState)
    val active = models[workspace.active]; val state = states[workspace.active]
    val volumes by first.volumes.collectAsStateWithLifecycle()
    val player by first.graph.playback.state.collectAsStateWithLifecycle()
    val context = LocalContext.current; val scope = rememberCoroutineScope()
    var command by rememberSaveable { mutableStateOf<String?>(null) }
    var selectionMenu by remember { mutableStateOf(false) }
    val openPanel: (String) -> Unit = { if (it == "재생 중") com.quickfiles.app.playback.openPlayer(context, music = !first.graph.playback.state.value.video) else controller.panel(it) }
    val previewOwner = workspace.viewerOwner?.takeIf { states[it].preview != null } ?: states.indexOfFirst { it.preview != null }.takeIf { it >= 0 }
    LaunchedEffect(firstState.preview?.entry?.id, secondState.preview?.entry?.id) { controller.viewer(previewOwner) }
    // A closed text, PDF or archive viewer stays on screen while it leaves, so the browser keeps its viewer layout until then.
    val leavingDocument = remember { LeavingDocument() }
    val viewerOwner = previewOwner ?: leavingDocument.owner
    val leavingSheet = remember { LeavingSheet() }
    val panelDepth = remember { mutableFloatStateOf(0f) }
    val towardStart = if (LocalLayoutDirection.current == LayoutDirection.Rtl) 1f else -1f
    // While a full panel comes in, this screen steps back a quarter of its width and dims slightly.
    BoxWithConstraints(Modifier.fillMaxSize()
        .graphicsLayer { translationX = .25f * size.width * panelDepth.floatValue * towardStart }
        .drawWithContent { drawContent(); if (panelDepth.floatValue > 0f) drawRect(Color.Black, alpha = .12f * panelDepth.floatValue) }
        .background(MaterialTheme.colorScheme.background)
        .then(if (viewerOwner == null) Modifier.safeDrawingPadding() else Modifier).imePadding()) {
        val canSplit = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE && maxWidth >= 720.dp
        val split = canSplit && workspace.split
        if (workspace.ready) {
            val haptics = LocalHapticFeedback.current
            val headerStates = listOf(rememberTopAppBarState(), rememberTopAppBarState())
            val selecting = state.selected.isNotEmpty()
            val showPlayer = player.visible && !selecting && workspace.pending == null
            val imeVisible = WindowInsets.isImeVisible
            val showPicker = active.picker != null && workspace.panel == null
            // Lists scroll under the floating dock; keep their last row reachable above every visible bottom bar.
            val bottomInset = if (imeVisible && !selecting) (24 + (if (showPicker) 64 else 0)).dp
            else (16 + 64 + 24 + (if (showPlayer) 64 else 0) + (if (workspace.pending != null) 56 else 0) + (if (showPicker) 64 else 0)).dp
            // Two thresholds, so a header resting near half-collapsed cannot make the dock flicker between shapes.
            var collapsed by remember { mutableStateOf(false) }
            LaunchedEffect(workspace.active) {
                snapshotFlow { headerStates[workspace.active].collapsedFraction }.collect { fraction ->
                    if (fraction > .6f) collapsed = true else if (fraction < .4f) collapsed = false
                }
            }
            // The preparation pill keeps its text while it shrinks away.
            var lastPending by remember { mutableStateOf(workspace.pending) }
            SideEffect { if (workspace.pending != null) lastPending = workspace.pending }
            // The panes are recorded once per frame so the floating dock can blur what scrolls beneath it.
            val backdrop = rememberBackdrop(MaterialTheme.colorScheme.background)
            Box(Modifier.fillMaxSize().then(if (viewerOwner != null) Modifier.safeDrawingPadding().clearAndSetSemantics {} else Modifier)) {
                Row(Modifier.fillMaxSize().backdropSource(backdrop)) {
                    models.forEachIndexed { index, model ->
                        if (split || index == workspace.active) Box(Modifier.weight(1f).fillMaxHeight()
                            .then(if (split) Modifier.border(1.dp, if (index == workspace.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant) else Modifier)
                            .pointerInput(index) { awaitPointerEventScope { while (true) { if (awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed } && controller.state.value.active != index) controller.activate(index) } } }) {
                            ExplorerScreen(model, hasPermission, settingsUnavailable, onSettings, active = workspace.active == index && workspace.panel == null && previewOwner == null,
                                renderPreview = false, onSwitch = { controller.panel("폴더 전환") }, onPanel = openPanel, headerState = headerStates[index], bottomInset = bottomInset)
                        }
                    }
                }
                // A viewer or full panel over the dock hides the mini player, so its video need not be decoded.
                val miniVideo: (@Composable (Modifier) -> Unit)? = if (viewerOwner != null || workspace.panel != null || player.error != null) null
                    else { modifier -> MiniVideo(first.graph.playback, modifier) }
                CompositionLocalProvider(LocalBackdrop provides backdrop, LocalMiniVideo provides miniVideo) {
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    active.picker?.let { request -> if (workspace.panel == null) PickerBar(request, active, state) }
                    AnimatedVisibility(workspace.pending != null && workspace.panel == null, Modifier.align(Alignment.CenterHorizontally),
                        enter = fadeIn(MaterialMotion.effects()) + expandVertically(MaterialMotion.spatial(), expandFrom = Alignment.Bottom),
                        exit = fadeOut(MaterialMotion.screenExit(100)) + shrinkVertically(MaterialMotion.spatial(), shrinkTowards = Alignment.Bottom)) {
                        val pending = workspace.pending ?: lastPending ?: return@AnimatedVisibility
                        Row(Modifier.heightIn(min = 48.dp).glass(LocalGlass.current, behind = Modifier.backdropBlur())
                            .clickable { controller.panel(if (pending.destination == null) "목적지 선택" else "목적지") }.padding(horizontal = 18.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("${pending.count}개 ${pending.label} 준비 · 목적지 확인", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    val names = states.mapIndexed { index, folder -> folder.location?.let { it.path.substringAfterLast('/').ifEmpty { models[index].sourceName(it.sourceId) } } }
                    val dock = DockModel(names[workspace.active] ?: "저장소", names[1 - workspace.active] ?: "저장소 선택", state.location == null,
                        canSearch = state.location != null && !state.searchOpen)
                    val actions = DockActions(home = { active.home() }, switchPanel = { controller.panel("폴더 전환") }, swap = { haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); controller.activate(1 - workspace.active) },
                        tasks = { controller.panel("작업 요약") }, search = { active.showSearch(true) }, player = { if (player.video) openPanel("재생 중") else controller.panel("빠른 재생") },
                        toggle = { first.graph.playback.toggle() }, stop = { scope.launch { first.graph.playback.stop() } })
                    // Remembered so recomposition keeps one query; it reads only the running tasks' progress, not every payload.
                    val running by remember(first) { first.graph.dao.activeProgress() }.collectAsStateWithLifecycle(emptyList())
                    val total = running.sumOf { it.totalBytes.coerceAtLeast(0) }
                    val progress = if (running.isEmpty()) null else if (total > 0) running.sumOf { it.bytes }.toFloat() / total else 0f
                    // The dock keeps its place and changes shape: the area eases to the new size while the controls cross-fade.
                    val mode = when {
                        selecting -> DockMode.SELECTING
                        // The dock steps aside while the keyboard is up so search results keep the space.
                        WindowInsets.isImeVisible -> DockMode.HIDDEN
                        collapsed && showPlayer -> DockMode.COMPACT
                        else -> DockMode.EXPANDED
                    }
                    AnimatedContent(mode, Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter, label = "dock", transitionSpec = {
                        (fadeIn(MaterialMotion.effects()) + scaleIn(MaterialMotion.spatial(), initialScale = .92f, transformOrigin = TransformOrigin(.5f, 1f))) togetherWith
                            (fadeOut(MaterialMotion.screenExit(100)) + scaleOut(MaterialMotion.spatial(), targetScale = .92f, transformOrigin = TransformOrigin(.5f, 1f))) using
                            SizeTransform(clip = false) { _, _ -> MaterialMotion.spatial() }
                    }) { shown ->
                        when (shown) {
                            DockMode.SELECTING -> {
                                val selection = remember(active, state.selected, state.entries, state.searchResults) { active.selection() }
                                val fromVault = selection.any { it.location.sourceId == VAULT_SOURCE }
                                val canModify = state.writable && selection.all { it.accessError == null && (isLocalSource(it.location.sourceId) || it.revision.strongEtag != null) }
                                GlassSurface(Modifier.fillMaxWidth().testTag("selection-bar")) {
                                    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 5.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                                        BarItem(Symbols.ContentCopy, "복사", { controller.prepare(PendingTransfer(workspace.active, selection.map { it.location }, false, states[1 - workspace.active].location)) }, Modifier.weight(1f), enabled = !fromVault)
                                        BarItem(Symbols.DriveFileMove, "이동", { controller.prepare(PendingTransfer(workspace.active, selection.map { it.location }, true, states[1 - workspace.active].location)) }, Modifier.weight(1f), enabled = canModify)
                                        BarItem(Symbols.Delete, "휴지통", { haptics.performHapticFeedback(HapticFeedbackType.Confirm); active.enqueue("TRASH") }, Modifier.weight(1f), enabled = canModify)
                                        Box(Modifier.weight(1f)) {
                                            BarItem(Symbols.MoreHoriz, "더보기", { selectionMenu = true }, Modifier.fillMaxWidth())
                                            StandardDropdownMenu(selectionMenu, { selectionMenu = false }) {
                                                DropdownMenuItem({ Text("전체 선택") }, { active.selectAll(); selectionMenu = false })
                                                DropdownMenuItem({ Text("선택 해제") }, { active.clearSelection(); selectionMenu = false })
                                                DropdownMenuItem({ Text("이름 변경") }, { command = "이름 변경"; selectionMenu = false }, enabled = canModify && selection.size == 1)
                                                DropdownMenuItem({ Text("일괄 이름 변경") }, { command = "일괄 이름 변경"; selectionMenu = false }, enabled = canModify && selection.size > 1, modifier = Modifier.testTag("menu-batch-rename"))
                                                DropdownMenuItem({ Text("경로 복사") }, { active.copyPaths(selection); selectionMenu = false }, enabled = selection.isNotEmpty(), modifier = Modifier.testTag("menu-copy-path"))
                                                DropdownMenuItem({ Text("다른 앱으로 열기") }, { selection.singleOrNull()?.let(active::openWith); selectionMenu = false }, enabled = selection.size == 1 && !selection.single().isDirectory)
                                                DropdownMenuItem({ Text("공유") }, { active.shareSelected(); selectionMenu = false }, enabled = selection.none { it.isDirectory })
                                                DropdownMenuItem({ Text("파일 정보") }, { command = "파일 정보"; selectionMenu = false }, enabled = selection.size == 1)
                                                // Server files can be kept on the phone to open without a connection; kept ones can be let go.
                                                val keptNow by active.kept.collectAsStateWithLifecycle()
                                                val origins = selection.filter { !it.isDirectory }.map { active.origin(it) }
                                                if (selection.none { it.isDirectory } && origins.isNotEmpty() && origins.all { it != null }) {
                                                    if (origins.all { it!!.key in keptNow }) DropdownMenuItem({ Text("기기 보관 해제") }, { active.forgetOffline(selection); selectionMenu = false }, modifier = Modifier.testTag("menu-forget-offline"))
                                                    else DropdownMenuItem({ Text("기기에 보관") }, { active.keepOffline(selection); selectionMenu = false }, enabled = selection.none { it.location.sourceId == OFFLINE_SOURCE }, modifier = Modifier.testTag("menu-keep-offline"))
                                                }
                                                // Phone files can be locked away; vault files can be taken out or deleted for good.
                                                if (selection.isNotEmpty() && selection.all { !it.isDirectory && isLocalSource(it.location.sourceId) })
                                                    DropdownMenuItem({ Text("잠금 보관함으로 이동") }, { command = "잠금 보관함으로 이동"; selectionMenu = false }, enabled = canModify, modifier = Modifier.testTag("menu-move-to-vault"))
                                                if (selection.isNotEmpty() && selection.all { it.location.sourceId == VAULT_SOURCE }) {
                                                    DropdownMenuItem({ Text("보관함에서 꺼내기") }, { active.takeOutOfVault(selection); selectionMenu = false }, modifier = Modifier.testTag("menu-take-out-vault"))
                                                    DropdownMenuItem({ Text("영구 삭제") }, { command = "보관함에서 영구 삭제"; selectionMenu = false }, modifier = Modifier.testTag("menu-delete-vault"))
                                                }
                                                // One-tap transfer to each plugged-in drive's root; the destination sheet still confirms.
                                                volumes.filter { !it.readOnly && selection.none { item -> item.location.sourceId == it.sourceId } }.forEach { volume ->
                                                    DropdownMenuItem({ Text("‘${volume.name}’으로 복사") }, { controller.prepare(PendingTransfer(workspace.active, selection.map { it.location }, false, StorageLocation(volume.sourceId))); selectionMenu = false })
                                                    DropdownMenuItem({ Text("‘${volume.name}’으로 이동") }, { controller.prepare(PendingTransfer(workspace.active, selection.map { it.location }, true, StorageLocation(volume.sourceId))); selectionMenu = false }, enabled = canModify)
                                                }
                                                DropdownMenuItem({ Text("ZIP 만들기") }, { command = "ZIP 만들기"; selectionMenu = false }, enabled = state.writable)
                                                if (!canModify) Text("권한 또는 서버 변경 확인 기능이 필요합니다", Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
                                            }
                                        }
                                    }
                                }
                            }
                            DockMode.HIDDEN -> Spacer(Modifier.fillMaxWidth())
                            DockMode.COMPACT -> CompactDock(dock, actions, player, first.graph.playback)
                            DockMode.EXPANDED -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                AnimatedVisibility(showPlayer, enter = fadeIn(MaterialMotion.effects()) + expandVertically(MaterialMotion.spatial(), expandFrom = Alignment.Bottom),
                                    exit = fadeOut(MaterialMotion.screenExit(100)) + shrinkVertically(MaterialMotion.spatial(), shrinkTowards = Alignment.Bottom)) {
                                    MiniPlayer(player, first.graph.playback, actions)
                                }
                                ExpandedDock(dock, actions, running.size, progress, compact = collapsed) { dismiss ->
                                    ExplorerMenuItems(state, active, openPanel, { name -> command = name }) { action -> dismiss(); action() }
                                }
                            }
                        }
                    }
                }
                }
            }
            previewOwner?.let { owner -> states[owner].preview?.let { preview -> if (preview.entry.isImage) PreviewScreen(preview, models[owner], backEnabled = workspace.panel == null) } }
            DocumentPreviewTransition(previewOwner, previewOwner?.let { states[it].preview }, previewOwner?.let { models[it] }, leavingDocument, backEnabled = workspace.panel == null)
        }
        // Shared across the main window and full-panel dialog windows so toasts fired inside panels remain visible.
        val snackbars = remember { SnackbarHostState() }
        states.forEachIndexed { index, folder -> folder.toast?.let { toast -> LaunchedEffect(index, toast.id) {
            try {
                val result = snackbars.showSnackbar(toast.message, toast.action, withDismissAction = true,
                    duration = if (toast.action == null) SnackbarDuration.Short else SnackbarDuration.Long)
                if (result == SnackbarResult.ActionPerformed) toast.run?.invoke()
            } finally { models[index].toastShown(toast.id) }
        } } }
        if (workspace.ready) {
            // Confirmations pass by above the dock (or the viewer's bottom edge) when no full-panel Dialog covers this window.
            val panelOverlay = workspace.panel != null && workspace.panel !in SHEET_PANELS
            val snackbarBottom = when {
                WindowInsets.isImeVisible -> if (active.picker != null && workspace.panel == null) 80.dp else 16.dp
                else -> (88 + (if (player.visible && state.selected.isEmpty() && workspace.pending == null) 64 else 0) + (if (workspace.pending != null) 56 else 0) + (if (active.picker != null && workspace.panel == null) 64 else 0)).dp
            }
            if (!panelOverlay) SnackbarHost(snackbars, Modifier.align(Alignment.BottomCenter).then(if (viewerOwner != null) Modifier.navigationBarsPadding().padding(bottom = 16.dp) else Modifier.padding(bottom = snackbarBottom))
                .padding(horizontal = 16.dp).testTag("toast")) { data ->
                Snackbar(data, shape = MaterialTheme.shapes.medium)
            }
        }
        FileActions(state, active, command, { command = null })
        CompositionLocalProvider(LocalPanelDepth provides panelDepth) {
        // Sheets leave with their own motion even when state removes them (a finished transfer, a panel switched elsewhere):
        // the last sheet stays composed, told it is no longer wanted, until its exit has played.
        val liveSheet = workspace.panel?.takeIf { it in SHEET_PANELS && (it != "목적지" || workspace.pending != null) }
        if (liveSheet != null) { leavingSheet.panel = liveSheet; workspace.pending?.let { leavingSheet.pending = it } }
        leavingSheet.panel?.let { sheet -> key(sheet) {
            CompositionLocalProvider(LocalSheetPresence provides SheetPresence(liveSheet == sheet) { if (leavingSheet.panel == sheet) leavingSheet.panel = null }) {
            when (sheet) {
            "폴더 전환" -> WorkspaceSheet("폴더 전환", onDismissRequest = { controller.panel(null) }) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    states.forEachIndexed { index, folder ->
                        val location = folder.location
                        val dismissSheet = LocalSheetDismiss.current
                        val isCurrent = workspace.active == index
                        Surface(onClick = { controller.activate(index); dismissSheet { controller.panel(null) } }, shape = MaterialTheme.shapes.large,
                            color = if (isCurrent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(1.dp, if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth().testTag("workspace-location-$index")) {
                            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(location?.path?.substringAfterLast('/')?.ifEmpty { models[index].sourceName(location.sourceId) } ?: "저장소 선택",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = if (isCurrent) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
                                    location?.let { Text("${models[index].sourceName(it.sourceId)} / ${it.path}", style = MaterialTheme.typography.bodySmall,
                                        color = if (isCurrent) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = .85f) else MaterialTheme.colorScheme.onSurfaceVariant) }
                                }
                                if (isCurrent) Icon(Symbols.Check, "현재 폴더", tint = MaterialTheme.colorScheme.onPrimaryContainer)
                            }
                        }
                    }
                    GroupCard {
                        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
                            .then(if (canSplit) Modifier.clickable(role = Role.Switch) { controller.split(!workspace.split) } else Modifier)
                            .semantics { contentDescription = "나란히 보기" }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                Text("나란히 보기", style = MaterialTheme.typography.bodyLarge)
                                Text(if (canSplit) "두 폴더를 같은 크기로 표시합니다" else "가로 화면 · 720dp 이상에서 사용", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(workspace.split, if (canSplit) ({ controller.split(it) }) else null, enabled = canSplit)
                        }
                    }
                }
            }
            "목적지" -> (workspace.pending ?: leavingSheet.pending)?.let { pending -> DestinationPanel(pending, models[pending.owner], state.location?.takeIf { pending.canTarget(it) }, controller::destination, { controller.panel(null) }, { controller.panel("목적지 선택") }, controller::cancelPreparation, controller::policy) { policy ->
                if (controller.state.value.pending?.submitting == false) {
                    controller.submitting(true)
                    if (pending.archiveEntries != null) models[pending.owner].enqueue("EXTRACT", pending.sources, pending.destination!!.child(pending.outputFolder), extra = org.json.JSONObject().put("entries", org.json.JSONArray(pending.archiveEntries)), onQueued = { controller.cancelPreparation() }, onFinished = { controller.submitting(false) })
                    else models[pending.owner].enqueue(if (pending.move) "MOVE" else "COPY", pending.sources, pending.destination, policy, onQueued = { controller.completePreparation() }, onFinished = { controller.submitting(false) })
                }
            } }
            // Music opens quick controls from the mini player; video still goes straight to its picture.
            "빠른 재생" -> QuickPlayerSheet(first.graph.playback, onDismiss = { controller.panel(null) }, onOpenPlayer = { openPanel("재생 중") },
                onStop = { scope.launch { first.graph.playback.stop() } })
            "작업 요약" -> WorkspaceSheet("작업", onDismissRequest = { controller.panel(null) }) { TaskSummary(active) { controller.panel("작업") } }
            }
            }
        } }
        workspace.panel?.let { currentPanel -> key(currentPanel) {
            when (currentPanel) {
                "백업 위치" -> state.location?.let { folder -> DestinationPicker(active, null, { controller.panel(null) }, remoteOnly = true, snackbars = snackbars) { destination -> active.addBackup(folder, destination); controller.panel(null) } }
                "목적지 선택" -> workspace.pending?.let { pending -> DestinationPicker(models[pending.owner], pending.destination, { controller.panel("목적지") }, snackbars = snackbars, choose = controller::destination) }
                "작업", "휴지통", "설정" -> FullPanel(currentPanel, { controller.panel(null) }, snackbars) { when (currentPanel) { "작업" -> TasksPanel(active); "휴지통" -> TrashPanel(active); else -> SettingsPanel(active) } }
                "최근 파일" -> FullPanel("최근 파일", { controller.panel(null) }, snackbars) {
                    val dismissPanel = LocalPanelDismiss.current
                    RecentFilesPanel(active, onSettings = onSettings) { after -> dismissPanel { controller.panel(null); after() } }
                }
                "저장공간 분석" -> FullPanel("저장공간 분석", { active.closeAnalysis(); controller.panel(null) }, snackbars) {
                    val dismissPanel = LocalPanelDismiss.current
                    StorageAnalysisPanel(active) { after -> dismissPanel { active.closeAnalysis(); controller.panel(null); after() } }
                }
            }
        } }
        }
    }
}

/** Shown while another app waits for Gotgan to pick a file: what to do, a send button for multi-select, and cancel. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PickerBar(request: PickRequest, model: ExplorerViewModel, state: ExplorerState) {
    val chosen = remember(state.selected, state.entries, state.searchResults) { model.selection().filter { !it.isDirectory } }
    FlowRow(Modifier.fillMaxWidth().heightIn(min = 56.dp).glass(LocalGlass.current, MaterialTheme.shapes.large, behind = Modifier.backdropBlur()).padding(horizontal = 16.dp, vertical = 6.dp).testTag("picker-bar"),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.Center, itemVerticalAlignment = Alignment.CenterVertically) {
        Text(if (request.multiple) "보낼 ${request.label}을 누르거나 길게 눌러 여러 개 선택하세요" else "보낼 ${request.label}을 눌러 주세요",
            Modifier.weight(1f, fill = true).padding(vertical = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (request.multiple && state.selected.isNotEmpty()) TextButton(shapes = capsuleButtonShapes(), onClick = { model.pick(chosen, request) }, enabled = chosen.isNotEmpty(),
                modifier = Modifier.testTag("picker-send")) { Text("${chosen.size}개 보내기") }
            TextButton(shapes = capsuleButtonShapes(), onClick = request.cancel, modifier = Modifier.testTag("picker-cancel")) { Text("취소") }
        }
    }
}

/** How far a full panel has come in, 0..1, so the screen beneath can step back while it does. */
internal val LocalPanelDepth = staticCompositionLocalOf<MutableFloatState?> { null }

/** Closes the enclosing [FullPanel] with its slide-out exit animation, then runs the action. */
internal val LocalPanelDismiss = staticCompositionLocalOf<(() -> Unit) -> Unit> { { action -> action() } }

/** One level deeper in the app: the panel slides in from the end edge and the screen beneath steps back.
 * A predictive back swipe shrinks and rounds the panel before it leaves the way it came. */
@Composable
internal fun FullPanel(title: String, close: () -> Unit, snackbars: SnackbarHostState? = null, content: @Composable ColumnScope.() -> Unit) {
    val enter = remember { Animatable(0f) }
    var back by remember { mutableFloatStateOf(0f) }
    var closing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val closeRequest by rememberUpdatedState(close)
    val depth = LocalPanelDepth.current
    fun dismiss(after: () -> Unit = { closeRequest() }) {
        if (closing) return
        closing = true
        scope.launch { enter.animateTo(0f, MaterialMotion.viewerExit()); after() }
    }
    LaunchedEffect(Unit) { enter.animateTo(1f, MaterialMotion.viewerEnter()) }
    LaunchedEffect(depth) { snapshotFlow { enter.value * (1f - .3f * back) }.collect { depth?.floatValue = it } }
    DisposableEffect(depth) { onDispose { depth?.floatValue = 0f } }
    Dialog(onDismissRequest = { dismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // Edge to edge without the dialog dim, so the status bar shows the panel's own background.
        val view = androidx.compose.ui.platform.LocalView.current
        val light = !LocalThemeExtras.current.dark
        SideEffect {
            (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.let { window ->
                window.setWindowAnimations(0)
                window.setDimAmount(0f)
                androidx.core.view.WindowCompat.getInsetsController(window, view).apply { isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light }
            }
        }
        // Keep this callback enabled through its committed animation, as the viewer's does.
        PredictiveBackHandler { events ->
            try {
                events.collect { back = it.progress.coerceIn(0f, 1f) }
                dismiss()
            } catch (cancelled: CancellationException) {
                scope.launch { animate(back, 0f, animationSpec = MaterialMotion.spatialSlow()) { value, _ -> back = value } }
                throw cancelled
            }
        }
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val corner = with(LocalDensity.current) { 28.dp.toPx() }
        Surface(Modifier.fillMaxSize().graphicsLayer {
            translationX = size.width * (1f - enter.value) * (if (rtl) -1f else 1f)
            scaleX = 1f - .1f * back; scaleY = scaleX
            transformOrigin = TransformOrigin(if (rtl) 0f else 1f, .5f)
            shape = RoundedCornerShape(corner * back); clip = back > 0f
            shadowElevation = if (enter.value < 1f || back > 0f) 12f else 0f
        }, color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                CompositionLocalProvider(LocalPanelDismiss provides { action -> dismiss(action) }) {
                    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                        Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(title, Modifier.weight(1f).padding(start = 4.dp).semantics { heading() }, style = MaterialTheme.typography.headlineLarge)
                            GlassIconButton(Symbols.Close, "닫기", { dismiss() }, size = 48.dp, iconSize = 20.dp)
                        }
                        content()
                    }
                }
                if (snackbars != null) {
                    SnackbarHost(snackbars, Modifier.align(Alignment.BottomCenter).padding(16.dp).testTag("panel-toast")) { data ->
                        Snackbar(data, shape = MaterialTheme.shapes.medium)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DestinationPanel(pending: PendingTransfer, model: ExplorerViewModel, here: StorageLocation?, useHere: (StorageLocation) -> Unit, collapse: () -> Unit, choose: () -> Unit, cancel: () -> Unit, setPolicy: (ConflictPolicy) -> Unit, execute: (ConflictPolicy) -> Unit) {
    val policy = pending.policy
    var writable by remember(pending.destination) { mutableStateOf(false) }
    var error by remember(pending.destination) { mutableStateOf<String?>(null) }
    LaunchedEffect(pending.destination) { try { writable = pending.destination?.let { model.provider(it.sourceId).capabilities.writable } ?: false } catch (e: CancellationException) { throw e } catch (e: Exception) { error = readableError(e) } }
    WorkspaceSheet("${pending.count}개 ${pending.label}", onDismissRequest = collapse) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(pending.destination?.let { "${model.sourceName(it.sourceId)} / ${it.path}" } ?: "저장소를 선택해 주세요")
            val leaveSheet = LocalSheetDismiss.current
            // After folding the sheet away and browsing, the folder on screen is one tap away as the destination.
            if (here != null) PillButton("지금 보는 폴더로: ${here.path.substringAfterLast('/').ifEmpty { model.sourceName(here.sourceId) }}",
                { useHere(here) }, Modifier.fillMaxWidth().testTag("destination-here"), enabled = !pending.submitting, primary = true)
            PillButton("목적지 변경", { leaveSheet(choose) }, enabled = !pending.submitting)
            if (pending.archiveEntries != null) Text("새 폴더: ${pending.outputFolder}\n기존 파일은 덮어쓰지 않습니다.")
            else Text("같은 이름이 있을 때", style = MaterialTheme.typography.titleMedium)
            if (pending.archiveEntries == null) GroupCard {
                listOf(ConflictPolicy.SKIP to "건너뛰기 (기본)", ConflictPolicy.RENAME to "새 이름으로 보관", ConflictPolicy.REPLACE to "파일 교체 · 기존 파일은 휴지통 보관", ConflictPolicy.MERGE to "폴더 병합 · 같은 파일은 건너뛰기").forEachIndexed { index, (value, label) ->
                    if (index > 0) GroupDivider()
                    ChoiceRow(label, policy == value, { setPolicy(value) }, enabled = !pending.submitting)
                }
            }
            error?.let { ErrorPanel(it) }
            if (!writable && pending.destination != null) Text("이 위치에는 쓸 수 없습니다. 다른 목적지를 선택해 주세요.", style = MaterialTheme.typography.bodySmall)
            PillButton(if (pending.submitting) "작업 기록 중…" else if (pending.archiveEntries != null) "여기에 압축 해제" else if (pending.received) "여기에 저장" else if (pending.move) "여기로 이동" else "여기에 복사",
                { execute(policy) }, Modifier.fillMaxWidth(), enabled = writable && !pending.submitting, primary = true)
            val dismissSheet = LocalSheetDismiss.current
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(shapes = capsuleButtonShapes(), onClick = { dismissSheet(collapse) }) { Text("접기") }
                TextButton(shapes = capsuleButtonShapes(), onClick = { dismissSheet(cancel) }, enabled = !pending.submitting) { Text("준비 취소") }
            }
        }
    }
}

@Composable
private fun DestinationPicker(model: ExplorerViewModel, initial: StorageLocation?, close: () -> Unit, remoteOnly: Boolean = false, snackbars: SnackbarHostState? = null, choose: (StorageLocation) -> Unit) {
    var encoded by rememberSaveable { mutableStateOf(initial?.encode()) }
    val location = remember(encoded) { encoded?.let(::decodeLocation) }
    var entries by remember { mutableStateOf<List<FileEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }; var error by remember { mutableStateOf<String?>(null) }; var writable by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    val state by model.state.collectAsStateWithLifecycle()
    val settings by model.settings.collectAsStateWithLifecycle()
    LaunchedEffect(location, refresh) { withContext(Dispatchers.Main.immediate) {
        entries = emptyList(); error = null; writable = false
        if (location != null) {
            loading = true
            try { val provider = model.provider(location.sourceId); val listing = provider.list(location); entries = withContext(Dispatchers.Default) { sortedEntries(listing.filter { it.isDirectory && !OperationEngine.isManagedName(it.name) }, SortOrder.NAME) }; writable = provider.capabilities.writable }
            catch (e: CancellationException) { throw e } catch (e: Exception) { error = readableError(e) } finally { loading = false }
        }
    } }
    FullPanel(if (remoteOnly) "백업 서버 폴더 선택" else "목적지 선택", close, snackbars) {
        BackHandler(location != null) { encoded = location?.parent()?.encode() }
        Row(verticalAlignment = Alignment.CenterVertically) { if (location != null) ToolIcon(Symbols.ArrowBackIosNew, "상위 폴더", { encoded = location.parent()?.encode() }); Text(location?.let { "${model.sourceName(it.sourceId)} / ${it.path}" } ?: if (remoteOnly) "서버 저장소" else "저장소", Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis) }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth(), strokeCap = androidx.compose.ui.graphics.StrokeCap.Round)
        error?.let { ErrorPanel(it); TextButton(shapes = capsuleButtonShapes(), onClick = { refresh++ }) { Text("다시 시도") } }
        BoxWithConstraints(Modifier.weight(1f)) {
            val width = maxWidth.value
            val columns = if (settings.grid) gridColumns(width, LocalDensity.current.fontScale, settings.density) else 1
            val volumes by model.volumes.collectAsStateWithLifecycle()
            val places = remember(location, entries, state.profiles, settings.showHidden, volumes, remoteOnly) {
                if (location == null) {
                    val locals = if (remoteOnly) emptyList() else listOf(PlaceItem(LOCAL_SOURCE, "휴대폰 저장소", "", StorageLocation(LOCAL_SOURCE))) + volumes.map(::volumePlace)
                    locals + state.profiles.map { PlaceItem(it.id, it.name, it.protocol.label, StorageLocation(it.id)) }
                } else entries.filter { settings.showHidden || !it.name.startsWith('.') }.map { PlaceItem(it.id, it.name, "", it.location) }
            }
            if (location == null && remoteOnly && places.isEmpty()) {
                StateMessage(StateKind.NETWORK, "자동 백업을 설정하려면 먼저 저장소 화면에서 WebDAV·SMB·SFTP 서버 연결을 추가해 주세요.")
            } else Column {
                ViewControls(model, width)
                LazyVerticalGrid(GridCells.Fixed(columns), Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(GRID_SPACING_DP.dp), verticalArrangement = Arrangement.spacedBy(GRID_SPACING_DP.dp)) {
                    items(places, key = { it.id }, contentType = { "place" }) { place -> PlaceCell(place, settings.grid, { encoded = place.location!!.encode() }, {}, listDensity = settings.listDensity) }
                }
            }
        }
        PillButton("이 폴더 선택", { location?.let(choose) }, Modifier.fillMaxWidth().padding(vertical = 12.dp), enabled = location != null && writable && !loading && error == null, primary = true)
    }
}

private val SHEET_PANELS = setOf("폴더 전환", "목적지", "작업 요약", "빠른 재생")

/** The sheet on screen and the transfer it shows, kept while it plays its exit after state has moved on. */
private class LeavingSheet {
    var panel by mutableStateOf<String?>(null)
    var pending by mutableStateOf<PendingTransfer?>(null)
}

private enum class DockMode { EXPANDED, COMPACT, SELECTING, HIDDEN }
