package com.aman.lumora

import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowCompat
import androidx.activity.compose.BackHandler
import android.content.Intent
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.RestoreFromTrash
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import coil.compose.rememberAsyncImagePainter
import coil.memory.MemoryCache
import coil.request.ImageRequest
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max

/**
 * Lets the viewer find a photo's tile in the grid behind it, so a photo can grow out of its
 * tile when it opens and shrink back into it when it closes. Only the grid on screen is
 * attached; lookups read the grid's own layout info, so nothing runs per tile while scrolling.
 */
class ThumbnailLocator {
    private var owner: Any? = null
    private var find: ((String) -> Rect?)? = null
    private var reveal: (suspend (String) -> Unit)? = null
    private val thumbnailKeys = object : LinkedHashMap<String, MemoryCache.Key>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MemoryCache.Key>?) = size > 400
    }

    fun attach(owner: Any, find: (String) -> Rect?, reveal: suspend (String) -> Unit) {
        this.owner = owner; this.find = find; this.reveal = reveal
    }

    fun detach(owner: Any) {
        if (this.owner === owner) { this.owner = null; find = null; reveal = null }
    }

    /** The tile's bounds on screen, or null when it isn't laid out. */
    fun boundsOnScreen(key: String): Rect? = find?.invoke(key)

    /** Scrolls the grid so the tile is on screen, ready for the photo to land on it. */
    suspend fun scrollTo(key: String) { reveal?.invoke(key) }

    /** Remembers the tile's decoded image so the viewer can show it at once while the full one loads. */
    fun rememberThumbnail(key: String, cacheKey: MemoryCache.Key?) { if (cacheKey != null) thumbnailKeys[key] = cacheKey }
    fun thumbnailKey(key: String): MemoryCache.Key? = thumbnailKeys[key]
}

/**
 * Attaches a lazy grid to [locator]: the viewer can then find a tile's bounds and scroll the grid
 * to an item. [indexOf] maps an item key to its index in the grid, headers included.
 */
@Composable
fun Modifier.thumbnailSource(locator: ThumbnailLocator?, gridState: LazyGridState, indexOf: (String) -> Int?): Modifier {
    if (locator == null) return this
    val view = LocalView.current
    val inWindow = remember { floatArrayOf(0f, 0f) }
    val currentIndexOf by rememberUpdatedState(indexOf)
    DisposableEffect(locator, gridState) {
        val owner = Any()
        locator.attach(owner,
            find = { key ->
                gridState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }?.let { item ->
                    val origin = view.windowOriginOnScreen() + Offset(inWindow[0], inWindow[1])
                    Rect(origin + Offset(item.offset.x.toFloat(), item.offset.y.toFloat()),
                        Size(item.size.width.toFloat(), item.size.height.toFloat()))
                }
            },
            reveal = { key ->
                if (gridState.layoutInfo.visibleItemsInfo.none { it.key == key }) currentIndexOf(key)?.let { gridState.scrollToItem(it) }
            })
        onDispose { locator.detach(owner) }
    }
    return onGloballyPositioned { val p = it.positionInWindow(); inWindow[0] = p.x; inWindow[1] = p.y }
}

/** Where this view's window sits on screen, so bounds from two windows can be compared. */
internal fun View.windowOriginOnScreen(): Offset {
    val screen = IntArray(2); val window = IntArray(2)
    getLocationOnScreen(screen); getLocationInWindow(window)
    return Offset((screen[0] - window[0]).toFloat(), (screen[1] - window[1]).toFloat())
}

private fun lerpF(a: Float, b: Float, t: Float) = a + (b - a) * t

/** The rectangle a picture of [aspect] fills when fitted inside a w × h box. */
private fun fitRect(w: Float, h: Float, aspect: Float?): Rect {
    if (aspect == null || aspect <= 0f || w <= 0f || h <= 0f) return Rect(0f, 0f, w, h)
    return if (w / h > aspect) { val fw = h * aspect; Rect((w - fw) / 2f, 0f, (w + fw) / 2f, h) }
    else { val fh = w / aspect; Rect(0f, (h - fh) / 2f, w, (h + fh) / 2f) }
}

/** One frame of the open, close and drag motion for a page, in the page's own coordinates. */
private class PageFrame(val scale: Float, val tx: Float, val ty: Float, val alpha: Float, val clip: RoundRect?)

