package com.aman.lumora

import android.content.Context
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/*
 * Lumora's draggable scroll indicator: a dot at the right edge that shows while a screen scrolls.
 * Held, it opens a timeline down the side and names where the finger is.
 */

/** What the indicator needs from whatever is scrolling. */
interface TimelineSource {
    val scrolling: Boolean
    /** Screens that barely scroll show nothing. */
    val worthShowing: Boolean
    /** How far down, from 0 to 1. */
    val fraction: Float
    suspend fun scrollTo(fraction: Float)
    /** Where the top of the screen is, in words. Null when there is nothing useful to say. */
    fun label(): String? = null
    /** Points to draw down the side while dragging, each with its place from 0 to 1. */
    fun marks(): List<Pair<Float, TimelineMark>> = emptyList()
    /** Set when a drag moves in whole days or years instead of smoothly. */
    fun stepper(): TimelineStepper? = null
}

/**
 * The stops of a drag that moves by day or year. With [relative] each stop takes a fixed stretch of
 * finger travel; otherwise the finger points at a place on the list and the stop there is shown.
 */
class TimelineStepper(
    val relative: Boolean,
    val count: Int,
    val current: () -> Int,
    val label: (Int) -> String,
    val fractionOf: (Int) -> Float,
    val scrollTo: suspend (Int) -> Unit
)

/** The app-wide choice of what the scroll dot moves by. */
object ScrollStepSetting {
    private const val PREFS = "lumora_settings"
    private const val KEY = "scroll_step"
    @Volatile private var state: MutableState<ScrollStep>? = null

    private fun holder(context: Context): MutableState<ScrollStep> = state ?: synchronized(this) {
        state ?: mutableStateOf(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            .let { saved -> ScrollStep.entries.firstOrNull { it.name == saved } ?: ScrollStep.Month }).also { state = it }
    }

    fun current(context: Context): ScrollStep = holder(context).value

    fun set(context: Context, step: ScrollStep) {
        holder(context).value = step
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, step.name).apply()
    }
}

/** The words for a photo grid, by position among its photos. */
class TimelineLabels(
    val at: (Int) -> String,
    val marks: () -> List<TimelineMark>,
    val step: ScrollStep = ScrollStep.Month,
    /** The photos a drag stops at, when [step] is by date or year. */
    val stops: (() -> List<Int>)? = null
)

/** Dates, first letters or sizes, following how the grid is sorted. */
@Composable
fun <T> rememberTimelineLabels(items: List<T>, sort: GridSort?, accessors: GridSort.Accessors<T>): TimelineLabels? {
    val context = LocalContext.current
    val step = ScrollStepSetting.current(context)
    return remember(items, sort, accessors, step) {
        when {
            sort == null -> null
            sort.field.isDate -> {
                val seconds = { i: Int -> sort.dayOf(items[i], accessors) ?: 0L }
                TimelineLabels(
                    at = {
                        when (step) {
                            ScrollStep.Date -> TimelineMarks.dayLabel(seconds(it))
                            ScrollStep.Month -> TimelineMarks.monthLabel(seconds(it))
                            ScrollStep.Year -> TimelineMarks.yearLabel(seconds(it))
                        }
                    },
                    marks = { TimelineMarks.dates(items.size, seconds) },
                    step = step,
                    stops = if (step == ScrollStep.Month) null
                        else ({ TimelineMarks.stops(items.size, seconds, byYear = step == ScrollStep.Year) })
                )
            }
            sort.field == SortField.Name -> TimelineLabels(
                at = { TimelineMarks.letter(accessors.name(items[it])) },
                marks = { TimelineMarks.letters(items.size) { accessors.name(items[it]) } })
            else -> TimelineLabels(
                at = { android.text.format.Formatter.formatShortFileSize(context, accessors.size(items[it])) },
                marks = { emptyList() })
        }
    }
}

/**
 * A grid of square tiles in sections of [counts], with a full-width header over each when
 * [headers] is set. Tile and header sizes are read from the grid as they appear.
 */
