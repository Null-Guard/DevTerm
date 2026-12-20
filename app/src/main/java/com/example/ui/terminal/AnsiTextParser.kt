package com.example.ui.terminal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import com.example.ui.theme.TerminalColorTheme

object AnsiTextParser {
    private val ansiRegex = Regex("\u001B\\[([0-9;]*)m")

    fun parse(raw: String, theme: TerminalColorTheme): AnnotatedString {
        return buildAnnotatedString {
            var currentColor: Color? = null
            var isBold = false
            var isDim = false
            var lastIndex = 0

            for (match in ansiRegex.findAll(raw)) {
                val chunk = raw.substring(lastIndex, match.range.first)
                if (chunk.isNotEmpty()) {
                    appendStyled(chunk, currentColor, isBold, isDim, theme)
                }

                val codes = match.groupValues[1]
                    .split(';')
                    .filter { it.isNotEmpty() }
                    .mapNotNull { it.toIntOrNull() }
                    .ifEmpty { listOf(0) }

                for (code in codes) {
                    when (code) {
                        0 -> {
                            currentColor = null
                            isBold = false
                            isDim = false
                        }
                        1 -> isBold = true
                        2 -> isDim = true
                        22 -> {
                            isBold = false
                            isDim = false
                        }
                        30 -> currentColor = theme.ansiBlack
                        31 -> currentColor = theme.ansiRed
                        32 -> currentColor = theme.ansiGreen
                        33 -> currentColor = theme.ansiYellow
                        34 -> currentColor = theme.ansiBlue
                        35 -> currentColor = theme.ansiMagenta
                        36 -> currentColor = theme.ansiCyan
                        37 -> currentColor = theme.ansiWhite
                        90 -> currentColor = theme.ansiBrightBlack
                        39 -> currentColor = null
                    }
                }
                lastIndex = match.range.last + 1
            }

            if (lastIndex < raw.length) {
                appendStyled(raw.substring(lastIndex), currentColor, isBold, isDim, theme)
            }
        }
    }

    private fun AnnotatedString.Builder.appendStyled(
        text: String,
        color: Color?,
        isBold: Boolean,
        isDim: Boolean,
        theme: TerminalColorTheme
    ) {
        val resolved = when {
            isDim && color == null -> theme.muted
            isDim && color != null -> color.copy(alpha = 0.72f)
            else -> color ?: theme.foreground
        }
        val start = length
        append(text)
        addStyle(
            style = SpanStyle(
                color = resolved,
                fontWeight = if (isBold) FontWeight.SemiBold else FontWeight.Normal
            ),
            start = start,
            end = length
        )
    }

    fun stripAnsi(raw: String): String = ansiRegex.replace(raw, "")
}
