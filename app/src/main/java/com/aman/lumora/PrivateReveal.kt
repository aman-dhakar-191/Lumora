package com.aman.lumora

import androidx.compose.animation.core.Animatable
import kotlin.math.sin
import kotlin.math.PI
import androidx.compose.ui.graphics.Path
import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot

/** How the pull-down into Private Space looks. Chosen in Private Space's own settings. */
enum class PrivatePullStyle(val key: String) {
    /** The page slides down and the space it uncovers fills with colour, the lock riding in it. */
    Water("water"),
    /** A lock tile fills as you pull, then becomes the lock as Private Space opens around it. */
    Fill("fill");

    companion object {
        /** Water took the place of the first Sheet style, so a saved "sheet" reads as Water too. */
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Water
    }
}

/** The numbers behind the pull, kept apart from the drawing so they can be checked. */
object PrivatePullMath {
    /** How far the finger travels, in dp, before letting go opens Private Space. */
    const val TRAVEL_DP = 320

    private fun mix(from: Float, to: Float, amount: Float) = from + (to - from) * amount

    /** What follows the finger moves less and less the further the pull goes. */
    fun stretch(pull: Float, max: Float) = max * (1f - exp(-1.1f * pull.coerceAtLeast(0f)))

    /** Water: how far down the page is, from held by the finger ([open] 0) to gone ([open] 1). */
    fun sheetOffset(pull: Float, open: Float, max: Float, height: Float) =
        mix(stretch(pull, max), height, open).coerceIn(0f, height.coerceAtLeast(0f))

    /** Water: how much of the page's status bar strip ([top]) is cut off once it has moved [offset]. */
    fun pageLift(offset: Float, top: Float, full: Float): Float =
        if (top <= 0f) 0f else top * (offset / maxOf(full, top)).coerceIn(0f, 1f)

    /** Water: the lock sits midway between the status bar ([top]) and the page's edge, and ends at
     * [rest] once the page is gone. */
    fun sheetLockY(offset: Float, height: Float, rest: Float, top: Float): Float {
        val gone = if (height > 0f) (offset / height).coerceIn(0f, 1f) else 0f
        return mix((offset + top) / 2f, rest, gone * gone)
    }

    /** The title and buttons appear only near the end, so they never sit on top of the gallery. */
    fun detail(open: Float) = ((open - 0.6f) / 0.4f).coerceIn(0f, 1f)
}

/**
 * The state of the way into Private Space, shared by the gallery page and Private Space so one
 * hands over to the other without the two screens ever fading through each other.
 */
@Stable
class PrivateReveal(initialStyle: PrivatePullStyle) {
    /** How far the pull has gone: 1 is far enough to open on release. */
    val pull = Animatable(0f)
    /** How open Private Space is, from 0 to 1. */
    val open = Animatable(0f)
    var armed by mutableStateOf(false)
    var style by mutableStateOf(initialStyle)
    /** Settings > Motion > Pull-down motion. */
    var follow by mutableStateOf(true)
    /** Opened by a pull, so there is a tile on the Albums tab to go back into. */
    var fromPull by mutableStateOf(false)
    /** Whether Private Space is unlocked, so there is no lock on screen to carry back into the tile. */
    var unlocked = false
    var height by mutableIntStateOf(0)
    /** Where the lock rests on the locked screen, in window pixels. 0 until measured. */
    var lockRestY by mutableFloatStateOf(0f)

    /** Set by the Albums tab while it is on screen: where it is, and whether its list is at the top. */
    var albums: LayoutCoordinates? = null
    var listAtTop: () -> Boolean = { false }
    /** Spots on the Albums tab with their own drag, where a pull must not start. */
    var blocked: (Offset) -> Boolean = { false }
    private var albumsTop by mutableFloatStateOf(0f)

    fun pageOffset(density: Density): Float = if (style != PrivatePullStyle.Water) 0f else with(density) {
        PrivatePullMath.sheetOffset(if (follow) pull.value else 0f, open.value, 230.dp.toPx(), height.toFloat())
    }

    /** Fill: the album list makes room for the tile. */
    fun listOffset(density: Density): Float = if (style != PrivatePullStyle.Fill || !follow) 0f else with(density) {
        PrivatePullMath.stretch(pull.value, 150.dp.toPx())
    }

    /** The middle of the tile, measured from the top of the Albums tab. */
    fun tileCenter(density: Density): Float = with(density) { maxOf(listOffset(density), 80.dp.toPx()) / 2f }

    /** The same spot in window pixels. Opened another way, there is no tile and it grows from near the top. */
    fun originY(density: Density): Float =
        if (fromPull) albumsTop + tileCenter(density) else with(density) { 150.dp.toPx() }

