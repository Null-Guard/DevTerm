package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.dp

val LocalTerminalTheme = staticCompositionLocalOf { TerminalColorTheme.OLED_BLACK }

val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(10.dp),
    large = RoundedCornerShape(14.dp),
    extraLarge = RoundedCornerShape(20.dp)
)

@Composable
fun DebTermTheme(
    terminalTheme: TerminalColorTheme = TerminalColorTheme.OLED_BLACK,
    content: @Composable () -> Unit
) {
    val colorScheme = darkColorScheme(
        primary = terminalTheme.accent,
        onPrimary = ObsidianBg,
        primaryContainer = AccentMintDim,
        onPrimaryContainer = terminalTheme.accent,
        secondary = TextSecondary,
        onSecondary = ObsidianBg,
        secondaryContainer = SurfaceElevated3,
        onSecondaryContainer = TextPrimary,
        tertiary = StatusInfo,
        onTertiary = ObsidianBg,
        background = ObsidianBg,
        onBackground = TextPrimary,
        surface = SurfaceElevated1,
        onSurface = TextPrimary,
        surfaceVariant = SurfaceElevated2,
        onSurfaceVariant = TextSecondary,
        surfaceContainerLowest = ObsidianBg,
        surfaceContainerLow = SurfaceElevated1,
        surfaceContainer = SurfaceElevated2,
        surfaceContainerHigh = SurfaceElevated3,
        surfaceContainerHighest = SurfaceElevated3,
        outline = HairlineBorder,
        outlineVariant = HairlineSubtle,
        error = StatusError,
        onError = ObsidianBg
    )

    CompositionLocalProvider(LocalTerminalTheme provides terminalTheme) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = AppTypography,
            shapes = AppShapes,
            content = content
        )
    }
}
