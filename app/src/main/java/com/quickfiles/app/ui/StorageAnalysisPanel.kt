package com.quickfiles.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.quickfiles.app.storage.*

/** Where a folder's space goes: by subfolder, by kind, the largest files, and duplicate copies that can be reclaimed. */
@Composable
internal fun ColumnScope.StorageAnalysisPanel(model: ExplorerViewModel, close: (after: () -> Unit) -> Unit) {
    val analysis by model.analysis.collectAsStateWithLifecycle()
    val current = analysis
    var confirm by remember { mutableStateOf<List<DuplicateGroup>?>(null) }
    if (current == null) {
        StateMessage(StateKind.EMPTY, "폴더를 연 뒤 더보기 메뉴에서 ‘저장공간 분석’을 눌러 주세요.")
        return
    }
    Text("${model.sourceName(current.root.sourceId)} / ${current.root.path}", maxLines = 2, overflow = TextOverflow.Ellipsis,
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (current.running) PillButton("중지", { model.cancelAnalysis() }, Modifier.testTag("analysis-cancel"))
        else PillButton("다시 분석", { model.analyze(current.root) }, Modifier.testTag("analysis-rescan"))
        current.report?.duplicates?.takeIf { it.isNotEmpty() }?.let { groups ->
            PillButton("중복 ${groups.sumOf { it.files.size - 1 }}개 정리", { confirm = groups }, primary = true, modifier = Modifier.testTag("analysis-clean-duplicates"))
        }
    }
    if (current.running) {
        LinearProgressIndicator(Modifier.fillMaxWidth(), strokeCap = StrokeCap.Round)
        Text(if (current.progress.hashing) "같은 크기의 파일 ${current.progress.files}개 내용을 비교하는 중 · ${formatBytes(current.progress.bytes)}"
            else "파일 ${current.progress.files}개 · ${formatBytes(current.progress.bytes)} 확인 중", Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
    }
    current.error?.let { ErrorPanel(it) }
    val report = current.report ?: return
    LazyColumn(Modifier.weight(1f).testTag("analysis-report"), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item(key = "summary", contentType = "summary") {
            GroupCard {
                Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(formatBytes(report.totalBytes), style = MaterialTheme.typography.headlineSmall)
                    Text("파일 ${report.files}개 · 폴더 ${report.folders}개" + if (report.unreadableFolders > 0) " · 읽지 못한 폴더 ${report.unreadableFolders}개" else "",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    report.kinds.filterValues { it > 0 }.forEach { (kind, bytes) -> UsageBar(kind.label, bytes, report.totalBytes) }
                    if (report.duplicates.isNotEmpty()) Text("중복 파일을 정리하면 ${formatBytes(report.reclaimable)}를 확보할 수 있습니다.", color = MaterialTheme.colorScheme.primary)
                    else if (report.duplicatesSkipped) Text(
                        if (!isLocalSource(current.root.sourceId)) "원격 저장소나 읽기 전용·보관함에서는 중복 확인을 하지 않습니다."
                        else "읽기 전용 저장소에서는 중복 정리를 지원하지 않습니다.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        section("폴더별 용량", report.children.isEmpty()) {
            item(key = "children-group", contentType = "group") {
                GroupCard {
                    report.children.forEachIndexed { index, child ->
                        if (index > 0) GroupDivider()
                        ReportRow(child.entry.name, if (child.entry.isDirectory) "파일 ${child.files}개" else "파일", child.bytes, report.totalBytes) {
                            close { if (child.entry.isDirectory) model.navigate(child.entry.location) else model.open(child.entry) }
                        }
                    }
                }
            }
        }
        section("큰 파일", report.largest.isEmpty()) {
            item(key = "largest-group", contentType = "group") {
                GroupCard {
                    report.largest.forEachIndexed { index, file ->
                        if (index > 0) GroupDivider()
                        ReportRow(file.name, file.location.parent()?.path?.ifEmpty { model.sourceName(file.location.sourceId) }.orEmpty(), file.size ?: 0, report.totalBytes) {
                            close { model.open(file) }
                        }
                    }
                }
            }
        }
        if (report.duplicates.isNotEmpty()) section("중복 파일", false) {
            items(report.duplicates, key = { "dup:" + it.digest }, contentType = { "duplicate" }) { group ->
                GroupCard {
                    Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("${group.files.size}개 · 각 ${formatBytes(group.size)}", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                            PillButton("첫 파일만 남기기", { confirm = listOf(group) })
                        }
                        group.files.forEachIndexed { index, file ->
                            if (index > 0) GroupDivider()
                            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { close { model.open(file) } }.padding(vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
                                Text((if (index == 0) "남김 · " else "") + "${model.sourceName(file.location.sourceId)} / ${file.location.path}", maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall, color = if (index == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
    confirm?.let { groups ->
        val count = groups.sumOf { it.files.size - 1 }
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("중복 ${count}개 정리") },
            text = { Text("각 묶음에서 경로 순으로 첫 파일만 남기고 나머지 ${count}개(${formatBytes(groups.sumOf { it.reclaimable })})를 휴지통으로 옮깁니다. 휴지통에서 복원할 수 있습니다.") },
            confirmButton = {
                TextButton(shapes = capsuleButtonShapes(), colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = { model.trashDuplicates(groups); confirm = null }, modifier = Modifier.testTag("confirm-clean-duplicates")) { Text("휴지통으로 이동") }
            },
            dismissButton = { TextButton(shapes = capsuleButtonShapes(), onClick = { confirm = null }) { Text("취소") } })
    }
}

private fun LazyListScope.section(title: String, empty: Boolean, content: LazyListScope.() -> Unit) {
    item(key = "title:$title", contentType = "header") {
        Text(title, Modifier.padding(start = 4.dp, top = 12.dp, bottom = 2.dp).semantics { heading() },
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (empty) item(key = "empty:$title", contentType = "empty") { Text("항목이 없습니다.", Modifier.padding(4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) } else content()
}

@Composable
private fun UsageBar(label: String, bytes: Long, total: Long) {
    Column {
        Row { Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium); Text(formatBytes(bytes), style = MaterialTheme.typography.bodyMedium) }
        LinearProgressIndicator({ if (total > 0) (bytes.toFloat() / total).coerceIn(0f, 1f) else 0f }, Modifier.fillMaxWidth().padding(top = 4.dp), strokeCap = StrokeCap.Round)
    }
}

@Composable
private fun ReportRow(title: String, detail: String, bytes: Long, total: Long, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(onClick = onClick).padding(vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                if (detail.isNotEmpty()) Text(detail, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(formatBytes(bytes), style = MaterialTheme.typography.bodyMedium)
        }
        LinearProgressIndicator({ if (total > 0) (bytes.toFloat() / total).coerceIn(0f, 1f) else 0f }, Modifier.fillMaxWidth().padding(top = 6.dp), strokeCap = StrokeCap.Round)
    }
}
