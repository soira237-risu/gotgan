package com.quickfiles.app.ui

import com.quickfiles.app.ui.icons.Symbols
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.takeOrElse
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.INBOX_SOURCE
import com.quickfiles.app.storage.LOCAL_SOURCE
import com.quickfiles.app.storage.OFFLINE_SOURCE
import com.quickfiles.app.storage.VAULT_SOURCE
import com.quickfiles.app.storage.isVolumeSource
import com.quickfiles.app.ui.theme.GlassLevel
import com.quickfiles.app.ui.theme.LocalBackdrop
import com.quickfiles.app.ui.theme.MediaGlass
import com.quickfiles.app.ui.theme.backdropBlur
import com.quickfiles.app.ui.theme.backdropSource
import com.quickfiles.app.ui.theme.glass
import com.quickfiles.app.ui.theme.rememberBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs


/** A fully pulled image shrinks to 78% before it is let go. */
private const val DISMISS_SHRINK = .22f

private val FILMSTRIP_ITEM_WIDTH = 30.dp
private val FILMSTRIP_ITEM_HEIGHT = 44.dp
private val FILMSTRIP_ACTIVE_WIDTH = 46.dp
private val FILMSTRIP_ACTIVE_HEIGHT = 52.dp
private val FILMSTRIP_GAP = 3.dp

internal fun imagePanBounds(viewport: Size, image: Size, zoom: Float): Offset {
    if (viewport.width <= 0 || viewport.height <= 0 || image.width <= 0 || image.height <= 0) return Offset.Zero
    val fit = minOf(viewport.width / image.width, viewport.height / image.height)
    return Offset(((image.width * fit * zoom - viewport.width) / 2).coerceAtLeast(0f),
        ((image.height * fit * zoom - viewport.height) / 2).coerceAtLeast(0f))
}

internal fun shouldDismissImage(dx: Float, dy: Float, velocityY: Float, density: Float): Boolean =
    dy > abs(dx) * 1.5f && (dy >= 120f * density || (dy >= 32f * density && velocityY >= 900f * density))

/** A mostly sideways stroke turns the page: 1 for the next image (finger moved toward the start), -1 for the previous, 0 to stay.
 * Distance alone decides as before; a quick flick in the same direction turns it from a shorter stroke. */
internal fun imagePageTurn(dx: Float, dy: Float, velocityX: Float, density: Float): Int {
    if (abs(dx) <= abs(dy) * 1.5f) return 0
    val far = abs(dx) > 72f * density
    val flung = abs(dx) >= 24f * density && abs(velocityX) >= 900f * density && (velocityX < 0) == (dx < 0)
    return if (far || flung) (if (dx < 0) 1 else -1) else 0
}

/** Visible item bounds in a horizontal filmstrip, in the strip's layout offset space. */
internal data class FilmstripItemBounds(val index: Int, val offset: Int, val size: Int)

/** Returns the index of the filmstrip thumbnail whose horizontal center is closest to [viewportCenter]. */
internal fun centeredFilmstripIndex(items: List<FilmstripItemBounds>, viewportCenter: Int): Int? =
    items.minByOrNull { abs((it.offset + it.size / 2) - viewportCenter) }?.index

/**
 * Standalone single-image viewer used by archive/CBZ previews where pages are decoded from archive bytes.
 * Gallery image browsing uses [HorizontalPager] + [PagerImagePage] for 1:1 interactive paging.
 */
