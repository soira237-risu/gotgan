package com.quickfiles.app.playback

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.quickfiles.app.ui.rememberMorphShape
import androidx.compose.foundation.layout.*
import com.quickfiles.app.ui.icons.Symbols
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val PlayerIvory = Color(0xFFFAF9F5)

/** Neutral media glass: palette tints never shift the picture's colors. */
internal val PlayerPanel = Color(0xB81C1C1E)

internal object PlayerSymbols {
    val previous get() = Symbols.SkipPreviousFilled
    val next get() = Symbols.SkipNextFilled
    val rotate get() = Symbols.ScreenRotation
    val lock get() = Symbols.Lock
    val pip get() = Symbols.PictureInPictureAlt
    val fill get() = Symbols.ZoomIn
    val fit get() = Symbols.FitScreen
    val audio get() = Symbols.Headphones
    val seekBack get() = Symbols.Replay10
    val seekForward get() = Symbols.Forward10
}

@Composable
internal fun PlayerIconButton(icon: ImageVector, label: String, tag: String, modifier: Modifier = Modifier,
    enabled: Boolean = true, primary: Boolean = false, solidPrimary: Boolean = false, checked: Boolean = false, action: () -> Unit) {
    // Video uses a translucent white glass disc so it never outshines the picture; music uses a crisp white disc (DESIGN.md).
    // The primary button changes shape like the Expressive toggle buttons: a rounded square while [checked] (playing),
    // tighter while pressed.
    val container = when {
        primary && solidPrimary -> Color.White
        primary -> Color.White.copy(alpha = .18f)
        else -> Color.Transparent
    }
    val content = if (primary && solidPrimary) Color(0xFF15110F) else PlayerIvory
    val interaction = remember { MutableInteractionSource() }
    val size = if (primary) 64.dp else 48.dp
    val shape = if (primary) rememberMorphShape(interaction, size, checked) else CircleShape
    FilledIconButton(onClick = action, enabled = enabled,
        modifier = modifier.size(size).testTag(tag).semantics { contentDescription = label }
            .then(if (primary && !solidPrimary) Modifier.border(1.dp, Color.White.copy(alpha = .28f), shape) else Modifier),
        shape = shape, interactionSource = interaction,
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = Color.Transparent, disabledContentColor = Color(0xFF8B8077))) {
        Icon(icon, null, Modifier.size(if (primary) 34.dp else 24.dp))
    }
}

@Composable
internal fun PlayerSeekButton(forward: Boolean, enabled: Boolean, action: () -> Unit) {
    FilledIconButton(onClick = action, enabled = enabled, modifier = Modifier.size(48.dp)
        .testTag(if (forward) "player-seek-forward" else "player-seek-back")
        .semantics { contentDescription = if (forward) "10초 앞으로" else "10초 뒤로" },
        shape = CircleShape,
        colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color.Transparent, contentColor = PlayerIvory,
            disabledContainerColor = Color.Transparent, disabledContentColor = Color(0xFF8B8077))) {
        Icon(if (forward) PlayerSymbols.seekForward else PlayerSymbols.seekBack, null, Modifier.size(30.dp))
    }
}

@Composable
internal fun PlayerSeekHint(preview: SeekPreview, modifier: Modifier = Modifier) {
    val delta = (preview.target - preview.origin) / 1000
    Column(modifier.background(PlayerPanel, RoundedCornerShape(24.dp)).border(1.dp, Color.White.copy(alpha = .14f), RoundedCornerShape(24.dp)).padding(horizontal = 24.dp, vertical = 12.dp)
        .testTag("player-seek-preview"), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("${if (delta < 0) "−" else "+"}${kotlin.math.abs(delta)}초", color = MaterialTheme.colorScheme.primary, fontSize = 28.sp)
        Text(clockText(preview.target), color = PlayerIvory, fontSize = 16.sp, modifier = Modifier.testTag("player-seek-target"))
        Text(if (preview.fine) "정밀 탐색 · 1/5" else "아래로 내리면 정밀 탐색", color = PlayerIvory,
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("player-seek-mode"))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerTimeline(positionProvider: () -> Long, detail: PlaybackDetails, preview: SeekPreview?,
    onStart: () -> Unit, onCommit: (Long) -> Unit, onSeeking: (Boolean) -> Unit) {
    var dragging by remember(detail.mediaId) { mutableStateOf<Float?>(null) }
    val endSeeking by rememberUpdatedState(onSeeking)
    DisposableEffect(detail.mediaId) { onDispose { endSeeking(false) } }
    // Read the 250ms clock inside PlayerTimeline only, so ticking never recomposes PlayerScreen or AudioStage.
    val shown = timelinePosition(preview, dragging, positionProvider())
    val timeline: @Composable (Modifier) -> Unit = { modifier ->
        // Material3 1.5 offers custom thumb/track only on the SliderState form. Like the value form did internally,
        // the state follows the shown position on every composition and drags report through onValueChange.
        val range = 0f..detail.duration.coerceAtLeast(1).toFloat()
        val sliderState = remember(range) { SliderState(trackRange = range) }
        sliderState.value = shown.toFloat().coerceIn(range)
        Slider(state = sliderState, enabled = detail.seekable && preview == null,
            onValueChange = {
                if (dragging == null) onStart()
                dragging = it; onSeeking(true)
            },
            onValueChangeFinished = {
                dragging?.let { onCommit(it.toLong()) }
                dragging = null; onSeeking(false)
            },
            thumb = { Box(Modifier.size(if (dragging != null) 16.dp else 14.dp).background(if (detail.seekable) Color.White else Color.Gray, CircleShape)) },
            track = { slider ->
                Box(Modifier.fillMaxWidth().height(4.dp).background(Color.White.copy(alpha = .22f), CircleShape)) {
                    Box(Modifier.fillMaxWidth((slider.value / detail.duration.coerceAtLeast(1)).coerceIn(0f, 1f))
                        .fillMaxHeight().background(if (detail.seekable) MaterialTheme.colorScheme.primary else Color.Gray, CircleShape))
                }
            },
            modifier = modifier.heightIn(min = 48.dp).testTag("player-timeline").semantics {
                contentDescription = "재생 위치"; stateDescription = "${clockText(shown)} / ${clockText(detail.duration)}"
            })
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Long times and large system fonts get a separate row instead of crushing the slider.
        val stacked = maxWidth < 400.dp && (LocalDensity.current.fontScale > 1.3f || detail.duration >= 3_600_000)
        if (stacked) Column {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(clockText(shown), Modifier.testTag("player-position"), color = PlayerIvory, style = MaterialTheme.typography.bodySmall)
                Text(clockText(detail.duration), color = PlayerIvory, style = MaterialTheme.typography.bodySmall)
            }
            timeline(Modifier.fillMaxWidth())
        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(clockText(shown), Modifier.testTag("player-position"), color = PlayerIvory, style = MaterialTheme.typography.bodySmall)
            timeline(Modifier.weight(1f))
            Text(clockText(detail.duration), color = PlayerIvory, style = MaterialTheme.typography.bodySmall)
        }
    }
}
