package dev.capturekit.sample.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.capturekit.sample.R

/** Cool slate neutrals with one indigo accent (the same as the Studio dashboard). Colour means status or action, nothing else. */
@Immutable
data class Colors(
    val bg: Color, val surface: Color, val surface2: Color, val line: Color,
    val ink: Color, val soft: Color,
    val accent: Color, val onAccent: Color, val accentSoft: Color,
    val warn: Color, val bad: Color,
)

val LightColors = Colors(
    bg = Color(0xFFF4F5F9), surface = Color(0xFFFFFFFF), surface2 = Color(0xFFECEEF4), line = Color(0xFFE2E5EE),
    ink = Color(0xFF141720), soft = Color(0xFF5C6373),
    accent = Color(0xFF4B4FD8), onAccent = Color(0xFFFFFFFF), accentSoft = Color(0xFFE5E6FB),
    warn = Color(0xFF9A5800), bad = Color(0xFFC2362B),
)

val NightColors = Colors(
    bg = Color(0xFF0B0C11), surface = Color(0xFF14161D), surface2 = Color(0xFF1D2029), line = Color(0xFF262A34),
    ink = Color(0xFFF1F2F7), soft = Color(0xFF9AA0AE),
    accent = Color(0xFF8E90FF), onAccent = Color(0xFF0E0F2E), accentSoft = Color(0xFF22244D),
    warn = Color(0xFFF2B45B), bad = Color(0xFFFF8A80),
)

@OptIn(ExperimentalTextApi::class)
private fun figtree(w: Int) = Font(R.font.figtree, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))
private val Figtree = FontFamily(figtree(400), figtree(500), figtree(600), figtree(700))

/** Type scale; `num` = tabular figures for anything that counts. */
object Type {
    private fun s(size: Int, line: Int, w: Int, track: Double = 0.0) =
        TextStyle(fontFamily = Figtree, fontSize = size.sp, lineHeight = line.sp, fontWeight = FontWeight(w), letterSpacing = track.em)
    val display = s(38, 42, 700, -0.025)
    val title = s(26, 31, 700, -0.02)
    val head = s(18, 24, 600, -0.01)
    val body = s(16, 24, 400)
    val bodyStrong = s(16, 24, 600)
    val small = s(14, 20, 400)
    val smallStrong = s(14, 20, 600)
    val tiny = s(12, 16, 500)
    val num = s(16, 22, 600).copy(fontFeatureSettings = "tnum")
    val bigNum = s(28, 32, 700, -0.02).copy(fontFeatureSettings = "tnum")
}

private val LocalColors = staticCompositionLocalOf { LightColors }

object Ck {
    val c: Colors @Composable @ReadOnlyComposable get() = LocalColors.current
}

@Composable
fun AppTheme(night: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val c = if (night) NightColors else LightColors
    val base = if (night) darkColorScheme() else lightColorScheme()
    val scheme = base.copy(
        primary = c.accent, onPrimary = c.onAccent, background = c.bg, onBackground = c.ink, surface = c.surface, onSurface = c.ink,
        surfaceVariant = c.surface2, onSurfaceVariant = c.soft, outline = c.line, outlineVariant = c.line, error = c.bad,
        surfaceContainer = c.surface, surfaceContainerHigh = c.surface, surfaceContainerLow = c.surface, secondaryContainer = c.accentSoft,
        onSecondaryContainer = c.ink,
    )
    CompositionLocalProvider(LocalColors provides c) {
        MaterialTheme(scheme, typography = Typography(bodyLarge = Type.body, bodyMedium = Type.small, labelLarge = Type.bodyStrong, titleMedium = Type.head), content = content)
    }
}