    /** The hidden way into Private Space. It only counts when the list is already at the very top,
     * the finger starts in the top band of the Albums tab, and it travels a long way, mostly
     * straight down. An ordinary scroll can't meet those conditions, so it won't open by accident. */
    fun gesture(onProgress: (Float) -> Unit, onEnd: (triggered: Boolean) -> Unit): Modifier =
        Modifier.pointerInput(this) {
            val startBand = 96.dp.toPx()
            val required = PrivatePullMath.TRAVEL_DP.dp.toPx()
            val slop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val area = albums?.takeIf { it.isAttached }?.boundsInRoot() ?: return@awaitEachGesture
                if (!listAtTop() || blocked(down.position) || down.position.x < area.left || down.position.x > area.right ||
                    down.position.y < area.top || down.position.y > area.top + startBand) return@awaitEachGesture
                albumsTop = area.top
                var progress = 0f
                var straight = true
                var pulling = false
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.size > 1) straight = false
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    val dy = change.position.y - down.position.y
                    val dx = abs(change.position.x - down.position.x)
                    if (dy < -24.dp.toPx() || dx > maxOf(48.dp.toPx(), dy * 0.5f)) straight = false
                    if (straight && !pulling && dy > slop) pulling = true
                    // Once it is clearly a pull, keep the grid from scrolling or stretching underneath.
                    if (pulling && straight) change.consume()
                    val next = if (straight && pulling) ((dy - slop) / required).coerceAtLeast(0f) else 0f
                    if (next != progress) { progress = next; onProgress(progress) }
                    if (!change.pressed) break
                }
                onEnd(straight && pulling && progress >= 1f)
            }
        }
}

/**
 * Fill: Private Space opens as a circle around the lock tile, and closes back into it. It is always
 * the page's own colour, so the only thing seen moving is the tile turning into the lock.
 */
fun Modifier.privateMorph(reveal: PrivateReveal): Modifier = graphicsLayer {
    val open = reveal.open.value
    if (reveal.style == PrivatePullStyle.Fill && open < 1f) {
        val center = Offset(size.width / 2f, reveal.originY(this))
        // Just big enough to hold the tile at first, and past the farthest corner at the end.
        val start = 48.dp.toPx()
        val end = hypot(size.width / 2f, maxOf(center.y, size.height - center.y))
        val radius = start + (end - start) * open
        clip = true
        shape = WindowShape(Rect(center, radius), radius)
        // With no tile to close into, the circle fades out at the end instead of vanishing.
        if (!reveal.fromPull) alpha = (open * 3f).coerceIn(0f, 1f)
    }
}

private class WindowShape(private val window: Rect, private val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(window, CornerRadius(radius)))
}

/** The tile that fills with the pull, and pops open once it is full. */
@Composable
fun PullLockTile(reveal: PrivateReveal, modifier: Modifier = Modifier) {
    val pop by animateFloatAsState(if (reveal.armed) 1.12f else 1f, spring(dampingRatio = 0.45f, stiffness = 600f), label = "lockPop")
    val icon = if (reveal.armed) Icons.Rounded.LockOpen else Icons.Rounded.Lock
    Box(modifier.graphicsLayer {
        val p = reveal.pull.value
        alpha = (p * 4f).coerceIn(0f, 1f)
        val scale = (0.5f + 0.5f * (p * 1.6f).coerceIn(0f, 1f)) * pop
        scaleX = scale; scaleY = scale
    }.size(72.dp).clip(RoundedCornerShape(22.dp))) {
        val level by remember { derivedStateOf { reveal.pull.value.coerceIn(0f, 1f) } }
        FillTile(level, Modifier.fillMaxSize())
        Icon(icon, null, tint = LumoraColors.TextPrimary, modifier = Modifier.align(Alignment.Center).size(30.dp))
        // The same icon in the water's ink, shown only where the water has reached.
        Box(Modifier.fillMaxSize().drawWithContent {
            clipRect(top = size.height * (1f - level)) { this@drawWithContent.drawContent() }
        }) {
            Icon(icon, null, tint = LumoraColors.OnAccent, modifier = Modifier.align(Alignment.Center).size(30.dp))
        }
    }
}

/**
 * Water: the colour that fills the uncovered space from the page's edge upwards as the pull goes,
 * then thins out as Private Space takes the screen. Drawn behind the lock.
 */
@Composable
fun PullWater(reveal: PrivateReveal) {
    val shown by remember(reveal) {
        derivedStateOf {
            val open = reveal.open.value
            // Only for a pull: opened from a button or a share there is nothing to fill.
            reveal.style == PrivatePullStyle.Water && reveal.follow && open < 0.6f &&
                (if (open > 0f) reveal.fromPull else reveal.pull.value > 0f)
        }
    }
    if (!shown) return
    val phase by rememberInfiniteTransition(label = "pullWave").animateFloat(0f, (2 * PI).toFloat(),
        infiniteRepeatable(tween(1400, easing = LinearEasing)), label = "pullPhase")
    val water = LumoraColors.Accent
    Canvas(Modifier.fillMaxSize()) {
        val offset = reveal.pageOffset(this)
        if (offset <= 0f) return@Canvas
        val open = reveal.open.value
        val level = if (open > 0f) 1f else reveal.pull.value.coerceIn(0f, 1f)
        val wave = if (level < 0.02f || level > 0.98f) 0f else 5.dp.toPx()
        val top = offset * (1f - level)
        // Runs on under the page's rounded corners.
        val bottom = offset + 28.dp.toPx()
        val path = Path().apply {
            moveTo(0f, bottom)
            for (step in 0..24) lineTo(size.width * step / 24f, top + wave * sin(phase + 2 * PI.toFloat() * step / 24f))
            lineTo(size.width, bottom)
            close()
        }
        drawPath(path, water, alpha = 0.32f * (1f - (open * 1.8f).coerceIn(0f, 1f)))
    }
}

/** The sliding page's outline: rounded at the top, starting [lift] down its own layer. */
class SlidingPageShape(private val lift: Float, private val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(Rect(0f, lift, size.width, size.height),
            topLeft = CornerRadius(radius), topRight = CornerRadius(radius)))
}

