package com.tessura.mobile.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.tessura.mobile.R

// Same palette as the PC app. The one addition is Ice: the tint of glass and of things that are on.
val Ink = Color(0xFF05070D)
val InkTop = Color(0xFF06142A)
val Bar = Color(0xFF080A11)
val SheetBg = Color(0xFF0B0E17)
val Line = Color(0x1AFFFFFF)
val TextPrimary = Color(0xFFECEEF2)
val TextSecondary = Color(0xFFA3A9B5)
val TextMuted = Color(0xFF7D8493)
val Paper = Color(0xFFE9EDF5)
val PaperInk = Color(0xFF0A1022)
val Ice = Color(0xFFA9CBFF)
val Ok = Color(0xFF7FD3A8)
val Warn = Color(0xFFE9BE72)
val Bad = Color(0xFFF19191)

// Names the QR scanner dialog still uses.
val ZincSurface = SheetBg
val ZincBorder = Color(0xFF2A2F36)

/** Hanken Grotesk (SIL Open Font License), bundled so the app looks the same on every phone. */
val Hanken = FontFamily(
    Font(R.font.hanken_grotesk_regular, FontWeight.Normal),
    Font(R.font.hanken_grotesk_medium, FontWeight.Medium),
    Font(R.font.hanken_grotesk_semibold, FontWeight.SemiBold),
    Font(R.font.hanken_grotesk_bold, FontWeight.Bold)
)

/** The few text styles the app uses. Numbers that change keep a fixed width ("tnum"). */
object Type {
    val title = TextStyle(fontFamily = Hanken, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, letterSpacing = (-0.02).em, color = TextPrimary)
    val sheetTitle = TextStyle(fontFamily = Hanken, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, letterSpacing = (-0.01).em, color = TextPrimary)
    val name = TextStyle(fontFamily = Hanken, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = TextPrimary)
    val label = TextStyle(fontFamily = Hanken, fontWeight = FontWeight.Medium, fontSize = 15.sp, color = TextPrimary)
    val meta = TextStyle(fontFamily = Hanken, fontWeight = FontWeight.Normal, fontSize = 13.sp, color = TextSecondary, fontFeatureSettings = "tnum")
    val button = TextStyle(fontFamily = Hanken, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = TextPrimary)
    val tab = TextStyle(fontFamily = Hanken, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = TextPrimary)
    val tag = TextStyle(fontFamily = Hanken, fontWeight = FontWeight.Bold, fontSize = 11.sp, letterSpacing = 0.05.em, color = TextMuted)
    val group = TextStyle(fontFamily = Hanken, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = TextMuted)
    val nav = TextStyle(fontFamily = Hanken, fontWeight = FontWeight.SemiBold, fontSize = 11.5.sp)
}

/** Enter, exit and press. */
val EaseOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)
/** Things already on screen that travel: the tab line, the bottom bar line. */
val EaseMove = CubicBezierEasing(0.65f, 0f, 0.35f, 1f)
/** Sheets coming up. */
val EaseDrawer = CubicBezierEasing(0.32f, 0.72f, 0f, 1f)

private val TessuraColors = darkColorScheme(
    primary = Paper,
    onPrimary = PaperInk,
    background = Ink,
    onBackground = TextPrimary,
    surface = SheetBg,
    onSurface = TextPrimary,
    surfaceVariant = SheetBg,
    onSurfaceVariant = TextSecondary,
    outline = Line,
    error = Bad,
    onError = PaperInk
)

private fun Typography.inHanken(): Typography = Typography(
    displayLarge = displayLarge.copy(fontFamily = Hanken),
    displayMedium = displayMedium.copy(fontFamily = Hanken),
    displaySmall = displaySmall.copy(fontFamily = Hanken),
    headlineLarge = headlineLarge.copy(fontFamily = Hanken),
    headlineMedium = headlineMedium.copy(fontFamily = Hanken),
    headlineSmall = headlineSmall.copy(fontFamily = Hanken),
    titleLarge = titleLarge.copy(fontFamily = Hanken),
    titleMedium = titleMedium.copy(fontFamily = Hanken),
    titleSmall = titleSmall.copy(fontFamily = Hanken),
    bodyLarge = bodyLarge.copy(fontFamily = Hanken),
    bodyMedium = bodyMedium.copy(fontFamily = Hanken),
    bodySmall = bodySmall.copy(fontFamily = Hanken),
    labelLarge = labelLarge.copy(fontFamily = Hanken),
    labelMedium = labelMedium.copy(fontFamily = Hanken),
    labelSmall = labelSmall.copy(fontFamily = Hanken)
)

@Composable
fun TessuraTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = TessuraColors, typography = Typography().inHanken(), content = content)
}
