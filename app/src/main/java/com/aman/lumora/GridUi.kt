package com.aman.lumora

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Sort
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.exifinterface.media.ExifInterface
import com.aman.lumora.agent.Places
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

// ---- Sort sheet --------------------------------------------------------------------------------------

/** The sort button over a photo grid. It opens a sheet with what to sort by and which way round. */
@Composable
fun GridSortButton(sort: GridSort, onChange: (GridSort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(Icons.Rounded.Sort, "Sort", tint = LumoraColors.TextPrimary) }
    if (open) SortSheet(sort, onChange) { open = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SortSheet(sort: GridSort, onChange: (GridSort) -> Unit, onDismiss: () -> Unit) {
    ActionSheet("Sort by", onDismiss, fullHeight = true) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            SortField.entries.forEach { field ->
                SheetChoice(field.label, field == sort.field) { if (field != sort.field) onChange(sort.pick(field)) }
            }
            HorizontalDivider(Modifier.padding(horizontal = 24.dp, vertical = 12.dp), color = LumoraColors.Outline)
            // The usual way round for this field comes first.
            val orders = listOf(sort.field.defaultDescending, !sort.field.defaultDescending)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                orders.forEachIndexed { index, descending ->
                    SegmentedButton(
                        selected = sort.descending == descending,
                        onClick = { onChange(sort.copy(descending = descending)) },
                        shape = SegmentedButtonDefaults.itemShape(index, orders.size),
                        modifier = Modifier.heightIn(min = 48.dp),
                        colors = SegmentedButtonDefaults.colors(
                            activeContainerColor = LumoraColors.Accent, activeContentColor = LumoraColors.OnAccent,
                            activeBorderColor = LumoraColors.Accent, inactiveContainerColor = Color.Transparent,
                            inactiveContentColor = LumoraColors.TextPrimary)
                    ) { Text(sort.field.orderLabel(descending), maxLines = 1) }
                }
            }
        }
    }
}

// ---- Day headers -------------------------------------------------------------------------------------

