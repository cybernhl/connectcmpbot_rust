package org.connectbot.terminal.ui

import androidx.compose.ui.input.key.Key
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Desktop 純 Kotlin 終端機 JVM 測試（kotlin-terminal-all）：
 * emulator 本體在 commonTest（VtTerminalEmulatorTest，jvmTest 一併
 * 跑），本檔驗 Desktop 鍵盤 escape sequence 與鍵盤 echo 路徑
 * （sendKeyboardInput -> onKeyboardInput -> 遠端回顯 writeInput
 * -> snapshot 渲染資料）。CI grep DESKTOP-KOTLIN-TERMINAL-OK
 * 確認真的有執行。Compose Canvas 實際繪製未在此驗（Xvfb/真機待驗）。
 */
class DesktopTerminalTest {

    @Test
    fun keyboardEchoRoundTrip() {
        val sent = mutableListOf<ByteArray>()
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 4,
            initialCols = 20,
            onKeyboardInput = { sent += it },
        ) as VtTerminalEmulator
        // 使用者打字送出，模擬遠端 echo 回來進 emulator 渲染
        emulator.sendKeyboardInput("echo-hello\r".encodeToByteArray())
        assertEquals("echo-hello\r", sent.last().decodeToString())
        val echo = "echo-hello\r\nhello\r\n".encodeToByteArray()
        emulator.writeInput(echo, 0, echo.size)
        val snap = emulator.snapshot.value
        assertEquals("echo-hello", snap.rows[0].joinToString("") { it.text }.trimEnd())
        assertEquals("hello", snap.rows[1].joinToString("") { it.text }.trimEnd())
        assertTrue(snap.cursorRow == 2)
    }

    @Test
    fun keyboardEscapeSequences() {
        fun bytes(
            key: Key, ctrl: Boolean = false, alt: Boolean = false,
            shift: Boolean = false, utf16: Int = 0, app: Boolean = false,
            del: DelKeyMode = DelKeyMode.Delete,
        ): String? = terminalKeyBytes(key, ctrl, alt, shift, utf16, app, del)
            ?.decodeToString()

        assertEquals("\u001B[A", bytes(Key.DirectionUp))
        assertEquals("\u001BOA", bytes(Key.DirectionUp, app = true))
        assertEquals("\u001B[1;5A", bytes(Key.DirectionUp, ctrl = true))
        assertEquals("\u001B[1;2D", bytes(Key.DirectionLeft, shift = true))
        assertEquals("\u001B[H", bytes(Key.MoveHome))
        assertEquals("\u001B[5~", bytes(Key.PageUp))
        assertEquals("\u001B[3;5~", bytes(Key.Delete, ctrl = true))
        assertEquals("\u001BOP", bytes(Key.F1))
        assertEquals("\u001B[1;5P", bytes(Key.F1, ctrl = true))
        assertEquals("\u001B[15~", bytes(Key.F5))
        assertEquals("\u001B[24~", bytes(Key.F12))
        assertEquals("\r", bytes(Key.Enter))
        assertEquals("\u007F", bytes(Key.Backspace))
        assertEquals("\b", bytes(Key.Backspace, del = DelKeyMode.Backspace))
        assertEquals("\t", bytes(Key.Tab))
        assertEquals("\u001B[Z", bytes(Key.Tab, shift = true))
        assertEquals("\u001B", bytes(Key.Escape))
        // Ctrl+C / Ctrl+A（utf16 已是控制碼與給字母兩種）
        assertEquals("\u0003", bytes(Key.C, ctrl = true, utf16 = 3))
        assertEquals("\u0001", bytes(Key.A, ctrl = true, utf16 = 'a'.code))
        assertEquals("\u0000", bytes(Key.Spacebar, ctrl = true, utf16 = ' '.code))
        // 一般字元交 IME，不攔
        assertNull(bytes(Key.A, utf16 = 'a'.code))
        println("DESKTOP-KOTLIN-TERMINAL-OK")
    }
}
