package com.aman.lumora

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.*

/** How many files one delete takes at most; Android's own prompt can't hold many more. */
private const val DELETE_AT_ONCE = 2000

/** The last scan and what is marked in it, kept while Lumora runs so leaving the screen loses nothing. */
class DuplicateScan {
    var running by mutableStateOf(false)
        private set
    var done by mutableIntStateOf(0)
        private set
    var total by mutableIntStateOf(0)
        private set
    /** Null until a scan finishes. */
    var groups by mutableStateOf<List<DuplicatePhotos.Group>?>(null)
        private set
    var failed by mutableStateOf(false)
        private set
    /** Keys of the copies to delete. */
    var marked by mutableStateOf<Set<String>>(emptySet())
    private var job: Job? = null
    /** Which scan is the live one, so a cancelled one that is still winding down changes nothing. */
    private var round = 0

    /** The card on the Albums tab. */
    fun label(extras: Int?): String = when {
        running -> "Scanning…"
        extras == null -> "Find exact copies"
        extras == 0 -> "None found"
        extras == 1 -> "1 extra copy"
        else -> "$extras extra copies"
    }

    fun start(scope: CoroutineScope, context: Context, photos: List<GalleryPhoto>) {
        if (running) return
        running = true; failed = false; done = 0; total = 0; groups = null; marked = emptySet()
        val app = context.applicationContext
        val mine = ++round
        job = scope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    DuplicatePhotos.scan(app, photos, check = { ensureActive() }) { d, t -> if (mine == round) { done = d; total = t } }
                }
                marked = found.flatMap { group -> group.items.drop(1).map { it.key } }.toSet()
                groups = found
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (mine == round) failed = true
            } finally {
                if (mine == round) running = false
            }
        }
    }

    fun cancel() { round++; job?.cancel(); running = false }
}

/** The groups that still have two copies in the library, without what was deleted or changed since the scan. */
fun DuplicateScan.current(photoByKey: Map<String, GalleryPhoto>): List<DuplicatePhotos.Group>? = groups?.mapNotNull { group ->
    val left = group.items.mapNotNull { item -> photoByKey[item.key]?.takeIf { it.sizeBytes == item.sizeBytes } }
    if (left.size > 1) group.copy(items = left) else null
}

