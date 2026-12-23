package com.aman.lumora

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** One set of colour roles, from the shared app design system. Only the accent is Lumora's own. */
data class LumoraPalette(
    val background: Color, val surface: Color, val surfaceContainer: Color, val surfaceHigh: Color,
    val accent: Color, val onAccent: Color, val success: Color,
    val text: Color, val textSecondary: Color, val textMuted: Color,
    val outline: Color, val outlineVariant: Color, val danger: Color
)

val LightPalette = LumoraPalette(
    background = Color(0xFFF7F7FA), surface = Color(0xFFFFFFFF), surfaceContainer = Color(0xFFF0F0F5),
    surfaceHigh = Color(0xFFE9E9F0), accent = Color(0xFF6A3FC8), onAccent = Color(0xFFFFFFFF), success = Color(0xFF187044),
    text = Color(0xFF1A1B22), textSecondary = Color(0xFF4B4E5C), textMuted = Color(0xFF5E6172),
    outline = Color(0xFF767A8C), outlineVariant = Color(0xFFDCDDE5), danger = Color(0xFFBA1A1A)
)

val DarkPalette = LumoraPalette(
    background = Color(0xFF0F1118), surface = Color(0xFF181B24), surfaceContainer = Color(0xFF1F2330),
    surfaceHigh = Color(0xFF272B3A), accent = Color(0xFFC5A6FF), onAccent = Color(0xFF0F1118), success = Color(0xFF5FD39A),
    text = Color(0xFFF2F1F7), textSecondary = Color(0xFFA8ACBD), textMuted = Color(0xFF8F95A7),
    outline = Color(0xFF7A8096), outlineVariant = Color(0xFF2C3040), danger = Color(0xFFFF8A8A)
)

/** Lumora's colour tokens. Every screen reads from here; they follow the phone's light or dark setting. */
object LumoraColors {
    var palette by mutableStateOf(DarkPalette)
    val Background get() = palette.background
    val Surface get() = palette.surface
    val SurfaceHigh get() = palette.surfaceHigh
    val NavBar get() = palette.surface
    val Accent get() = palette.accent
    val OnAccent get() = palette.onAccent
    val Teal get() = palette.success
    val TextPrimary get() = palette.text
    val TextSecondary get() = palette.textSecondary
    val TextMuted get() = palette.textMuted
    /** Borders and dividers. */
    val Outline get() = palette.outlineVariant
    val Danger get() = palette.danger
    /** Behind controls over a photo or video, the same in light and dark. */
    val Scrim = Color(0xCC0F1118)
}

// Outfit for titles, Manrope for everything else: variable fonts (OFL, see licenses/fonts).
@OptIn(ExperimentalTextApi::class)
private fun variable(res: Int, weight: Int) =
    Font(res, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)))

val TitleFont = FontFamily(variable(R.font.outfit, 500), variable(R.font.outfit, 600), variable(R.font.outfit, 700))
val BodyFont = FontFamily(variable(R.font.manrope, 400), variable(R.font.manrope, 500),
    variable(R.font.manrope, 600), variable(R.font.manrope, 700))

private fun lumoraTypography(): Typography {
    val base = Typography()
    fun TextStyle.title() = copy(fontFamily = TitleFont)
    fun TextStyle.body() = copy(fontFamily = BodyFont)
    return Typography(
        displayLarge = base.displayLarge.title(), displayMedium = base.displayMedium.title(), displaySmall = base.displaySmall.title(),
        headlineLarge = base.headlineLarge.title(), headlineMedium = base.headlineMedium.title(), headlineSmall = base.headlineSmall.title(),
        titleLarge = base.titleLarge.title(), titleMedium = base.titleMedium.body(), titleSmall = base.titleSmall.body(),
        bodyLarge = base.bodyLarge.body(), bodyMedium = base.bodyMedium.body(), bodySmall = base.bodySmall.body(),
        labelLarge = base.labelLarge.body(), labelMedium = base.labelMedium.body(), labelSmall = base.labelSmall.body()
    )
}

private fun scheme(p: LumoraPalette, dark: Boolean): ColorScheme =
    (if (dark) darkColorScheme() else lightColorScheme()).copy(
        background = p.background, surface = p.surface, surfaceVariant = p.surfaceHigh,
        surfaceContainerLow = p.surface, surfaceContainer = p.surfaceContainer,
        surfaceContainerHigh = p.surfaceHigh, surfaceContainerHighest = p.surfaceHigh,
        primary = p.accent, onPrimary = p.onAccent, primaryContainer = p.surfaceHigh, onPrimaryContainer = p.accent,
        secondary = p.success, secondaryContainer = p.surfaceHigh, onSecondaryContainer = p.text,
        onBackground = p.text, onSurface = p.text, onSurfaceVariant = p.textSecondary,
        outline = p.outline, outlineVariant = p.outlineVariant, error = p.danger
    )

@Composable
fun LumoraTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    LumoraColors.palette = if (dark) DarkPalette else LightPalette
    val typography = remember { lumoraTypography() }
    MaterialTheme(colorScheme = scheme(LumoraColors.palette, dark), typography = typography, content = content)
}

/** Photo and video viewing stays dark in both themes. */
@Composable
fun ViewerTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme(DarkPalette, dark = true), typography = MaterialTheme.typography, content = content)
}

/** A card or tile eases to 96% while pressed. Pass the same [source] to its clickable. */
@Composable
fun Modifier.pressShrink(source: MutableInteractionSource): Modifier {
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.96f else 1f, spring(dampingRatio = 0.6f, stiffness = 800f), label = "press")
    return graphicsLayer { scaleX = scale; scaleY = scale }
}

/** A short heading above a group of rows. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier, trailing: @Composable (() -> Unit)? = null) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, color = LumoraColors.Accent, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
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
                label = { Text("Album name") },
                shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth())
        },
        confirmButton = { TextButton(onClick = { onConfirm(value.trim()) }, enabled = value.isNotBlank()) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
