package com.quickfiles.app.playback

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import androidx.compose.ui.text.input.KeyboardType
import com.quickfiles.app.ui.icons.Symbols
import kotlinx.coroutines.launch

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerOptionsDialog(connection: PlaybackConnection, title: String, navigate: (String) -> Unit, close: () -> Unit, onStop: () -> Unit) {
    val state by connection.state.collectAsStateWithLifecycle()
    val detail by connection.details.collectAsStateWithLifecycle()
    val session by connection.sessionState.collectAsStateWithLifecycle()
    val fill by connection.options.fill.collectAsStateWithLifecycle()
    val player = connection.controller
    val scope = rememberCoroutineScope()
    val contentScroll = rememberScrollState()
    var cp949 by remember(detail.mediaId) { mutableStateOf(connection.options.choices[detail.mediaId]?.cp949 ?: false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val isSubmenu = title != "재생 옵션"
    LaunchedEffect(title) { contentScroll.scrollTo(0) }
    ModalBottomSheet(onDismissRequest = close, // Hidden or fully open, never half way (as skipPartiallyExpanded did).
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
        BackHandler(enabled = isSubmenu) { navigate("재생 옵션") }
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).weight(1f, fill = false)) {
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (isSubmenu) {
                    IconButton({ navigate("재생 옵션") }, Modifier.size(48.dp).semantics { contentDescription = "재생 옵션으로 돌아가기" }) {
                        Icon(Symbols.ArrowBackIosNew, null, Modifier.size(18.dp))
                    }
                }
                Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                IconButton(close, Modifier.size(48.dp).semantics { contentDescription = "닫기" }) {
                    Icon(Symbols.Close, null, Modifier.size(22.dp))
                }
            }
            // The queue and the subtitles can be a whole folder of files, so only the rows on screen are composed.
            if (title == "재생 목록") {
                if (detail.queue.isEmpty()) Text("재생 목록이 비어 있습니다.", Modifier.padding(top = 12.dp, bottom = 20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                // Opens around the file that is playing, with a couple of earlier ones above it.
                else LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).testTag("player-queue-list"),
                    state = rememberLazyListState(initialFirstVisibleItemIndex = (detail.currentIndex - 2).coerceIn(0, detail.queue.lastIndex)),
                    contentPadding = PaddingValues(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    itemsIndexed(detail.queue) { index, entry ->
                        val current = index == detail.currentIndex
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(MaterialTheme.shapes.medium)
                                .then(if (current) Modifier.background(MaterialTheme.colorScheme.primaryContainer) else Modifier)
                                .clickable(role = Role.Button) { connection.playAt(index); close() }
                                .semantics { selected = current }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("${index + 1}", style = MaterialTheme.typography.labelMedium,
                                color = if (current) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(entry.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                                color = if (current) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
                            if (current) Icon(Symbols.GraphicEq, "현재 재생 중", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                        }
                    }
                }
            } else if (title == "자막") {
                val type = C.TRACK_TYPE_TEXT
                val choice = connection.options.choices[detail.mediaId]
                val entries = connection.options.subtitles[detail.mediaId].orEmpty()
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), contentPadding = PaddingValues(bottom = 20.dp)) {
                    item(key = "subtitle-off") { OptionChoice("자막 끄기", choice?.textDisabled == true) { connection.selectTrack(type, null) } }
                    detail.tracks.groups.forEachIndexed { groupIndex, group -> if (group.type == type) {
                        (0 until group.length).forEach { trackIndex ->
                            val supported = group.isTrackSupported(trackIndex)
                            item(key = "track-$groupIndex-$trackIndex") {
                                OptionChoice(trackLabel(group.getTrackFormat(trackIndex), trackIndex) + if (supported) "" else " · 지원하지 않음", group.isTrackSelected(trackIndex), supported) { connection.selectTrack(type, groupIndex, trackIndex) }
                            }
                        }
                    } }
                    item(key = "external-subtitles-header") {
                        Column(Modifier.fillMaxWidth()) {
                            Text("같은 폴더의 외부 자막", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(cp949, enabled = !loading, role = Role.Checkbox, onValueChange = { cp949 = it }),
                                verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(cp949, null, enabled = !loading); Text("CP949로 읽기", Modifier.padding(start = 8.dp))
                            }
                        }
                    }
                    if (entries.isEmpty()) item(key = "external-subtitles-empty") {
                        Text("SRT·VTT 자막 파일이 없습니다.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(entries, key = { it.id }) { entry ->
                        TextButton(enabled = !loading, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                            scope.launch { loading = true; error = null
                                try { connection.attachSubtitle(entry, cp949) }
                                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                catch (e: Exception) { error = e.message ?: "자막을 읽지 못했습니다." }
                                finally { loading = false }
                            }
                        }) { Text(entry.name) }
                    }
                    if (loading) item(key = "external-subtitles-loading") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    error?.let { message -> item(key = "external-subtitles-error") { Text(message, color = MaterialTheme.colorScheme.error) } }
                }
            } else Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(contentScroll).padding(bottom = 20.dp)) {
            if (title == "재생 옵션") {
                Text("재생 속도", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
                    (2..8).forEach { step -> val speed = step / 4f
                        FilterChip(detail.speed == speed, { player?.setPlaybackSpeed(speed) }, label = { Text("${speed}×") }, shape = CircleShape, modifier = Modifier.padding(end = 6.dp).testTag("speed-$speed"))
                    }
                }
                if (state.video) {
                    OptionChoice("화면 맞춤", !fill) { connection.options.fill.value = false }
                    OptionChoice("화면 채움", fill) { connection.options.fill.value = true }
                }
                listOf("반복 없음", "한 파일 반복", "전체 반복").forEachIndexed { index, label -> OptionChoice(label, detail.repeat == index) { player?.repeatMode = index } }
                if (detail.queue.size > 1) {
                    OptionAction("재생 목록 (${detail.currentIndex + 1}/${detail.queue.size})", Symbols.ViewList, "player-queue-entry") { navigate("재생 목록") }
                }
                if (state.video) OptionAction("자막", Symbols.Article) { navigate("자막") }
                OptionAction("오디오", Symbols.Headphones) { navigate("오디오") }
                OptionAction("취침 타이머", Symbols.Bedtime, "player-sleep-timer-entry") { navigate("취침 타이머") }
                OptionAction(if (detail.muted) "음소거 해제" else "음소거", Symbols.VolumeOff, "player-mute") { player?.volume = if (detail.muted) 1f else 0f }
                OptionAction("재생 정지", Symbols.Stop, "player-stop", alarming = true, action = onStop)
                Text("화면 좌우 드래그로 시간 이동 · 드래그 중 아래로 내리면 정밀 탐색", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (title == "취침 타이머") {
                SleepTimerMenu(connection, detail, session)
            } else {
                val type = C.TRACK_TYPE_AUDIO
                val choice = connection.options.choices[detail.mediaId]
                OptionChoice("자동 선택", choice?.audio == null) { connection.selectTrack(type, null) }
                detail.tracks.groups.forEachIndexed { groupIndex, group -> if (group.type == type) {
                    (0 until group.length).forEach { trackIndex ->
                        val supported = group.isTrackSupported(trackIndex)
                        OptionChoice(trackLabel(group.getTrackFormat(trackIndex), trackIndex) + if (supported) "" else " · 지원하지 않음", group.isTrackSelected(trackIndex), supported) { connection.selectTrack(type, groupIndex, trackIndex) }
                    }
                } }
            }
            }
        }
    }
}

@Composable
private fun OptionAction(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, tag: String? = null, alarming: Boolean = false, action: () -> Unit) {
    val tint = if (alarming) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MaterialTheme.shapes.medium)
            .clickable(role = Role.Button, onClick = action)
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = tint)
        Text(label, Modifier.weight(1f), color = tint, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun SleepTimerMenu(connection: PlaybackConnection, detail: PlaybackDetails, session: PlaybackSessionState) {
    val scope = rememberCoroutineScope()
    var customMinutes by rememberSaveable(detail.mediaId) { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    val running = timerLabel(session)
    if (running.isNotEmpty()) {
        Text("실행 중: $running", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag("sleep-timer-running"))
        TextButton(enabled = !loading, onClick = {
            scope.launch { loading = true; error = null; try { if (!connection.clearSleepTimer()) error = "타이머를 해제하지 못했습니다." } finally { loading = false } }
        }, modifier = Modifier.testTag("sleep-timer-clear")) { Text("해제") }
    } else {
        Text("재생 중인 파일을 기준으로 자동 종료합니다.", style = MaterialTheme.typography.bodyMedium)
    }
    Text("빠른 설정", Modifier.padding(top = 12.dp))
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        listOf(15, 30, 60).forEach { minutes ->
            OutlinedButton(enabled = !loading, onClick = {
                scope.launch { loading = true; error = null; try { if (!connection.setSleepTimerMinutes(minutes)) error = "타이머를 설정하지 못했습니다." } finally { loading = false } }
            }, modifier = Modifier.padding(end = 8.dp).testTag("sleep-timer-$minutes")) { Text("${minutes}분") }
        }
    }
    val endEnabled = detail.mediaId.isNotBlank() && detail.duration > 0
    OutlinedButton(enabled = endEnabled && !loading, onClick = {
        scope.launch { loading = true; error = null; try { if (!connection.setSleepTimerEndOfItem()) error = "현재 파일 끝 타이머를 설정하지 못했습니다." } finally { loading = false } }
    }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("sleep-timer-end")) { Text("현재 파일 끝") }
    if (!endEnabled) Text("재생 시간이 확인된 파일에서만 사용할 수 있습니다.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(value = customMinutes, onValueChange = { value ->
        customMinutes = value.filter(Char::isDigit).take(3)
        error = null
    }, label = { Text("직접 설정 (1~720분)") }, singleLine = true, enabled = !loading,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth().padding(top = 12.dp).testTag("sleep-timer-custom-input"))
    TextButton(enabled = !loading, onClick = {
        val minutes = customMinutes.toIntOrNull()
        if (minutes == null || minutes !in 1..720) {
            error = "1~720분 사이의 숫자를 입력해 주세요."
        } else {
            scope.launch { loading = true; error = null; try { if (!connection.setSleepTimerMinutes(minutes)) error = "타이머를 설정하지 못했습니다." } finally { loading = false } }
        }
    }, modifier = Modifier.fillMaxWidth().testTag("sleep-timer-custom-submit")) { Text("설정") }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("sleep-timer-error")) }
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
}

@Composable
private fun OptionChoice(label: String, selected: Boolean, enabled: Boolean = true, select: () -> Unit) {
    Surface(onClick = select, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { this.selected = selected }, color = Color.Transparent) {
        Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(selected, null, enabled = enabled); Text(label, Modifier.padding(start = 8.dp), color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}
