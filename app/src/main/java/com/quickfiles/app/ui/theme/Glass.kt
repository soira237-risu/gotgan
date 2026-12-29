package com.quickfiles.app.ui.theme

import android.os.Build
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.floor

/** Thin: buttons over photos. Regular: dock, header buttons, mini player. Thick: sheets and popovers. */
enum class GlassLevel { THIN, REGULAR, THICK }

/**
 * Translucent surface tokens. Floating controls only; list rows and cards stay opaque.
 * The top highlight and outer hairline keep an edge visible on plain backgrounds.
 */
@Immutable
data class GlassColors(
    val base: Color,
    val thin: Float, val regular: Float, val thick: Float,
    val highlight: Color, val lowlight: Color, val hairline: Color, val shadow: Color,
    /** Selected item inside a glass bar, such as the current dock entry. */
    val pill: Color,
) {
    fun tint(level: GlassLevel) = base.copy(alpha = when (level) { GlassLevel.THIN -> thin; GlassLevel.REGULAR -> regular; GlassLevel.THICK -> thick })
}

internal fun lightGlass(background: Color) = GlassColors(background, .5f, .72f, .86f,
    Color.White.copy(alpha = .9f), Color.White.copy(alpha = .3f), Color.Black.copy(alpha = .1f), Color(0x3D1E1814), Color.White.copy(alpha = .85f))

internal fun darkGlass(surface: Color) = GlassColors(surface, .5f, .72f, .9f,
    Color.White.copy(alpha = .16f), Color.White.copy(alpha = .05f), Color.Black.copy(alpha = .5f), Color(0x73000000), Color.White.copy(alpha = .12f))

/** Neutral glass over photos, video and pages, so a palette tint never shifts media colors. */
val MediaGlass = GlassColors(Color(0xFF1C1C1E), .4f, .56f, .72f,
    Color.White.copy(alpha = .2f), Color.White.copy(alpha = .06f), Color.Black.copy(alpha = .4f), Color(0x66000000), Color.White.copy(alpha = .16f))

val LocalGlass = staticCompositionLocalOf { lightGlass(Color(0xFFFAF9F5)) }

/** [behind] draws between the clip and the tint, e.g. [backdropBlur]. */
fun Modifier.glass(colors: GlassColors, shape: Shape = CircleShape, level: GlassLevel = GlassLevel.REGULAR, elevated: Boolean = true,
    behind: Modifier = Modifier): Modifier =
    (if (elevated) shadow(8.dp, shape, clip = false, ambientColor = colors.shadow, spotColor = colors.shadow) else this)
        .clip(shape)
        .then(behind)
        .drawWithCache {
            val outline = shape.createOutline(size, layoutDirection, this)
            val edge = Brush.verticalGradient(listOf(colors.highlight, colors.lowlight))
            // Strokes are centred on the clipped edge, so only their inner half shows.
            val highlight = Stroke(2.dp.toPx())
            val hairline = Stroke(1.dp.toPx())
            onDrawWithContent {
                drawOutline(outline, colors.tint(level))
                drawContent()
                drawOutline(outline, edge, style = highlight)
                drawOutline(outline, colors.hairline, style = hairline)
            }
        }

/**
 * [glass] for one half of a connected pair, whose [inner] corners differ from its [outer] ones, over an accent [fill].
 * Clipping to unequal corners is a general path for the renderer and made the first frame of a folder about 40% slower
 * (software GPU, 2026-12-29), so this never clips: each side is an evenly rounded rectangle cut straight down the middle,
 * where both have the same straight edges, and the edge lines are inset. Callers clip only while a ripple shows.
 */
fun Modifier.glassHalf(colors: GlassColors, outer: Dp, inner: Dp, first: Boolean, fill: Color, level: GlassLevel = GlassLevel.REGULAR): Modifier =
    drawWithCache {
        val middle = floor(size.width / 2)
        val leftOuter = first == (layoutDirection == LayoutDirection.Ltr)
        val edge = Brush.verticalGradient(listOf(colors.highlight, colors.lowlight))
        val highlight = Stroke(1.dp.toPx())
        val hairline = Stroke(.5.dp.toPx())
        fun DrawScope.shape(brush: Brush, stroke: Stroke?) {
            val inset = (stroke?.width ?: 0f) / 2
            for (left in listOf(true, false)) {
                val radius = (if (left == leftOuter) outer else inner).toPx().coerceAtMost(size.minDimension / 2) - inset
                clipRect(left = if (left) 0f else middle, right = if (left) middle else size.width) {
                    drawRoundRect(brush, Offset(inset, inset), Size(size.width - 2 * inset, size.height - 2 * inset), CornerRadius(radius.coerceAtLeast(0f)), style = stroke ?: Fill)
                }
            }
        }
        val tint = SolidColor(colors.tint(level)); val accent = SolidColor(fill); val outline = SolidColor(colors.hairline)
        onDrawWithContent {
            shape(tint, null)
            if (fill.alpha > 0f) shape(accent, null)
            drawContent()
            shape(edge, highlight)
            shape(outline, hairline)
        }
    }

