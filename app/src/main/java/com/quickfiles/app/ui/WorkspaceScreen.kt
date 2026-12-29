package com.quickfiles.app.ui

import android.content.Intent
import android.content.res.Configuration
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import com.quickfiles.app.ui.icons.Symbols
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.semantics.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.quickfiles.app.data.*
import com.quickfiles.app.operations.*
import com.quickfiles.app.playback.PlayerActivity
import com.quickfiles.app.storage.*
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal fun taskKindLabel(kind: String) = when (kind) { "COPY" -> "복사"; "BACKUP" -> "자동 백업"; "MOVE" -> "이동"; "RENAME" -> "이름 변경"; "TRASH" -> "휴지통 이동"; "RESTORE" -> "복원"; "PURGE" -> "영구 삭제"; "MKDIR" -> "폴더 생성"; "NEWFILE" -> "파일 생성"; "SAVE", "SAVE_AS" -> "텍스트 저장"; "ZIP" -> "ZIP 만들기"; "EXTRACT" -> "압축 해제"; else -> kind }

internal fun taskStateLabel(state: String) = when (state) { "QUEUED" -> "대기"; "RUNNING" -> "진행 중"; "PAUSING" -> "일시정지 중"; "CANCELLING" -> "취소 중"; "PAUSED" -> "일시정지"; "COMPLETE" -> "완료"; "PARTIAL" -> "부분 완료"; "FAILED" -> "실패"; "CANCELLED" -> "취소"; "PREPARING" -> "준비 중"; else -> state }

internal fun taskTone(state: String) = when (state) {
    "RUNNING", "QUEUED", "PREPARING", "PAUSING", "CANCELLING" -> StatusTone.ACTIVE
    "COMPLETE" -> StatusTone.DONE
    "FAILED", "PARTIAL" -> StatusTone.PROBLEM
    else -> StatusTone.IDLE
}

internal fun taskKindIcon(kind: String) = when (kind) {
    "COPY" -> Symbols.ContentCopy; "BACKUP" -> Symbols.Sync; "MOVE" -> Symbols.DriveFileMove; "RENAME", "SAVE", "SAVE_AS" -> Symbols.Edit
    "TRASH", "PURGE" -> Symbols.Delete; "RESTORE" -> Symbols.Refresh; "MKDIR" -> Symbols.CreateNewFolder
    "ZIP" -> Symbols.FolderZip; "EXTRACT" -> Symbols.Unarchive; else -> Symbols.SwapVert
}

