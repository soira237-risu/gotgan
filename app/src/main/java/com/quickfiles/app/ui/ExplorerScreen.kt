package com.quickfiles.app.ui

import com.quickfiles.app.ui.icons.Symbols
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.quickfiles.app.storage.*
import kotlinx.coroutines.flow.distinctUntilChanged
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import coil3.compose.AsyncImage
import com.quickfiles.app.data.decodeLocation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ErrorPanel(message: String) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Symbols.Error, "오류", tint = MaterialTheme.colorScheme.onErrorContainer)
            Text(message, color = MaterialTheme.colorScheme.onErrorContainer)
        }
    }
}

@Composable
internal fun ConnectionDialog(edit: ConnectionEditor, model: ExplorerViewModel) {
    var showPassword by remember(edit.token) { mutableStateOf(false) }
    Dialog(onDismissRequest = { model.closeEditor() }) {
        Surface(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth().heightIn(max = 720.dp)) {
            Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (edit.existing == null) "서버 연결 추가" else "서버 연결 수정", style = MaterialTheme.typography.titleLarge)
                Text("WebDAV(https://), Windows·NAS 공유(smb://서버/공유), SFTP(sftp://)를 지원합니다. SFTP는 처음 연결할 때 서버 키 지문을 확인받고, 그 뒤로 키가 바뀌면 연결하지 않습니다.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(edit.name, { model.updateEditor(edit.copy(name = it)) }, label = { Text("연결 이름") }, singleLine = true, enabled = !edit.busy, modifier = Modifier.fillMaxWidth().testTag("connection-name"))
                OutlinedTextField(edit.url, { model.updateEditor(edit.copy(url = it)) }, label = { Text("서버 주소") }, placeholder = { Text("https://nas.example.com:5006/ · smb://nas.local/공유 · sftp://host/") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), enabled = !edit.busy, modifier = Modifier.fillMaxWidth().testTag("connection-url"))
                OutlinedTextField(edit.username, { model.updateEditor(edit.copy(username = it)) }, label = { Text("사용자 이름") }, supportingText = { if (Protocol.of(edit.url) == Protocol.SMB) Text("도메인 계정은 도메인\\사용자 형식으로 입력합니다.") }, singleLine = true, enabled = !edit.busy, modifier = Modifier.fillMaxWidth().testTag("connection-user"))
                OutlinedTextField(edit.password, { model.updateEditor(edit.copy(password = it)) }, label = { Text("비밀번호") }, supportingText = { if (edit.existing != null) Text("비워두면 기존 비밀번호를 유지합니다.") }, singleLine = true,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton({ showPassword = !showPassword }, enabled = !edit.busy) {
                            Icon(Symbols.Visibility, if (showPassword) "비밀번호 숨기기" else "비밀번호 표시",
                                tint = if (showPassword) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), enabled = !edit.busy, modifier = Modifier.fillMaxWidth().testTag("connection-password"))
                if (edit.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                edit.result?.let { message ->
                    val ok = message.startsWith("연결 성공")
                    Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("connection-result"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (ok) com.quickfiles.app.ui.theme.LocalThemeExtras.current.success else MaterialTheme.colorScheme.error)
                }
                if (edit.hostKey != null) PillButton("지문이 같습니다. 이 서버 키 신뢰", { model.trustHostKey() }, Modifier.fillMaxWidth().testTag("connection-trust-key"), enabled = !edit.busy, primary = true)
                PillButton("연결 확인", { model.checkOrSaveConnection(false) }, Modifier.fillMaxWidth().testTag("connection-test"), enabled = !edit.busy)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(shapes = capsuleButtonShapes(), onClick = { model.closeEditor() }) { Text(if (edit.busy) "취소" else "닫기") }
                    PillButton("저장", { model.checkOrSaveConnection(true) }, Modifier.testTag("connection-save"), enabled = !edit.busy, primary = true)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PreviewScreen(preview: PreviewState, model: ExplorerViewModel, backEnabled: Boolean = true) {
    if (preview.entry.isImage) {
        ImagePreviewTransition(preview, model, backEnabled)
        return
    }
    Scaffold(modifier = Modifier.fillMaxSize().testTag("preview"),
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
        topBar = {
        TopAppBar(
            windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            title = { Text(preview.entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium) },
            navigationIcon = {
                GlassIconButton(Symbols.ArrowBackIosNew, "닫기", { model.closePreview() }, Modifier.padding(start = 8.dp).testTag("close-preview"), iconSize = 18.dp)
            }, actions = {
                ToolIcon(Symbols.Share, "공유", { model.shareEntry(preview.entry) }, modifier = Modifier.testTag("viewer-share"))
                ToolIcon(Symbols.OpenInNew, "다른 앱으로 열기", { model.openWith(preview.entry) }, modifier = Modifier.testTag("viewer-open-with"))
                ViewerTrashAction(preview, model)
            }, colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background))
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            when {
                preview.loading -> Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(if (preview.read == 0L) "파일을 읽고 있습니다…" else "${formatBytes(preview.read)}${preview.total?.let { " / ${formatBytes(it)}" }.orEmpty()}")
                    TextButton(shapes = capsuleButtonShapes(), onClick = { model.closePreview() }) { Text("취소") }
                }
                preview.error != null -> Column(Modifier.padding(20.dp)) {
                    ErrorPanel(preview.error)
                    if (preview.entry.isImage || preview.entry.isText) Button(shapes = capsuleButtonShapes(), onClick = { model.open(preview.entry) }) { Text("다시 시도") }
                    if (preview.unsupported) Button(shapes = capsuleButtonShapes(), onClick = { model.openWith(preview.entry) }, modifier = Modifier.testTag("unsupported-open-with")) { Text("다른 앱으로 열기") }
                }
                preview.document != null -> TextDocumentView(preview, model)
                preview.pdf != null -> PdfDocumentView(preview, model)
                preview.archive != null -> ArchiveDocumentView(preview, model)
            }
        }
    }
}

internal fun formatBytes(value: Long): String = when {
    value >= 1024 * 1024 * MIB -> String.format(Locale.getDefault(), "%.1f TiB", value.toDouble() / (1024 * 1024 * MIB))
    value >= 1024 * MIB -> String.format(Locale.getDefault(), "%.1f GiB", value.toDouble() / (1024 * MIB))
    value >= MIB -> String.format(Locale.getDefault(), "%.1f MiB", value.toDouble() / MIB)
    value >= 1024 -> String.format(Locale.getDefault(), "%.1f KiB", value / 1024.0)
    else -> "$value B"
}
