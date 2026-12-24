package com.aman.lumora

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.Path
import kotlin.math.PI
import kotlin.math.sin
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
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
fun RowScope.BarAction(icon: ImageVector, label: String, tint: Color = LumoraColors.TextPrimary, enabled: Boolean = true, onClick: () -> Unit) {
    Column(
        Modifier.weight(1f).heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).alpha(if (enabled) 1f else 0.38f).padding(vertical = 6.dp),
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

/**
 * Search in place of a title bar: back, the field and a clear button. It takes the keyboard when
 * it opens empty; coming back to a search already typed leaves the results in view.
 */
@Composable
fun SearchTopBar(value: String, onValueChange: (String) -> Unit, placeholder: String, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(Unit) { if (value.isEmpty()) focus.requestFocus() }
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClose) { Icon(Icons.Rounded.ArrowBack, "Close search", tint = LumoraColors.TextPrimary) }
        BasicTextField(
            value = value, onValueChange = onValueChange,
            modifier = Modifier.weight(1f).focusRequester(focus),
            textStyle = TextStyle(color = LumoraColors.TextPrimary, fontSize = 16.sp, fontFamily = BodyFont),
            cursorBrush = SolidColor(LumoraColors.Accent),
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
            decorationBox = { field ->
                Row(Modifier.heightIn(min = 48.dp).clip(CircleShape).background(LumoraColors.SurfaceHigh).padding(start = 18.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        if (value.isEmpty()) Text(placeholder, color = LumoraColors.TextMuted, fontSize = 16.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        field()
                    }
                    if (value.isNotEmpty()) IconButton(onClick = { onValueChange("") }) {
                        Icon(Icons.Rounded.Close, "Clear search", tint = LumoraColors.TextSecondary)
                    } else Spacer(Modifier.width(18.dp))
                }
            }
        )
    }
}

/** A filter or choice chip, fully round like every button. */
@Composable
fun PillChip(label: String, selected: Boolean, leading: ImageVector? = null, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(label, maxLines = 1) },
        leadingIcon = leading?.let { icon -> { Icon(icon, null, Modifier.size(16.dp)) } },
        shape = CircleShape, border = null,
        colors = FilterChipDefaults.filterChipColors(containerColor = LumoraColors.SurfaceHigh, labelColor = LumoraColors.TextPrimary,
            selectedContainerColor = LumoraColors.Accent, selectedLabelColor = LumoraColors.OnAccent,
            selectedLeadingIconColor = LumoraColors.OnAccent))
}

/** One choice of several in a bottom sheet, ticked when it is the current one. */
@Composable
fun SheetChoice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
        .padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = if (selected) LumoraColors.Accent else LumoraColors.TextPrimary, fontSize = 16.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, modifier = Modifier.weight(1f))
        if (selected) Icon(Icons.Rounded.Check, null, tint = LumoraColors.Accent)
    }
}

/** An album's actions in a bottom sheet: the same list wherever the album is. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActionSheet(title: String, onDismiss: () -> Unit, fullHeight: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = LumoraColors.SurfaceHigh,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = fullHeight)) {
        Text(title, color = LumoraColors.TextPrimary, fontSize = 18.sp, fontFamily = TitleFont, maxLines = 1,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        content()
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
fun SheetRow(icon: ImageVector, label: String, tint: Color = LumoraColors.TextPrimary, enabled: Boolean = true, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .alpha(if (enabled) 1f else 0.38f).padding(horizontal = 24.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = tint)
        Spacer(Modifier.width(16.dp))
        Text(label, color = tint, fontSize = 16.sp)
    }
}

/** Progress drawn as the thing itself filling up with water in the accent colour. */
@Composable
fun FillTile(fraction: Float, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    // With the phone's animations off there is no wave, and the level moves in 5% steps.
    val still = remember { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
    val target = fraction.coerceIn(0f, 1f).let { if (still) (it * 20).toInt() / 20f else it }
    val level by animateFloatAsState(target, spring(dampingRatio = 1f, stiffness = 200f), label = "fillLevel")
    val phase by rememberInfiniteTransition(label = "fillWave").animateFloat(0f, (2 * PI).toFloat(),
        infiniteRepeatable(tween(1400, easing = LinearEasing)), label = "fillPhase")
    val water = LumoraColors.Accent
    Canvas(modifier.clip(RoundedCornerShape(16.dp)).background(LumoraColors.SurfaceHigh)) {
        val wave = if (still || level < 0.05f || level > 0.95f) 0f else 4.dp.toPx()
        val top = size.height * (1f - level)
        val path = Path().apply {
            moveTo(0f, size.height)
            for (step in 0..24) {
                val x = size.width * step / 24f
                lineTo(x, top + wave * sin(phase + 2 * PI.toFloat() * step / 24f))
            }
            lineTo(size.width, size.height)
            close()
        }
        drawPath(path, water)
    }
}

/** Title bar for a full-screen picker or sub-screen: back (or close), the title and one line under it. */
@Composable
fun PickerTopBar(title: String, subtitle: String, icon: ImageVector = Icons.Rounded.ArrowBack, iconLabel: String = "Back",
                 onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(icon, iconLabel, tint = LumoraColors.TextPrimary) }
        Column(Modifier.weight(1f)) {
            Text(title, color = LumoraColors.TextPrimary, fontSize = 22.sp, fontFamily = TitleFont,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = LumoraColors.TextSecondary, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        actions()
    }
}

/** The confirm button of a dialog that deletes something: the one place Delete is a filled red button. */
@Composable
fun DangerButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp),
        colors = ButtonDefaults.buttonColors(containerColor = LumoraColors.Danger, contentColor = LumoraColors.Background)) {
        Text(label, fontWeight = FontWeight.SemiBold)
    }
}
