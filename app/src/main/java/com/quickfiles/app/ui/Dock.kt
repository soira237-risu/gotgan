package com.quickfiles.app.ui

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.quickfiles.app.playback.PlaybackConnection
import com.quickfiles.app.playback.PlaybackState
import com.quickfiles.app.playback.clockText
import com.quickfiles.app.ui.icons.Symbols
import com.quickfiles.app.ui.theme.LocalGlass
import com.quickfiles.app.ui.theme.backdropBlur
import com.quickfiles.app.ui.theme.glass
import kotlinx.coroutines.delay

/** Names for the two remembered locations; A/B labels are never shown. */
internal data class DockModel(val current: String, val other: String, val atHome: Boolean, val canSearch: Boolean)

internal class DockActions(val home: () -> Unit, val switchPanel: () -> Unit, val swap: () -> Unit, val tasks: () -> Unit,
    val search: () -> Unit, val player: () -> Unit, val toggle: () -> Unit, val stop: () -> Unit)

/** Floating glass dock with a separate circular search button. [compact] hides labels while content scrolls. */
@Composable
internal fun ExpandedDock(dock: DockModel, actions: DockActions, running: Int, progress: Float?, compact: Boolean,
    menu: @Composable (dismiss: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val glass = LocalGlass.current
    // Scrolling eases the dock between its full and slim heights instead of stepping.
    val height by animateDpAsState(if (compact) 54.dp else 64.dp, MaterialMotion.spatial(), label = "dock-height")
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    // On a phone-width dock the labels would leave the location names a few letters, so the buttons go icon-only there.
    val iconOnly = compact || maxWidth - (if (dock.canSearch) height + 10.dp else 0.dp) < 340.dp
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
        Row(Modifier.weight(1f).height(height).glass(glass, behind = Modifier.backdropBlur()).padding(horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            DockButton(if (dock.atHome) Symbols.HardDriveFilled else Symbols.HardDrive, "저장소", actions.home, iconOnly, dock.atHome, Modifier.testTag("storage-home-button"))
            LocationSwitch(dock, actions, compact, Modifier.weight(1f))
            DockButton(Symbols.SwapVert, "작업", actions.tasks, iconOnly, false,
                description = if (running > 0) "작업 진행 중 ${running}개" else "작업",
                ring = if (running > 0) progress ?: 0f else null)
            Box {
                DockButton(Symbols.MoreHoriz, "더보기", { open = true }, iconOnly, false, Modifier.testTag("explorer-menu"))
                StandardDropdownMenu(open, { open = false }) { menu { open = false } }
            }
        }
        if (dock.canSearch) GlassIconButton(Symbols.Search, "검색", actions.search, size = height, iconSize = 26.dp)
    }
    }
}

@Composable
private fun DockButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit, iconOnly: Boolean, selected: Boolean,
    modifier: Modifier = Modifier, description: String = label, ring: Float? = null) {
    // One button that grows or folds its label, instead of swapping between two layouts when the dock slims down.
    val showLabel = !iconOnly && LocalDensity.current.fontScale < 1.5f
    val color = if (selected) MaterialTheme.colorScheme.primary else LocalContentColor.current
    val iconSize by animateDpAsState(if (ring != null) 18.dp else if (showLabel) 24.dp else 22.dp, MaterialMotion.spatialFast(), label = "dock-icon")
    Column(modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).clip(CircleShape)
        .then(if (selected) Modifier.background(LocalGlass.current.pill, CircleShape) else Modifier)
        .clickable(role = Role.Button, onClick = onClick)
        .semantics { this.selected = selected; if (!showLabel || description != label) contentDescription = description }
        .padding(horizontal = 6.dp, vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Box(contentAlignment = Alignment.Center) {
            if (ring != null) ProgressRing(ring)
            Icon(icon, null, Modifier.size(iconSize), tint = color)
        }
        AnimatedVisibility(showLabel, enter = fadeIn(MaterialMotion.effects()) + expandVertically(MaterialMotion.spatial()),
            exit = fadeOut(MaterialMotion.screenExit(100)) + shrinkVertically(MaterialMotion.spatial())) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Current (●) and other (○) location names; the body opens the switcher, the ⇄ button swaps directly. */
@Composable
private fun LocationSwitch(dock: DockModel, actions: DockActions, compact: Boolean, modifier: Modifier) {
    // The capsule and its swap button ease with the dock around them rather than stepping inside it.
    val height by animateDpAsState(if (compact) 48.dp else 52.dp, MaterialMotion.spatial(), label = "dock-switch-height")
    val swapVisual by animateDpAsState(if (compact) 38.dp else 40.dp, MaterialMotion.spatialFast(), label = "dock-swap-size")
    Row(modifier.height(height).clip(CircleShape).background(LocalGlass.current.pill, CircleShape)
        .clickable(role = Role.Button, onClickLabel = "폴더 전환 열기", onClick = actions.switchPanel)
        .semantics { contentDescription = "폴더 전환"; stateDescription = "현재 ${dock.current}, 다른 위치 ${dock.other}" }
        .testTag("folder-switch")
        .padding(start = 12.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).background(MaterialTheme.colorScheme.primary, CircleShape)); Spacer(Modifier.width(5.dp))
                Text(dock.current, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // At large font sizes the second name no longer fits the capsule, so only the current one stays.
            AnimatedVisibility(!compact && LocalDensity.current.fontScale < 1.5f,
                enter = fadeIn(MaterialMotion.effects()) + expandVertically(MaterialMotion.spatial()),
                exit = fadeOut(MaterialMotion.screenExit(100)) + shrinkVertically(MaterialMotion.spatial())) { Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).background(MaterialTheme.colorScheme.outline, CircleShape).padding(1.dp).background(LocalGlass.current.pill, CircleShape)); Spacer(Modifier.width(5.dp))
                Text(dock.other, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } }
        }
        Box(Modifier.size(48.dp).clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = "다른 위치로 전환", onClick = actions.swap)
            .semantics { contentDescription = "다른 위치로 전환: ${dock.other}" }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(swapVisual).background(MaterialTheme.colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                Icon(Symbols.SwapHoriz, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
    }
}

/** Playback capsule shown above the expanded dock. */
@Composable
internal fun MiniPlayer(player: PlaybackState, playback: PlaybackConnection, actions: DockActions, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp).glass(LocalGlass.current, behind = Modifier.backdropBlur()).padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        PlayerBody(player, playback, actions, Modifier.weight(1f))
        PlayToggle(player.playWhenReady, actions.toggle)
        ToolIcon(Symbols.Close, "재생 정지", actions.stop)
    }
}

