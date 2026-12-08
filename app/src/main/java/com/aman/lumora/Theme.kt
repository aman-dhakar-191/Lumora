package com.aman.lumora

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Lumora's colour tokens. Every screen reads from here instead of hard-coding hex values. */
object LumoraColors {
    val Background = Color(0xFF0F1118)
    val Surface = Color(0xFF191C26)
    val SurfaceHigh = Color(0xFF242735)
    val NavBar = Color(0xFF151821)
    val Accent = Color(0xFFC5A6FF)
    val OnAccent = Color(0xFF171421)
    val Teal = Color(0xFF9DD9CF)
    val TextPrimary = Color(0xFFF4F1FA)
    /** 7.1:1 on Surface. */
    val TextSecondary = Color(0xFFA2A7B8)
    /** 5.7:1 on Surface; the old #777D90 placeholder was 4.1:1. */
    val TextMuted = Color(0xFF8F95A7)
    val Outline = Color(0xFF303443)
    val Danger = Color(0xFFFF8A8A)
    val Scrim = Color(0xCC0F1118)
}

@Composable
fun LumoraTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            background = LumoraColors.Background,
            surface = LumoraColors.Surface,
            surfaceVariant = LumoraColors.SurfaceHigh,
            surfaceContainer = LumoraColors.SurfaceHigh,
            surfaceContainerHigh = LumoraColors.SurfaceHigh,
            surfaceContainerHighest = LumoraColors.SurfaceHigh,
            surfaceContainerLow = LumoraColors.Surface,
            primary = LumoraColors.Accent,
            onPrimary = LumoraColors.OnAccent,
            primaryContainer = LumoraColors.SurfaceHigh,
            onPrimaryContainer = LumoraColors.Accent,
            secondary = LumoraColors.Teal,
            onBackground = LumoraColors.TextPrimary,
            onSurface = LumoraColors.TextPrimary,
            onSurfaceVariant = LumoraColors.TextSecondary,
            outline = LumoraColors.Outline,
            error = LumoraColors.Danger
        ),
        content = content
    )
}

/** Small uppercase label above a group of rows. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier, trailing: @Composable (() -> Unit)? = null) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text.uppercase(), color = LumoraColors.Accent, fontSize = 11.sp, fontWeight = FontWeight.Bold,
            letterSpacing = 1.8.sp, modifier = Modifier.weight(1f))
        trailing?.invoke()
    }
}

/** Consistent text-field dialog used for naming and renaming albums. */
@Composable
fun NameDialog(title: String, initial: String, confirmLabel: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(value, { if (it.length <= 80) value = it }, singleLine = true,
                placeholder = { Text("Album name", color = LumoraColors.TextMuted) },
                shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth())
        },
        confirmButton = { TextButton(onClick = { onConfirm(value.trim()) }, enabled = value.isNotBlank()) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
