package com.example

import com.example.ui.terminal.TerminalKeySequences
import com.example.ui.terminal.TerminalScreenBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Local JVM unit tests for VT100 DECCKM mode tracking and key sequence mapping.
 */
class ExampleUnitTest {
  @Test
  fun addition_isCorrect() {
    assertEquals(4, 2 + 2)
  }

  @Test
  fun decckm_modeTracksEnableDisableAndCombinedSequences() {
    val buffer = TerminalScreenBuffer()
    assertFalse(buffer.isApplicationCursorKeysMode)

    buffer.append("\u001B[?1h")
    assertTrue(buffer.isApplicationCursorKeysMode)

    buffer.append("\u001B[?1l")
    assertFalse(buffer.isApplicationCursorKeysMode)

    buffer.append("\u001B[?1;1049h")
    assertTrue(buffer.isApplicationCursorKeysMode)

    buffer.setApplicationCursorKeysMode(false)
    assertFalse(buffer.isApplicationCursorKeysMode)
  }

  @Test
  fun terminalKeySequences_matchNormalAndApplicationCursorModes() {
    assertEquals("\u001B[A", TerminalKeySequences.resolve("↑", false))
    assertEquals("\u001B[B", TerminalKeySequences.resolve("↓", false))
    assertEquals("\u001B[C", TerminalKeySequences.resolve("→", false))
    assertEquals("\u001B[D", TerminalKeySequences.resolve("←", false))
    assertEquals("\u001B[H", TerminalKeySequences.resolve("Home", false))
    assertEquals("\u001B[F", TerminalKeySequences.resolve("End", false))

    assertEquals("\u001BOA", TerminalKeySequences.resolve("↑", true))
    assertEquals("\u001BOB", TerminalKeySequences.resolve("↓", true))
    assertEquals("\u001BOC", TerminalKeySequences.resolve("→", true))
    assertEquals("\u001BOD", TerminalKeySequences.resolve("←", true))
    assertEquals("\u001BOH", TerminalKeySequences.resolve("Home", true))
    assertEquals("\u001BOF", TerminalKeySequences.resolve("End", true))

    assertEquals("\u001B", TerminalKeySequences.resolve("Esc", false))
    assertEquals("\t", TerminalKeySequences.resolve("Tab", true))
  }
}
