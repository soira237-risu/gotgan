package com.quickfiles.app.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonShapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Corner radius as a share of the button size: a rounded square while on (playing), tighter still while pressed. */
internal const val MORPH_CHECKED_RATIO = .3f
internal const val MORPH_PRESSED_RATIO = .2f

/** Target corner radius for a round button of [size]; pressing wins over [checked], and at rest it is a circle. */
internal fun morphRadius(size: Dp, pressed: Boolean, checked: Boolean): Dp = when {
    pressed -> size * MORPH_PRESSED_RATIO
    checked -> size * MORPH_CHECKED_RATIO
    else -> size / 2
}

/**
 * Material 3 Expressive shape change for a round button: the corners follow the fast spatial spring, so they settle with a small
 * bounce. Pass the same [interactionSource] to the clickable so presses reach it.
 */
@Composable
internal fun rememberMorphShape(interactionSource: InteractionSource, size: Dp, checked: Boolean = false): Shape {
    val pressed by interactionSource.collectIsPressedAsState()
    val radius by animateDpAsState(morphRadius(size, pressed, checked), MaterialMotion.spatialFast(), label = "button-shape")
    // The spring overshoots; keep the corners inside a circle and never below square.
    return RoundedCornerShape(radius.coerceIn(0.dp, size / 2))
}

/** Capsule action buttons that square off slightly while pressed (DESIGN.md: actions are capsule buttons). */
@Composable
internal fun capsuleButtonShapes(): ButtonShapes = ButtonDefaults.shapes(shape = CircleShape, pressedShape = ButtonDefaults.pressedShape)