/**
 * Accent play/pause button: a circle while paused, a rounded square while playing, tighter while pressed (Expressive).
 * The 48 dp touch target stays round and still; only the 42 dp accent shape inside changes.
 */
@Composable
private fun PlayToggle(playing: Boolean, onToggle: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val shape = rememberMorphShape(interaction, 42.dp, checked = playing)
    Box(Modifier.size(48.dp).clip(CircleShape)
        .clickable(interaction, ripple(), role = Role.Button, onClick = onToggle)
        .semantics { contentDescription = if (playing) "일시정지" else "재생" }, contentAlignment = Alignment.Center) {
        Box(Modifier.size(42.dp).background(MaterialTheme.colorScheme.primary, shape), contentAlignment = Alignment.Center) {
            Icon(if (playing) Symbols.PauseFilled else Symbols.PlayArrowFilled, null, tint = MaterialTheme.colorScheme.onPrimary)
        }
    }
}

@Composable
private fun PlayerBody(player: PlaybackState, playback: PlaybackConnection, actions: DockActions, modifier: Modifier) {
    val detail by playback.details.collectAsStateWithLifecycle()
    val artwork by playback.artwork.collectAsStateWithLifecycle()
    val artBitmap = remember(artwork) {
        artwork?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }.getOrNull() }
    }
    var position by remember(detail.mediaId) { mutableLongStateOf(playback.position()) }
    LaunchedEffect(detail.mediaId, player.playing) {
        position = playback.position()
        while (player.playing) { delay(1000); position = playback.position() }
    }
    val status = player.error ?: run {
        val stateWord = if (player.playWhenReady) "재생 중" else "일시정지"
        if (detail.duration > 0) "${clockText(position.coerceAtMost(detail.duration))} / ${clockText(detail.duration)}"
        else stateWord
    }
    Row(modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(onClickLabel = if (player.video) "재생 화면 열기" else "빠른 재생 제어 열기", onClick = actions.player).testTag("mini-player-open"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val video = LocalMiniVideo.current
        if (player.video) Box(Modifier.size(width = 64.dp, height = 40.dp).clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
            // The icon shows until the picture arrives, and stays when the film cannot be drawn here.
            Icon(Symbols.Movie, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            video?.invoke(Modifier.matchParentSize())
        } else Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape), contentAlignment = Alignment.Center) {
            if (artBitmap != null) Image(artBitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(Symbols.MusicNote, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(Modifier.weight(1f)) {
            Text(player.title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (LocalDensity.current.fontScale < 1.5f || player.error != null) {
                Text(status, style = MaterialTheme.typography.labelSmall,
                    color = if (player.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Collapsed while scrolling: swap button, the playing item, and search on one 54dp line. */
@Composable
internal fun CompactDock(dock: DockModel, actions: DockActions, player: PlaybackState, playback: PlaybackConnection) {
    val glass = LocalGlass.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        GlassIconButton(Symbols.SwapHoriz, "다른 위치로 전환: ${dock.other}", actions.swap, size = 54.dp, iconSize = 24.dp)
        Row(Modifier.weight(1f).heightIn(min = 54.dp).glass(glass, behind = Modifier.backdropBlur()).padding(start = 7.dp, end = 3.dp, top = 3.dp, bottom = 3.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PlayerBody(player, playback, actions, Modifier.weight(1f))
            PlayToggle(player.playWhenReady, actions.toggle)
        }
        if (dock.canSearch) GlassIconButton(Symbols.Search, "검색", actions.search, size = 54.dp, iconSize = 24.dp)
    }
}
