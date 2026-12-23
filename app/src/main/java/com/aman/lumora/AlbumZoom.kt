package com.aman.lumora

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** The same springs a photo uses to grow out of its tile and shrink back into it. */
private val OpenMotion: AnimationSpec<Float> = spring(dampingRatio = 0.86f, stiffness = 380f)
private val CloseMotion: AnimationSpec<Float> = spring(dampingRatio = 0.9f, stiffness = 420f)

/** One open or close in flight. [shot] is the screen being left behind (open) or shrinking away (close). */
private class Moving(val shot: ImageBitmap) {
    /** The card's place in the host, and a picture of the list with that card in it. */
    var card by mutableStateOf<Rect?>(null)
    var cardShot by mutableStateOf<ImageBitmap?>(null)
}

/**
 * Grows an album screen out of the card that was tapped, and shrinks it back into that card.
 * Cards mark themselves with [albumZoomOrigin]; the screens live inside an [AlbumZoomHost].
 * The pictures it moves stay in memory only for the length of one animation, and go with the
 * composition that owns this, so nothing from Private Space outlives its unlocked screen.
 */
class AlbumZoom internal constructor(private val scope: CoroutineScope, internal val layer: GraphicsLayer) {
    var enabled = true

    /** True while an open or close is in flight, so the usual screen slide stays out of the way. */
    var active by mutableStateOf(false)
        private set

    internal var host: LayoutCoordinates? = null
    private val cards = HashMap<String, Pair<Any, LayoutCoordinates>>()
    internal val progress = Animatable(1f)
    private var opening by mutableStateOf<Moving?>(null)
    private var closing by mutableStateOf<Moving?>(null)
    private var origin: String? = null
    private var job: Job? = null
    private var capturing = false

    internal fun place(card: String, owner: Any, coordinates: LayoutCoordinates) { cards[card] = owner to coordinates }
    internal fun remove(card: String, owner: Any) { if (cards[card]?.first === owner) cards.remove(card) }

    /** Runs [switch] to show the album, growing it out of [card]. */
    fun open(card: String, switch: () -> Unit) {
        // A second tap while the first is still starting would open twice.
        if (capturing) return
        val bounds = cardBounds(card)
        if (!enabled || bounds == null) { forget(); switch(); return }
        job?.cancel()
        capturing = true
        job = scope.launch {
            val list = snapshot()
            capturing = false
            if (list == null) { stop(); forget(); switch(); return@launch }
            progress.snapTo(0f)
            closing = null
            opening = Moving(list).apply { this.card = bounds; cardShot = list }
            origin = card
            active = true
            switch()
            progress.animateTo(1f, OpenMotion)
            stop()
        }
    }

    /** Runs [switch] to leave the album, shrinking it back into the card it came from. */
    suspend fun close(switch: () -> Unit) {
        val card = origin
        forget()
        job?.cancel()
        capturing = false
        val album = if (enabled && card != null) snapshot() else null
        if (card == null || album == null) { stop(); switch(); return }
        // Back during the opening shrinks from where the album had got to.
        progress.snapTo(if (opening != null) progress.value else 1f)
        val moving = Moving(album)
        opening = null
        closing = moving
        active = true
        switch()
        job = scope.launch {
            // Two frames for the list to lay out, so the card can be found where it is now.
            withFrameNanos { }; withFrameNanos { }
            val bounds = cardBounds(card)
            moving.cardShot = if (bounds != null) snapshot() else null
            moving.card = bounds
            progress.animateTo(0f, if (bounds != null) CloseMotion else tween(170))
            stop()
        }
    }

    /** [close] for a plain click. */
    fun closeSoon(switch: () -> Unit) { scope.launch { close(switch) } }

    /** Drops the remembered card, for when the album is left some other way. */
    fun forget() { origin = null }

    private fun stop() { opening = null; closing = null; active = false }

    private suspend fun snapshot(): ImageBitmap? = try {
        layer.toImageBitmap()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        null
    }