/**
 * Content recorded once per frame so floating glass can blur what lies behind it.
 * [frame] changes whenever the source redraws, invalidating the glass that samples it.
 */
@Stable
class Backdrop internal constructor(internal val layer: GraphicsLayer) {
    internal var origin by mutableStateOf(Offset.Zero)
    internal var frame by mutableIntStateOf(0)
    /** Opaque colour under the recorded content, so the blurred copy hides the sharp original beneath the glass. */
    internal var fill by mutableStateOf(Color.Black)
}

@Composable
fun rememberBackdrop(fill: Color): Backdrop {
    val layer = rememberGraphicsLayer()
    return remember(layer) { Backdrop(layer) }.also { it.fill = fill }
}

val LocalBackdrop = staticCompositionLocalOf<Backdrop?> { null }

/** Backdrop blur needs `RenderEffect`, which exists only on API 31+. Older versions draw the tint alone. */
internal fun supportsBackdropBlur(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
    sdkInt >= Build.VERSION_CODES.S

/**
 * Keeps one blur effect per distinct pixel radius, so redraws that only advance [Backdrop.frame]
 * do not allocate a new `BlurEffect` or reassign `RenderNode.renderEffect` on every frame.
 * [getIfChanged] returns null when the current radius was already applied to this cache's layer.
 */
internal class BlurEffectCache<T : Any>(private val create: (Float) -> T) {
    private var cachedPx: Float = Float.NaN
    private var cached: T? = null

    fun get(px: Float): T {
        val current = cached
        if (current != null && same(px, cachedPx)) return current
        return create(px).also {
            cachedPx = px
            cached = it
        }
    }

    fun getIfChanged(px: Float): T? {
        val current = cached
        if (current != null && same(px, cachedPx)) return null
        return create(px).also {
            cachedPx = px
            cached = it
        }
    }

    private fun same(a: Float, b: Float): Boolean = a == b || (a.isNaN() && b.isNaN())
}

/**
 * Records this content into [backdrop]; it still draws normally.
 * The frame is bumped without observing it, and the source is its own layer so it re-records only
 * when its content changes. Otherwise this draw invalidates itself, or a glass sampler invalidated
 * by [Backdrop.frame] re-records the shared parent and re-runs this draw; either way the window
 * draws on every vsync while nothing moves.
 */
fun Modifier.backdropSource(backdrop: Backdrop): Modifier {
    // On API < 31 no glass reads the recorded layer, so skip the full-screen offscreen recording entirely.
    if (!supportsBackdropBlur()) return this
    return onGloballyPositioned { backdrop.origin = it.positionInRoot() }
        .graphicsLayer {}
        .drawWithContent {
            backdrop.layer.record { this@drawWithContent.drawContent() }
            drawLayer(backdrop.layer)
            // Bump without observing the read: a draw that read [Backdrop.frame] and then changed it would invalidate
            // itself and redraw the whole source every frame. Only the glass sampling the backdrop should follow it.
            Snapshot.withoutReadObservation { backdrop.frame++ }
        }
}

/** Real blur of the recorded backdrop on API 31+; older versions keep the translucent tint only. */
@Composable
fun Modifier.backdropBlur(backdrop: Backdrop? = LocalBackdrop.current, radius: Dp = 24.dp): Modifier {
    if (backdrop == null || !supportsBackdropBlur()) return this
    val blur = rememberGraphicsLayer()
    var origin by remember { mutableStateOf(Offset.Zero) }
    // Keyed on the layer: a replaced GraphicsLayer starts with no renderEffect and must receive it on first draw.
    val effects = remember(blur) { BlurEffectCache { px -> BlurEffect(px, px, TileMode.Clamp) } }
    return onGloballyPositioned { origin = it.positionInRoot() }.drawBehind {
        backdrop.frame // Re-sample whenever the source redraws.
        val px = radius.toPx()
        effects.getIfChanged(px)?.let { blur.renderEffect = it }
        blur.record {
            drawRect(backdrop.fill)
            translate(backdrop.origin.x - origin.x, backdrop.origin.y - origin.y) { drawLayer(backdrop.layer) }
        }
        drawLayer(blur)
    }
}
