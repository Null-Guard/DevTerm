package com.example.ui.terminal

/**
 * Compact packed cell style stored per character in [TerminalScreenBuffer].
 *
 * Bit layout (57 bits used of 64-bit Long):
 * - 0..23 : fg value (ANSI index 0..255 or 24-bit RGB)
 * - 24..25: fg mode (0 = default, 1 = ANSI index, 2 = RGB)
 * - 26..49: bg value (ANSI index 0..255 or 24-bit RGB)
 * - 50..51: bg mode (0 = default, 1 = ANSI index, 2 = RGB)
 * - 52    : bold
 * - 53    : dim
 * - 54    : italic
 * - 55    : underline
 * - 56    : inverse
 */
object TerminalStyle {
    const val DEFAULT: Long = 0L

    const val MODE_DEFAULT = 0
    const val MODE_INDEX = 1
    const val MODE_RGB = 2

    private const val FG_VALUE_MASK = 0xFFFFFFL
    private const val FG_MODE_SHIFT = 24
    private const val BG_VALUE_SHIFT = 26
    private const val BG_VALUE_MASK = 0xFFFFFFL
    private const val BG_MODE_SHIFT = 50
    private const val MODE_MASK = 0x3L

    const val FLAG_BOLD = 1L shl 52
    const val FLAG_DIM = 1L shl 53
    const val FLAG_ITALIC = 1L shl 54
    const val FLAG_UNDERLINE = 1L shl 55
    const val FLAG_INVERSE = 1L shl 56

    fun fgMode(style: Long): Int = ((style ushr FG_MODE_SHIFT) and MODE_MASK).toInt()
    fun fgValue(style: Long): Int = (style and FG_VALUE_MASK).toInt()
    fun bgMode(style: Long): Int = ((style ushr BG_MODE_SHIFT) and MODE_MASK).toInt()
    fun bgValue(style: Long): Int = ((style ushr BG_VALUE_SHIFT) and BG_VALUE_MASK).toInt()

    fun isBold(style: Long): Boolean = (style and FLAG_BOLD) != 0L
    fun isDim(style: Long): Boolean = (style and FLAG_DIM) != 0L
    fun isItalic(style: Long): Boolean = (style and FLAG_ITALIC) != 0L
    fun isUnderline(style: Long): Boolean = (style and FLAG_UNDERLINE) != 0L
    fun isInverse(style: Long): Boolean = (style and FLAG_INVERSE) != 0L

    fun withFg(style: Long, mode: Int, value: Int): Long {
        val cleared = style and ((FG_VALUE_MASK or (MODE_MASK shl FG_MODE_SHIFT)).inv())
        return cleared or (value.toLong() and FG_VALUE_MASK) or ((mode.toLong() and MODE_MASK) shl FG_MODE_SHIFT)
    }

    fun withBg(style: Long, mode: Int, value: Int): Long {
        val cleared = style and (((BG_VALUE_MASK shl BG_VALUE_SHIFT) or (MODE_MASK shl BG_MODE_SHIFT)).inv())
        return cleared or ((value.toLong() and BG_VALUE_MASK) shl BG_VALUE_SHIFT) or ((mode.toLong() and MODE_MASK) shl BG_MODE_SHIFT)
    }
}

data class StyledTerminalLine(
    val text: String,
    val styles: LongArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StyledTerminalLine) return false
        return text == other.text && styles.contentEquals(other.styles)
    }

    override fun hashCode(): Int = 31 * text.hashCode() + styles.contentHashCode()
}

data class TerminalScreenSnapshot(
    val lines: List<StyledTerminalLine> = emptyList(),
    val endsWithNewline: Boolean = true,
    val version: Long = 0L,
    val isApplicationCursorKeysMode: Boolean = false
) {
    fun toPlainText(): String = buildString {
        lines.forEachIndexed { idx, line ->
            append(line.text)
            if (idx < lines.lastIndex || endsWithNewline) append('\n')
        }
    }
}

