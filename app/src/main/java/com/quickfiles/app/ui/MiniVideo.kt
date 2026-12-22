package com.quickfiles.app.ui

import android.graphics.Matrix
import android.view.TextureView
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.quickfiles.app.playback.PlaybackConnection
import com.quickfiles.app.playback.VideoOutput

/** Draws the playing video into a given box, or nothing; the dock shows a type icon beneath. */
internal val LocalMiniVideo = compositionLocalOf<(@Composable (Modifier) -> Unit)?> { null }

/**
 * The playing video, cropped to fill [modifier]'s box. It draws only while this screen is visible, the player
 * window is not using the picture and the user has not asked for sound only.
 */
@Composable
internal fun MiniVideo(playback: PlaybackConnection, modifier: Modifier) {
    val windowHolds by VideoOutput.windowHolds.collectAsStateWithLifecycle()
    val session by playback.sessionState.collectAsStateWithLifecycle()
    val detail by playback.details.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val player = playback.controller ?: return
    if (windowHolds || session.audioOnly) return
    var view by remember { mutableStateOf<TextureView?>(null) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val aspect = detail.aspect ?: (16f / 9f)
    AndroidView(factory = { context -> TextureView(context).also { view = it } }, modifier = modifier.onSizeChanged { size = it }, update = { texture ->
        if (size.width > 0 && size.height > 0) {
            // A TextureView stretches the picture to its bounds; scale the longer side back out so it is cropped instead.
            val box = size.width.toFloat() / size.height
            texture.setTransform(Matrix().apply {
                setScale((aspect / box).coerceAtLeast(1f), (box / aspect).coerceAtLeast(1f), size.width / 2f, size.height / 2f)
            })
        }
    })
    // A stopped screen is not recomposed, so leaving the app has to be heard from the lifecycle itself.
    DisposableEffect(lifecycle, player, view) {
        val texture = view
        val observer = LifecycleEventObserver { _, event ->
            if (texture == null) return@LifecycleEventObserver
            if (event == Lifecycle.Event.ON_START) VideoOutput.borrow(player, texture)
            else if (event == Lifecycle.Event.ON_STOP) VideoOutput.giveBack(player, texture)
        }
        // A new observer is brought up to date at once, so a started screen borrows the picture right here.
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); if (texture != null) VideoOutput.giveBack(player, texture) }
    }
}
