// Clean up a backup: what it holds that this phone doesn't, to look through and remove, and the bin.
package com.aman.lumora.backup

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aman.lumora.DangerButton
import com.aman.lumora.DayGroups
import com.aman.lumora.DayHeader
import com.aman.lumora.GridSort
import com.aman.lumora.GridSortButton
import com.aman.lumora.GridSortSetting
import com.aman.lumora.GridTileSize
import com.aman.lumora.LumoraColors
import com.aman.lumora.PickerTopBar
import com.aman.lumora.PillChip
import com.aman.lumora.SelectionCheck
import com.aman.lumora.TimelineScroller
import com.aman.lumora.dragToSelect
import com.aman.lumora.pinchToResizeGrid
import com.aman.lumora.rememberGridSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

private val accessors = GridSort.Accessors<RemoteFile>(
    added = { it.meta.optLong("modified") / 1000 },
    captured = { (it.meta.optLong("taken").takeIf { t -> t > 0 } ?: it.meta.optLong("modified")) / 1000 },
    name = { CleanupEngine.name(it) },
    size = { it.size }
)

private const val DAY = 24L * 60 * 60 * 1000

@Composable
internal fun CleanupScreen(location: BackupLocation, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    val target = remember(location.id, attempt) { BackupTargets.open(context, location) }
    val previews = remember(target) { Previews(context.applicationContext, target) }
    var list by remember(target) { mutableStateOf<CleanupList?>(null) }
    var problem by remember(target) { mutableStateOf<String?>(null) }
    var step by remember(target) { mutableStateOf(Triple("Looking for ${location.name}", 0, 0)) }
    var showBin by remember { mutableStateOf(false) }
    val selected = remember(showBin, target) { mutableStateListOf<String>() }
    var confirming by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    /** Why the last removing or bringing back didn't work. */
    var notice by remember { mutableStateOf<String?>(null) }
    val metered = remember { context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered != false }
    var fetch by remember { mutableStateOf(!metered) }

    LaunchedEffect(target) {
        try {
            list = withContext(Dispatchers.IO) {
                val job = coroutineContext
                CleanupEngine.load(context, location, target, { job.ensureActive() }) { text, done, total ->
                    step = Triple(text, done, total)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = e.message ?: "Couldn't read the backup"
        }
    }

    val current = list
    val sort = GridSortSetting.current(context)
    val files = remember(current, showBin, sort) {
        sort.sort(if (showBin) current?.bin.orEmpty() else current?.items.orEmpty(), accessors)
    }
    val days = remember(files, sort) {
        if (sort.field.isDate) DayGroups.group(files, { sort.dayOf(it, accessors) ?: 0L }) else null
    }
    val keys = remember(files) { files.map { it.sha } }

    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
    val chosenBytes = files.filter { it.sha in selected }.sumOf { it.size }

    fun act() {
        val shas = selected.toList()
        val bringBack = showBin
        val before = list ?: return
        working = true
        notice = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (bringBack) CleanupEngine.bringBack(target, shas) else CleanupEngine.remove(context, location, target, shas)
                }
                val moved = shas.toHashSet()
                fun RemoteFile.at(removed: Long) = RemoteFile(sha, size, gone, meta, removed)
                list = if (bringBack) CleanupList(before.items + before.bin.filter { it.sha in moved }.map { it.at(0) },
                    before.bin.filter { it.sha !in moved }, before.binDays)
                else CleanupList(before.items.filter { it.sha !in moved },
                    before.bin + before.items.filter { it.sha in moved }.map { it.at(System.currentTimeMillis()) }, before.binDays)
                selected.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Some may have moved: read the backup again.
                notice = e.message ?: "That didn't work"
                attempt++
            } finally {
                working = false
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        PickerTopBar("Clean up", "In ${location.name}, not on this phone", onBack = onBack) {
            GridSortButton(sort) { GridSortSetting.set(context, it) }
        }
        if (current == null) {
            Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val message = problem
                if (message != null) {
                    Text(message, color = LumoraColors.TextPrimary, fontSize = 14.sp)
                    TextButton(onClick = { problem = null; attempt++ }) { Text("Try again") }
                } else {
                    Text(step.first, color = LumoraColors.TextPrimary, fontSize = 15.sp)
                    if (step.third > 0) LinearProgressIndicator({ step.second.toFloat() / step.third }, Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            return@Column
        }
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillChip("Not on this phone (${current.items.size})", !showBin) { showBin = false }
            PillChip("Bin (${current.bin.size})", showBin) { showBin = true }
        }
        val about = when {
            showBin && location.isDrive -> "Google deletes these ${current.binDays} days after they were removed. Until then they still take up space in Drive."
            showBin -> "These are deleted for good ${current.binDays} days after they were removed."
            else -> "Nothing is removed unless you remove it. This includes anything another phone backed up here."
        }
        Text(about, color = LumoraColors.TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
        notice?.let { Text(it, color = LumoraColors.Danger, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 20.dp)) }
        if (!fetch && files.any(previews::possible)) {
            TextButton(onClick = { fetch = true }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("Load previews (uses mobile data)") }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val grid = remember(showBin) { LazyGridState() }
            if (files.isEmpty()) {
                Text(if (showBin) "The bin is empty." else "Nothing to clean up: everything here is still on this phone.",
                    color = LumoraColors.TextSecondary, fontSize = 14.sp, modifier = Modifier.padding(24.dp))
            } else {
                LazyVerticalGrid(GridCells.Adaptive(GridTileSize.current(context).dp), state = grid,
                    modifier = Modifier.fillMaxSize().pinchToResizeGrid().dragToSelect(grid, keys, selected, startPadding = 3.dp),
                    contentPadding = PaddingValues(start = 3.dp, end = 3.dp, bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    fun tiles(group: List<RemoteFile>) = items(group, key = { it.sha }) { file ->
                        val left = if (!file.binned) null
                        else (current.binDays - (System.currentTimeMillis() - file.removed) / DAY).coerceAtLeast(0)
                        Tile(file, previews, fetch, file.sha in selected, left?.let { "$it days" } ?: size(file.size)) {
                            if (file.sha in selected) selected.remove(file.sha) else selected.add(file.sha)
                        }
                    }
                    if (days == null) tiles(files)
                    else days.forEach { day ->
                        item(span = { GridItemSpan(maxLineSpan) }, key = "day:${day.epochDay}:${day.items.first().sha}") {
                            DayHeader(day.title, null)
                        }
                        tiles(day.items)
                    }
                }
                TimelineScroller(rememberGridSource(grid))
            }
        }
        if (files.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                val all = selected.size == files.size
                TextButton(onClick = { selected.clear(); if (!all) selected.addAll(keys) }) { Text(if (all) "Clear" else "Select all") }
                Spacer(Modifier.weight(1f))
                Button(onClick = { if (showBin) act() else confirming = true }, enabled = selected.isNotEmpty() && !working,
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(when {
                        working -> "Working…"
                        showBin -> "Bring back ${selected.size}"
                        selected.isEmpty() -> "Remove"
                        else -> "Remove ${selected.size} · ${size(chosenBytes)}"
                    })
                }
            }
        }
    }

    if (confirming && current != null) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("Move ${selected.size} to the bin?") },
        text = {
            Text("They can be brought back for ${current.binDays} days. After that they are deleted from " +
                "${location.name} for good. Nothing on this phone changes.")
        },
        confirmButton = { DangerButton("Move to bin") { confirming = false; act() } },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } }
    )
}

@Composable
private fun Tile(file: RemoteFile, previews: Previews, fetch: Boolean, isSelected: Boolean, label: String, onClick: () -> Unit) {
    var picture by remember(file.sha) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(file.sha, fetch) {
        if (picture == null) picture = previews.load(file, fetch)
    }
    val name = CleanupEngine.name(file)
    Box(Modifier.aspectRatio(1f).background(LumoraColors.Surface)
        .clickable(role = Role.Checkbox, onClick = onClick)
        .semantics { contentDescription = name; selected = isSelected }) {
        val bitmap = picture
        if (bitmap != null) Image(bitmap.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        else Column(Modifier.align(Alignment.Center).padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(if (file.meta.optString("mime").startsWith("video/")) Icons.Rounded.PlayCircle else Icons.Rounded.Image, null,
                tint = LumoraColors.TextSecondary)
            Text(name, color = LumoraColors.TextSecondary, fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Text(label, color = Color.White, fontSize = 11.sp, modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)
            .background(Color.Black.copy(alpha = 0.55f), androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp))
        if (isSelected) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)))
            SelectionCheck(true, Modifier.align(Alignment.TopStart))
        }
    }
}
