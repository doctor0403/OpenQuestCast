package com.openquestcast.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val BgDeep = Color(0xFF0B0F19)
val BgCard = Color(0xFF141B2D)
val BgCardElevated = Color(0xFF1B243B)
val BorderSubtle = Color(0xFF26324D)
val AccentCyan = Color(0xFF38BDF8)
val AccentIndigo = Color(0xFF818CF8)
val StatusLive = Color(0xFF10B981)
val StatusWarning = Color(0xFFF59E0B)
val StatusError = Color(0xFFEF4444)
val TextPrimary = Color(0xFFF8FAFC)
val TextSecondary = Color(0xFF94A3B8)

private val OpenCastColorScheme = darkColorScheme(
    primary = AccentCyan,
    onPrimary = Color(0xFF04131E),
    secondary = AccentIndigo,
    onSecondary = Color.White,
    background = BgDeep,
    onBackground = TextPrimary,
    surface = BgCard,
    onSurface = TextPrimary,
    surfaceVariant = BgCardElevated,
    onSurfaceVariant = TextSecondary,
    outline = BorderSubtle,
    error = StatusError
)

@Composable
fun OpenQuestCastTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = OpenCastColorScheme,
        content = content
    )
}
