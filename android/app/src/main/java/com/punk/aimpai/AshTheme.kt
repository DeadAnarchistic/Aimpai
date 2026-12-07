package com.punk.aimpai

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val AshBackground = Color(0xFF111214)
val AshSurface = Color(0xFF1A1C20)
val AshSurfaceElevated = Color(0xFF22252B)
val AshBorder = Color(0xFF2E323B)

val EmberAmber = Color(0xFFE87A3E)
val EmberAmberDim = Color(0xFF9E4E24)
val StaticCyan = Color(0xFF4FA3A5)
val DangerRust = Color(0xFFD9534F)

val AshTextPrimary = Color(0xFFEAE6DF)
val AshTextSecondary = Color(0xFF8E929B)

// Алиасы для совместимости со всеми экранами (новая палитра AshFM)
val BgDark = AshBackground
val CardDark = AshSurface
val AccentYellow = EmberAmber
val TextPrimary = AshTextPrimary
val TextSecondary = AshTextSecondary
val OnlineGreen = StaticCyan
val OfflineGray = Color(0xFF636873)

val AshDarkColorScheme = darkColorScheme(
    primary = EmberAmber,
    onPrimary = Color(0xFF141210),
    primaryContainer = EmberAmberDim,
    onPrimaryContainer = AshTextPrimary,
    secondary = StaticCyan,
    onSecondary = Color(0xFF0E1718),
    secondaryContainer = Color(0xFF1E3538),
    onSecondaryContainer = AshTextPrimary,
    background = AshBackground,
    onBackground = AshTextPrimary,
    surface = AshSurface,
    onSurface = AshTextPrimary,
    surfaceVariant = AshSurfaceElevated,
    onSurfaceVariant = AshTextSecondary,
    outline = AshBorder,
    error = DangerRust
)

@Composable
fun AshPlayerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AshDarkColorScheme,
        content = content
    )
}
