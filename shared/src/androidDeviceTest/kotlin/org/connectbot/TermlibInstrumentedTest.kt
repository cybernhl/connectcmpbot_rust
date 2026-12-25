package org.connectbot

import org.connectbot.terminal.ui.TerminalEmulatorFactory
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Android emulator instrumented 基本檢查：真 termlib（libvterm native）
 * 能建立 emulator、吃 VT 資料、resize 不崩。Compose 渲染與實機輸入
 * 不在此驗證範圍（emulator 證據不等於實機）。
 */
class TermlibInstrumentedTest {

    @Test
    fun termlibEmulatorCreatesAndAcceptsInput() {
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
            onKeyboardInput = {},
        )
        assertEquals(24, emulator.rows)
        assertEquals(80, emulator.cols)
        val data = "hello termlib\r\n\u001B[31mred\u001B[0m\r\n".encodeToByteArray()
        emulator.writeInput(data, 0, data.size)
        emulator.resize(100, 40)
        assertEquals(40, emulator.rows)
        assertEquals(100, emulator.cols)
        println("ANDROID-TERMLIB-OK")
    }
}
