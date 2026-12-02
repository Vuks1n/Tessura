package com.tessura.mobile.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Same world as the PC app: navy-black room, light from above, monochrome; colour only for state.
val Ink = Color(0xFF05070D)
val Panel = Color(0xFF11141B)
val PanelHigh = Color(0xFF20242C)
val Line = Color(0x14FFFFFF)
val LineStrong = Color(0x26FFFFFF)
val TextPrimary = Color(0xFFECEEF2)
val TextSecondary = Color(0xFFA3A9B5)
val TextMuted = Color(0xFF7D8493)
val Paper = Color(0xFFEEF1F6)
val TileTop = Color(0xFFF4F6FB)
val TileBottom = Color(0xFFD8DEEB)
val Ok = Color(0xFF7FD3A8)
val Warn = Color(0xFFE9BE72)
val Bad = Color(0xFFF19191)

// Names the QR scanner dialog still uses.
val ZincSurface = Panel
val ZincBorder = Color(0xFF2A2F36)

private val TessuraColors = darkColorScheme(
    primary = Paper,
    onPrimary = Ink,
    background = Ink,
    onBackground = TextPrimary,
    surface = Panel,
    onSurface = TextPrimary,
    surfaceVariant = PanelHigh,
    onSurfaceVariant = TextSecondary,
    outline = LineStrong,
    error = Bad,
    onError = Ink
)

// shortcut: uses the system font; drop Urbanist into res/font and set a Typography here to match the PC exactly.
@Composable
fun TessuraTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = TessuraColors, content = content)
}