private fun pageFrame(
    w: Float, h: Float, aspect: Float?, tile: Rect?, hero: Boolean, progress: Float, drag: Float, tileCorner: Float
): PageFrame {
    val center = Offset(w / 2f, h / 2f)
    var heroScale = 1f
    var heroCenter = center
    var alpha = 1f
    var clip: RoundRect? = null
    if (hero && tile != null && tile.width > 0f && tile.height > 0f) {
        // Grow from the cropped square tile to the fitted photo: the clip opens from the tile's
        // rectangle to the photo's, while the photo itself scales from "covers the tile" to "fits".
        val fit = fitRect(w, h, aspect)
        val startScale = max(tile.width / fit.width, tile.height / fit.height)
        heroScale = lerpF(startScale, 1f, progress)
        heroCenter = Offset(lerpF(tile.center.x, center.x, progress), lerpF(tile.center.y, center.y, progress))
        if (progress < 0.999f) {
            val visible = Rect(lerpF(tile.left, fit.left, progress), lerpF(tile.top, fit.top, progress),
                lerpF(tile.right, fit.right, progress), lerpF(tile.bottom, fit.bottom, progress))
            fun local(p: Offset) = center + (p - heroCenter) / heroScale
            val corner = tileCorner * (1f - progress) / heroScale
            clip = RoundRect(Rect(local(visible.topLeft), local(visible.bottomRight)), CornerRadius(corner, corner))
        }
    } else if (hero) {
        heroScale = lerpF(0.9f, 1f, progress)
        alpha = progress
    }
    val dragFraction = (abs(drag) / h.coerceAtLeast(1f)).coerceIn(0f, 1f)
    val dragScale = 1f - 0.22f * dragFraction
    return PageFrame(heroScale * dragScale, (heroCenter.x - center.x) * dragScale,
        (heroCenter.y - center.y) * dragScale + drag, alpha, clip)
}

/** What a viewer page shows: the picture to draw, and whether it is still loading or failed. */
class ViewerMedia(val painter: Painter, val loading: Boolean = false, val error: String? = null)

/**
 * Full-screen pager for pictures and videos. With a [locator], an item grows out of its grid tile
 * when it opens and shrinks back into its tile when it closes.
 */
