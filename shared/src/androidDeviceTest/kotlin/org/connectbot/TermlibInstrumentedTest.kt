package org.connectbot

import org.connectbot.terminal.ui.TerminalEmulatorFactory
import org.connectbot.terminal.ui.VtTerminalEmulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android emulator instrumented 檢查（kotlin-terminal-all）：純
 * Kotlin emulator 經 factory 建立、吃 ANSI/寬字元、鍵盤 echo
 * 路徑、resize。Compose 渲染與實機 IME/selection 手勢不在此驗證
 * 範圍（emulator 證據不等於實機）。
 */
class TermlibInstrumentedTest {

    @Test
    fun kotlinTerminalEmulatorCreatesEchoesAndResizes() {
        val sent = mutableListOf<ByteArray>()
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
            onKeyboardInput = { sent += it },
        ) as VtTerminalEmulator
        assertEquals(24, emulator.rows)
        assertEquals(80, emulator.cols)
        val data = "hello kotlin\r\n\u001B[31mred\u001B[0m 中文\r\n".encodeToByteArray()
        emulator.writeInput(data, 0, data.size)
        var snap = emulator.snapshot.value
        assertEquals("hello kotlin", snap.rows[0].joinToString("") { it.text }.trimEnd())
        assertEquals(VtTerminalEmulator.PALETTE[1], snap.rows[1][0].fg)
        assertEquals("中", snap.rows[1][4].text)
        assertEquals(2, snap.rows[1][4].width)
        // 鍵盤 echo 路徑
        emulator.sendKeyboardInput("echo-android\r".encodeToByteArray())
        assertEquals("echo-android\r", sent.last().decodeToString())
        val echo = "echo-android\r\n".encodeToByteArray()
        emulator.writeInput(echo, 0, echo.size)
        snap = emulator.snapshot.value
        assertTrue(snap.screenText().contains("echo-android"))
        emulator.resize(100, 40)
        assertEquals(40, emulator.rows)
        assertEquals(100, emulator.cols)
        println("ANDROID-KOTLIN-TERMINAL-OK")
    }
}