    private fun cardBounds(card: String): Rect? {
        val root = host?.takeIf { it.isAttached } ?: return null
        val item = cards[card]?.second?.takeIf { it.isAttached } ?: return null
        return root.localBoundingBoxOf(item, clipBounds = false)
            .takeIf { it.width > 0f && it.height > 0f && it.overlaps(Rect(Offset.Zero, root.size.toSize())) }
    }

    /** Moves the live album screen while it grows. */
    internal fun Modifier.zoomingIn(): Modifier = graphicsLayer {
        val card = opening?.card ?: return@graphicsLayer
        val frame = lerp(card, Rect(Offset.Zero, size), progress.value)
        val scale = frame.width / size.width
        transformOrigin = TransformOrigin(0f, 0f)
        scaleX = scale; scaleY = scale
        translationX = frame.left; translationY = frame.top
    }.drawWithContent {
        val card = opening?.card
        if (card == null) drawContent() else {
            val p = progress.value
            val frame = lerp(card, Rect(Offset.Zero, size), p)
            val scale = frame.width / size.width
            val corner = corner(p) / scale
            clipPath(rounded(Rect(0f, 0f, size.width, frame.height / scale), corner)) { this@drawWithContent.drawContent() }
        }
    }

    /** Blurs and dims the live list while the album shrinks back into it. */
    internal fun Modifier.behindClosing(): Modifier = graphicsLayer {
        if (closing != null) blur(progress.value)
    }.drawWithContent {
        drawContent()
        if (closing != null) drawRect(Color.Black, alpha = dim(progress.value))
    }

    /** The list an album is opening out of, behind the growing screen. */
    @Composable
    internal fun Behind() {
        val moving = opening ?: return
        Spacer(Modifier.fillMaxSize().graphicsLayer { blur(progress.value) }.drawBehind {
            drawImage(moving.shot)
            drawRect(Color.Black, alpha = dim(progress.value))
        })
    }

    /** The shrinking album, and the card's picture fading over whichever way the album is moving. */
    @Composable
    internal fun InFront() {
        val moving = opening ?: closing ?: return
        val leaving = opening == null
        Spacer(Modifier.fillMaxSize().drawBehind {
            val p = progress.value
            val full = Rect(Offset.Zero, size)
            val card = moving.card
            if (leaving && card == null) {
                // The card is gone or scrolled away: the album eases out where it is.
                val shrink = 0.9f + 0.1f * p
                val frame = Rect(center - Offset(size.width, size.height) * (shrink / 2f), Size(size.width, size.height) * shrink)
                drawScreen(moving.shot, frame, corner(p), p.coerceIn(0f, 1f))
                return@drawBehind
            }
            if (card == null) return@drawBehind
            val frame = lerp(card, full, p)
            if (leaving) drawScreen(moving.shot, frame, corner(p), 1f)
            val picture = moving.cardShot ?: return@drawBehind
            drawCard(picture, card, frame, corner(p), coverAlpha(p))
        })
    }

    private fun DrawScope.drawScreen(shot: ImageBitmap, frame: Rect, corner: Float, alpha: Float) {
        clipPath(rounded(frame, corner)) {
            drawImage(shot, dstOffset = IntOffset(frame.left.roundToInt(), frame.top.roundToInt()),
                dstSize = IntSize(frame.width.roundToInt(), (size.height * frame.width / size.width).roundToInt()), alpha = alpha)
        }
    }

    private fun DrawScope.drawCard(list: ImageBitmap, card: Rect, frame: Rect, corner: Float, alpha: Float) {
        if (alpha <= 0f) return
        val inList = card.intersect(Rect(0f, 0f, list.width.toFloat(), list.height.toFloat()))
        if (inList.width < 1f || inList.height < 1f) return
        val (source, target) = cardCrop(inList, frame)
        clipPath(rounded(frame, corner)) {
            drawImage(list,
                srcOffset = IntOffset(source.left.toInt(), source.top.toInt()),
                srcSize = IntSize(source.width.toInt().coerceAtLeast(1), source.height.toInt().coerceAtLeast(1)),
                dstOffset = IntOffset(target.left.roundToInt(), target.top.roundToInt()),
                dstSize = IntSize(target.width.roundToInt(), target.height.roundToInt()),
                alpha = alpha)
        }
    }

