package com.zayan.beam.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val BgDark = Color(0xFF0F1115)
val CardDark = Color(0xFF181B21)
val CardElevated = Color(0xFF21252D)
val AccentCyan = Color(0xFF22D3EE)
val AccentGreen = Color(0xFF10B981)
val TextMuted = Color(0xFF8B93A1)

private val BeamColors = darkColorScheme(
    primary = AccentCyan,
    onPrimary = Color(0xFF081216),
    secondary = AccentGreen,
    background = BgDark,
    onBackground = Color(0xFFF3F5F9),
    surface = CardDark,
    onSurface = Color(0xFFF3F5F9),
    surfaceVariant = CardElevated,
    onSurfaceVariant = TextMuted
)

@Composable
fun BeamTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = BeamColors, content = content)
}
