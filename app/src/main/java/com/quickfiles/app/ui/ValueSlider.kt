package com.quickfiles.app.ui

import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier

/**
 * A slider driven by a plain value, on the Material3 1.5 [SliderState] API (the value overload is deprecated there).
 * Like that overload did internally, the state follows [value] on every composition and drags report through [onValueChange].
 */
@Composable
internal fun ValueSlider(value: Float, onValueChange: (Float) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f, steps: Int = 0, onValueChangeFinished: (() -> Unit)? = null) {
    val state = remember(steps, valueRange) { SliderState(value.coerceIn(valueRange), steps, valueRange) }
    state.value = value.coerceIn(valueRange)
    Slider(state = state, onValueChange = onValueChange, modifier = modifier, enabled = enabled, onValueChangeFinished = onValueChangeFinished)
}