@Composable
fun <T> MediaViewer(
    items: List<T>,
    initialKey: String,
    keyOf: (T) -> String,
    nameOf: (T) -> String,
    isVideo: (T) -> Boolean,
    media: @Composable (T) -> ViewerMedia,
    video: @Composable (item: T, active: Boolean) -> Unit,
    dragToCloseDirection: String = "down",
    locator: ThumbnailLocator? = null,
    animate: Boolean = true,
    onShare: ((T) -> Unit)? = null,
    onMemoryBook: ((T) -> Unit)? = null,
    canMemoryBook: (T) -> Boolean = { true },
    onMoveOut: ((T) -> Unit)? = null,
    onSetCover: ((T) -> Unit)? = null,
    canSetCover: (T) -> Boolean = { true },
    onRestore: ((T) -> Unit)? = null,
    onDelete: ((T) -> Unit)? = null,
    deleteForever: Boolean = false,
    /** The title over an item (its date in the gallery); its name when null. */
    titleOf: ((T) -> String)? = null,
    /** A second line under the title, such as the place. */
    detailOf: (@Composable (T) -> String?)? = null,
    /** Messages show here too: the viewer covers the screen that would otherwise show them. */
    messages: SnackbarHostState? = null,
    onClose: () -> Unit
) {
    if (items.isEmpty()) return
    // A tap on a photo hides the bars, and another brings them back.
    var barsHidden by remember { mutableStateOf(false) }
    val initialPage = remember(items, initialKey) {
        items.indexOfFirst { keyOf(it) == initialKey }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(
        initialPage = initialPage,
        pageCount = { items.size }
    )
    // Keep zoom state observable by the pager. A zoomed image owns horizontal drags;
    // the pager is only allowed to page when the current image is at its fit scale.
    val zoomScales = remember { mutableStateMapOf<String, Float>() }
    // 0 = sitting in its grid tile, 1 = open full screen.
    val reveal = remember { Animatable(0f) }
    val dragY = remember { Animatable(0f) }
    val heroSettled by remember { derivedStateOf { reveal.value >= 0.999f } }
    var heroPage by remember { mutableIntStateOf(initialPage) }
    var heroTile by remember { mutableStateOf<Rect?>(null) }
    var closing by remember { mutableStateOf(false) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    val boxOnScreen = remember { floatArrayOf(0f, 0f) }
    val scope = rememberCoroutineScope()
    val currentOnClose by rememberUpdatedState(onClose)

    fun toLocal(screen: Rect?): Rect? = screen?.translate(-boxOnScreen[0], -boxOnScreen[1])

    fun close() {
        if (closing) return
        closing = true
        if (!animate) { currentOnClose(); return }
        scope.launch {
            val key = keyOf(items[pagerState.currentPage.coerceAtMost(items.lastIndex)])
            heroPage = pagerState.currentPage
            if (locator != null) {
                // The grid may need to scroll to this photo first; give it two frames to lay out.
                locator.scrollTo(key)
                withFrameNanos { }; withFrameNanos { }
            }
            heroTile = toLocal(locator?.boundsOnScreen(key))
            if (heroTile != null) {
                val motion: AnimationSpec<Float> = spring(dampingRatio = 0.9f, stiffness = 420f)
                coroutineScope {
                    launch { reveal.animateTo(0f, motion) }
                    launch { dragY.animateTo(0f, motion) }
                }
            } else reveal.animateTo(0f, tween(170))
            currentOnClose()
        }
    }

    // Start growing out of the tile once the viewer knows its own size and place.
    LaunchedEffect(boxSize) {
        if (boxSize == IntSize.Zero || closing || reveal.value > 0f || reveal.isRunning) return@LaunchedEffect
        if (!animate) { reveal.snapTo(1f); return@LaunchedEffect }
        heroTile = toLocal(locator?.boundsOnScreen(initialKey))
        val motion: AnimationSpec<Float> =
            if (heroTile != null) spring(dampingRatio = 0.86f, stiffness = 380f) else tween(200)
        reveal.animateTo(1f, motion)
    }

    val fullscreen = remember { mutableStateOf(false) }
    // Height of the bottom action bar, so a video's own controls sit just above it.
    var actionBarPx by remember { mutableIntStateOf(0) }
    Dialog(
        onDismissRequest = ::close,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) { ViewerTheme {
        val dialogView = LocalView.current
        // The viewer draws its own backdrop and motion, so switch off the window's fade and dim.
        DisposableEffect(dialogView) {
            (dialogView.parent as? DialogWindowProvider)?.window?.apply {
                setWindowAnimations(0)
                clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                // Cover the whole screen, status and navigation bars included. Without this the
                // window sat below the status bar but kept its full height, so its bottom edge,
                // with the video controls, ran off the screen.
                addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                if (android.os.Build.VERSION.SDK_INT >= 28) attributes = attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                statusBarColor = android.graphics.Color.TRANSPARENT
                navigationBarColor = android.graphics.Color.TRANSPARENT
                // Light system icons over the black backdrop, whatever the phone's theme.
                WindowCompat.getInsetsController(this, decorView).apply {
                    isAppearanceLightStatusBars = false
                    isAppearanceLightNavigationBars = false
                }
            }
            onDispose { }
        }
        // Full screen video hides the phone's status and navigation bars and the viewer's own bar.
        val dialogWindow = (dialogView.parent as? DialogWindowProvider)?.window
        val immersive = fullscreen.value || (barsHidden && !isVideo(items[pagerState.currentPage.coerceAtMost(items.lastIndex)]))
        DisposableEffect(immersive, dialogWindow) {
            val controller = dialogWindow?.let { WindowCompat.getInsetsController(it, it.decorView) }
            if (immersive) {
                controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller?.hide(WindowInsetsCompat.Type.systemBars())
            } else controller?.show(WindowInsetsCompat.Type.systemBars())
            onDispose { controller?.show(WindowInsetsCompat.Type.systemBars()) }
        }
        BackHandler(enabled = fullscreen.value) { fullscreen.value = false }
        LaunchedEffect(pagerState.currentPage) { fullscreen.value = false }
        val density = LocalDensity.current
        val barInset = if (fullscreen.value) 0.dp else with(density) { actionBarPx.toDp() }
        CompositionLocalProvider(LocalViewerFullscreen provides fullscreen, LocalViewerBottomBar provides barInset) {
        Box(
            Modifier.fillMaxSize()
                .onGloballyPositioned { coords ->
                    val origin = dialogView.windowOriginOnScreen() + coords.positionInWindow()
                    boxOnScreen[0] = origin.x; boxOnScreen[1] = origin.y
                    boxSize = coords.size
                }
                .drawBehind {
                    val dragFraction = (abs(dragY.value) / (size.height * 0.5f).coerceAtLeast(1f)).coerceIn(0f, 1f)
                    drawRect(Color.Black, alpha = (reveal.value * (1f - 0.85f * dragFraction)).coerceIn(0f, 1f))
                }
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                userScrollEnabled = !closing && !fullscreen.value && (zoomScales[keyOf(items[pagerState.currentPage.coerceAtMost(items.lastIndex)])] ?: 1f) <= 1.001f,
                key = { page -> keyOf(items[page]) }
            ) { page ->
                val photo = items[page]
                val photoKey = keyOf(photo)
                val photoIsVideo = isVideo(photo)
                val isHero = page == heroPage
                val shown = media(photo)
                val painter = shown.painter
                var scale by remember(photoKey) { mutableFloatStateOf(1f) }
                // Primitive state keeps pan updates cheap; graphicsLayer observes these
                // values directly, avoiding a full composable recomposition per pointer move.
                var offsetX by remember(photoKey) { mutableFloatStateOf(0f) }
                var offsetY by remember(photoKey) { mutableFloatStateOf(0f) }
                fun clampPan(w: Float, h: Float) {
                    val maxX = w * (scale - 1f) / 2f
                    val maxY = h * (scale - 1f) / 2f
                    offsetX = offsetX.coerceIn(-maxX, maxX)
                    offsetY = offsetY.coerceIn(-maxY, maxY)
                }
                var pageSize by remember { mutableStateOf(IntSize.Zero) }
                fun zoomBy(zoomChange: Float, panChange: Offset) {
                    val nextScale = (scale * zoomChange).coerceIn(1f, 5f)
                    scale = nextScale
                    zoomScales[photoKey] = nextScale
                    if (nextScale > 1f) {
                        offsetX += panChange.x
                        offsetY += panChange.y
                        clampPan(pageSize.width.toFloat(), pageSize.height.toFloat())
                    } else {
                        offsetX = 0f
                        offsetY = 0f
                    }
                }
                fun aspect(): Float? = painter.intrinsicSize.takeIf { it != Size.Unspecified && it.width > 0f && it.height > 0f }
                    ?.let { it.width / it.height }
                fun frame(w: Float, h: Float, corner: Float) =
                    pageFrame(w, h, aspect(), heroTile, isHero, reveal.value, dragY.value, corner)

                val swipeToClose = Modifier.pointerInput(photoKey, scale <= 1.001f, dragToCloseDirection, closing) {
                                if (scale > 1.001f || dragToCloseDirection == "off" || closing) return@pointerInput
                                var total = 0f
                                var pastPoint = false
                                val tracker = VelocityTracker()
                                val threshold = 110.dp.toPx()
                                val flingSpeed = 900.dp.toPx()
                                detectVerticalDragGestures(
                                    onDragStart = { total = 0f; pastPoint = false; tracker.resetTracking() },
                                    onVerticalDrag = { change, dragAmount ->
                                        total += dragAmount
                                        tracker.addPosition(change.uptimeMillis, Offset(0f, total))
                                        val allowed = when (dragToCloseDirection) {
                                            "up" -> total <= 0f
                                            "both" -> true
                                            else -> total >= 0f
                                        }
                                        scope.launch { dragY.snapTo(if (allowed) total else 0f) }
                                        // A tick at the point where letting go will close.
                                        val past = allowed && abs(total) >= threshold
                                        if (past != pastPoint) {
                                            pastPoint = past
                                            if (past) dialogView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                        }
                                        if (allowed) change.consume()
                                    },
                                    onDragEnd = {
                                        val v = tracker.calculateVelocity().y
                                        val shouldClose = when (dragToCloseDirection) {
                                            "up" -> total < 0f && (total <= -threshold || v < -flingSpeed)
                                            "both" -> abs(total) >= threshold || abs(v) > flingSpeed
                                            else -> total > 0f && (total >= threshold || v > flingSpeed)
                                        }
                                        if (shouldClose) close()
                                        else scope.launch { dragY.animateTo(0f, spring(dampingRatio = 0.8f, stiffness = 500f)) }
                                    },
                                    onDragCancel = {
                                        scope.launch { dragY.animateTo(0f, spring(dampingRatio = 0.8f, stiffness = 500f)) }
                                    }
                                )
                            }

                Box(
                    Modifier.fillMaxSize()
                        .onSizeChanged { pageSize = it }
                        .graphicsLayer {
                            val f = frame(size.width, size.height, 4.dp.toPx())
                            scaleX = f.scale; scaleY = f.scale
                            translationX = f.tx; translationY = f.ty
                            alpha = f.alpha
                        }
                        .drawWithContent {
                            val clip = frame(size.width, size.height, 4.dp.toPx()).clip
                            if (clip == null) drawContent()
                            else clipPath(Path().apply { addRoundRect(clip) }) { this@drawWithContent.drawContent() }
                        }
                ) {
                    Image(
                        painter = painter,
                        contentDescription = nameOf(photo),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .then(if (photoIsVideo) Modifier else swipeToClose)
                            .pointerInput(photoKey) {
                                if (photoIsVideo) return@pointerInput
                                detectTapGestures(onTap = { barsHidden = !barsHidden }, onDoubleTap = { tap ->
                                    // Zoom in on the spot that was tapped, or ease back to fit.
                                    val from = scale; val to = if (scale > 1.01f) 1f else 2.5f
                                    val startX = offsetX; val startY = offsetY
                                    val w = size.width.toFloat(); val h = size.height.toFloat()
                                    val endX = if (to == 1f) 0f else ((w / 2f - tap.x) * (to - 1f)).coerceIn(-w * (to - 1f) / 2f, w * (to - 1f) / 2f)
                                    val endY = if (to == 1f) 0f else ((h / 2f - tap.y) * (to - 1f)).coerceIn(-h * (to - 1f) / 2f, h * (to - 1f) / 2f)
                                    scope.launch {
                                        animate(0f, 1f, animationSpec = spring(dampingRatio = 0.9f, stiffness = 520f)) { t, _ ->
                                            scale = lerpF(from, to, t)
                                            offsetX = lerpF(startX, endX, t)
                                            offsetY = lerpF(startY, endY, t)
                                            zoomScales[photoKey] = scale
                                        }
                                    }
                                })
                            }
                            // Gestures come before the zoom layer so they read finger movement
                            // in screen pixels. This one is last, so it sees two fingers before
                            // swipe-to-close and the pager can take them. One finger is left to
                            // those two until the photo is zoomed, then it pans.
                            .pointerInput(photoKey) {
                                if (photoIsVideo) return@pointerInput
                                awaitEachGesture {
                                    var moved = Offset.Zero
                                    var panning = false
                                    awaitFirstDown(requireUnconsumed = false)
                                    do {
                                        val event = awaitPointerEvent()
                                        val fingers = event.changes.count { it.pressed }
                                        if (fingers >= 2 || scale > 1.001f) {
                                            val pan = event.calculatePan()
                                            moved += pan
                                            // Leave a still finger alone, so double tap keeps working.
                                            if (fingers >= 2 || moved.getDistance() > viewConfiguration.touchSlop) panning = true
                                            if (panning) {
                                                zoomBy(event.calculateZoom(), pan)
                                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                                            }
                                        }
                                    } while (event.changes.any { it.pressed })
                                }
                            }
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offsetX
                                translationY = offsetY
                            }
                    )
                    // A video plays only once it is fully open, so the still frame can do the motion.
                    if (photoIsVideo && !(isHero && (closing || !heroSettled))) {
                        // With video gestures off, a vertical swipe closes a video like a photo.
                        val context = LocalContext.current
                        Box(if (videoGesturesEnabled(context)) Modifier.fillMaxSize() else Modifier.fillMaxSize().then(swipeToClose)) {
                            video(photo, page == pagerState.currentPage)
                        }
                    }
                    if (shown.error != null) Text(shown.error, color = Color.White.copy(alpha = 0.7f), fontSize = 14.sp,
                        modifier = Modifier.align(Alignment.Center).padding(24.dp))
                    else if (shown.loading && aspect() == null) CircularProgressIndicator(
                        Modifier.align(Alignment.Center).size(32.dp), color = Color.White, strokeWidth = 2.5.dp)
                }
            }

            if (!immersive) Box(Modifier.fillMaxSize().graphicsLayer {
                val dragFraction = (abs(dragY.value) / (size.height * 0.25f).coerceAtLeast(1f)).coerceIn(0f, 1f)
                alpha = (reveal.value * (1f - dragFraction)).coerceIn(0f, 1f)
            }) {
            val current = items[pagerState.currentPage.coerceAtMost(items.lastIndex)]
            // Back and name sit on a dark fade, so they stay readable over bright photos.
            Row(
                modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter)
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Black.copy(alpha = 0.35f), Color.Transparent)))
                    .statusBarsPadding().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 28.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = ::close) {
                    Icon(Icons.Rounded.ArrowBack, contentDescription = "Close viewer", tint = Color.White)
                }
                Column(Modifier.weight(1f)) {
                    Text(titleOf?.invoke(current) ?: nameOf(current), color = Color.White,
                        fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val place = detailOf?.invoke(current)?.takeIf { it.isNotBlank() }
                    val count = if (items.size > 1) "${pagerState.currentPage.coerceAtMost(items.lastIndex) + 1} of ${items.size}" else null
                    val detail = listOfNotNull(place, count).joinToString("  ·  ")
                    if (detail.isNotEmpty()) Text(detail, color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            // Actions sit in a bar of their own at the bottom, with a solid background behind them.
            val actions = buildList {
                if (onShare != null) add(ViewerAction(Icons.Rounded.Share, "Share", "Share photo") { onShare(current) })
                if (onMemoryBook != null && canMemoryBook(current)) add(ViewerAction(Icons.Rounded.AutoStories, "MemoryBook", "Add to MemoryBook") { onMemoryBook(current) })
                if (onSetCover != null && canSetCover(current)) add(ViewerAction(Icons.Rounded.Wallpaper, "Cover", "Set as album cover") { onSetCover(current) })
                if (onMoveOut != null) add(ViewerAction(Icons.Rounded.LockOpen, "Move out", "Move out of Private Space") { onMoveOut(current) })
                if (onRestore != null) add(ViewerAction(Icons.Rounded.RestoreFromTrash, "Restore", "Restore") { onRestore(current) })
                if (onDelete != null) add(if (deleteForever) ViewerAction(Icons.Rounded.DeleteForever, "Delete", "Delete for good") { onDelete(current) }
                    else ViewerAction(Icons.Rounded.DeleteOutline, "Delete", "Delete") { onDelete(current) })
            }
            if (actions.isNotEmpty()) Row(
                Modifier.fillMaxWidth().align(Alignment.BottomCenter)
                    .onSizeChanged { actionBarPx = it.height }
                    .background(ViewerBarColor)
                    .navigationBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                actions.forEach { action ->
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable(onClick = action.onClick)
                            .semantics(mergeDescendants = true) { contentDescription = action.description }
                            .padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(action.icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
                        Spacer(Modifier.height(3.dp))
                        Text(action.label, color = Color.White.copy(alpha = 0.85f), fontSize = 12.sp, maxLines = 1)
                    }
                }
            } else if (!isVideo(current)) Text(
                "Swipe to browse  ·  Pinch to zoom",
                color = Color.White.copy(alpha = 0.72f),
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 18.dp)
            )
            }
            // Messages sit above the action bar (or the navigation bar when the bars are hidden).
            if (messages != null) SnackbarHost(messages, Modifier.align(Alignment.BottomCenter)
                .then(if (immersive || actionBarPx == 0) Modifier.navigationBarsPadding() else Modifier.padding(bottom = barInset)))
        }
        }
    } }
}