@Composable
fun DuplicatesScreen(
    scan: DuplicateScan,
    groups: List<DuplicatePhotos.Group>?,
    albumsOf: (String) -> List<String>,
    onScan: () -> Unit,
    onView: (List<GalleryPhoto>, GalleryPhoto) -> Unit,
    onKeepOne: () -> Unit,
    /** The copies to delete, and for each the copy that stays. */
    onDelete: (List<GalleryPhoto>, Map<String, String>) -> Unit
) {
    val context = LocalContext.current
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
    LaunchedEffect(Unit) { if (scan.groups == null && !scan.failed) onScan() }

    when {
        scan.running -> CenterColumn {
            FillTile(if (scan.total == 0) 0f else scan.done / scan.total.toFloat(), Modifier.size(112.dp))
            Spacer(Modifier.height(16.dp))
            Text(if (scan.total == 0) "Looking for files of the same size…" else "Comparing ${minOf(scan.done + 1, scan.total)} of ${scan.total}",
                color = LumoraColors.TextSecondary, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = scan::cancel) { Text("Cancel") }
        }
        groups == null || groups.isEmpty() -> CenterColumn {
            Icon(Icons.Rounded.ContentCopy, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(48.dp))
            Spacer(Modifier.height(12.dp))
            Text(when {
                scan.failed -> "The scan stopped before it finished."
                groups == null -> "Find photos and videos that are exact copies of each other."
                else -> "No exact copies found."
            }, color = LumoraColors.TextPrimary, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
            Spacer(Modifier.height(16.dp))
            FilledTonalButton(onClick = onScan) { Text(if (groups == null) "Find duplicates" else "Scan again") }
        }
        else -> Column(Modifier.fillMaxSize()) {
            // What the button deletes: never every copy of a set, whatever is marked.
            val going = CopyRules.safeDeletions(groups.map { g -> g.items.map { it.key } }, scan.marked)
                .take(DELETE_AT_ONCE).toSet()
            val bytes = groups.sumOf { g -> g.bytes * g.items.count { it.key in going } }
            val sets = rememberLazyListState()
            Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(Modifier.fillMaxSize(), state = sets, contentPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Column {
                        Text("Each set holds the same file more than once. Tap a copy to keep or delete it. " +
                            "A copy in two folders or albums may be one you want in both.",
                            color = LumoraColors.TextSecondary, fontSize = 13.sp)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (groups.size == 1) "1 set" else "${groups.size} sets", color = LumoraColors.TextPrimary,
                                fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                            if (scan.marked.isNotEmpty()) TextButton(onClick = { scan.marked = emptySet() }) { Text("Keep all") }
                            else TextButton(onClick = { scan.marked = groups.flatMap { g -> g.items.drop(1).map { it.key } }.toSet() }) { Text("Mark extras") }
                            TextButton(onClick = onScan) { Text("Scan again") }
                        }
                    }
                }
                items(groups, key = { it.items.first().key }) { group ->
                    val keys = group.items.map { it.key }
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface).padding(vertical = 8.dp)) {
                        Text("${group.items.size} copies · ${size(group.bytes)} each", color = LumoraColors.TextMuted, fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 12.dp))
                        group.items.forEach { photo ->
                            val delete = photo.key in scan.marked && !keys.all { it in scan.marked }
                            CopyRow(photo, albumsOf(photo.key), delete, onView = { onView(group.items, photo) }) {
                                when {
                                    delete -> scan.marked = scan.marked - photo.key
                                    keys.count { it !in scan.marked } <= 1 -> onKeepOne()
                                    else -> scan.marked = scan.marked + photo.key
                                }
                            }
                        }
                    }
                }
            }
            TimelineScroller(rememberListSource(sets))
            }
            Button(
                onClick = {
                    val copies = groups.flatMap { g -> g.items.filter { it.key in going } }
                    val standIns = groups.flatMap { g ->
                        val kept = g.items.firstOrNull { it.key !in going } ?: return@flatMap emptyList()
                        g.items.filter { it.key in going }.map { it.key to kept.key }
                    }.toMap()
                    onDelete(copies, standIns)
                },
                enabled = going.isNotEmpty(),
                colors = ButtonDefaults.buttonColors(containerColor = LumoraColors.Danger, contentColor = LumoraColors.Background),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp).heightIn(min = 52.dp)
            ) {
                Text(when (going.size) {
                    0 -> "Nothing marked"
                    1 -> "Delete 1 copy · ${size(bytes)}"
                    else -> "Delete ${going.size} copies · ${size(bytes)}"
                }, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun CenterColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().padding(28.dp), verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally, content = content)
}

/** One copy: its picture (tap to look), where it is, and whether it stays. Tapping the rest of the row changes that. */
@Composable
private fun CopyRow(photo: GalleryPhoto, albums: List<String>, delete: Boolean, onView: () -> Unit, onToggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value = delete, role = Role.Checkbox, onValueChange = { onToggle() })
        .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(64.dp).clip(RoundedCornerShape(12.dp)).background(LumoraColors.SurfaceHigh)
            .clickable(onClickLabel = "View ${photo.name}", onClick = onView)) {
            AsyncImage(photo.uri, photo.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            if (photo.isVideo) VideoDurationBadge(rememberVideoDuration(photo), Modifier.align(Alignment.BottomEnd).padding(4.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(photo.name, color = LumoraColors.TextPrimary, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // Two folders can share a path on different storage (Dual apps, SD card), so say which.
            val storage = listOf("Dual apps", "SD card").firstOrNull { photo.albumName.endsWith("($it)") }
            val folder = photo.relativePath.ifBlank { photo.folderPath }.trim('/').ifBlank { photo.albumName }
            Text(listOfNotNull(folder, storage, if (RecentlyDeleted.isHiddenFile(photo)) "hidden" else null).joinToString(" · "),
                color = LumoraColors.TextSecondary, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 15.sp)
            if (albums.isNotEmpty()) Text("In " + albums.joinToString(", "), color = LumoraColors.TextMuted, fontSize = 12.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 15.sp)
        }
        Spacer(Modifier.width(8.dp))
        Text(if (delete) "Delete" else "Keep", color = if (delete) LumoraColors.Danger else LumoraColors.Accent,
            fontSize = 13.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(LumoraColors.SurfaceHigh).padding(horizontal = 12.dp, vertical = 6.dp))
    }
}