private class PhotoGridSource(
    private val grid: LazyGridState,
    private val counts: IntArray,
    private val headers: Boolean,
    private val spacing: Float,
    private val sidePadding: Float,
    private var headerHeight: Float,
    private val labels: TimelineLabels?
) : TimelineSource {
    private var tile = 0
    private var model: GridTimeline? = null
    private var modelKey = Triple(0, 0, 0f)

    private fun model(): GridTimeline? {
        val info = grid.layoutInfo
        val width = info.viewportSize.width
        for (item in info.visibleItemsInfo) {
            if (item.size.width > width * 0.75f) headerHeight = item.size.height.toFloat() else tile = item.size.width
        }
        if (tile <= 0 || counts.isEmpty()) return model
        val columns = ((width - 2 * sidePadding + spacing) / (tile + spacing)).roundToInt().coerceAtLeast(1)
        val key = Triple(columns, tile, headerHeight)
        if (model == null || key != modelKey) {
            modelKey = key
            model = GridTimeline(counts, headers, columns, tile + spacing, headerHeight + spacing)
        }
        return model
    }

    /** How far the grid can scroll, in pixels. */
    private fun range(model: GridTimeline): Float = grid.layoutInfo.let {
        model.height + it.beforeContentPadding + it.afterContentPadding - it.viewportSize.height
    }

    override val scrolling get() = grid.isScrollInProgress
    override val worthShowing: Boolean
        get() {
            val model = model() ?: return false
            return range(model) > grid.layoutInfo.viewportSize.height * 0.5f
        }
    override val fraction: Float
        get() {
            val model = model() ?: return 0f
            if (!grid.canScrollForward && grid.canScrollBackward) return 1f
            val range = range(model).coerceAtLeast(1f)
            return ((model.offsetOfIndex(grid.firstVisibleItemIndex) + grid.firstVisibleItemScrollOffset) / range).coerceIn(0f, 1f)
        }

    override suspend fun scrollTo(fraction: Float) {
        val model = model() ?: return
        val (index, offset) = model.at(fraction * range(model).coerceAtLeast(0f))
        // The very end goes past the last item, so the grid settles flush with its bottom.
        if (fraction >= 1f) grid.scrollToItem((grid.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
        else grid.scrollToItem(index, offset)
    }

    override fun label(): String? {
        val model = model() ?: return null
        val count = counts.sum()
        if (count == 0) return null
        val item = if (!grid.canScrollForward && grid.canScrollBackward) count - 1 else model.itemAtIndex(grid.firstVisibleItemIndex)
        return labels?.at?.invoke(item.coerceIn(0, count - 1))
    }

    override fun stepper(): TimelineStepper? {
        val words = labels ?: return null
        val starts = words.stops?.invoke().orEmpty()
        // A list inside one year has nothing to jump between, so the dot moves smoothly.
        if (starts.isEmpty() || (words.step == ScrollStep.Year && starts.size < 2)) return null
        val model = model() ?: return null
        val stops = TimelineMarks.reachable(starts, counts.sum(), model.columns,
            split = words.step == ScrollStep.Date, aligned = headers)
        val range = range(model).coerceAtLeast(1f)
        return TimelineStepper(
            relative = words.step == ScrollStep.Date,
            count = stops.size,
            current = {
                val item = model.itemAtIndex(grid.firstVisibleItemIndex)
                stops.indexOfLast { it <= item }.coerceAtLeast(0)
            },
            label = { words.at(stops[it]) },
            fractionOf = { (model.offsetOfItem(stops[it]) / range).coerceIn(0f, 1f) },
            scrollTo = {
                val (index, offset) = model.at(model.offsetOfItem(stops[it]))
                grid.scrollToItem(index, offset)
            }
        )
    }

    override fun marks(): List<Pair<Float, TimelineMark>> {
        val model = model() ?: return emptyList()
        val range = range(model).coerceAtLeast(1f)
        return labels?.marks?.invoke().orEmpty().map { (model.offsetOfItem(it.item) / range).coerceIn(0f, 1f) to it }
    }
}

@Composable
fun rememberPhotoGridSource(grid: LazyGridState, counts: IntArray, headers: Boolean, labels: TimelineLabels?): TimelineSource {
    val density = LocalDensity.current
    return remember(grid, counts.contentHashCode(), counts.size, headers, labels, density) {
        with(density) { PhotoGridSource(grid, counts, headers, 3.dp.toPx(), 3.dp.toPx(), 44.dp.toPx(), labels) }
    }
}

/** One row entry on screen: its item, where it starts and how tall it is. */
private class Seen(val index: Int, val top: Int, val height: Int)

/** Any other list, where rows differ: heights are learned as they come on screen. */
private class MeasuredSource(
    private val seen: () -> List<Seen>,
    private val spacing: () -> Int,
    private val count: () -> Int,
    private val viewport: () -> Int,
    private val padding: () -> Int,
    private val first: () -> Pair<Int, Int>,
    private val atEnd: () -> Boolean,
    private val moving: () -> Boolean,
    private val jump: suspend (Int, Int) -> Unit
) : TimelineSource {
    private val measured = MeasuredScroll()

    private fun observe() {
        seen().groupBy { it.top }.values.forEach { row ->
            val share = (row.maxOf { it.height } + spacing()).toFloat() / row.size
            row.forEach { measured.observe(it.index, share) }
        }
    }

    private fun range(): Float {
        observe()
        return measured.height(count()) + padding() - viewport()
    }

    override val scrolling get() = moving()
    override val worthShowing get() = range() > viewport() * 0.5f
    override val fraction: Float
        get() {
            val range = range().coerceAtLeast(1f)
            if (atEnd()) return 1f
            val (index, offset) = first()
            return ((measured.offsetOf(index) + offset) / range).coerceIn(0f, 1f)
        }

    override suspend fun scrollTo(fraction: Float) {
        val range = range().coerceAtLeast(0f)
        if (fraction >= 1f) jump((count() - 1).coerceAtLeast(0), 0)
        else measured.at(fraction * range, count()).let { jump(it.first, it.second) }
    }
}

@Composable
fun rememberGridSource(grid: LazyGridState): TimelineSource = remember(grid) {
    MeasuredSource(
        seen = { grid.layoutInfo.visibleItemsInfo.map { Seen(it.index, it.offset.y, it.size.height) } },
        spacing = { grid.layoutInfo.mainAxisItemSpacing },
        count = { grid.layoutInfo.totalItemsCount },
        viewport = { grid.layoutInfo.viewportSize.height },
        padding = { grid.layoutInfo.beforeContentPadding + grid.layoutInfo.afterContentPadding },
        first = { grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset },
        atEnd = { !grid.canScrollForward && grid.canScrollBackward },
        moving = { grid.isScrollInProgress },
        jump = { index, offset -> grid.scrollToItem(index, offset) }
    )
}

@Composable
fun rememberListSource(list: LazyListState): TimelineSource = remember(list) {
    MeasuredSource(
        seen = { list.layoutInfo.visibleItemsInfo.map { Seen(it.index, it.offset, it.size) } },
        spacing = { list.layoutInfo.mainAxisItemSpacing },
        count = { list.layoutInfo.totalItemsCount },
        viewport = { list.layoutInfo.viewportSize.height },
        padding = { list.layoutInfo.beforeContentPadding + list.layoutInfo.afterContentPadding },
        first = { list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset },
        atEnd = { !list.canScrollForward && list.canScrollBackward },
        moving = { list.isScrollInProgress },
        jump = { index, offset -> list.scrollToItem(index, offset) }
    )
}

/** Where the dot is on screen, so another gesture can leave a touch on it alone. */
class TimelineThumbArea { var bounds: Rect? = null }

/** Lays the indicator over its sibling in a Box. Touches anywhere but the pill pass through. */
@Composable
fun BoxScope.TimelineScroller(source: TimelineSource, area: TimelineThumbArea? = null) {
    var dragging by remember(source) { mutableStateOf(false) }
    var shown by remember { mutableStateOf(false) }
    val scrolling by remember(source) { derivedStateOf { source.scrolling } }
    val worth by remember(source) { derivedStateOf { source.worthShowing } }
    val active = scrolling || dragging
    LaunchedEffect(active) {
        if (active) shown = true else { delay(1600); shown = false }
    }
    val alpha by animateFloatAsState(if (shown) 1f else 0f, tween(200), label = "timelineFade")
    DisposableEffect(area) { onDispose { area?.bounds = null } }
    if ((!worth && !dragging) || (!shown && alpha == 0f)) {
        SideEffect { area?.bounds = null }
        return
    }

    val view = LocalView.current
    val scope = rememberCoroutineScope()
    var height by remember { mutableIntStateOf(0) }
    var finger by remember { mutableFloatStateOf(0f) }
    // The box that takes the touch: taller than the pill inside it, so it's easy to catch.
    val thumbWidth = 48.dp
    val thumbHeight = 64.dp
    val thumbPx = with(LocalDensity.current) { thumbHeight.toPx() }
    // Set for the length of a drag that moves by date or year.
    var stepper by remember(source) { mutableStateOf<TimelineStepper?>(null) }
    var stop by remember(source) { mutableIntStateOf(0) }
    val stopTravel = with(LocalDensity.current) { 14.dp.toPx() }
    // Moving by date is slower than the finger, so the pill stays where the list really is.
    fun thumbTop() = ((if (dragging && stepper?.relative != true) finger else source.fraction) * (height - thumbPx).coerceAtLeast(0f))
    LaunchedEffect(dragging, source) {
        if (!dragging) return@LaunchedEffect
        val steps = stepper
        if (steps == null) snapshotFlow { finger }.collect { source.scrollTo(it) }
        else {
            var shownStop = steps.current()
            snapshotFlow { stop }.collect { if (it != shownStop) { shownStop = it; steps.scrollTo(it) } }
        }
    }
    val marks = remember(dragging, source) { if (dragging) source.marks() else emptyList() }
    val label by remember(source) {
        derivedStateOf { if (!dragging) null else stepper?.let { it.label(stop) } ?: source.label() }
    }
    LaunchedEffect(label) { if (label != null) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }

    Box(Modifier.matchParentSize().graphicsLayer { this.alpha = alpha }) {
        if (marks.isNotEmpty()) Box(Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(150.dp)
            .background(Brush.horizontalGradient(listOf(Color.Transparent, LumoraColors.Background))))
        Box(Modifier.fillMaxSize().padding(top = 8.dp, bottom = 14.dp).onSizeChanged { height = it.height }) {
            if (marks.isNotEmpty()) TimelineMarksColumn(marks, height - thumbPx, thumbPx / 2)
            val pillWidth by animateDpAsState(if (dragging) 16.dp else 12.dp, label = "timelinePillWidth")
            val pillHeight by animateDpAsState(if (dragging) 56.dp else 48.dp, label = "timelinePillHeight")
            Box(
                Modifier.align(Alignment.TopEnd)
                    .offset { IntOffset(0, thumbTop().roundToInt()) }
                    .size(thumbWidth, thumbHeight)
                    // Keeps Android's back swipe off the pill.
                    .systemGestureExclusion()
                    .onGloballyPositioned { area?.bounds = it.boundsInRoot() }
                    .pointerInput(source) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            finger = source.fraction
                            val steps = source.stepper()
                            val from = steps?.current() ?: 0
                            var travelled = 0f
                            stepper = steps
                            stop = from
                            dragging = true
                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                    if (change == null || !change.pressed) break
                                    val span = (height - thumbPx).coerceAtLeast(1f)
                                    val moved = change.positionChange().y
                                    finger = (finger + moved / span).coerceIn(0f, 1f)
                                    if (steps != null && moved != 0f) {
                                        travelled += moved
                                        stop = if (steps.relative) (from + (travelled / stopTravel).roundToInt()).coerceIn(0, steps.count - 1)
                                            else (0 until steps.count).lastOrNull { steps.fractionOf(it) <= finger } ?: 0
                                    }
                                    event.changes.forEach { it.consume() }
                                }
                            } finally {
                                dragging = false
                            }
                        }
                    }
                    .semantics {
                        contentDescription = "Scroll position"
                        progressBarRangeInfo = ProgressBarRangeInfo(source.fraction, 0f..1f)
                        source.label()?.let { stateDescription = it }
                        setProgress { value -> scope.launch { source.scrollTo(value.coerceIn(0f, 1f)) }; true }
                    },
                contentAlignment = Alignment.CenterEnd
            ) {
                // A rectangle with half-circle ends, ringed so it stands out on any photo.
                Box(Modifier.padding(end = 3.dp).size(pillWidth + 6.dp, pillHeight + 6.dp)
                    .background(LumoraColors.Background, CircleShape)
                    .padding(3.dp).background(LumoraColors.Accent, CircleShape))
            }
            label?.let { text ->
                Text(text, color = LumoraColors.OnAccent, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                    modifier = Modifier.align(Alignment.TopEnd)
                        // Raised above the finger on the pill; at the very top it stops there.
                        .offset { IntOffset(0, (thumbTop() - 44.dp.toPx()).coerceAtLeast(0f).roundToInt()) }
                        .padding(end = if (marks.isNotEmpty()) 104.dp else 52.dp)
                        .background(LumoraColors.Accent, CircleShape)
                        .padding(horizontal = 14.dp, vertical = 8.dp))
            }
        }
    }
}

