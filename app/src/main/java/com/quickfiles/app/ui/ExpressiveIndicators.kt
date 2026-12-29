package com.quickfiles.app.ui

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

/**
 * Material 3 Expressive waiting indicator: a shape that keeps morphing and turning, for short waits with no known end
 * (a folder or picture still arriving, a player buffering). Over media it is white so it never tints the picture.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BusyIndicator(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    LoadingIndicator(modifier, color)
}

/**
 * Wavy progress bar for work that is moving (copies, moves, folder reads). [progress] null means the amount is not known yet.
 * Plain flat bars stay for quantities that are not activity, such as storage usage.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun WorkProgress(progress: (() -> Float)?, modifier: Modifier = Modifier) {
    if (progress != null) LinearWavyProgressIndicator(progress, modifier)
    else LinearWavyProgressIndicator(modifier)
}
