package io.github.sparkcyf.voicesipagent.app

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

// Palette shared with the Mizan brand mark and the voice gateway pages, so
// every Mizan app reads as the same product.
val MizanNavyDeep = Color(0xFF071F35)
val MizanNavy = Color(0xFF0B2D4B)
val MizanTeal = Color(0xFF009090)
val MizanTealBright = Color(0xFF30C0B0)
val MizanCyan = Color(0xFF7CE8F3)
val MizanCream = Color(0xFFF7F9FC)
val MizanInk = Color(0xFF18212F)
val MizanSlate = Color(0xFF64748B)

fun mizanColorScheme(darkTheme: Boolean) = if (darkTheme) darkColorScheme(
    primary = MizanTealBright,
    onPrimary = MizanNavyDeep,
    secondary = MizanCyan,
    onSecondary = MizanNavyDeep,
    background = MizanNavyDeep,
    onBackground = MizanCream,
    surface = MizanNavy,
    onSurface = MizanCream,
    surfaceVariant = Color(0xFF123B5C),
    onSurfaceVariant = Color(0xFFD1DFEE),
) else lightColorScheme(
    primary = MizanTeal,
    onPrimary = Color.White,
    secondary = Color(0xFF087E8B),
    onSecondary = Color.White,
    background = MizanCream,
    onBackground = MizanInk,
    surface = Color.White,
    onSurface = MizanInk,
    surfaceVariant = Color(0xFFD1DFEE),
    onSurfaceVariant = MizanSlate,
)