/**
 * Maps terminal navigation/control keys to raw VT100/ANSI escape sequences,
 * respecting DEC Application Cursor Keys Mode (DECCKM: `\u001B[?1h` / `\u001B[?1l`).
 */
object TerminalKeySequences {
    fun resolve(key: String, applicationCursorKeysMode: Boolean): String? = when (key) {
        "↑" -> if (applicationCursorKeysMode) "\u001BOA" else "\u001B[A"
        "↓" -> if (applicationCursorKeysMode) "\u001BOB" else "\u001B[B"
        "→" -> if (applicationCursorKeysMode) "\u001BOC" else "\u001B[C"
        "←" -> if (applicationCursorKeysMode) "\u001BOD" else "\u001B[D"
        "Home" -> if (applicationCursorKeysMode) "\u001BOH" else "\u001B[H"
        "End" -> if (applicationCursorKeysMode) "\u001BOF" else "\u001B[F"
        "Esc" -> "\u001B"
        "Tab" -> "\t"
        else -> null
    }
}

/**
 * Thread-safe VT100/ANSI screen buffer supporting:
 * - `\r` (carriage return overwrite), `\n` (newline + col reset for pipe mode), `\b`, `\t`
 * - CSI cursor movement: A/B/C/D/E/F/G/H/f, save/restore (s/u)
 * - CSI erase: ED (`J`), EL (`K`)
 * - SGR colors & attributes (`m`): standard 16, 256-color (`38;5`/`48;5`), truecolor RGB (`38;2`/`48;2`), bold/dim/italic/underline/inverse
 * - Silent stripping of unsupported CSI, DEC private modes (`\u001B[?...h/l`), and OSC sequences (`\u001B]...\u0007` or ST)
 * - Incremental parsing across chunk boundaries so partial escape sequences never leak raw text.
 */
