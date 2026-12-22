package com.quickfiles.app.playback

import android.view.TextureView
import androidx.media3.common.C
import androidx.media3.common.Player
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Who draws the video. The player window has it while it shows or floats the picture; otherwise the mini player
 * may borrow it, so the film stays on screen while browsing. Main thread only.
 */
internal object VideoOutput {
    /** True while the player window has the picture, including in picture-in-picture. */
    val windowHolds = MutableStateFlow(false)
    /** Mini player views, newest last: the dock briefly holds two while it changes shape. */
    private val previews = ArrayList<TextureView>(2)
    val borrowed: Boolean get() = previews.isNotEmpty()

    fun borrow(player: Player, view: TextureView) {
        previews.remove(view); previews.add(view)
        player.setVideoTextureView(view)
        video(player, true)
    }

    fun giveBack(player: Player, view: TextureView) {
        if (!previews.remove(view)) return
        player.clearVideoTextureView(view)
        // The window has set its own surface by now; leave it alone.
        if (windowHolds.value) return
        val next = previews.lastOrNull()
        // With nowhere to draw, stop decoding the picture and keep the sound.
        if (next != null) player.setVideoTextureView(next) else video(player, false)
    }

    /** Turns the video track on or off, which starts or stops its decoder. */
    fun video(player: Player, enabled: Boolean) {
        if (player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO) == enabled)
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enabled).build()
    }
}