/** Compact sheet from the dock's progress ring: active work first, then the latest finished items. */
@Composable
internal fun TaskSummary(model: ExplorerViewModel, openAll: () -> Unit) {
    // Room makes a new Flow per call; remembering it keeps a recomposition from restarting the query.
    val tasks by remember(model) { model.graph.dao.tasks() }.collectAsStateWithLifecycle(emptyList())
    val active = tasks.filter { taskTone(it.state) == StatusTone.ACTIVE }
    val recent = tasks.filter { taskTone(it.state) != StatusTone.ACTIVE }.take(3)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (tasks.isEmpty()) Text("진행 중인 작업이 없습니다.", Modifier.padding(4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        (active + recent).take(5).forEach { task ->
            Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow, MaterialTheme.shapes.large).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(36.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(taskKindIcon(task.kind), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(taskKindLabel(task.kind), style = MaterialTheme.typography.titleMedium, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if (task.state == "RUNNING" && task.totalBytes > 0) {
                        WorkProgress({ (task.bytes.toFloat() / task.totalBytes).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
                        Text("${formatBytes(task.bytes)} / ${formatBytes(task.totalBytes)} · ${formatBytes(task.speed)}/s", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else Text(task.message.ifBlank { "완료 ${task.completed} · 실패 ${task.failed}" }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                StatusChip(taskStateLabel(task.state), taskTone(task.state))
            }
        }
        // The summary sheet leaves the way it came before the full task panel slides in.
        val dismissSheet = LocalSheetDismiss.current
        PillButton("전체 작업 보기", { dismissSheet(openAll) }, Modifier.fillMaxWidth().testTag("task-summary-all"), primary = true)
    }
}

@Composable
internal fun TasksPanel(model: ExplorerViewModel) {
    // Room makes a new Flow per call; remembering it keeps a recomposition from restarting the query.
    val tasks by remember(model) { model.graph.dao.tasks() }.collectAsStateWithLifecycle(emptyList())
    val scope = rememberCoroutineScope(); val context = LocalContext.current
    var savingAs by remember { mutableStateOf<FileTask?>(null) }
    var saveName by remember { mutableStateOf("") }
    var saveError by remember { mutableStateOf<String?>(null) }
    val hasClearable = remember(tasks) { tasks.any { it.state == "COMPLETE" || (it.state == "CANCELLED" && it.kind !in listOf("SAVE", "SAVE_AS")) } }
    if (hasClearable) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.End) {
            PillButton("완료 기록 비우기", { model.clearFinishedTasks() }, Modifier.testTag("tasks-clear-finished"))
        }
    }
    if (tasks.isEmpty()) StateMessage(StateKind.EMPTY, "아직 작업이 없습니다. 복사·이동·휴지통 이동 같은 작업이 여기에 기록됩니다.")
    else LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
        items(tasks, key = { it.id }) { task ->
            var details by remember(task.id) { mutableStateOf<List<TaskItem>?>(null) }
            var detailLimit by remember(task.id) { mutableIntStateOf(50) }
            GroupCard { Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val kind = taskKindLabel(task.kind)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(40.dp).background(MaterialTheme.colorScheme.primaryContainer, androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) {
                        Icon(taskKindIcon(task.kind), null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                    Text(kind, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    StatusChip(taskStateLabel(task.state), taskTone(task.state))
                }
                // A finished task's message is the same counts summary, so it is shown only when it says something more.
                val counts = "완료 ${task.completed} · 건너뜀 ${task.skipped} · 실패 ${task.failed}"
                if (task.message.isNotBlank() && !counts.startsWith(task.message)) Text(task.message, style = MaterialTheme.typography.bodyMedium)
                Text(counts, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (task.state == "RUNNING") {
                    if (task.totalBytes > 0) WorkProgress({ (task.bytes.toFloat() / task.totalBytes).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(vertical = 4.dp))
                    else WorkProgress(null, Modifier.fillMaxWidth().padding(vertical = 4.dp))
                    Text("${formatBytes(task.bytes)} / ${if (task.totalBytes >= 0) formatBytes(task.totalBytes) else "계산 중"} · ${formatBytes(task.speed)}/s", style = MaterialTheme.typography.bodySmall)
                    if (task.totalBytes > 0) Text("남은 전송량 ${formatBytes((task.totalBytes - task.bytes).coerceAtLeast(0))}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (task.state in listOf("RUNNING", "QUEUED")) PillButton("일시정지", { scope.launch { model.graph.operations.pause(task.id) } })
                    if (task.state in listOf("PAUSED", "FAILED", "PARTIAL")) PillButton(if (task.state == "PAUSED") "재개" else "실패 항목 재시도", { scope.launch { try { val network = model.graph.operations.needsNetwork(task.id); model.graph.operations.resume(task.id); TransferScheduler.schedule(context, network) } catch (e: Exception) { model.notice(readableError(e)) } } }, primary = true)
                    if (task.state in listOf("RUNNING", "QUEUED", "PAUSED")) PillButton("취소", { scope.launch { model.graph.operations.pause(task.id, true) } })
                    if (task.failed > 0) PillButton(if (details == null) "실패 항목 보기" else "접기", { scope.launch { details = if (details == null) model.graph.dao.items(task.id).filter { it.phase == "RESULT_FAILED" } else null } })
                    if (task.kind in listOf("SAVE", "SAVE_AS") && task.state in listOf("FAILED", "PARTIAL", "PAUSED", "CANCELLED")) PillButton("편집본 다른 이름 저장", {
                        savingAs = task; saveError = null
                        saveName = decodeLocation(JSONObject(task.payload).getString("destination")).path.substringAfterLast('/').substringBeforeLast('.') + "_edited.txt"
                    })
                }
                details?.let { rows ->
                    rows.take(detailLimit).forEach { result ->
                        Text(runCatching { decodeLocation(result.source).path.substringAfterLast('/') }.getOrDefault(kind), style = MaterialTheme.typography.labelLarge)
                        Text(result.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    if (rows.size > detailLimit) TextButton(shapes = capsuleButtonShapes(), onClick = { detailLimit += 50 }) { Text("다음 50개") }
                }
            } }
        }
    }
    savingAs?.let { task -> AlertDialog(onDismissRequest = { savingAs = null }, title = { Text("보존한 편집 내용 저장") }, text = { Column { OutlinedTextField(saveName, { saveName = it }, singleLine = true, label = { Text("새 파일 이름") }); saveError?.let { Text(it, color = MaterialTheme.colorScheme.error) } } }, confirmButton = { TextButton(shapes = capsuleButtonShapes(), onClick = {
        scope.launch {
            try {
                requireFileName(saveName)
                val destination = decodeLocation(JSONObject(task.payload).getString("destination")).parent()!!.child(saveName)
                model.graph.operations.retryTextAs(task.id, destination)
                TransferScheduler.schedule(context, !com.quickfiles.app.storage.isLocalSource(destination.sourceId)); savingAs = null
            } catch (e: Exception) { saveError = readableError(e) }
        }
    }) { Text("저장") } }, dismissButton = { TextButton(shapes = capsuleButtonShapes(), onClick = { savingAs = null }) { Text("취소") } }) }
}

@Composable
internal fun TrashPanel(model: ExplorerViewModel) {
    val items by remember(model) { model.graph.dao.activeTrashItems() }.collectAsStateWithLifecycle(emptyList())
    var chosen by remember { mutableStateOf(setOf<String>()) }
    // Only rows still in the trash count, so a restored or purged item can never be queued again.
    val selected = chosen intersect items.mapTo(HashSet()) { it.id }
    var purge by remember { mutableStateOf<List<String>?>(null) }
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PillButton(if (selected.size == items.size && items.isNotEmpty()) "선택 해제" else "전체 선택", { chosen = if (selected.size == items.size) emptySet() else items.map { it.id }.toSet() }, enabled = items.isNotEmpty())
        PillButton(if (selected.isEmpty()) "복원" else "${selected.size}개 복원", { model.enqueue("RESTORE", emptyList(), null, extra = JSONObject().put("trashIds", JSONArray(selected.toList()))); chosen = emptySet() }, enabled = selected.isNotEmpty(), primary = true, icon = Symbols.Refresh)
        PillButton("영구 삭제", { purge = selected.toList() }, enabled = selected.isNotEmpty())
        PillButton("비우기", { purge = items.map { it.id } }, enabled = items.isNotEmpty())
    }
    if (items.isEmpty()) StateMessage(StateKind.EMPTY, "휴지통이 비어 있습니다. 삭제한 파일은 여기에 보관되고 직접 비우기 전까지 남아 있습니다.")
    else LazyColumn(Modifier.background(MaterialTheme.colorScheme.surfaceContainerLow, MaterialTheme.shapes.large), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp)) { items(items, key = { it.id }, contentType = { "trash" }) { item ->
        val checked = item.id in selected
        Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = { chosen = if (it) selected + item.id else selected - item.id }).heightIn(min = 60.dp).padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(item.name, style = MaterialTheme.typography.bodyLarge)
                Text("${model.sourceName(item.source)} / ${item.original}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val status = when (item.state) { "TRASHED" -> "보관 중"; "PREPARING" -> "보관 확인 중"; "RESTORING" -> "복원 확인 중"; "PURGING" -> "삭제 확인 중"; else -> "상태 확인 필요" }
                Text("${UiDateFormats.formatDefaultDateTime(item.deleted)} · $status", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (checked) Box(Modifier.size(26.dp).background(MaterialTheme.colorScheme.primary, CircleShape), contentAlignment = Alignment.Center) {
                Icon(Symbols.Check, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onPrimary)
            } else Box(Modifier.size(26.dp).border(1.8.dp, MaterialTheme.colorScheme.outline, CircleShape))
        }
        if (item != items.last()) GroupDivider()
    } }
    purge?.let { ids -> AlertDialog(onDismissRequest = { purge = null }, title = { Text("${ids.size}개 영구 삭제") }, text = { Text("선택한 휴지통 항목을 영구 삭제합니다. 이 작업은 되돌릴 수 없습니다.") }, confirmButton = { TextButton(shapes = capsuleButtonShapes(), colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error), onClick = { model.enqueue("PURGE", emptyList(), null, extra = JSONObject().put("trashIds", JSONArray(ids))); purge = null; chosen = emptySet() }) { Text("영구 삭제") } }, dismissButton = { TextButton(shapes = capsuleButtonShapes(), onClick = { purge = null }) { Text("취소") } }) }
}

@Composable
internal fun SettingsPanel(model: ExplorerViewModel) {
    val settings by model.settings.collectAsStateWithLifecycle()
    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        SectionLabel("화면")
        GroupCard {
            ThemeMode.entries.forEachIndexed { index, mode -> if (index > 0) GroupDivider(); ChoiceRow(mode.label, settings.theme == mode, { model.updateSettings { it.copy(theme = mode) } }) }
            GroupDivider()
            ToggleRow("OLED 검정 · 어둡게일 때 완전한 검정 배경", settings.oledBlack) { value -> model.updateSettings { it.copy(oledBlack = value) } }
        }
        SectionLabel("색상 테마")
        ColorThemeChoices(settings.colorTheme) { color -> model.updateSettings { it.copy(colorTheme = color) } }
        SectionLabel("목록 간격")
        GroupCard {
            ListDensity.entries.forEachIndexed { index, value -> if (index > 0) GroupDivider(); ChoiceRow(value.label, settings.listDensity == value,
                { model.updateSettings { it.copy(listDensity = value) } }, modifier = Modifier.testTag("settings-list-${value.name}")) }
        }
        SectionLabel("기본 그리드 밀도")
        GroupCard {
            GridDensity.entries.forEachIndexed { index, value -> if (index > 0) GroupDivider(); ChoiceRow(value.label, settings.density == value, { model.updateSettings { it.copy(density = value) } }) }
        }
        SectionLabel("탐색")
        GroupCard {
            ToggleRow("숨김 파일 표시", settings.showHidden) { value -> model.updateSettings { it.copy(showHidden = value) } }
            GroupDivider()
            ToggleRow("격자로 보기", settings.grid) { value -> model.updateSettings { it.copy(grid = value) } }
            GroupDivider()
            Text("미리보기 캐시 ${settings.cacheMiB}MiB", Modifier.padding(top = 12.dp))
            ValueSlider(settings.cacheMiB.toFloat(), { value -> model.updateSettings { it.copy(cacheMiB = (value / 256).toInt() * 256) } }, valueRange = 256f..4096f, steps = 14,
                modifier = Modifier.semantics { contentDescription = "미리보기 캐시 한도"; stateDescription = "${settings.cacheMiB}MiB" })
        }
        SectionLabel("자동 백업")
        BackupSettings(model)
        SectionLabel("재생")
        GroupCard {
            ToggleRow("영상에서 홈으로 나갈 때 자동 PiP", settings.autoPip) { value -> model.updateSettings { it.copy(autoPip = value) } }
        }
        SectionLabel("텍스트")
        GroupCard {
            ToggleRow("텍스트 줄바꿈", settings.wrapText) { value -> model.updateSettings { it.copy(wrapText = value) } }
            GroupDivider()
            Text("글자 크기 ${settings.textSize}", Modifier.padding(top = 12.dp))
            ValueSlider(settings.textSize.toFloat(), { value -> model.updateSettings { it.copy(textSize = value.toInt()) } }, valueRange = 12f..32f, steps = 19,
                modifier = Modifier.semantics { contentDescription = "텍스트 글자 크기"; stateDescription = "${settings.textSize}sp" })
        }
        CrashReportsSection(model.graph.crashLog)
        val context = LocalContext.current
        val version = remember { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty() }
        Text("곳간 $version · 개인 설치용\n휴지통은 자동으로 비우지 않습니다.", Modifier.padding(start = 4.dp, top = 24.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Name, place, size and date; a folder's size is measured on open, since listings carry no folder sizes. */
@Composable
private fun FileInfo(entry: FileEntry, model: ExplorerViewModel) {
    var size by remember(entry.id) { mutableStateOf(entry.size?.let(::formatBytes) ?: "크기 계산 중…") }
    if (entry.isDirectory) LaunchedEffect(entry.id) {
        size = try { model.folderSize(entry).let { (bytes, files) -> "${formatBytes(bytes)} · 파일 ${files}개" } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { "크기를 계산하지 못했습니다. ${readableError(e)}" }
    }
    Column(Modifier.testTag("file-info"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        @Composable fun infoRow(label: String, value: String) {
            Column {
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value, style = MaterialTheme.typography.bodyMedium)
            }
        }
        infoRow("이름", entry.name)
        infoRow("위치", "${model.sourceName(entry.location.sourceId)} / ${entry.location.path}")
        infoRow("크기", size)
        entry.modified?.let { infoRow("수정 시각", UiDateFormats.formatDefaultDateTime(it)) }
    }
    if (!entry.isDirectory) ChecksumSection(entry, model)
}

/** MD5, SHA-1 and SHA-256 on request (a remote file is read in full), with a field to check a published value. */
@Composable
private fun ChecksumSection(entry: FileEntry, model: ExplorerViewModel) {
    var running by remember(entry.id) { mutableStateOf(false) }
    var read by remember(entry.id) { mutableStateOf(0L) }
    var results by remember(entry.id) { mutableStateOf<Map<ChecksumKind, String>?>(null) }
    var error by remember(entry.id) { mutableStateOf<String?>(null) }
    var expected by rememberSaveable(entry.id) { mutableStateOf("") }
    if (running) LaunchedEffect(entry.id) {
        try { results = model.checksums(entry) { read = it }; error = null }
        catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { error = readableError(e) }
        finally { running = false }
    }
    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val done = results
        when {
            running -> {
                val total = entry.size
                if (total != null && total > 0) LinearProgressIndicator({ read.toFloat() / total }, Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("체크섬 계산 중 · ${formatBytes(read)}${total?.let { " / ${formatBytes(it)}" }.orEmpty()}", style = MaterialTheme.typography.bodySmall)
                TextButton(shapes = capsuleButtonShapes(), onClick = { running = false }) { Text("중지") }
            }
            done == null -> OutlinedButton(shapes = capsuleButtonShapes(), onClick = { read = 0; running = true }, modifier = Modifier.testTag("compute-checksums")) {
                Text(if (isDeviceSource(entry.location.sourceId)) "체크섬 계산" else "체크섬 계산 (파일 전체를 내려받습니다)")
            }
            else -> {
                // The copy button turns into a check for a moment; a dialog on top of this one would be too much.
                var copied by remember { mutableStateOf<ChecksumKind?>(null) }
                LaunchedEffect(copied) { if (copied != null) { kotlinx.coroutines.delay(1500); copied = null } }
                ChecksumKind.entries.forEach { kind ->
                    val value = done.getValue(kind)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(kind.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(value, style = MaterialTheme.typography.bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace), modifier = Modifier.testTag("checksum-${kind.name}"))
                        }
                        IconButton({ model.copyText(kind.label, value); copied = kind }) {
                            Icon(if (copied == kind) Symbols.Check else Symbols.ContentCopy, if (copied == kind) "${kind.label} 복사됨" else "${kind.label} 복사",
                                tint = if (copied == kind) MaterialTheme.colorScheme.primary else LocalContentColor.current)
                        }
                    }
                }
                OutlinedTextField(expected, { expected = it }, Modifier.fillMaxWidth().testTag("checksum-compare"), label = { Text("비교할 값 붙여넣기") }, singleLine = true)
                if (expected.isNotBlank()) {
                    val match = Checksums.match(done, expected)
                    Text(match?.let { "${it.label} 값과 일치합니다." } ?: "어떤 값과도 일치하지 않습니다.", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("checksum-result"),
                        color = if (match != null) com.quickfiles.app.ui.theme.LocalThemeExtras.current.success else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        error?.let { Text("체크섬을 계산하지 못했습니다. $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

/** File actions that only ask for confirmation, with no name to type. */
private val CONFIRM_ONLY = setOf("휴지통으로 이동", "파일 정보", "잠금 보관함으로 이동", "보관함에서 영구 삭제")

/** The part of a suggested name worth retyping: the name without its extension, or all of it for folders and dotfiles. */
internal fun nameSelection(name: String, folder: Boolean): TextRange {
    val dot = name.lastIndexOf('.')
    return if (folder || dot <= 0) TextRange(0, name.length) else TextRange(0, dot)
}

@Composable
internal fun FileActions(state: ExplorerState, model: ExplorerViewModel, command: String? = null, onConsumed: () -> Unit = {}) {
    var action by rememberSaveable { mutableStateOf<String?>(null) }
    var name by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    LaunchedEffect(command) { if (command != null) {
        action = command
        val target = model.selection().singleOrNull()
        val suggested = when (command) { "이름 변경" -> target?.name.orEmpty(); "ZIP 만들기" -> "Archive.zip"; "새 파일" -> "새 텍스트.txt"; else -> "" }
        name = TextFieldValue(suggested, nameSelection(suggested, command == "이름 변경" && target?.isDirectory == true))
        onConsumed()
    } }
    if (action == "일괄 이름 변경") { BatchRenameDialog(model) { action = null }; return }
    action?.let { title ->
        val selection = remember(state.selected, state.entries, state.searchResults) { model.selection() }
        val naming = title !in CONFIRM_ONLY
        val renaming = selection.singleOrNull()?.takeIf { title == "이름 변경" }
        val finalName = if (title == "ZIP 만들기" && !name.text.endsWith(".zip", true)) "${name.text}.zip" else name.text
        val taken = remember(state.entries) { state.entries.map { it.name } }
        val problem = if (naming) fileNameProblem(finalName, taken, renaming?.name) else null
        // An empty field just opened is not an error yet; say so only after typing.
        var touched by remember(title) { mutableStateOf(false) }
        val ready = !naming || (problem == null && finalName != renaming?.name)
        fun confirm() {
            if (!ready) { touched = true; return }
            when (title) {
                "휴지통으로 이동" -> model.enqueue("TRASH")
                "잠금 보관함으로 이동" -> model.moveToVault(selection)
                "보관함에서 영구 삭제" -> model.deleteFromVault(selection)
                "새 파일" -> model.newFile(finalName)
                "새 폴더" -> model.enqueue("MKDIR", emptyList(), state.location!!.child(finalName))
                "이름 변경" -> model.enqueue("RENAME", extra = JSONObject().put("name", finalName))
                "ZIP 만들기" -> model.enqueue("ZIP", destination = state.location!!.child(finalName))
            }
            action = null
        }
        val focus = remember { FocusRequester() }
        if (naming) LaunchedEffect(title) { focus.requestFocus() }
        AlertDialog(onDismissRequest = { action = null }, title = { Text(title) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                when (title) {
                    "휴지통으로 이동" -> Text("${selection.size}개 항목을 휴지통에 보관합니다. 복원할 수 있으며, 보관할 수 없으면 삭제하지 않습니다.")
                    "잠금 보관함으로 이동" -> Text("${selection.size}개 파일을 암호화해 잠금 보관함에 넣고 원본은 지웁니다. 지문이나 화면 잠금으로만 열 수 있습니다. 휴대폰 화면 잠금을 없애거나 앱을 삭제하면 보관함 파일은 되살릴 수 없습니다.")
                    "보관함에서 영구 삭제" -> Text("${selection.size}개 파일을 보관함에서 영구 삭제합니다. 휴지통을 거치지 않으며 되돌릴 수 없습니다.")
                    "파일 정보" -> selection.singleOrNull()?.let { FileInfo(it, model) }
                    else -> {
                        val shown = problem?.takeIf { touched || name.text.isNotEmpty() }
                        OutlinedTextField(name, { name = it; touched = true }, label = { Text("이름") }, singleLine = true, isError = shown != null,
                            supportingText = { Text(shown ?: if (title == "ZIP 만들기" && !name.text.endsWith(".zip", true) && name.text.isNotBlank()) "‘$finalName’으로 만듭니다." else "") },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { confirm() }),
                            modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("name-field"))
                    }
                }
            }
        }, confirmButton = {
            val alarming = title == "휴지통으로 이동" || title == "보관함에서 영구 삭제"
            TextButton(shapes = capsuleButtonShapes(), onClick = ::confirm, enabled = ready,
                colors = if (alarming) ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error) else ButtonDefaults.textButtonColors(),
                modifier = Modifier.testTag("name-confirm")) {
                Text(when (title) { "파일 정보" -> "닫기"; "휴지통으로 이동" -> "휴지통으로 이동"; "잠금 보관함으로 이동" -> "옮기기"; "보관함에서 영구 삭제" -> "영구 삭제"; "이름 변경" -> "바꾸기"; else -> "만들기" })
            }
        }, dismissButton = { if (title != "파일 정보") TextButton(shapes = capsuleButtonShapes(), onClick = { action = null }) { Text("취소") } })
    }
}


/** Each phone folder mirrored to a server: on/off, a pass now, and removal. */
@Composable
private fun BackupSettings(model: ExplorerViewModel) {
    val rules by model.backups.collectAsStateWithLifecycle()
    // Room makes a new Flow per call; remembering it keeps a recomposition from restarting the query.
    val tasks by remember(model) { model.graph.dao.tasks() }.collectAsStateWithLifecycle(emptyList())
    var deleting by remember { mutableStateOf<com.quickfiles.app.operations.BackupRule?>(null) }
    GroupCard(Modifier.testTag("backup-settings")) {
        if (rules.isEmpty()) Text("휴대폰 폴더를 연 뒤 더보기 메뉴의 ‘이 폴더 자동 백업’으로 서버 폴더를 고르면, 새 파일을 와이파이에서 ${com.quickfiles.app.operations.BackupScheduler.INTERVAL_HOURS}시간마다 올립니다. 서버나 휴대폰의 파일은 지우지 않습니다.",
            Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        rules.forEachIndexed { index, rule ->
            if (index > 0) GroupDivider()
            val last = rule.lastTask?.let { id -> tasks.firstOrNull { it.id == id } }
            Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).toggleable(rule.enabled, role = Role.Switch, onValueChange = { model.setBackupEnabled(rule, it) }),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("${model.sourceName(rule.source.sourceId)} / ${rule.source.path}", style = MaterialTheme.typography.bodyLarge)
                        Text("→ ${model.sourceName(rule.destination.sourceId)} / ${rule.destination.path.ifEmpty { "(최상위)" }}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(rule.enabled, null, modifier = Modifier.semantics { contentDescription = "${rule.source.path} 자동 백업" })
                }
                Text(when {
                    last?.state == "PAUSED" -> "백업 일시정지 · ${last.message}"
                    last != null && last.state in com.quickfiles.app.operations.BackupRules.ACTIVE -> "백업 중 · ${last.message}"
                    last != null -> "마지막 백업 ${UiDateFormats.formatShortDateTime(last.updated)} · ${last.message}"
                    else -> "아직 백업하지 않았습니다."
                }, style = MaterialTheme.typography.bodySmall, color = if (last?.state == "FAILED") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton("지금 백업", { model.backupNow(rule) }, enabled = last?.state == "PAUSED" || last?.state !in com.quickfiles.app.operations.BackupRules.ACTIVE)
                    PillButton("삭제", { deleting = rule })
                }
            }
        }
    }
    deleting?.let { rule ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("자동 백업 삭제") },
            text = { Text("‘${rule.source.path}’의 자동 백업 규칙을 삭제합니다. 이미 서버에 올린 파일과 휴대폰 파일은 그대로 남습니다.") },
            confirmButton = {
                TextButton(shapes = capsuleButtonShapes(), colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = { model.removeBackup(rule); deleting = null }) { Text("삭제") }
            },
            dismissButton = { TextButton(shapes = capsuleButtonShapes(), onClick = { deleting = null }) { Text("취소") } })
    }
}
