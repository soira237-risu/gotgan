package com.quickfiles.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade

/**
 * A playing file's embedded cover, drawn over [fallback]. The fallback is what stays when the file carries no cover
 * or its bytes cannot be decoded.
 */
@Composable
internal fun CoverArt(data: ByteArray?, modifier: Modifier, fallback: @Composable BoxScope.() -> Unit) {
    Box(modifier, contentAlignment = Alignment.Center) {
        fallback()
        if (data != null) {
            val context = LocalContext.current
            val request = remember(context, data) { ImageRequest.Builder(context).data(data).crossfade(MaterialMotion.THUMBNAIL_FADE_MS).build() }
            AsyncImage(request, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        }
    }
}