    private fun DrawScope.corner(p: Float) = (16.dp.toPx() + 8.dp.toPx() * p).takeIf { p < 0.999f } ?: 0f

    private fun GraphicsLayerScope.blur(amount: Float) {
        val radius = 16.dp.toPx() * amount.coerceIn(0f, 1f)
        renderEffect = if (Build.VERSION.SDK_INT >= 31 && radius >= 1f) BlurEffect(radius, radius) else null
    }

    private fun dim(p: Float) = 0.5f * p.coerceIn(0f, 1f)
}

private fun rounded(rect: Rect, corner: Float) = Path().apply { addRoundRect(RoundRect(rect, CornerRadius(corner, corner))) }

/** The card's picture is solid on the card and gone by a little under half way. */
internal fun coverAlpha(progress: Float) = (1f - progress / 0.45f).coerceIn(0f, 1f)

/**
 * Which part of the card to draw, and where in [frame]. A cover fills the frame, cropped from its
 * middle; a wide row card keeps its shape across the top, so its picture and name aren't cut off.
 */
internal fun cardCrop(card: Rect, frame: Rect): Pair<Rect, Rect> {
    if (card.width > card.height * 1.6f) {
        return card to Rect(frame.left, frame.top, frame.right, frame.top + frame.width * card.height / card.width)
    }
    val shape = frame.width / frame.height.coerceAtLeast(1f)
    val source = if (card.width / card.height > shape) {
        val width = card.height * shape
        Rect(card.center.x - width / 2f, card.top, card.center.x + width / 2f, card.bottom)
    } else {
        val height = card.width / shape.coerceAtLeast(0.001f)
        Rect(card.left, card.center.y - height / 2f, card.right, card.center.y + height / 2f)
    }
    return source to frame
}

/** The zoom the album cards on screen belong to; null where albums just switch. */
val LocalAlbumZoom = staticCompositionLocalOf<AlbumZoom?> { null }

/** Runs [switch] growing out of [card] when there's a zoom, and plainly otherwise. */
fun AlbumZoom?.openFrom(card: String, switch: () -> Unit) { if (this == null) switch() else open(card, switch) }

/** Runs [switch] shrinking back into the card when there's a zoom, and plainly otherwise. */
fun AlbumZoom?.closeFrom(switch: () -> Unit) { if (this == null) switch() else closeSoon(switch) }

@Composable
fun rememberAlbumZoom(enabled: Boolean): AlbumZoom {
    val scope = rememberCoroutineScope()
    val layer = rememberGraphicsLayer()
    return remember(scope, layer) { AlbumZoom(scope, layer) }.also { it.enabled = enabled }
}

/** Holds the list and album screens an [AlbumZoom] moves between. */
@Composable
fun AlbumZoomHost(zoom: AlbumZoom, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalAlbumZoom provides zoom) {
        Box(modifier.onGloballyPositioned { zoom.host = it }) {
            zoom.Behind()
            val moving = with(zoom) { Modifier.fillMaxSize().behindClosing().zoomingIn() }
            Box(moving.drawWithContent {
                // Keeps a recording of the screen as it is, to take a picture from when a zoom starts.
                zoom.layer.record { this@drawWithContent.drawContent() }
                drawLayer(zoom.layer)
            }.background(LumoraColors.Background)) { content() }
            zoom.InFront()
        }
    }
}

/** Marks this as the card an album grows out of. */
@Composable
fun Modifier.albumZoomOrigin(card: String): Modifier {
    val zoom = LocalAlbumZoom.current ?: return this
    val owner = remember { Any() }
    DisposableEffect(zoom, card) { onDispose { zoom.remove(card, owner) } }
    return onGloballyPositioned { zoom.place(card, owner, it) }
}