/** Written-out marks as pills, the rest as dots. A pill too close to the one above becomes a dot. */
@Composable
private fun BoxScope.TimelineMarksColumn(marks: List<Pair<Float, TimelineMark>>, span: Float, middle: Float) {
    val density = LocalDensity.current
    val placed = remember(marks, span, middle, density) {
        val pillGap = with(density) { 26.dp.toPx() }
        val dotGap = with(density) { 7.dp.toPx() }
        var lastPill = -pillGap
        var lastDot = -dotGap
        marks.mapNotNull { (fraction, mark) ->
            val y = fraction * span.coerceAtLeast(0f) + middle
            when {
                mark.major && y - lastPill >= pillGap -> { lastPill = y; y to mark.label }
                y - lastDot >= dotGap && y - lastPill >= dotGap -> { lastDot = y; y to null }
                else -> null
            }
        }
    }
    placed.forEach { (y, text) ->
        if (text != null) Text(text, color = LumoraColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.TopEnd)
                .offset { IntOffset(0, (y - 12.dp.toPx()).roundToInt()) }
                .padding(end = 44.dp).height(24.dp)
                .background(LumoraColors.Surface, CircleShape)
                .border(1.dp, LumoraColors.Outline, CircleShape)
                .padding(horizontal = 10.dp, vertical = 3.dp))
        else Box(Modifier.align(Alignment.TopEnd)
            .offset { IntOffset(0, (y - 2.dp.toPx()).roundToInt()) }
            .padding(end = 14.dp).size(4.dp).background(LumoraColors.TextMuted, CircleShape))
    }
}
