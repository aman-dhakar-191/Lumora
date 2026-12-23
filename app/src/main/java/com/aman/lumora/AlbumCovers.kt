package com.aman.lumora

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Covers chosen for gallery albums (phone, hidden and Lumora albums): album key to the chosen
 * item's key, kept beside the pinned albums. When the chosen item is gone the album falls back
 * to its usual cover. Private Space albums never come here: their covers live in the encrypted
 * Private Space index.
 */
object AlbumCovers {
    private const val PREFS = "lumora_album_preferences"
    private const val PREFIX = "cover:"

    fun all(context: Context): Map<String, String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.mapNotNull { (key, value) ->
            if (key.startsWith(PREFIX) && value is String) key.removePrefix(PREFIX) to value else null
        }.toMap()

    /** Saves [itemKey] as [albumKey]'s cover, or goes back to the usual cover when it is null. */
    fun set(context: Context, albumKey: String, itemKey: String?) {
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (itemKey == null) edit.remove(PREFIX + albumKey) else edit.putString(PREFIX + albumKey, itemKey)
        edit.apply()
    }
}

/**
 * Full screen grid for picking an album's cover. Drawn inside the app's own window (not a dialog),
 * so the window's screenshot protection covers it too. [tile] draws one item filling its cell.
 */
@Composable
fun <T> CoverPickerScreen(
    albumName: String,
    items: List<T>,
    keyOf: (T) -> String,
    nameOf: (T) -> String,
    currentKey: String?,
    chosen: Boolean,
    onPick: (T) -> Unit,
    onUseDefault: () -> Unit,
    onClose: () -> Unit,
    tile: @Composable (T) -> Unit
) {
    BackHandler(onBack = onClose)
    // Blocks touches from reaching the screen underneath.
    Box(Modifier.fillMaxSize().background(LumoraColors.Background)
        .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.Rounded.ArrowBack, "Back", tint = LumoraColors.TextPrimary) }
                Column(Modifier.weight(1f)) {
                    Text("Choose cover", color = LumoraColors.TextPrimary, fontSize = 22.sp, fontFamily = TitleFont,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(albumName, color = LumoraColors.TextSecondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (chosen) TextButton(onClick = onUseDefault) {
                    Icon(Icons.Rounded.Restore, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Default")
                }
            }
            if (items.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("This album is empty", color = LumoraColors.TextSecondary, fontSize = 14.sp)
                }
            } else Box(Modifier.fillMaxSize().navigationBarsPadding()) {
            val coverGrid = rememberLazyGridState()
            LazyVerticalGrid(GridCells.Fixed(3), Modifier.fillMaxSize(), state = coverGrid,
                contentPadding = PaddingValues(3.dp),
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(3.dp),
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(3.dp)) {
                items(items, key = keyOf) { item ->
                    val isCurrent = keyOf(item) == currentKey
                    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(4.dp))
                        .then(if (isCurrent) Modifier.border(3.dp, LumoraColors.Accent, RoundedCornerShape(4.dp)) else Modifier)
                        .clickable { onPick(item) }
                        .semantics { contentDescription = (if (isCurrent) "Current cover: " else "Use as cover: ") + nameOf(item) }) {
                        tile(item)
                        if (isCurrent) Icon(Icons.Rounded.CheckCircle, null, tint = LumoraColors.Accent,
                            modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(22.dp))
                    }
                }
            }
            TimelineScroller(rememberGridSource(coverGrid))
            }
        }
    }
}
