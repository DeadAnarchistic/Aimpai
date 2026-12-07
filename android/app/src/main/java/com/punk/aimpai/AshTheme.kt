package com.punk.aimpai

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val AshBackground = Color(0xFF121316)
val AshSurface = Color(0xFF191B20)
val AshSurfaceElevated = Color(0xFF21242B)
val AshBorder = Color(0xFF2B2E36)

val EmberAmber = Color(0xFFC89B6E)      // Мягкая состаренная латунь / бронза
val EmberAmberDim = Color(0xFF6E5338)
val StaticCyan = Color(0xFF769A98)      // Спокойный серо-бирюзовый (патина)
val DangerRust = Color(0xFFB85D5B)

val AshTextPrimary = Color(0xFFDCD9D2)
val AshTextSecondary = Color(0xFF858992)

val BgDark = AshBackground
val CardDark = AshSurface
val AccentYellow = EmberAmber
val TextPrimary = AshTextPrimary
val TextSecondary = AshTextSecondary
val OnlineGreen = StaticCyan
val OfflineGray = Color(0xFF5D616B)

val AshDarkColorScheme = darkColorScheme(
    primary = EmberAmber,
    onPrimary = Color(0xFF161412),
    primaryContainer = EmberAmberDim,
    onPrimaryContainer = AshTextPrimary,
    secondary = StaticCyan,
    onSecondary = Color(0xFF111616),
    secondaryContainer = Color(0xFF243332),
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
    MaterialTheme(colorScheme = AshDarkColorScheme, content = content)
}
