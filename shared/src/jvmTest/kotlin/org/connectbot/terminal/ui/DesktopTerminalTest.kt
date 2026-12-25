package org.connectbot.terminal.ui

import androidx.compose.ui.input.key.Key
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Desktop 真終端機 JVM 測試（0.0.S libvterm JNI 路線）：emulator
 * 吃 ANSI 後的 screen buffer / cursor / resize / scrollback 與
 * 鍵盤 escape sequence。native 由 CI 以 zig/mingw cross 建置並
 * 進 jar 資源，測試在 host 平台真載入 .so/.dll/.dylib。
 * CI build job 跑 :shared:jvmTest 並 grep DESKTOP-TERMLIB-TEST-OK，
 * 確認測試真的有執行（不是被跳過的綠）。
 * 純 Kotlin 版測試保留在 kotlin-terminal branch。
 */
class DesktopTerminalTest {

    private fun emulator(
        rows: Int = 4,
        cols: Int = 10,
        sent: MutableList<ByteArray> = mutableListOf(),
        bells: MutableList<Unit> = mutableListOf(),
    ): LibvtermTerminalEmulator = LibvtermTerminalEmulator(
        initialRows = rows,
        initialCols = cols,
        keyboardInputCallback = { sent += it },
        onBell = { bells += Unit },
    )

    private fun LibvtermTerminalEmulator.feed(s: String) {
        val bytes = s.encodeToByteArray()
        writeInput(bytes, 0, bytes.size)
    }

    @Test
    fun plainTextAndCursor() {
        val e = emulator()
        e.feed("hello\r\nworld")
        val snap = e.snapshot.value
        assertEquals("hello", snap.rows[0].joinToString("") { it.text }.trimEnd())
        assertEquals("world", snap.rows[1].joinToString("") { it.text }.trimEnd())
        assertEquals(1, snap.cursorRow)
        assertEquals(5, snap.cursorCol)
    }

    @Test
    fun ansiColors256AndTruecolor() {
        val e = emulator()
        e.feed("\u001B[31mR\u001B[1;32mG\u001B[38;5;196mX\u001B[48;2;10;20;30mY\u001B[0mZ\u001B[8mH\u001B[28mI")
        val row = e.snapshot.value.rows[0]
        assertEquals(LibvtermTerminalEmulator.PALETTE[1], row[0].fg)
        assertFalse(row[0].bold)
        assertEquals(LibvtermTerminalEmulator.PALETTE[10], row[1].fg) // bold-highbright 亮綠
        assertTrue(row[1].bold)
        assertEquals(LibvtermTerminalEmulator.argb(255, 0, 0), row[2].fg) // 256 色 196
        assertEquals(LibvtermTerminalEmulator.argb(10, 20, 30), row[3].bg)
        assertEquals(TermCell.DEFAULT_FG, row[4].fg)
        assertEquals(TermCell.DEFAULT_BG, row[4].bg)
        assertTrue(row[5].hidden) // SGR 8 conceal
        assertFalse(row[6].hidden)
    }

    @Test
    fun cursorMovementEraseAndWrap() {
        val e = emulator(rows = 3, cols = 5)
        e.feed("abcdeX") // 滿行後 wrap
        assertEquals("abcde", e.snapshot.value.rows[0].joinToString("") { it.text })
        assertEquals('X', e.snapshot.value.rows[1][0].text[0])
        e.feed("\u001B[1;1H\u001B[K") // 回左上清行
        assertEquals("", e.snapshot.value.rows[0].joinToString("") { it.text }.trimEnd())
        assertEquals(0, e.snapshot.value.cursorRow)
        assertEquals(0, e.snapshot.value.cursorCol)
        e.feed("ab\u001B[2D\u001B[P") // 左移 2 刪 1 字元
        assertEquals("b", e.snapshot.value.rows[0].joinToString("") { it.text }.trimEnd())
    }

    @Test
    fun scrollbackAndAltScreen() {
        val e = emulator(rows = 2, cols = 10)
        e.feed("one\r\ntwo\r\nthree")
        var snap = e.snapshot.value
        assertEquals(listOf("one"), snap.scrollbackText().lines())
        assertEquals("two", snap.rows[0].joinToString("") { it.text }.trimEnd())
        assertEquals("three", snap.rows[1].joinToString("") { it.text }.trimEnd())

        // libvterm 進 alt screen 不自動歸零 cursor（與 Android
        // termlib 同行為），明示 home 後寫 ALT。
        e.feed("\u001B[?1049h\u001B[HALT")
        snap = e.snapshot.value
        assertTrue(snap.alternateScreen)
        assertEquals("ALT", snap.rows[0].joinToString("") { it.text }.trimEnd())
        e.feed("\u001B[?1049l")
        snap = e.snapshot.value
        assertFalse(snap.alternateScreen)
        assertEquals("three", snap.rows[1].joinToString("") { it.text }.trimEnd())
    }