@Composable
internal fun AnimatedAssetImage(asset: Any, model: ExplorerViewModel, modifier: Modifier = Modifier,
    previous: (() -> Unit)? = null, next: (() -> Unit)? = null, onTap: (() -> Unit)? = null, onDismiss: ((Rect?) -> Unit)? = null,
    onDismissDrag: ((Float) -> Unit)? = null, onShown: (() -> Unit)? = null, sourceName: String? = null, enterFrom: Float = 0f) {
    var zoom by remember(asset) { mutableFloatStateOf(1f) }
    // Sideways travel while a fitted image is dragged toward the next or previous one.
    var swipe by remember(asset) { mutableFloatStateOf(0f) }
    var turning by remember(asset) { mutableStateOf(false) }
    // An image reached by paging slides in from the side it came from once it has decoded.
    val entrance = remember(asset) { androidx.compose.animation.core.Animatable(if (enterFrom != 0f) 0f else 1f) }
    var pan by remember(asset) { mutableStateOf(Offset.Zero) }
    // 0..1 while pulling a fitted image down to close: it shrinks and the viewer fades with it.
    var pull by remember(asset) { mutableFloatStateOf(0f) }
    var dimensions by remember(asset) { mutableStateOf(Size.Zero) }
    var error by remember(asset) { mutableStateOf(false) }
    var animation by remember(asset) { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val tap by rememberUpdatedState(onTap)
    val dismiss by rememberUpdatedState(onDismiss)
    val dismissDrag by rememberUpdatedState(onDismissDrag)
    val previousPage by rememberUpdatedState(previous)
    val nextPage by rememberUpdatedState(next)
    fun transition(targetZoom: Float, targetPan: Offset, after: () -> Unit = {}) {
        animation?.cancel()
        val startZoom = zoom; val startPan = pan; val startPull = pull; val startSwipe = swipe
        animation = scope.launch {
            animate(0f, 1f, animationSpec = MaterialMotion.enter()) { value, _ ->
                zoom = startZoom + (targetZoom - startZoom) * value
                pan = startPan + (targetPan - startPan) * value
                swipe = startSwipe * (1f - value)
                if (startPull > 0f) { pull = startPull * (1f - value); dismissDrag?.invoke(pull) }
            }
            after()
        }
    }
    // Where the image draws right now, in this surface's coordinates, so closing can fly on from there.
    fun shownBounds(viewport: Size): Rect? {
        if (dimensions == Size.Zero || viewport.width <= 0f) return null
        val fit = minOf(viewport.width / dimensions.width, viewport.height / dimensions.height)
        val size = Size(dimensions.width * fit, dimensions.height * fit)
        val center = Offset(viewport.width / 2, viewport.height / 2)
        val scale = zoom * (1f - DISMISS_SHRINK * pull)
        return Rect(center - Offset(size.width, size.height) * (scale / 2), Size(size.width * scale, size.height * scale)).translate(pan)
    }
    // The page carries on in the finger's direction and the neighbour opens once it has left.
    fun turnPage(direction: Int, width: Float, page: () -> Unit) {
        animation?.cancel()
        turning = true
        val start = swipe
        animation = scope.launch {
            animate(start, -direction * width, animationSpec = MaterialMotion.pageTurn()) { value, _ -> swipe = value }
            page()
            // Normally the next image replaces this one now; if it could not open, this one comes back.
            turning = false
            transition(1f, Offset.Zero)
        }
    }
    LaunchedEffect(dimensions) { if (dimensions != Size.Zero && entrance.value < 1f) entrance.animateTo(1f, MaterialMotion.viewerEnter()) }
    DisposableEffect(asset) { onDispose { animation?.cancel() } }
    Box(modifier.clipToBounds().testTag("image-gesture-surface")
        .semantics {
            contentDescription = "이미지 미리보기"
            stateDescription = when {
                error -> "이미지 표시 실패"
                dimensions == Size.Zero -> "이미지 불러오는 중"
                zoom > 1.01f -> "확대됨"
                else -> "화면 맞춤"
            }
            if (onTap != null) onClick("도구 표시 또는 숨기기") { tap?.invoke(); true }
            customActions = listOf(CustomAccessibilityAction("화면에 맞추기") { transition(1f, Offset.Zero); true }) +
                if (onDismiss != null) listOf(CustomAccessibilityAction("뷰어 닫기") { dismiss?.invoke(null); true }) else emptyList()
        }
        .pointerInput(asset) {
            awaitEachGesture {
                val first = awaitFirstDown(requireUnconsumed = false)
                // A page already on its way out finishes; the next image takes the following touch.
                if (turning) return@awaitEachGesture
                animation?.cancel()
                val tracker = VelocityTracker().apply { addPosition(first.uptimeMillis, first.position) }
                var movement = Offset.Zero
                var dragging = false
                var multiTouch = false
                // A fitted single-finger stroke commits to one axis: down closes the viewer, sideways turns the page.
                var vertical: Boolean? = null
                val startedAtFit = zoom <= 1.01f
                do {
                    val event = awaitPointerEvent()
                    event.changes.firstOrNull { it.id == first.id }?.let { tracker.addPosition(it.uptimeMillis, it.position) }
                    val delta = event.calculatePan()
                    movement += delta
                    if (!multiTouch && event.changes.count { it.pressed } > 1) {
                        multiTouch = true
                        // A second finger turns a pull-to-close or page swipe into a pinch: undo what the first finger had started.
                        if (pull > 0f) { pull = 0f; dismissDrag?.invoke(0f) }
                        vertical = null
                    }
                    if (!dragging && (movement.getDistance() > viewConfiguration.touchSlop || multiTouch)) dragging = true
                    if (dragging) {
                        val viewport = Size(size.width.toFloat(), size.height.toFloat())
                        val newZoom = (zoom * event.calculateZoom()).coerceIn(1f, 8f)
                        if (multiTouch || !startedAtFit || newZoom > 1.01f) {
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val focus = event.calculateCentroid(useCurrent = false).takeOrElse { center }
                            val adjusted = (pan - (focus - center)) * (newZoom / zoom) + (focus - center) + delta
                            val bounds = imagePanBounds(viewport, dimensions, newZoom)
                            pan = Offset(adjusted.x.coerceIn(-bounds.x, bounds.x), adjusted.y.coerceIn(-bounds.y, bounds.y))
                            zoom = newZoom
                            swipe = 0f
                        } else {
                            if (vertical == null) vertical = when {
                                dismiss != null && movement.y > abs(movement.x) -> true
                                abs(movement.x) > abs(movement.y) -> false
                                else -> null
                            }
                            if (vertical == true) {
                                pan = Offset(0f, movement.y.coerceAtLeast(0f))
                                pull = (movement.y / (size.height * .5f)).coerceIn(0f, 1f)
                                dismissDrag?.invoke(pull)
                            } else if (vertical == false) {
                                // The image follows the finger; past the first or last image it only gives a little.
                                val page = if (movement.x < 0) nextPage else previousPage
                                swipe = if (page != null) movement.x else movement.x * .2f
                            }
                        }
                        event.changes.forEach { it.consume() }
                    }
                } while (event.changes.any { it.pressed })
                // A pinch that ends at (or just above) the fitted size settles exactly on it, centred.
                if (multiTouch && zoom <= 1.01f && (zoom != 1f || pan != Offset.Zero || swipe != 0f)) transition(1f, Offset.Zero)
                if (dragging && startedAtFit && !multiTouch) {
                    val velocity = tracker.calculateVelocity()
                    val turn = if (vertical == false) imagePageTurn(movement.x, movement.y, velocity.x, density) else 0
                    val page = when (turn) { 1 -> nextPage; -1 -> previousPage; else -> null }
                    when {
                        vertical == true && dismiss != null && shouldDismissImage(movement.x, movement.y, velocity.y, density) ->
                            dismiss?.invoke(shownBounds(Size(size.width.toFloat(), size.height.toFloat())))
                        page != null -> turnPage(turn, size.width.toFloat(), page)
                        else -> transition(1f, Offset.Zero)
                    }
                }
            }
        }
        .pointerInput(asset) {
            detectTapGestures(onTap = { tap?.invoke() }, onDoubleTap = { point ->
                val target = if (zoom > 1.01f) 1f else 2.5f
                val bounds = imagePanBounds(Size(size.width.toFloat(), size.height.toFloat()), dimensions, target)
                val focus = point - Offset(size.width / 2f, size.height / 2f)
                val targetPan = if (target == 1f) Offset.Zero else (focus * (1f - target)).let {
                    Offset(it.x.coerceIn(-bounds.x, bounds.x), it.y.coerceIn(-bounds.y, bounds.y))
                }
                transition(target, targetPan)
            })
        }) {
        AsyncImage(asset, null, imageLoader = model.graph.imageLoader,
            modifier = Modifier.fillMaxSize().graphicsLayer {
                scaleX = zoom * (1f - DISMISS_SHRINK * pull); scaleY = scaleX; translationY = pan.y
                translationX = pan.x + swipe + enterFrom * (1f - entrance.value) * .25f * size.width
                alpha = entrance.value * (1f - .5f * (abs(swipe) / size.width.coerceAtLeast(1f)).coerceIn(0f, 1f))
            }, contentScale = ContentScale.Fit,
            onSuccess = { dimensions = Size(it.result.image.width.toFloat(), it.result.image.height.toFloat()); error = false; onShown?.invoke() },
            onError = { error = true; onShown?.invoke() })
        if (dimensions == Size.Zero && !error) BusyIndicator(Modifier.align(Alignment.Center), color = Color.White)
        if (error) ImageDecodeError(sourceName, Modifier.align(Alignment.Center).padding(24.dp))
    }
}

@Composable
private fun ImageDecodeError(sourceName: String?, modifier: Modifier = Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.large) {
        Text(when {
            sourceName?.endsWith(".avif", ignoreCase = true) == true && android.os.Build.VERSION.SDK_INT < 34 ->
                "이 기기에서 AVIF 이미지를 표시하지 못했습니다. Android 14 미만에서는 기기 디코더 지원이 필요합니다."
            sourceName != null && com.quickfiles.app.storage.FileFormats.isRawImage(sourceName) ->
                "RAW 이미지를 표시하지 못했습니다. 이 기기의 디코더가 해당 카메라 형식을 지원하지 않거나 파일이 손상되었을 수 있습니다."
            else -> "이미지를 표시하지 못했습니다. 파일이 손상되었거나 지원하지 않는 형식일 수 있습니다."
        }, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
    }
}

/**
 * One page inside [HorizontalPager]. At 1x fit, horizontal drags flow unconsumed to the pager for native 1:1
 * paging and rapid flicking, while downward pulls shrink and dismiss the viewer and pinch/double-tap zoom cleanly.
 */
@Composable
private fun PagerImagePage(
    entry: FileEntry,
    asset: Any?,
    loading: Boolean,
    read: Long,
    total: Long?,
    loadError: String?,
    isCurrentPage: Boolean,
    model: ExplorerViewModel,
    canPrevious: Boolean,
    canNext: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onTap: () -> Unit,
    onDismiss: (Rect?) -> Unit,
    onDismissDrag: (Float) -> Unit,
    onZoomed: (Boolean) -> Unit,
    onDimensions: (Size) -> Unit,
    onRetry: () -> Unit,
    onShown: () -> Unit,
) {
    var zoom by remember(entry.id) { mutableFloatStateOf(1f) }
    var pan by remember(entry.id) { mutableStateOf(Offset.Zero) }
    var pull by remember(entry.id) { mutableFloatStateOf(0f) }
    var dimensions by remember(entry.id, asset) { mutableStateOf(Size.Zero) }
    var decodeError by remember(entry.id, asset) { mutableStateOf(false) }
    var animation by remember(entry.id) { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val tap by rememberUpdatedState(onTap)
    val dismiss by rememberUpdatedState(onDismiss)
    val dismissDrag by rememberUpdatedState(onDismissDrag)
    val zoomedCallback by rememberUpdatedState(onZoomed)
    val prevAction by rememberUpdatedState(onPrevious)
    val nextAction by rememberUpdatedState(onNext)

    LaunchedEffect(isCurrentPage) {
        if (!isCurrentPage && (zoom > 1.01f || pan != Offset.Zero || pull > 0f)) {
            animation?.cancel()
            zoom = 1f; pan = Offset.Zero; pull = 0f
        }
        if (isCurrentPage) {
            zoomedCallback(zoom > 1.01f)
            if (dimensions != Size.Zero) onDimensions(dimensions)
        }
    }
    LaunchedEffect(zoom > 1.01f, isCurrentPage) {
        if (isCurrentPage) zoomedCallback(zoom > 1.01f)
    }
    DisposableEffect(entry.id) { onDispose { animation?.cancel() } }

    fun transition(targetZoom: Float, targetPan: Offset, after: () -> Unit = {}) {
        animation?.cancel()
        val startZoom = zoom; val startPan = pan; val startPull = pull
        animation = scope.launch {
            animate(0f, 1f, animationSpec = MaterialMotion.enter()) { value, _ ->
                zoom = startZoom + (targetZoom - startZoom) * value
                pan = startPan + (targetPan - startPan) * value
                if (startPull > 0f) { pull = startPull * (1f - value); dismissDrag(pull) }
            }
            after()
        }
    }

    fun shownBounds(viewport: Size): Rect? {
        if (dimensions == Size.Zero || viewport.width <= 0f) return null
        val fit = minOf(viewport.width / dimensions.width, viewport.height / dimensions.height)
        val size = Size(dimensions.width * fit, dimensions.height * fit)
        val center = Offset(viewport.width / 2, viewport.height / 2)
        val scale = zoom * (1f - DISMISS_SHRINK * pull)
        return Rect(center - Offset(size.width, size.height) * (scale / 2), Size(size.width * scale, size.height * scale)).translate(pan)
    }

    val surfaceModifier = Modifier.fillMaxSize().clipToBounds()
        .then(if (isCurrentPage) Modifier.testTag("image-gesture-surface") else Modifier)
        .semantics {
            contentDescription = "이미지 미리보기"
            stateDescription = when {
                loadError != null || decodeError -> "이미지 표시 실패"
                loading || asset == null || dimensions == Size.Zero -> "이미지 불러오는 중"
                zoom > 1.01f -> "확대됨"
                else -> "화면 맞춤"
            }
            onClick("도구 표시 또는 숨기기") { tap(); true }
            customActions = buildList {
                add(CustomAccessibilityAction("화면에 맞추기") { transition(1f, Offset.Zero); true })
                if (canPrevious) add(CustomAccessibilityAction("이전 사진") { prevAction(); true })
                if (canNext) add(CustomAccessibilityAction("다음 사진") { nextAction(); true })
                add(CustomAccessibilityAction("뷰어 닫기") { dismiss(null); true })
            }
        }
        .pointerInput(entry.id) {
            awaitEachGesture {
                val first = awaitFirstDown(requireUnconsumed = false)
                animation?.cancel()
                val tracker = VelocityTracker().apply { addPosition(first.uptimeMillis, first.position) }
                var movement = Offset.Zero
                var dragging = false
                var multiTouch = false
                // Null while undecided; true once locked into pull-to-dismiss; false once handed off to HorizontalPager.
                var verticalDismiss: Boolean? = null
                val startedAtFit = zoom <= 1.01f
                do {
                    val event = awaitPointerEvent()
                    event.changes.firstOrNull { it.id == first.id }?.let { tracker.addPosition(it.uptimeMillis, it.position) }
                    val pressedCount = event.changes.count { it.pressed }
                    if (!multiTouch && pressedCount > 1) {
                        multiTouch = true
                        if (pull > 0f) { pull = 0f; dismissDrag(0f) }
                        verticalDismiss = null
                        zoomedCallback(true)
                    }
                    val delta = event.calculatePan()
                    movement += delta
                    if (!dragging && (movement.getDistance() > viewConfiguration.touchSlop || multiTouch)) dragging = true
                    if (dragging) {
                        val viewport = Size(size.width.toFloat(), size.height.toFloat())
                        val zoomFactor = event.calculateZoom()
                        val newZoom = (zoom * zoomFactor).coerceIn(1f, 8f)
                        if (multiTouch || !startedAtFit || newZoom > 1.01f) {
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val focus = event.calculateCentroid(useCurrent = false).takeOrElse { center }
                            val adjusted = (pan - (focus - center)) * (newZoom / zoom) + (focus - center) + delta
                            val bounds = imagePanBounds(viewport, dimensions, newZoom)
                            pan = Offset(adjusted.x.coerceIn(-bounds.x, bounds.x), adjusted.y.coerceIn(-bounds.y, bounds.y))
                            zoom = newZoom
                            event.changes.forEach { it.consume() }
                        } else {
                            if (verticalDismiss == null) {
                                verticalDismiss = when {
                                    movement.y > abs(movement.x) * 1.2f -> true
                                    abs(movement.x) >= abs(movement.y) -> false
                                    else -> null
                                }
                            }
                            if (verticalDismiss == true) {
                                pan = Offset(0f, movement.y.coerceAtLeast(0f))
                                pull = (movement.y / (size.height * .5f)).coerceIn(0f, 1f)
                                dismissDrag(pull)
                                event.changes.forEach { it.consume() }
                            }
                            // When verticalDismiss == false (horizontal), leave events unconsumed so HorizontalPager scrolls 1:1.
                        }
                    }
                } while (event.changes.any { it.pressed })
                if (multiTouch) {
                    if (zoom <= 1.01f) {
                        zoomedCallback(false)
                        if (zoom != 1f || pan != Offset.Zero) transition(1f, Offset.Zero)
                    }
                } else if (dragging && startedAtFit && verticalDismiss == true) {
                    val velocity = tracker.calculateVelocity()
                    if (shouldDismissImage(movement.x, movement.y, velocity.y, density)) {
                        dismiss(shownBounds(Size(size.width.toFloat(), size.height.toFloat())))
                    } else {
                        transition(1f, Offset.Zero)
                    }
                }
            }
        }
        .pointerInput(entry.id) {
            detectTapGestures(
                onTap = { tap() },
                onDoubleTap = { point ->
                    val target = if (zoom > 1.01f) 1f else 2.5f
                    val bounds = imagePanBounds(Size(size.width.toFloat(), size.height.toFloat()), dimensions, target)
                    val focus = point - Offset(size.width / 2f, size.height / 2f)
                    val targetPan = if (target == 1f) Offset.Zero else (focus * (1f - target)).let {
                        Offset(it.x.coerceIn(-bounds.x, bounds.x), it.y.coerceIn(-bounds.y, bounds.y))
                    }
                    transition(target, targetPan)
                }
            )
        }

    Box(surfaceModifier) {
        when {
            loadError != null -> Surface(Modifier.align(Alignment.Center).safeDrawingPadding().padding(24.dp), shape = MaterialTheme.shapes.large) {
                Column(Modifier.padding(16.dp)) {
                    ErrorPanel(loadError)
                    TextButton(shapes = capsuleButtonShapes(), onClick = onRetry) { Text("다시 시도") }
                }
            }
            asset != null -> {
                // Keep the cached thumbnail aligned underneath until full-res finishes decoding, avoiding black flashes.
                if (dimensions == Size.Zero && !decodeError) {
                    Thumbnail(entry, model, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                }
                val request = remember(asset, entry.id, entry.modified) {
                    ImageRequest.Builder(context)
                        .data(asset)
                        .memoryCacheKey("full:${entry.id}:${entry.modified ?: 0L}")
                        .build()
                }
                AsyncImage(request, null, imageLoader = model.graph.imageLoader,
                    modifier = Modifier.fillMaxSize().graphicsLayer {
                        scaleX = zoom * (1f - DISMISS_SHRINK * pull); scaleY = scaleX
                        translationX = pan.x; translationY = pan.y
                    }, contentScale = ContentScale.Fit,
                    onSuccess = {
                        val size = Size(it.result.image.width.toFloat(), it.result.image.height.toFloat())
                        dimensions = size; decodeError = false
                        onDimensions(size)
                        if (isCurrentPage) onShown()
                    },
                    onError = {
                        decodeError = true
                        if (isCurrentPage) onShown()
                    })
                if (decodeError) ImageDecodeError(entry.name, Modifier.align(Alignment.Center).padding(24.dp))
            }
            else -> {
                // Remote or vault image still fetching: show the thumbnail clearly and only surface a subtle top pill if slow.
                Thumbnail(entry, model, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                var showSlowIndicator by remember(entry.id, loading) { mutableStateOf(false) }
                LaunchedEffect(entry.id, loading) {
                    if (loading && isCurrentPage) {
                        delay(220)
                        showSlowIndicator = true
                    } else {
                        showSlowIndicator = false
                    }
                }
                AnimatedVisibility(showSlowIndicator && loading && isCurrentPage,
                    enter = fadeIn(MaterialMotion.state()), exit = fadeOut(MaterialMotion.exit()),
                    modifier = Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).padding(top = 68.dp)) {
                    Row(Modifier.glass(MediaGlass, CircleShape, GlassLevel.THICK).padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BusyIndicator(Modifier.size(20.dp), color = Color.White)
                        Text(if (read > 0L) "${formatBytes(read)}${total?.let { " / ${formatBytes(it)}" }.orEmpty()}" else "원본 불러오는 중",
                            color = Color.White, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

private fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

@Composable
private fun ImageSystemBars(immersive: Boolean) {
    val activity = LocalContext.current.activity()
    val view = LocalView.current
    DisposableEffect(activity, view) {
        val controller = activity?.let { WindowCompat.getInsetsController(it.window, view) }
        val originalBehavior = controller?.systemBarsBehavior
        val originalInsets = ViewCompat.getRootWindowInsets(view)
        onDispose {
            if (originalBehavior != null) controller?.systemBarsBehavior = originalBehavior
            for (type in listOf(WindowInsetsCompat.Type.statusBars(), WindowInsetsCompat.Type.navigationBars())) {
                if (originalInsets?.isVisible(type) != false) controller?.show(type) else controller?.hide(type)
            }
        }
    }
    LaunchedEffect(activity, view, immersive) {
        activity?.let {
            val controller = WindowCompat.getInsetsController(it.window, view)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (immersive) controller.hide(WindowInsetsCompat.Type.systemBars()) else controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
internal fun ViewerTrashAction(preview: PreviewState, model: ExplorerViewModel, overMedia: Boolean = false, plain: Boolean = false) {
    val state by model.state.collectAsStateWithLifecycle()
    val volumes by model.volumes.collectAsStateWithLifecycle()
    var confirm by remember(preview.entry.id) { mutableStateOf(false) }
    var submitting by remember(preview.entry.id) { mutableStateOf(false) }
    val sourceId = preview.entry.location.sourceId
    val sourceWritable = when {
        sourceId == VAULT_SOURCE || sourceId == OFFLINE_SOURCE || sourceId == INBOX_SOURCE -> false
        sourceId == LOCAL_SOURCE -> state.hasPermission
        isVolumeSource(sourceId) -> state.hasPermission && volumes.firstOrNull { it.sourceId == sourceId }?.readOnly == false
        else -> preview.entry.revision.strongEtag != null
    }
    val canTrash = sourceWritable && preview.entry.accessError == null
    when {
        plain -> IconButton(onClick = { confirm = true }, enabled = canTrash && !submitting, modifier = Modifier.size(48.dp).testTag("viewer-trash")) {
            Icon(Symbols.Delete, "휴지통으로 이동", Modifier.size(22.dp), tint = if (canTrash) Color.White else Color.White.copy(alpha = .38f))
        }
        overMedia -> GlassIconButton(Symbols.Delete, "휴지통으로 이동", { confirm = true }, Modifier.testTag("viewer-trash"),
            enabled = canTrash && !submitting, colors = MediaGlass, tint = Color.White)
        else -> ToolIcon(Symbols.Delete, "휴지통으로 이동", { confirm = true }, enabled = canTrash && !submitting, modifier = Modifier.testTag("viewer-trash"))
    }
    if (confirm) AlertDialog(onDismissRequest = { if (!submitting) confirm = false }, title = { Text("휴지통으로 이동") },
        text = { Text("‘${preview.entry.name}’을 휴지통으로 이동할까요? 휴지통에서 복원할 수 있습니다.") },
        confirmButton = { TextButton(shapes = capsuleButtonShapes(), enabled = !submitting,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error), onClick = {
            submitting = true
            model.enqueue("TRASH", listOf(preview.entry.location), destination = null,
                onQueued = { confirm = false; model.closePreview() }, onFinished = { submitting = false }, preserveSelection = true)
        }, modifier = Modifier.testTag("confirm-viewer-trash")) { Text("휴지통으로 이동") } },
        dismissButton = { TextButton(shapes = capsuleButtonShapes(), enabled = !submitting, onClick = { confirm = false }) { Text("취소") } })
}

/**
 * Interactive Samsung Gallery / Photos-style bottom filmstrip scrubber.
 * Dragging or flinging the strip immediately scrubs the main pager 1:1 with subtle tick haptics;
 * swiping the main pager keeps the active thumbnail centered in the strip.
 */
@Composable
private fun InteractiveFilmstrip(
    images: List<FileEntry>,
    activeIndex: Int,
    model: ExplorerViewModel,
    onScrub: (Int) -> Unit,
    onTap: (Int) -> Unit,
    onScrubbingChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (images.size <= 1) return
    val stripState = rememberLazyListState(initialFirstVisibleItemIndex = activeIndex.coerceIn(0, images.lastIndex))
    val isDragged by stripState.interactionSource.collectIsDraggedAsState()
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val currentActive by rememberUpdatedState(activeIndex)
    val onScrubLatest by rememberUpdatedState(onScrub)
    var lastHapticIndex by remember { mutableIntStateOf(activeIndex) }
    // True from finger-down drag on the filmstrip until its fling inertia comes to rest; false during programmatic follow.
    var stripDriving by remember { mutableStateOf(false) }

    LaunchedEffect(stripState) {
        snapshotFlow { stripState.isScrollInProgress }.distinctUntilChanged().collect { scrolling ->
            if (!scrolling && stripDriving && !isDragged) {
                stripDriving = false
                onScrubbingChanged(false)
                val target = currentActive.coerceIn(0, images.lastIndex)
                val info = stripState.layoutInfo
                val center = (info.viewportStartOffset + info.viewportEndOffset) / 2
                val activeInfo = info.visibleItemsInfo.firstOrNull { it.index == target }
                if (activeInfo == null || abs((activeInfo.offset + activeInfo.size / 2) - center) > 2) {
                    stripState.animateScrollToItem(target)
                }
            }
        }
    }
    LaunchedEffect(isDragged) {
        if (isDragged) {
            stripDriving = true
            onScrubbingChanged(true)
        } else if (stripDriving && !stripState.isScrollInProgress) {
            stripDriving = false
            onScrubbingChanged(false)
        }
    }

    // While the user drags or flings the filmstrip, live-update the main viewer to whichever thumbnail crosses center.
    LaunchedEffect(stripState, images) {
        snapshotFlow {
            if (!stripDriving) return@snapshotFlow null
            val info = stripState.layoutInfo
            val items = info.visibleItemsInfo.map { FilmstripItemBounds(it.index, it.offset, it.size) }
            val center = (info.viewportStartOffset + info.viewportEndOffset) / 2
            centeredFilmstripIndex(items, center)
        }.filterNotNull().distinctUntilChanged().collect { centered ->
            if (centered in images.indices && centered != currentActive) {
                if (centered != lastHapticIndex) {
                    lastHapticIndex = centered
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
                onScrubLatest(centered)
            }
        }
    }

    // When the main pager moves externally (swipe/tap), follow along to keep the active thumbnail centered.
    LaunchedEffect(activeIndex, images.size) {
        if (!stripDriving && activeIndex in images.indices) {
            lastHapticIndex = activeIndex
            val first = stripState.firstVisibleItemIndex
            if (abs(first - activeIndex) > 12) stripState.scrollToItem(activeIndex)
            else stripState.animateScrollToItem(activeIndex)
        }
    }

    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        AnimatedVisibility(stripDriving, enter = fadeIn(MaterialMotion.state()), exit = fadeOut(MaterialMotion.exit())) {
            Box(Modifier.glass(MediaGlass, CircleShape, GlassLevel.THICK, behind = Modifier.backdropBlur()).padding(horizontal = 12.dp, vertical = 4.dp)) {
                Text("${activeIndex + 1} / ${images.size}", style = MaterialTheme.typography.labelMedium, color = Color.White)
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().height(FILMSTRIP_ACTIVE_HEIGHT + 8.dp)
            .testTag("image-filmstrip")
            .semantics { contentDescription = "사진 필름스트립 ${activeIndex + 1} / ${images.size}" }) {
            // Half viewport minus half active item width centers index 0 and lastIndex cleanly on screen center.
            val sidePadding = ((maxWidth - FILMSTRIP_ACTIVE_WIDTH - 12.dp) / 2).coerceAtLeast(0.dp)
            LazyRow(
                state = stripState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = sidePadding),
                horizontalArrangement = Arrangement.spacedBy(FILMSTRIP_GAP),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(images.size, key = { images[it].id }, contentType = { "thumb" }) { idx ->
                    val entry = images[idx]
                    val current = idx == activeIndex
                    val width by animateDpAsState(if (current) FILMSTRIP_ACTIVE_WIDTH else FILMSTRIP_ITEM_WIDTH, MaterialMotion.settle(), label = "strip-w")
                    val height by animateDpAsState(if (current) FILMSTRIP_ACTIVE_HEIGHT else FILMSTRIP_ITEM_HEIGHT, MaterialMotion.settle(), label = "strip-h")
                    val sideGap by animateDpAsState(if (current) 6.dp else 0.dp, MaterialMotion.settle(), label = "strip-gap")
                    val shape = RoundedCornerShape(if (current) 7.dp else 4.dp)
                    Box(Modifier
                        .padding(horizontal = sideGap)
                        .width(width).height(height)
                        .clip(shape)
                        .background(Color.White.copy(alpha = .14f))
                        .then(if (current) Modifier.border(2.dp, Color.White, shape) else Modifier)
                        .clickable(onClickLabel = "${idx + 1}번째 사진 ${entry.name}") {
                            onTap(idx)
                            scope.launch { stripState.animateScrollToItem(idx) }
                        }) {
                        Thumbnail(entry, model, Modifier.fillMaxSize())
                    }
                }
            }
        }
    }
}

/**
 * The photo's own pixel size, read from its header. The viewer decodes only as many pixels as the screen needs, so the
 * size it draws, [shown], gives just the upright direction: headers of rotated camera photos list the sides swapped.
 * Null when the file has no pixel size to read, such as SVG.
 */
internal fun sourcePixels(file: File, shown: Size): IntSize? {
    val header = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, header)
    if (header.outWidth <= 0 || header.outHeight <= 0) return null
    val swapped = (header.outWidth > header.outHeight && shown.width < shown.height) || (header.outWidth < header.outHeight && shown.width > shown.height)
    return if (swapped) IntSize(header.outHeight, header.outWidth) else IntSize(header.outWidth, header.outHeight)
}

@Composable
private fun ImageInfoDialog(entry: FileEntry, file: File?, shown: Size, model: ExplorerViewModel, onDismiss: () -> Unit) {
    val path = remember(entry.id) { model.pathText(entry) }
    val pixels by produceState<IntSize?>(null, file, shown) {
        value = if (file == null || shown == Size.Zero) null else withContext(Dispatchers.IO) { sourcePixels(file, shown) }
    }
    val dateText = remember(entry.modified) { entry.modified?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("파일 정보") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(entry.name, style = MaterialTheme.typography.titleSmall)
                pixels?.let { Text("해상도 · ${it.width} × ${it.height} px", style = MaterialTheme.typography.bodyMedium) }
                entry.size?.let { Text("크기 · ${formatBytes(it)}", style = MaterialTheme.typography.bodyMedium) }
                dateText?.let { Text("수정일 · $it", style = MaterialTheme.typography.bodyMedium) }
                Text("위치 · $path", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(shapes = capsuleButtonShapes(), onClick = { model.copyPaths(listOf(entry)); onDismiss() }) { Text("경로 복사") }
        },
        dismissButton = {
            TextButton(shapes = capsuleButtonShapes(), onClick = onDismiss) { Text("닫기") }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ImagePreviewScreen(preview: PreviewState, model: ExplorerViewModel, onClose: () -> Unit, onSwipedClosed: (Rect?) -> Unit,
    background: Color = Color.Black, onDismissDrag: (Float) -> Unit = {}, onShown: () -> Unit = {}) {
    var immersive by rememberSaveable { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    var currentZoomed by remember { mutableStateOf(false) }
    var stripScrolling by remember { mutableStateOf(false) }
    val pageDimensions = remember(preview.token) { mutableStateMapOf<String, Size>() }
    val galleryAssets by model.galleryAssets.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val images = remember(preview.gallery, preview.entry.id) {
        preview.gallery.ifEmpty { listOf(preview.entry) }
    }
    val initialIndex = remember(preview.token) {
        model.imageGallery(images).indexOf(preview.entry.id).coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(initialPage = initialIndex, pageCount = { images.size })
    val activeEntry = images.getOrElse(pagerState.currentPage) { preview.entry }

    LaunchedEffect(preview.error) { if (preview.error != null) { immersive = false; onShown() } }
    ImageSystemBars(immersive)
    val backdrop = rememberBackdrop(Color.Black)

    // Keep ExplorerViewModel synchronized with the pager's active page (debouncing uncached remote fetches while scrubbing fast).
    LaunchedEffect(pagerState.currentPage, stripScrolling) {
        val entry = images.getOrNull(pagerState.currentPage) ?: return@LaunchedEffect
        val ready = model.localImageFile(entry) != null || entry.id in galleryAssets
        if (!ready && stripScrolling) delay(160)
        model.selectGalleryImage(entry)
    }
    // If ViewModel externally selected another image inside the same gallery, sync pager to it.
    LaunchedEffect(preview.entry.id) {
        val idx = model.imageGallery(images).indexOf(preview.entry.id)
        if (idx >= 0 && idx != pagerState.currentPage && !pagerState.isScrollInProgress && !stripScrolling) {
            pagerState.scrollToPage(idx)
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(background).testTag("preview")) {
        val viewportWidthPx = with(density) { maxWidth.roundToPx().coerceAtLeast(1) }
        val viewportHeightPx = with(density) { maxHeight.roundToPx().coerceAtLeast(1) }

        // Prefetch +/-2 local or already-downloaded NAS neighbor images into Coil's memory cache for zero-frame-drop swiping.
        LaunchedEffect(pagerState.currentPage, images, galleryAssets, viewportWidthPx, viewportHeightPx) {
            val center = pagerState.currentPage
            val offsets = listOf(1, -1, 2, -2)
            for (delta in offsets) {
                val neighbor = images.getOrNull(center + delta) ?: continue
                val file = model.localImageFile(neighbor) ?: galleryAssets[neighbor.id] ?: continue
                model.graph.imageLoader.enqueue(
                    ImageRequest.Builder(context)
                        .data(file)
                        .size(viewportWidthPx, viewportHeightPx)
                        .memoryCacheKey("full:${neighbor.id}:${neighbor.modified ?: 0L}")
                        .build()
                )
            }
        }

        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize().backdropSource(backdrop),
            pageSpacing = 16.dp,
            beyondViewportPageCount = 1,
            userScrollEnabled = !currentZoomed,
            key = { images[it].id },
        ) { page ->
            val entry = images[page]
            val isCurrent = page == pagerState.currentPage
            val localFile = remember(entry.id, entry.modified) { model.localImageFile(entry) }
            val readyFile = localFile ?: galleryAssets[entry.id]
            val pageAsset: Any? = readyFile ?: if (preview.entry.id == entry.id) (preview.asset ?: preview.bitmap) else null
            val pageLoading = pageAsset == null && preview.entry.id == entry.id && preview.loading
            val pageError = if (preview.entry.id == entry.id) preview.error else null
            PagerImagePage(
                entry = entry,
                asset = pageAsset,
                loading = pageLoading,
                read = if (preview.entry.id == entry.id) preview.read else 0L,
                total = if (preview.entry.id == entry.id) preview.total else null,
                loadError = pageError,
                isCurrentPage = isCurrent,
                model = model,
                canPrevious = page > 0,
                canNext = page + 1 < images.size,
                onPrevious = { if (page > 0) scope.launch { pagerState.animateScrollToPage(page - 1) } },
                onNext = { if (page + 1 < images.size) scope.launch { pagerState.animateScrollToPage(page + 1) } },
                onTap = { immersive = !immersive },
                onDismiss = onSwipedClosed,
                onDismissDrag = onDismissDrag,
                onZoomed = { zoomed -> if (isCurrent) currentZoomed = zoomed },
                onDimensions = { size -> pageDimensions[entry.id] = size },
                onRetry = { model.open(entry) },
                onShown = onShown,
            )
        }

        // Tools float on neutral media glass over the black canvas; one tap hides them with the system bars.
        // Text-bearing bars use GlassLevel.THICK (72%+) to maintain >=4.5:1 contrast even over white photos (DESIGN.md).
        CompositionLocalProvider(LocalContentColor provides Color.White, LocalBackdrop provides backdrop) {
            AnimatedVisibility(!immersive, enter = fadeIn(MaterialMotion.state()), exit = fadeOut(MaterialMotion.exit()), modifier = Modifier.align(Alignment.TopCenter)) {
                Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    GlassIconButton(Symbols.ArrowBackIosNew, "닫기", onClose, Modifier.testTag("close-preview"), iconSize = 18.dp, colors = MediaGlass, tint = Color.White)
                    Row(Modifier.weight(1f).heightIn(min = 48.dp).glass(MediaGlass, level = GlassLevel.THICK, behind = Modifier.backdropBlur()).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(activeEntry.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall, color = Color.White)
                        if (images.size > 1) {
                            Text("${pagerState.currentPage + 1} / ${images.size}", style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = .78f), maxLines = 1)
                        }
                    }
                }
            }
            AnimatedVisibility(!immersive, enter = fadeIn(MaterialMotion.state()), exit = fadeOut(MaterialMotion.exit()), modifier = Modifier.align(Alignment.BottomCenter)) {
                Column(
                    Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)).padding(bottom = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    InteractiveFilmstrip(
                        images = images,
                        activeIndex = pagerState.currentPage,
                        model = model,
                        onScrub = { target ->
                            scope.launch {
                                if (target in images.indices && target != pagerState.currentPage) {
                                    pagerState.scrollToPage(target)
                                }
                            }
                        },
                        onTap = { target ->
                            scope.launch {
                                if (target in images.indices) {
                                    if (abs(target - pagerState.currentPage) <= 3) pagerState.animateScrollToPage(target)
                                    else pagerState.scrollToPage(target)
                                }
                            }
                        },
                        onScrubbingChanged = { stripScrolling = it },
                    )
                    // Floating dark-glass action capsule modeled after modern gallery apps, comfortably thumb-reachable.
                    Row(
                        Modifier.padding(horizontal = 24.dp).heightIn(min = 56.dp)
                            .glass(MediaGlass, CircleShape, GlassLevel.THICK, behind = Modifier.backdropBlur())
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        IconButton(onClick = { model.shareEntry(activeEntry) }, modifier = Modifier.size(48.dp).testTag("viewer-share")) {
                            Icon(Symbols.Share, "공유", Modifier.size(22.dp), tint = Color.White)
                        }
                        IconButton(onClick = { showInfo = true }, modifier = Modifier.size(48.dp).testTag("viewer-info")) {
                            Icon(Symbols.Info, "파일 정보", Modifier.size(22.dp), tint = Color.White)
                        }
                        IconButton(onClick = { model.openWith(activeEntry) }, modifier = Modifier.size(48.dp).testTag("viewer-open-with")) {
                            Icon(Symbols.OpenInNew, "다른 앱으로 열기", Modifier.size(22.dp), tint = Color.White)
                        }
                        ViewerTrashAction(preview.copy(entry = activeEntry), model, overMedia = true, plain = true)
                    }
                }
            }
        }
        if (showInfo) {
            val file = model.localImageFile(activeEntry) ?: galleryAssets[activeEntry.id] ?: preview.asset.takeIf { preview.entry.id == activeEntry.id }
            ImageInfoDialog(activeEntry, file, pageDimensions[activeEntry.id] ?: Size.Zero, model) { showInfo = false }
        }
    }
}
