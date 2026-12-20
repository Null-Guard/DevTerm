package com.example.ui.theme

import androidx.compose.ui.graphics.Color

// Core Chrome Palette — Precision Monochrome Dark Studio + Crisp Mint Accent
val ObsidianBg = Color(0xFF090B0E)
val SurfaceElevated1 = Color(0xFF10141A)
val SurfaceElevated2 = Color(0xFF151A22)
val SurfaceElevated3 = Color(0xFF1C232D)
val HairlineBorder = Color(0xFF252D38)
val HairlineSubtle = Color(0xFF1A2029)

val AccentMint = Color(0xFF2EE6A6)
val AccentMintDim = Color(0xFF183A31)
val AccentMintBorder = Color(0xFF2B6F5B)

val TextPrimary = Color(0xFFE6EDF3)
val TextSecondary = Color(0xFF9AA4B2)
val TextMuted = Color(0xFF6B7686)

val StatusSuccess = Color(0xFF34D399)
val StatusWarning = Color(0xFFFBBF24)
val StatusError = Color(0xFFF87171)
val StatusInfo = Color(0xFF60A5FA)

enum class TerminalColorTheme(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val background: Color,
    val surfaceBar: Color,
    val border: Color,
    val foreground: Color,
    val muted: Color,
    val accent: Color,
    val cursor: Color,
    val selection: Color,
    val ansiBlack: Color,
    val ansiRed: Color,
    val ansiGreen: Color,
    val ansiYellow: Color,
    val ansiBlue: Color,
    val ansiMagenta: Color,
    val ansiCyan: Color,
    val ansiWhite: Color,
    val ansiBrightBlack: Color
) {
    OLED_BLACK(
        id = "oled_black",
        displayName = "OLED Black",
        subtitle = "True black · crisp mint",
        background = Color(0xFF000000),
        surfaceBar = Color(0xFF0A0D10),
        border = Color(0xFF1F2630),
        foreground = Color(0xFFE6EDF3),
        muted = Color(0xFF7D8590),
        accent = Color(0xFF2EE6A6),
        cursor = Color(0xFF2EE6A6),
        selection = Color(0x402EE6A6),
        ansiBlack = Color(0xFF161B22),
        ansiRed = Color(0xFFFF6B6B),
        ansiGreen = Color(0xFF2EE6A6),
        ansiYellow = Color(0xFFF5C451),
        ansiBlue = Color(0xFF6CB6FF),
        ansiMagenta = Color(0xFFC596FF),
        ansiCyan = Color(0xFF56D4DD),
        ansiWhite = Color(0xFFE6EDF3),
        ansiBrightBlack = Color(0xFF6E7681)
    ),
    DRACULA(
        id = "dracula",
        displayName = "Dracula",
        subtitle = "Slate violet · high contrast",
        background = Color(0xFF1E1F29),
        surfaceBar = Color(0xFF171820),
        border = Color(0xFF343746),
        foreground = Color(0xFFF8F8F2),
        muted = Color(0xFF8A92B2),
        accent = Color(0xFF50FA7B),
        cursor = Color(0xFFBD93F9),
        selection = Color(0x4444475A),
        ansiBlack = Color(0xFF21222C),
        ansiRed = Color(0xFFFF5555),
        ansiGreen = Color(0xFF50FA7B),
        ansiYellow = Color(0xFFF1FA8C),
        ansiBlue = Color(0xFF8BE9FD),
        ansiMagenta = Color(0xFFFF79C6),
        ansiCyan = Color(0xFF8BE9FD),
        ansiWhite = Color(0xFFF8F8F2),
        ansiBrightBlack = Color(0xFF6272A4)
    ),
    NORD(
        id = "nord",
        displayName = "Nord",
        subtitle = "Arctic charcoal · frost cyan",
        background = Color(0xFF242933),
        surfaceBar = Color(0xFF1E222A),
        border = Color(0xFF3B4252),
        foreground = Color(0xFFE5E9F0),
        muted = Color(0xFF8892A4),
        accent = Color(0xFF88C0D0),
        cursor = Color(0xFF88C0D0),
        selection = Color(0x444C566A),
        ansiBlack = Color(0xFF3B4252),
        ansiRed = Color(0xFFBF616A),
        ansiGreen = Color(0xFFA3BE8C),
        ansiYellow = Color(0xFFEBCB8B),
        ansiBlue = Color(0xFF81A1C1),
        ansiMagenta = Color(0xFFB48EAD),
        ansiCyan = Color(0xFF88C0D0),
        ansiWhite = Color(0xFFE5E9F0),
        ansiBrightBlack = Color(0xFF616E88)
    ),
    SOLARIZED_DARK(
        id = "solarized_dark",
        displayName = "Solarized Dark",
        subtitle = "Deep teal · balanced warmth",
        background = Color(0xFF002B36),
        surfaceBar = Color(0xFF00212B),
        border = Color(0xFF0E414E),
        foreground = Color(0xFF93A1A1),
        muted = Color(0xFF657B83),
        accent = Color(0xFF2AA198),
        cursor = Color(0xFF2AA198),
        selection = Color(0x44073642),
        ansiBlack = Color(0xFF073642),
        ansiRed = Color(0xFFDC322F),
        ansiGreen = Color(0xFF859900),
        ansiYellow = Color(0xFFB58900),
        ansiBlue = Color(0xFF268BD2),
        ansiMagenta = Color(0xFFD33682),
        ansiCyan = Color(0xFF2AA198),
        ansiWhite = Color(0xFFEEE8D5),
        ansiBrightBlack = Color(0xFF586E75)
    );

    companion object {
        fun fromId(id: String): TerminalColorTheme =
            entries.firstOrNull { it.id == id } ?: OLED_BLACK
    }
}
