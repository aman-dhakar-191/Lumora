package com.aman.lumora

import android.content.Context
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** One labelled action in a bottom bar. */
@Composable
fun RowScope.BarAction(icon: ImageVector, label: String, tint: Color = LumoraColors.TextPrimary, onClick: () -> Unit) {
    Column(
        Modifier.weight(1f).heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
        Spacer(Modifier.height(4.dp))
        Text(label, color = tint, fontSize = 12.sp, textAlign = TextAlign.Center, lineHeight = 14.sp)
    }
}

/** The one look for a selected tile, in the gallery, Private Space and its picker. */
@Composable
fun SelectionCheck(selected: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.padding(6.dp).size(22.dp).clip(CircleShape)
        .background(if (selected) LumoraColors.Accent else Color.Black.copy(alpha = 0.35f))
        .border(2.dp, Color.White, CircleShape), contentAlignment = Alignment.Center) {
        if (selected) Icon(Icons.Rounded.Check, null, tint = LumoraColors.OnAccent, modifier = Modifier.size(15.dp))
    }
}

/** How big photo tiles are on every grid; pinching a grid steps through the sizes. */
object GridTileSize {
    private val sizes = listOf(84, 112, 170)
    private val state = mutableStateOf<Int?>(null)
    private fun prefs(context: Context) = context.getSharedPreferences("lumora_settings", Context.MODE_PRIVATE)

    fun current(context: Context): Int = state.value ?: prefs(context).getInt("grid_tile_dp", 112)

    /** Returns true when the size changed. Spreading fingers ([bigger]) means fewer, larger tiles. */
    fun step(context: Context, bigger: Boolean): Boolean {
        val now = current(context)
        val index = sizes.indexOf(now).takeIf { it >= 0 } ?: 1
        val next = sizes[(index + if (bigger) 1 else -1).coerceIn(0, sizes.lastIndex)]
        if (next == now) return false
        state.value = next
        prefs(context).edit().putInt("grid_tile_dp", next).apply()
        return true
    }
}

fun Modifier.pinchToResizeGrid(): Modifier = composed {
    val context = LocalContext.current
    val view = LocalView.current
    pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var zoom = 1f
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.count { it.pressed } >= 2) {
                    zoom *= event.calculateZoom()
                    if (zoom > 1.25f || zoom < 0.8f) {
                        if (GridTileSize.step(context, bigger = zoom > 1f)) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        zoom = 1f
                    }
                    // Two fingers resize; the grid doesn't scroll and no tile is tapped.
                    event.changes.forEach { it.consume() }
                }
            } while (event.changes.any { it.pressed })
        }
    }
}

/** Placeholder tiles while the library loads. Nothing shows for the first 0.3 s, so a quick load doesn't flicker. */
@Composable
fun SkeletonGrid(modifier: Modifier = Modifier) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(300); show = true }
    if (!show) return
    Column(modifier.padding(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        repeat(5) {
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                repeat(3) { Box(Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(4.dp)).background(LumoraColors.SurfaceHigh)) }
            }
        }
    }
}

/** An album's actions in a bottom sheet: the same list wherever the album is. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActionSheet(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = LumoraColors.SurfaceHigh) {
        Text(title, color = LumoraColors.TextPrimary, fontSize = 18.sp, maxLines = 1,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        content()
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
fun SheetRow(icon: ImageVector, label: String, tint: Color = LumoraColors.TextPrimary, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 24.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = tint)
        Spacer(Modifier.width(16.dp))
        Text(label, color = tint, fontSize = 16.sp)
    }
}