class TerminalScreenBuffer(
    private val maxLines: Int = DEFAULT_MAX_LINES
) {
    private class MutableLine {
        val chars = StringBuilder()
        var styles = LongArray(0)

        val length: Int get() = chars.length

        fun ensureCapacity(needed: Int) {
            if (styles.size < needed) {
                val nextSize = maxOf(needed, styles.size * 2, 32)
                styles = styles.copyOf(nextSize)
            }
        }

        fun setAt(col: Int, ch: Char, style: Long) {
            ensureCapacity(col + 1)
            while (chars.length < col) {
                val idx = chars.length
                chars.append(' ')
                styles[idx] = TerminalStyle.DEFAULT
            }
            if (col == chars.length) {
                chars.append(ch)
            } else {
                chars.setCharAt(col, ch)
            }
            styles[col] = style
        }

        fun padTo(col: Int) {
            if (col <= chars.length) return
            ensureCapacity(col)
            while (chars.length < col) {
                val idx = chars.length
                chars.append(' ')
                styles[idx] = TerminalStyle.DEFAULT
            }
        }

        fun clearFrom(col: Int) {
            if (col <= 0) {
                chars.setLength(0)
            } else if (col < chars.length) {
                chars.setLength(col)
            }
        }

        fun clearTo(colInclusive: Int) {
            val end = minOf(colInclusive, chars.length - 1)
            for (i in 0..end) {
                chars.setCharAt(i, ' ')
                styles[i] = TerminalStyle.DEFAULT
            }
        }

        fun clearAll() {
            chars.setLength(0)
        }

        fun toImmutable(): StyledTerminalLine {
            val len = chars.length
            return StyledTerminalLine(
                text = chars.toString(),
                styles = if (len == 0) EMPTY_STYLES else styles.copyOf(len)
            )
        }
    }

    private enum class ParseState {
        NORMAL,
        ESC,
        ESC_SKIP_NEXT,
        CSI,
        OSC,
        OSC_ESC
    }

    private val lock = Any()
    private val lines = mutableListOf(MutableLine())
    private var cursorRow = 0
    private var cursorCol = 0
    private var savedRow = 0
    private var savedCol = 0
    private var mainScreenBackup: BackupScreen? = null
    private var inAltScreen = false
    private var currentStyle = TerminalStyle.DEFAULT
    private var parseState = ParseState.NORMAL
    private val seqBuffer = StringBuilder()
    private var version = 0L
    @Volatile
    private var applicationCursorKeysMode = false

    val isApplicationCursorKeysMode: Boolean
        get() = applicationCursorKeysMode

    private class BackupScreen(
        val lines: List<MutableLine>,
        val cursorRow: Int,
        val cursorCol: Int,
        val savedRow: Int,
        val savedCol: Int
    )

    fun append(chunk: String): TerminalScreenSnapshot = synchronized(lock) {
        if (chunk.isEmpty()) return buildSnapshotLocked()
        var i = 0
        while (i < chunk.length) {
            val ch = chunk[i]
            when (parseState) {
                ParseState.NORMAL -> handleNormalChar(ch)
                ParseState.ESC -> handleEscChar(ch)
                ParseState.ESC_SKIP_NEXT -> parseState = ParseState.NORMAL
                ParseState.CSI -> handleCsiChar(ch)
                ParseState.OSC -> {
                    if (ch == '\u0007') {
                        parseState = ParseState.NORMAL
                    } else if (ch == '\u001B') {
                        parseState = ParseState.OSC_ESC
                    }
                }
                ParseState.OSC_ESC -> {
                    parseState = if (ch == '\\') ParseState.NORMAL else ParseState.OSC
                }
            }
            i++
        }
        version++
        buildSnapshotLocked()
    }

    fun clear(): TerminalScreenSnapshot = synchronized(lock) {
        clearAllLocked()
        version++
        buildSnapshotLocked()
    }

    fun setApplicationCursorKeysMode(enabled: Boolean) = synchronized(lock) {
        applicationCursorKeysMode = enabled
    }

    fun snapshot(): TerminalScreenSnapshot = synchronized(lock) {
        buildSnapshotLocked()
    }

    private fun handleNormalChar(ch: Char) {
        when (ch) {
            '\u001B' -> {
                seqBuffer.setLength(0)
                parseState = ParseState.ESC
            }
            '\r' -> {
                cursorCol = 0
            }
            '\n' -> {
                cursorCol = 0
                cursorRow++
                ensureRowExists(cursorRow)
                trimOverflowIfNeeded()
            }
            '\b' -> {
                cursorCol = (cursorCol - 1).coerceAtLeast(0)
            }
            '\t' -> {
                val nextTab = ((cursorCol / 8) + 1) * 8
                ensureRowExists(cursorRow)
                lines[cursorRow].padTo(nextTab)
                cursorCol = nextTab
            }
            '\u0007', '\u000C' -> {
                if (ch == '\u000C') clearAllLocked()
            }
            else -> {
                if (ch >= ' ') {
                    ensureRowExists(cursorRow)
                    lines[cursorRow].setAt(cursorCol, ch, currentStyle)
                    cursorCol++
                }
            }
        }
    }

    private fun handleEscChar(ch: Char) {
        when (ch) {
            '[' -> {
                seqBuffer.setLength(0)
                parseState = ParseState.CSI
            }
            ']' -> {
                seqBuffer.setLength(0)
                parseState = ParseState.OSC
            }
            '7' -> {
                savedRow = cursorRow
                savedCol = cursorCol
                parseState = ParseState.NORMAL
            }
            '8' -> {
                cursorRow = savedRow.coerceIn(0, lines.lastIndex)
                cursorCol = savedCol.coerceAtLeast(0)
                parseState = ParseState.NORMAL
            }
            'c' -> {
                clearAllLocked()
                currentStyle = TerminalStyle.DEFAULT
                applicationCursorKeysMode = false
                parseState = ParseState.NORMAL
            }
            'M' -> {
                // Reverse index (move up 1 line)
                cursorRow = (cursorRow - 1).coerceAtLeast(0)
                parseState = ParseState.NORMAL
            }
            '(', ')', '*', '+' -> {
                // Charset designation sequences (e.g., ESC(B): skip the following designator byte
                parseState = ParseState.ESC_SKIP_NEXT
            }
            else -> {
                parseState = ParseState.NORMAL
            }
        }
    }

    private fun handleCsiChar(ch: Char) {
        val code = ch.code
        // Parameter bytes (0x30..0x3F) and intermediate bytes (0x20..0x2F)
        if (code in 0x20..0x3F) {
            if (seqBuffer.length < MAX_SEQ_LEN) {
                seqBuffer.append(ch)
            }
            return
        }
        // Final byte (0x40..0x7E) completes CSI sequence
        if (code in 0x40..0x7E) {
            dispatchCsi(seqBuffer.toString(), ch)
            seqBuffer.setLength(0)
            parseState = ParseState.NORMAL
        } else {
            // Abort malformed sequence cleanly
            seqBuffer.setLength(0)
            parseState = ParseState.NORMAL
        }
    }

    private fun dispatchCsi(rawParams: String, finalChar: Char) {
        // DEC private mode sequences: handle DECCKM (?1h/l) and alternate screen buffer (?1049h/l, ?1047h/l, ?47h/l)
        if (rawParams.startsWith('?')) {
            if (finalChar == 'h' || finalChar == 'l') {
                val enable = finalChar == 'h'
                val modes = rawParams.drop(1).split(';').mapNotNull { it.trim().toIntOrNull() }
                if (modes.any { it == 1 }) {
                    applicationCursorKeysMode = enable
                }
                if (modes.any { it == 1049 || it == 1047 || it == 47 }) {
                    if (enable) enterAltScreen() else exitAltScreen()
                }
            }
            return
        }
        if (rawParams.startsWith('>') || rawParams.startsWith('=')) {
            return
        }

        val params = if (rawParams.isEmpty()) {
            emptyList()
        } else {
            rawParams.split(';').map { it.trim().toIntOrNull() }
        }

        fun p(index: Int, default: Int): Int {
            val v = params.getOrNull(index)
            return if (v == null || v == 0) default else v
        }

        fun pRaw(index: Int, default: Int): Int = params.getOrNull(index) ?: default

        when (finalChar) {
            'm' -> applySgr(params)
            'A' -> { // CUU: Cursor Up
                cursorRow = (cursorRow - p(0, 1)).coerceAtLeast(0)
            }
            'B' -> { // CUD: Cursor Down
                cursorRow += p(0, 1)
                ensureRowExists(cursorRow)
                trimOverflowIfNeeded()
            }
            'C' -> { // CUF: Cursor Forward (Right)
                val delta = p(0, 1)
                val target = (cursorCol + delta).coerceAtMost(MAX_COL)
                ensureRowExists(cursorRow)
                lines[cursorRow].padTo(target)
                cursorCol = target
            }
            'D' -> { // CUB: Cursor Back (Left)
                cursorCol = (cursorCol - p(0, 1)).coerceAtLeast(0)
            }
            'E' -> { // CNL: Cursor Next Line
                cursorRow += p(0, 1)
                cursorCol = 0
                ensureRowExists(cursorRow)
                trimOverflowIfNeeded()
            }
            'F' -> { // CPL: Cursor Previous Line
                cursorRow = (cursorRow - p(0, 1)).coerceAtLeast(0)
                cursorCol = 0
            }
            'G' -> { // CHA: Cursor Horizontal Absolute (1-based)
                val target = (p(0, 1) - 1).coerceIn(0, MAX_COL)
                ensureRowExists(cursorRow)
                lines[cursorRow].padTo(target)
                cursorCol = target
            }
            'H', 'f' -> { // CUP: Cursor Position (1-based relative to visible window)
                val screenTop = (lines.size - VIRTUAL_SCREEN_ROWS).coerceAtLeast(0)
                val targetRow = (screenTop + (p(0, 1) - 1)).coerceAtLeast(0)
                val targetCol = (p(1, 1) - 1).coerceIn(0, MAX_COL)
                ensureRowExists(targetRow)
                trimOverflowIfNeeded()
                cursorRow = targetRow.coerceIn(0, lines.lastIndex)
                lines[cursorRow].padTo(targetCol)
                cursorCol = targetCol
            }
            'J' -> { // ED: Erase in Display
                when (pRaw(0, 0)) {
                    0 -> {
                        ensureRowExists(cursorRow)
                        lines[cursorRow].clearFrom(cursorCol)
                        for (r in cursorRow + 1 until lines.size) {
                            lines[r].clearAll()
                        }
                        while (lines.size > cursorRow + 1 && lines.last().length == 0) {
                            lines.removeAt(lines.lastIndex)
                        }
                    }
                    1 -> {
                        for (r in 0 until cursorRow) {
                            lines[r].clearAll()
                        }
                        ensureRowExists(cursorRow)
                        lines[cursorRow].clearTo(cursorCol)
                    }
                    2, 3 -> {
                        clearAllLocked()
                    }
                }
            }
            'K' -> { // EL: Erase in Line
                ensureRowExists(cursorRow)
                when (pRaw(0, 0)) {
                    0 -> lines[cursorRow].clearFrom(cursorCol)
                    1 -> lines[cursorRow].clearTo(cursorCol)
                    2 -> lines[cursorRow].clearAll()
                }
            }
            's' -> {
                savedRow = cursorRow
                savedCol = cursorCol
            }
            'u' -> {
                cursorRow = savedRow.coerceIn(0, lines.lastIndex)
                cursorCol = savedCol.coerceAtLeast(0)
            }
            // Any other unsupported CSI sequence is silently dropped
            else -> Unit
        }
    }

    private fun applySgr(params: List<Int?>) {
        if (params.isEmpty()) {
            currentStyle = TerminalStyle.DEFAULT
            return
        }
        var i = 0
        while (i < params.size) {
            val code = params[i] ?: 0
            when (code) {
                0 -> currentStyle = TerminalStyle.DEFAULT
                1 -> currentStyle = currentStyle or TerminalStyle.FLAG_BOLD
                2 -> currentStyle = currentStyle or TerminalStyle.FLAG_DIM
                3 -> currentStyle = currentStyle or TerminalStyle.FLAG_ITALIC
                4 -> currentStyle = currentStyle or TerminalStyle.FLAG_UNDERLINE
                7 -> currentStyle = currentStyle or TerminalStyle.FLAG_INVERSE
                22 -> currentStyle = currentStyle and (TerminalStyle.FLAG_BOLD or TerminalStyle.FLAG_DIM).inv()
                23 -> currentStyle = currentStyle and TerminalStyle.FLAG_ITALIC.inv()
                24 -> currentStyle = currentStyle and TerminalStyle.FLAG_UNDERLINE.inv()
                27 -> currentStyle = currentStyle and TerminalStyle.FLAG_INVERSE.inv()
                in 30..37 -> currentStyle = TerminalStyle.withFg(currentStyle, TerminalStyle.MODE_INDEX, code - 30)
                39 -> currentStyle = TerminalStyle.withFg(currentStyle, TerminalStyle.MODE_DEFAULT, 0)
                in 40..47 -> currentStyle = TerminalStyle.withBg(currentStyle, TerminalStyle.MODE_INDEX, code - 40)
                49 -> currentStyle = TerminalStyle.withBg(currentStyle, TerminalStyle.MODE_DEFAULT, 0)
                in 90..97 -> currentStyle = TerminalStyle.withFg(currentStyle, TerminalStyle.MODE_INDEX, code - 90 + 8)
                in 100..107 -> currentStyle = TerminalStyle.withBg(currentStyle, TerminalStyle.MODE_INDEX, code - 100 + 8)
                38, 48 -> {
                    val isFg = code == 38
                    val colorType = params.getOrNull(i + 1) ?: -1
                    if (colorType == 5) {
                        val idx = (params.getOrNull(i + 2) ?: 0).coerceIn(0, 255)
                        currentStyle = if (isFg) {
                            TerminalStyle.withFg(currentStyle, TerminalStyle.MODE_INDEX, idx)
                        } else {
                            TerminalStyle.withBg(currentStyle, TerminalStyle.MODE_INDEX, idx)
                        }
                        i += 2
                    } else if (colorType == 2) {
                        val r = (params.getOrNull(i + 2) ?: 0).coerceIn(0, 255)
                        val g = (params.getOrNull(i + 3) ?: 0).coerceIn(0, 255)
                        val b = (params.getOrNull(i + 4) ?: 0).coerceIn(0, 255)
                        val rgb = (r shl 16) or (g shl 8) or b
                        currentStyle = if (isFg) {
                            TerminalStyle.withFg(currentStyle, TerminalStyle.MODE_RGB, rgb)
                        } else {
                            TerminalStyle.withBg(currentStyle, TerminalStyle.MODE_RGB, rgb)
                        }
                        i += 4
                    }
                }
            }
            i++
        }
    }

    private fun ensureRowExists(row: Int) {
        while (lines.size <= row) {
            lines.add(MutableLine())
        }
    }

    private fun trimOverflowIfNeeded() {
        if (lines.size > maxLines) {
            val dropCount = lines.size - maxLines
            repeat(dropCount) { lines.removeAt(0) }
            cursorRow = (cursorRow - dropCount).coerceAtLeast(0)
            savedRow = (savedRow - dropCount).coerceAtLeast(0)
        }
    }

    private fun enterAltScreen() {
        if (inAltScreen) return
        mainScreenBackup = BackupScreen(
            lines = lines.toList(),
            cursorRow = cursorRow,
            cursorCol = cursorCol,
            savedRow = savedRow,
            savedCol = savedCol
        )
        lines.clear()
        lines.add(MutableLine())
        cursorRow = 0
        cursorCol = 0
        savedRow = 0
        savedCol = 0
        inAltScreen = true
    }

    private fun exitAltScreen() {
        if (!inAltScreen) return
        val backup = mainScreenBackup
        mainScreenBackup = null
        lines.clear()
        if (backup != null && backup.lines.isNotEmpty()) {
            lines.addAll(backup.lines)
            cursorRow = backup.cursorRow.coerceIn(0, lines.lastIndex)
            cursorCol = backup.cursorCol.coerceAtLeast(0)
            savedRow = backup.savedRow.coerceIn(0, lines.lastIndex)
            savedCol = backup.savedCol.coerceAtLeast(0)
        } else {
            lines.add(MutableLine())
            cursorRow = 0
            cursorCol = 0
            savedRow = 0
            savedCol = 0
        }
        inAltScreen = false
    }

    private fun clearAllLocked() {
        lines.clear()
        lines.add(MutableLine())
        cursorRow = 0
        cursorCol = 0
        savedRow = 0
        savedCol = 0
    }

    private fun buildSnapshotLocked(): TerminalScreenSnapshot {
        var lastContentRow = -1
        for (idx in lines.indices.reversed()) {
            if (lines[idx].length > 0) {
                lastContentRow = idx
                break
            }
        }
        if (lastContentRow < 0) {
            return TerminalScreenSnapshot(
                lines = emptyList(),
                endsWithNewline = true,
                version = version,
                isApplicationCursorKeysMode = applicationCursorKeysMode
            )
        }

        val endsWithNewline = cursorRow > lastContentRow ||
            (cursorRow == lastContentRow && cursorCol == 0)

        val immutable = ArrayList<StyledTerminalLine>(lastContentRow + 1)
        for (idx in 0..lastContentRow) {
            immutable.add(lines[idx].toImmutable())
        }

        return TerminalScreenSnapshot(
            lines = immutable,
            endsWithNewline = endsWithNewline,
            version = version,
            isApplicationCursorKeysMode = applicationCursorKeysMode
        )
    }

    companion object {
        private const val DEFAULT_MAX_LINES = 600
        private const val VIRTUAL_SCREEN_ROWS = 40
        private const val MAX_COL = 512
        private const val MAX_SEQ_LEN = 128
        private val EMPTY_STYLES = LongArray(0)
    }
}