/** "Today | Hyderabad, Telangana": a day's title with its place, or its albums when no place is known. */
@Composable
fun DayHeader(title: String, label: String?) {
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 16.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = LumoraColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        if (!label.isNullOrBlank()) {
            Spacer(Modifier.width(10.dp))
            Box(Modifier.width(1.dp).height(14.dp).background(LumoraColors.TextMuted))
            Spacer(Modifier.width(10.dp))
            Text(label, color = LumoraColors.TextSecondary, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A gallery day's header: the place its photos were taken, worked out once and remembered while Lumora runs. */
@Composable
fun GalleryDayHeader(title: String, photos: List<GalleryPhoto>, showAlbums: Boolean) {
    val context = LocalContext.current
    val key = remember(photos, showAlbums) { DayLabels.key(photos, showAlbums) }
    var label by remember(key) { mutableStateOf(DayLabels.cached(key)) }
    LaunchedEffect(key) {
        if (label == null) {
            // Headers that only flash by while scrolling never start reading files.
            delay(250)
            label = DayLabels.label(context, key, photos, showAlbums)
        }
    }
    DayHeader(title, label)
}

/**
 * Works out what goes beside a day's title. Places come from the photos' own GPS data, read
 * only when Lumora may see photo locations, and named by Android's Geocoder. When none of the
 * day's photos has a place, the albums they are in stand in.
 */
object DayLabels {
    private val labels = LruCache<String, String>(1024)
    private val coords = LruCache<String, DoubleArray>(4096)
    private val places = LruCache<String, PlaceNames.Parts>(512)
    private val NONE = DoubleArray(0)
    private val geocoder = Semaphore(2)
    private val reader = Semaphore(3)

    fun key(photos: List<GalleryPhoto>, showAlbums: Boolean): String =
        "$showAlbums:${photos.size}:${photos.firstOrNull()?.key}:${photos.lastOrNull()?.key}"

    fun cached(key: String): String? = labels.get(key)

    suspend fun label(context: Context, key: String, photos: List<GalleryPhoto>, showAlbums: Boolean): String {
        val albums = if (showAlbums) photos.map { it.albumName }.filter { it.isNotBlank() }.distinct().take(2).joinToString(", ") else ""
        if (!canReadLocation(context)) return albums.also { labels.put(key, it) }
        val sample = sample(photos.filter { !it.isVideo }, 6)
        val found = mutableListOf<PlaceNames.Parts>()
        var lookupFailed = false
        sample.forEach { photo ->
            val ll = reader.withPermit { withContext(Dispatchers.IO) { latLong(context, photo) } } ?: return@forEach
            val cell = "${(ll[0] * 100).roundToLong()}:${(ll[1] * 100).roundToLong()}"
            val parts = places.get(cell) ?: geocoder.withPermit {
                Places.lookup(context, ll[0], ll[1])?.let { a ->
                    PlaceNames.Parts(a.locality ?: a.subAdminArea, a.adminArea, a.countryName).also { places.put(cell, it) }
                }
            }
            if (parts != null) found += parts else lookupFailed = true
        }
        val label = PlaceNames.label(found) ?: albums
        // A failed lookup (often no internet) is tried again next time the day shows.
        if (!lookupFailed || found.isNotEmpty()) labels.put(key, label)
        return label
    }

    private fun <T> sample(items: List<T>, count: Int): List<T> {
        if (items.size <= count) return items
        return (0 until count).map { items[it * (items.size - 1) / (count - 1)] }.distinct()
    }

    private fun canReadLocation(context: Context): Boolean = Build.VERSION.SDK_INT < 29 ||
        context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Latitude and longitude from the photo's EXIF, or null when it has none. */
    private fun latLong(context: Context, photo: GalleryPhoto): DoubleArray? {
        coords.get(photo.key)?.let { return if (it.isEmpty()) null else it }
        val read = runCatching {
            val uri = photo.uri
            if (uri.scheme == "file") ExifInterface(File(uri.path ?: return@runCatching null)).latLong
            else {
                val source: Uri = if (Build.VERSION.SDK_INT >= 29 && uri.authority == MediaStore.AUTHORITY) MediaStore.setRequireOriginal(uri) else uri
                context.contentResolver.openFileDescriptor(source, "r")?.use { ExifInterface(it.fileDescriptor).latLong }
            }
        }.getOrNull()
        val valid = read?.takeIf { ll ->
            ll.size >= 2 && !ll[0].isNaN() && !ll[1].isNaN() && !(ll[0] == 0.0 && ll[1] == 0.0) &&
                ll[0] in -90.0..90.0 && ll[1] in -180.0..180.0
        }
        coords.put(photo.key, valid ?: NONE)
        return valid
    }
}

/** A private day's header shows the folders its items came from, when the album holds more than one. Never a place. */
fun privateDayLabel(items: List<PrivateSpaceStore.Item>): String =
    items.map { it.relativePath.trim('/').substringAfterLast('/') }.filter { it.isNotBlank() }
        .distinctBy { it.lowercase(Locale.ROOT) }.take(2).joinToString(", ")

// ---- Drag to select ----------------------------------------------------------------------------------

/**
 * Long-press a tile to select it, then keep the finger down and slide: every tile between the
 * one pressed and the one under the finger is selected. Sliding back unselects them again.
 * Starting on a tile that is already selected unselects the range instead. Near the top or
 * bottom edge the grid scrolls on its own.
 *
 * [keys] are the grid's tile keys in the order shown (headers left out); [selected] is
 * changed in place. Tiles should not handle long presses themselves.
 */
@Composable
fun Modifier.dragToSelect(
    gridState: LazyGridState,
    keys: List<String>,
    selected: MutableList<String>,
    startPadding: Dp = 0.dp
): Modifier {
    val view = LocalView.current
    val latestKeys by rememberUpdatedState(keys)
    val indexByKey = remember(keys) { HashMap<Any, Int>(keys.size * 2).also { map -> keys.forEachIndexed { i, k -> map[k] = i } } }
    val latestIndex by rememberUpdatedState(indexByKey)
    val session = remember { DragSession() }
    var scrollSpeed by remember { mutableFloatStateOf(0f) }

    fun indexAt(point: Offset, startPx: Float): Int? {
        val info = gridState.layoutInfo
        // Item offsets leave out the grid's content padding; pointer positions include it.
        val x = point.x - startPx
        val y = point.y - info.beforeContentPadding
        val item = info.visibleItemsInfo.firstOrNull {
            x >= it.offset.x && x < it.offset.x + it.size.width && y >= it.offset.y && y < it.offset.y + it.size.height
        } ?: return null
        return latestIndex[item.key]
    }

    LaunchedEffect(scrollSpeed != 0f) {
        while (isActive && scrollSpeed != 0f) {
            gridState.scrollBy(scrollSpeed)
            val point = session.lastPoint
            val index = point?.let { indexAt(it, session.startPx) }
            if (index != null && session.extendTo(index, latestKeys, selected)) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            withFrameNanos { }
        }
    }

    return this.pointerInput(gridState) {
        val edge = 80.dp.toPx()
        val maxSpeed = 22.dp.toPx()
        val startPx = startPadding.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val startIndex = indexAt(down.position, startPx) ?: return@awaitEachGesture
            // Wait for a long press. Lifting, a second finger or moving first (a scroll or a
            // tap) leaves the gesture to the grid and the tiles as usual.
            val interrupted = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                var stop = false
                while (!stop) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id }
                    stop = event.changes.size > 1 || change == null || !change.pressed || change.isConsumed ||
                        (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                }
                true
            }
            if (interrupted != null) return@awaitEachGesture
            val keysNow = latestKeys
            if (startIndex !in keysNow.indices) return@awaitEachGesture
            session.start(startIndex, keysNow, selected, startPx)
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id }
                    // From here the finger only selects: the tiles don't see a tap and the grid doesn't scroll.
                    event.changes.forEach { it.consume() }
                    if (change == null || !change.pressed) break
                    session.lastPoint = change.position
                    indexAt(change.position, startPx)?.let { index ->
                        if (session.extendTo(index, latestKeys, selected)) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    val y = change.position.y
                    val height = size.height.toFloat()
                    scrollSpeed = when {
                        y < edge -> -maxSpeed * min(1f, (edge - y) / edge)
                        y > height - edge -> maxSpeed * min(1f, (y - (height - edge)) / edge)
                        else -> 0f
                    }
                }
            } finally {
                scrollSpeed = 0f
                session.end()
            }
        }
    }
}

