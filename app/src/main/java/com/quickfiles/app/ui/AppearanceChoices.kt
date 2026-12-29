package com.quickfiles.app.ui

import com.quickfiles.app.ui.icons.Symbols
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.quickfiles.app.data.ColorTheme
import androidx.compose.ui.platform.LocalContext
import com.quickfiles.app.ui.theme.LocalThemeExtras
import com.quickfiles.app.ui.theme.dynamicColorAvailable
import com.quickfiles.app.ui.theme.themeColors

@Composable
internal fun ColorThemeChoices(selected: ColorTheme, choose: (ColorTheme) -> Unit) {
    val dark = LocalThemeExtras.current.dark
    val context = LocalContext.current
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    // Wallpaper colours exist from Android 12; older devices never offer the choice.
    val themes = remember { ColorTheme.entries.filter { it != ColorTheme.DYNAMIC || dynamicColorAvailable() } }
    val previews = remember(dark, context, configuration) { themes.associateWith { themeColors(context, dark, it) } }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        val columns = if (maxWidth >= 320.dp && LocalDensity.current.fontScale < 1.5f) 2 else 1
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            themes.chunked(columns).forEach { rowThemes ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    rowThemes.forEach { theme ->
                        val preview = previews.getValue(theme)
                        val active = selected == theme
                        Surface(shape = MaterialTheme.shapes.medium, color = preview.surfaceContainerLow,
                            border = BorderStroke(if (active) 2.dp else 1.dp, if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.weight(1f)) {
                            Row(Modifier.fillMaxWidth().testTag("color-theme-${theme.name}")
                                .selectable(active, role = Role.RadioButton, onClick = { choose(theme) })
                                .heightIn(min = 56.dp).padding(8.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.size(24.dp).background(preview.primary, CircleShape), contentAlignment = Alignment.Center) {
                                    if (active) Icon(Symbols.Check, null, Modifier.size(18.dp), tint = preview.onPrimary)
                                }
                                Text(theme.label, Modifier.weight(1f), color = preview.onSurface, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    if (themes.size < columns) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}
