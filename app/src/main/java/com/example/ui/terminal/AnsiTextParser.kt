package com.example.ui.terminal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import com.example.ui.theme.TerminalColorTheme

object AnsiTextParser {
    private val sgrRegex = Regex("\u001B\\[([0-9;]*)m")
    private val allEscapeRegex = Regex("\u001B\\[[0-?]*[ -/]*[@-~]|\u001B\\][^\u0007]*(?:\u0007|\u001B\\\\)|\u001B[@-Z\\\\-_]")

    fun renderSnapshot(snapshot: TerminalScreenSnapshot, theme: TerminalColorTheme): AnnotatedString {
        if (snapshot.lines.isEmpty()) return AnnotatedString("")
        return buildAnnotatedString {
            snapshot.lines.forEachIndexed { lineIdx, line ->
                appendStyledLine(line, theme)
                if (lineIdx < snapshot.lines.lastIndex) {
                    append('\n')
                }
            }
        }
    }

    private fun AnnotatedString.Builder.appendStyledLine(
        line: StyledTerminalLine,
        theme: TerminalColorTheme
    ) {
        val text = line.text
        if (text.isEmpty()) return
        val styles = line.styles
        var runStart = 0
        var runStyle = if (styles.isNotEmpty()) styles[0] else TerminalStyle.DEFAULT

        for (i in 1 until text.length) {
            val s = if (i < styles.size) styles[i] else TerminalStyle.DEFAULT
            if (s != runStyle) {
                appendRun(text, runStart, i, runStyle, theme)
                runStart = i
                runStyle = s
            }
        }
        appendRun(text, runStart, text.length, runStyle, theme)
    }

    private fun AnnotatedString.Builder.appendRun(
        text: String,
        startIdx: Int,
        endIdx: Int,
        packed: Long,
        theme: TerminalColorTheme
    ) {
        val start = length
        append(text, startIdx, endIdx)
        if (packed == TerminalStyle.DEFAULT) {
            return
        }
        val span = packedToSpanStyle(packed, theme)
        addStyle(span, start, length)
    }

    private fun packedToSpanStyle(packed: Long, theme: TerminalColorTheme): SpanStyle {
        val isDim = TerminalStyle.isDim(packed)
        val isBold = TerminalStyle.isBold(packed)
        val isItalic = TerminalStyle.isItalic(packed)
        val isUnderline = TerminalStyle.isUnderline(packed)
        val isInverse = TerminalStyle.isInverse(packed)

        var fg = when (TerminalStyle.fgMode(packed)) {
            TerminalStyle.MODE_INDEX -> resolve256Color(TerminalStyle.fgValue(packed), theme)
            TerminalStyle.MODE_RGB -> Color(0xFF000000.toInt() or TerminalStyle.fgValue(packed))
            else -> theme.foreground
        }
        var bg = when (TerminalStyle.bgMode(packed)) {
            TerminalStyle.MODE_INDEX -> resolve256Color(TerminalStyle.bgValue(packed), theme)
            TerminalStyle.MODE_RGB -> Color(0xFF000000.toInt() or TerminalStyle.bgValue(packed))
            else -> Color.Unspecified
        }

        if (isInverse) {
            val oldFg = fg
            fg = if (bg == Color.Unspecified) theme.background else bg
            bg = oldFg
        }

        val resolvedFg = when {
            isDim && TerminalStyle.fgMode(packed) == TerminalStyle.MODE_DEFAULT && !isInverse -> theme.muted
            isDim -> fg.copy(alpha = 0.72f)
            else -> fg
        }

        return SpanStyle(
            color = resolvedFg,
            background = bg,
            fontWeight = if (isBold) FontWeight.SemiBold else FontWeight.Normal,
            fontStyle = if (isItalic) FontStyle.Italic else FontStyle.Normal,
            textDecoration = if (isUnderline) TextDecoration.Underline else TextDecoration.None
        )
    }

    private fun resolve256Color(index: Int, theme: TerminalColorTheme): Color {
        return when (index) {
            0 -> theme.ansiBlack
            1 -> theme.ansiRed
            2 -> theme.ansiGreen
            3 -> theme.ansiYellow
            4 -> theme.ansiBlue
            5 -> theme.ansiMagenta
            6 -> theme.ansiCyan
            7 -> theme.ansiWhite
            8 -> theme.ansiBrightBlack
            9 -> brighten(theme.ansiRed)
            10 -> brighten(theme.ansiGreen)
            11 -> brighten(theme.ansiYellow)
            12 -> brighten(theme.ansiBlue)
            13 -> brighten(theme.ansiMagenta)
            14 -> brighten(theme.ansiCyan)
            15 -> Color.White
            in 16..231 -> {
                val n = index - 16
                val rIdx = n / 36
                val gIdx = (n % 36) / 6
                val bIdx = n % 6
                Color(cubeLevel(rIdx), cubeLevel(gIdx), cubeLevel(bIdx))
            }
            in 232..255 -> {
                val gray = 8 + (index - 232) * 10
                Color(gray, gray, gray)
            }
            else -> theme.foreground
        }
    }

    private fun cubeLevel(level: Int): Int = if (level == 0) 0 else 55 + level * 40

    private fun brighten(color: Color): Color = Color(
        red = (color.red + (1f - color.red) * 0.28f).coerceIn(0f, 1f),
        green = (color.green + (1f - color.green) * 0.28f).coerceIn(0f, 1f),
        blue = (color.blue + (1f - color.blue) * 0.28f).coerceIn(0f, 1f),
        alpha = 1f
    )

    fun parse(raw: String, theme: TerminalColorTheme): AnnotatedString {
        if (raw.isEmpty()) return AnnotatedString("")
        val buffer = TerminalScreenBuffer(maxLines = 800)
        return renderSnapshot(buffer.append(raw), theme)
    }

    fun stripAnsi(raw: String): String = allEscapeRegex.replace(sgrRegex.replace(raw, ""), "")
}