/** One long-press-and-slide: where it started, what was selected before it, and the range it covers now. */
private class DragSession {
    private var anchor = -1
    private var last = -1
    private var selecting = true
    private var before: Set<String> = emptySet()
    private val now = HashSet<String>()
    var lastPoint: Offset? = null
    var startPx = 0f

    fun start(index: Int, keys: List<String>, selected: MutableList<String>, startPx: Float) {
        this.startPx = startPx
        before = selected.toHashSet()
        now.clear(); now.addAll(before)
        selecting = keys[index] !in before
        anchor = index
        last = index
        set(keys[index], selecting, selected)
    }

    /** Moves the range's far end to [index]. Returns true when the selection changed. */
    fun extendTo(index: Int, keys: List<String>, selected: MutableList<String>): Boolean {
        if (anchor < 0 || index == last) return false
        val oldRange = min(anchor, last)..max(anchor, last)
        val newRange = min(anchor, index)..max(anchor, index)
        var changed = false
        for (i in min(oldRange.first, newRange.first)..max(oldRange.last, newRange.last)) {
            val key = keys.getOrNull(i) ?: continue
            val want = if (i in newRange) selecting else key in before
            if (set(key, want, selected)) changed = true
        }
        last = index
        return changed
    }

    fun end() { anchor = -1; last = -1; lastPoint = null; before = emptySet(); now.clear() }

    private fun set(key: String, on: Boolean, selected: MutableList<String>): Boolean {
        if (on == (key in now)) return false
        if (on) { now.add(key); selected.add(key) } else { now.remove(key); selected.remove(key) }
        return true
    }
}