    @Test
    fun resizeReflowAndClampsCursor() {
        val e = emulator(rows = 4, cols = 10)
        e.feed("hello\r\nworld!")
        e.resize(5, 2)
        var snap = e.snapshot.value
        assertEquals(5, snap.cols)
        assertEquals(2, snap.rowCount)
        // libvterm resize reflow：hello/world 保留，超出列寬的
        // "!" 被截斷（與 Android termlib 同行為）。
        assertEquals("hello", snap.rows[0].joinToString("") { it.text }.trimEnd())
        assertEquals("world", snap.rows[1].joinToString("") { it.text }.trimEnd())
        assertTrue(snap.cursorCol < 5)
        assertTrue(snap.cursorRow < 2)
        e.resize(20, 6)
        snap = e.snapshot.value
        assertEquals("hello", snap.rows[0].joinToString("") { it.text }.trimEnd())
        assertEquals(20, snap.rows[0].size)
    }

    @Test
    fun splitEscapeAndUtf8AcrossChunks() {
        val e = emulator()
        e.feed("\u001B[3")
        e.feed("2m\u4E2D") // 中：寬字元佔 2 格
        val snap = e.snapshot.value
        assertEquals("\u4E2D", snap.rows[0][0].text)
        assertEquals(2, snap.rows[0][0].width)
        assertEquals(0, snap.rows[0][1].width)
        assertEquals(LibvtermTerminalEmulator.PALETTE[2], snap.rows[0][0].fg)
        assertEquals(2, snap.cursorCol)
        // UTF-8 位元組切一半
        val bytes = "\u6587".encodeToByteArray()
        e.writeInput(bytes, 0, 1)
        e.writeInput(bytes, 1, bytes.size - 1)
        assertEquals("\u6587", e.snapshot.value.rows[0][2].text)
    }

    @Test
    fun scrollRegionInsertDeleteLines() {
        val e = emulator(rows = 4, cols = 10)
        e.feed("a\r\nb\r\nc\r\nd")
        e.feed("\u001B[2;3r\u001B[2;1H\u001B[L") // region 2-3 行，於第 2 行插一行
        var snap = e.snapshot.value
        assertEquals("", snap.rows[1].joinToString("") { it.text }.trimEnd())
        assertEquals("b", snap.rows[2].joinToString("") { it.text }.trimEnd())
        assertEquals("d", snap.rows[3].joinToString("") { it.text }.trimEnd())
        e.feed("\u001B[M") // 刪一行
        snap = e.snapshot.value
        assertEquals("b", snap.rows[1].joinToString("") { it.text }.trimEnd())
    }

    @Test
    fun oscTitleBellProgressModesAndDsr() {
        val sent = mutableListOf<ByteArray>()
        val bells = mutableListOf<Unit>()
        var progress: Pair<ProgressState, Int>? = null
        val e = LibvtermTerminalEmulator(
            initialRows = 4, initialCols = 10,
            keyboardInputCallback = { sent += it },
            onBell = { bells += Unit },
            onProgressChange = { s, p -> progress = s to p },
        )
        e.feed("\u001B]2;my title\u0007")
        assertEquals("my title", e.snapshot.value.title)
        assertEquals(0, bells.size) // OSC 結尾的 BEL 不是 bell
        e.feed("\u0007")
        assertEquals(1, bells.size)
        e.feed("\u001B]9;4;1;42\u001B\\")
        assertEquals(ProgressState.DEFAULT to 42, progress)
        e.feed("ab\u001B[6n")
        assertEquals("\u001B[1;3R", sent.last().decodeToString())
        // 使用者鍵盤輸入也要真的送出（同名解析遞迴的回歸測試）
        e.sendKeyboardInput("echo-hello\r".encodeToByteArray())
        assertEquals("echo-hello\r", sent.last().decodeToString())
        // DECCKM / bracketed paste 經 nativeGetModes 讀回
        assertFalse(e.snapshot.value.applicationCursorKeys)
        assertFalse(e.snapshot.value.bracketedPaste)
        e.feed("\u001B[?1h\u001B[?2004h")
        assertTrue(e.snapshot.value.applicationCursorKeys)
        assertTrue(e.snapshot.value.bracketedPaste)
        e.feed("\u001B[?1l\u001B[?2004l\u001B[?25l")
        assertFalse(e.snapshot.value.applicationCursorKeys)
        assertFalse(e.snapshot.value.bracketedPaste)
        assertFalse(e.snapshot.value.cursorVisible)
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
        println("DESKTOP-TERMLIB-TEST-OK")
    }
}