/** One button in the viewer's bottom bar. */
private class ViewerAction(val icon: ImageVector, val label: String, val description: String, val onClick: () -> Unit)

/** The viewer's bottom bar: dark and nearly solid, so its icons read on any photo. */
private val ViewerBarColor = Color(0xE6101218)

/**
 * How tall the viewer's bottom action bar is, navigation bar included, or 0 when it isn't showing.
 * The video player lifts its controls by this much so they don't sit under the bar.
 */
val LocalViewerBottomBar = compositionLocalOf { 0.dp }

/** Whether the viewer is showing a video full screen. The video player switches it. */
val LocalViewerFullscreen = staticCompositionLocalOf<MutableState<Boolean>?> { null }

@Composable
fun PhotoViewer(
    photos: List<GalleryPhoto>,
    initialKey: String,
    dragToCloseDirection: String = "down",
    locator: ThumbnailLocator? = null,
    animate: Boolean = true,
    canShare: Boolean = true,
    onRestore: ((GalleryPhoto) -> Unit)? = null,
    onDelete: ((GalleryPhoto) -> Unit)? = null,
    deleteForever: Boolean = false,
    onSetCover: ((GalleryPhoto) -> Unit)? = null,
    canSetCover: (GalleryPhoto) -> Boolean = { true },
    /** Title each photo with its date and place instead of its file name. */
    dated: Boolean = false,
    messages: SnackbarHostState? = null,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    MediaViewer(
        items = photos, initialKey = initialKey,
        keyOf = { it.key }, nameOf = { it.name }, isVideo = { it.isVideo },
        media = { photo ->
            // The tile's cached thumbnail shows at once, so the photo can animate while the full one loads.
            val painter = rememberAsyncImagePainter(remember(photo.key) {
                ImageRequest.Builder(context).data(photo.uri).fullQuality()
                    .placeholderMemoryCacheKey(locator?.thumbnailKey(photo.key)).build()
            })
            ViewerMedia(painter)
        },
        video = { photo, active ->
            val gestures = remember { videoGesturesEnabled(context) }
            LumoraVideoPlayer(photo.key, active, open = { player -> player.setDataSource(context, photo.uri); null }, gestures = gestures)
        },
        dragToCloseDirection = dragToCloseDirection, locator = locator, animate = animate,
        onRestore = onRestore, onDelete = onDelete, deleteForever = deleteForever,
        onSetCover = onSetCover, canSetCover = canSetCover, messages = messages,
        titleOf = if (!dated) null else ({ photo -> viewerDate(context, photo) }),
        detailOf = if (!dated) null else ({ photo ->
            var place by remember(photo.key) { mutableStateOf<String?>(null) }
            LaunchedEffect(photo.key) {
                val one = listOf(photo)
                place = DayLabels.label(context, DayLabels.key(one, false), one, false)
            }
            place
        }),
        onMemoryBook = if (!canShare || onRestore != null) null else ({ photo ->
            context.startActivity(Intent(Intent.ACTION_SEND).setClassName(context,
                "com.aman.lumora.memorybook.MemoryBookShareActivity")
                .setType(photo.mimeType).putExtra(Intent.EXTRA_STREAM, photo.uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }),
        // Only gallery photos: Private Space (file) and hidden albums (folder access) never go to MemoryBook.
        canMemoryBook = { it.uri.authority == "media" && !it.isVideo && it.mimeType.startsWith("image/") },
        onShare = if (!canShare) null else ({ photo ->
            val share = Intent(Intent.ACTION_SEND).apply {
                        type = photo.mimeType
                        val uri = photo.uri
                        // A file:// address can't be shared; hand other apps a content address instead.
                        putExtra(Intent.EXTRA_STREAM, if (uri.scheme == "file") androidx.core.content.FileProvider.getUriForFile(
                            context, "${context.packageName}.files", java.io.File(uri.path.orEmpty())) else uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
            val chooser = Intent.createChooser(share, "Share photo")
            // Android's share menu leaves out Lumora's own "MemoryBook album" when Lumora opens it, so add it first.
            if (photo.uri.scheme != "file" && photo.mimeType.startsWith("image/")) {
                chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(Intent(share).setClassName(context,
                    "com.aman.lumora.memorybook.MemoryBookShareActivity")))
            }
            context.startActivity(chooser)
        }),
        onClose = onClose
    )
}

/** "Today, 4:15 PM"; the file name when the photo has no date. */
private fun viewerDate(context: android.content.Context, photo: GalleryPhoto): String {
    if (photo.dateSeconds <= 0L) return photo.name
    val day = DayGroups.group(listOf(photo), { it.dateSeconds }).first().title
    return day + ", " + android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(photo.dateSeconds * 1000))
}
