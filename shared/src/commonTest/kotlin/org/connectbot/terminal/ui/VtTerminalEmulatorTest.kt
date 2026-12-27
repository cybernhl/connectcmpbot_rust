package org.connectbot.terminal.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 純 Kotlin emulator commonTest（kotlin-terminal-all）：同一份測試
 * 在 JVM（jvmTest）、iOS simulator（iosSimulatorArm64Test）跑，
 * Android 由 instrumented test 另驗 factory 路徑。來源為舊
 * kotlin-terminal branch 的 9 測試，擴充寬字元邊界、bracketed
 * paste、alt screen cursor 還原、resize 縮列進 scrollback、
 * selection 擷取、combining、DEC graphics、ED3 等。
 */
class VtTerminalEmulatorTest {

    private fun emulator(
        rows: Int = 4,
        cols: Int = 10,
        sent: MutableList<ByteArray> = mutableListOf(),
        bells: MutableList<Unit> = mutableListOf(),
    ): VtTerminalEmulator = VtTerminalEmulator(
        initialRows = rows,
        initialCols = cols,
        onKeyboardInput = { sent += it },
        onBell = { bells += Unit },
    )

    private fun VtTerminalEmulator.feed(s: String) {
        val bytes = s.encodeToByteArray()
        writeInput(bytes, 0, bytes.size)
    }

    private fun VtSnapshot.line(row: Int): String =
        rows[row].joinToString("") { it.text }.trimEnd()

    @Test
    fun plainTextAndCursor() {
        val e = emulator()
        e.feed("hello\r\nworld")
        val snap = e.snapshot.value
        assertEquals("hello", snap.line(0))
        assertEquals("world", snap.line(1))
        assertEquals(1, snap.cursorRow)
        assertEquals(5, snap.cursorCol)
    }

    @Test
    fun ansiColors256TruecolorDimHidden() {
        val e = emulator()
        e.feed("\u001B[31mR\u001B[1;32mG\u001B[38;5;196mX\u001B[48;2;10;20;30mY\u001B[0mZ\u001B[2mD\u001B[8mH")
        val row = e.snapshot.value.rows[0]
        assertEquals(VtTerminalEmulator.PALETTE[1], row[0].fg)
        assertFalse(row[0].bold)
        assertEquals(VtTerminalEmulator.PALETTE[10], row[1].fg) // bold 亮綠
        assertTrue(row[1].bold)
        assertEquals(VtTerminalEmulator.palette256(196), row[2].fg)
        assertEquals(VtTerminalEmulator.argb(10, 20, 30), row[3].bg)
        assertEquals(VtCell.DEFAULT_FG, row[4].fg)
        assertEquals(VtCell.DEFAULT_BG, row[4].bg)
        assertTrue(row[5].dim) // SGR 2（libvterm 版無此 attr）
        assertTrue(row[6].hidden) // SGR 8 conceal
        // 冒號形式 truecolor 38:2::r:g:b
        e.feed("\u001B[38:2::1:2:3mC")
        assertEquals(VtTerminalEmulator.argb(1, 2, 3), e.snapshot.value.rows[0][7].fg)
    }

    @Test
    fun cursorMovementEraseAndWrap() {
        val e = emulator(rows = 3, cols = 5)
        e.feed("abcdeX") // 滿行後 wrap
        assertEquals("abcde", e.snapshot.value.line(0))
        assertEquals('X', e.snapshot.value.rows[1][0].text[0])
        e.feed("\u001B[1;1H\u001B[K") // 回左上清行
        assertEquals("", e.snapshot.value.line(0))
        assertEquals(0, e.snapshot.value.cursorRow)
        assertEquals(0, e.snapshot.value.cursorCol)
        e.feed("ab\u001B[2D\u001B[P") // 左移 2 刪 1 字元
        assertEquals("b", e.snapshot.value.line(0))
    }

    @Test
    fun scrollbackAltScreenAndCursorRestore() {
        val e = emulator(rows = 2, cols = 10)
        e.feed("one\r\ntwo\r\nthree")
        var snap = e.snapshot.value
        assertEquals(listOf("one"), snap.scrollbackText().lines())
        assertEquals("two", snap.line(0))
        assertEquals("three", snap.line(1))

        // 1049：進 alt screen 存 cursor 並歸零，離開還原主畫面與 cursor
        e.feed("\u001B[?1049hALT")
        snap = e.snapshot.value
        assertTrue(snap.alternateScreen)
        assertEquals("ALT", snap.line(0))
        e.feed("\u001B[?1049l")
        snap = e.snapshot.value
        assertFalse(snap.alternateScreen)
        assertEquals("three", snap.line(1))
        assertEquals(1, snap.cursorRow)
        assertEquals(5, snap.cursorCol)
        // alt screen 內容不進 scrollback
        assertEquals(listOf("one"), snap.scrollbackText().lines())
    }

    @Test
    fun resizePreservesContentClampsCursorAndShrinkToScrollback() {
        val e = emulator(rows = 4, cols = 10)
        e.feed("hello\r\nworld!")
        e.resize(5, 2)
        var snap = e.snapshot.value
        assertEquals(5, snap.cols)
        assertEquals(2, snap.rowCount)
        // 不 reflow（與 libvterm 差異）：保留左上，超出列寬截斷
        assertEquals("hello", snap.line(0))
        assertEquals("world", snap.line(1))
        assertTrue(snap.cursorCol < 5)
        assertTrue(snap.cursorRow < 2)
        e.resize(20, 6)
        snap = e.snapshot.value
        assertEquals("hello", snap.line(0))
        assertEquals(20, snap.rows[0].size)

        // 縮小列數且 cursor 在下方：上方行進 scrollback 保住 cursor 行
        val e2 = emulator(rows = 4, cols = 10)
        e2.feed("a\r\nb\r\nc\r\nd")
        e2.resize(10, 2)
        val snap2 = e2.snapshot.value
        assertEquals(listOf("a", "b"), snap2.scrollbackText().lines())
        assertEquals("c", snap2.line(0))
        assertEquals("d", snap2.line(1))
        assertEquals(1, snap2.cursorRow)
    }

    @Test
    fun wideCharBoundaryCombiningAndSplitUtf8() {
        val e = emulator(rows = 3, cols = 5)
        e.feed("\u001B[3")
        e.feed("2m\u4E2D") // 中：寬字元佔 2 格，escape 跨 chunk
        var snap = e.snapshot.value
        assertEquals("\u4E2D", snap.rows[0][0].text)
        assertEquals(2, snap.rows[0][0].width)
        assertEquals(0, snap.rows[0][1].width)
        assertEquals(VtTerminalEmulator.PALETTE[2], snap.rows[0][0].fg)
        assertEquals(2, snap.cursorCol)
        // UTF-8 位元組切一半
        val bytes = "\u6587".encodeToByteArray()
        e.writeInput(bytes, 0, 1)
        e.writeInput(bytes, 1, bytes.size - 1)
        assertEquals("\u6587", e.snapshot.value.rows[0][2].text)
        // 寬字元落在最後一格：換行到下一列首格，殘格空白
        val e2 = emulator(rows = 3, cols = 4)
        e2.feed("abc\u4E2D")
        snap = e2.snapshot.value
        assertEquals("abc", snap.line(0))
        assertEquals("\u4E2D", snap.rows[1][0].text)
        assertEquals(2, snap.rows[1][0].width)
        // combining mark 附加到前一格不佔格
        val e3 = emulator(rows = 2, cols = 10)
        e3.feed("e\u0301x")
        snap = e3.snapshot.value
        assertEquals("e\u0301", snap.rows[0][0].text)
        assertEquals("x", snap.rows[0][1].text)
        assertEquals(2, snap.cursorCol)
    }

    @Test
    fun scrollRegionInsertDeleteLines() {
        val e = emulator(rows = 4, cols = 10)
        e.feed("a\r\nb\r\nc\r\nd")
        e.feed("\u001B[2;3r\u001B[2;1H\u001B[L") // region 2-3 行，於第 2 行插一行
        var snap = e.snapshot.value
        assertEquals("", snap.line(1))
        assertEquals("b", snap.line(2))
        assertEquals("d", snap.line(3))
        e.feed("\u001B[M") // 刪一行
        snap = e.snapshot.value
        assertEquals("b", snap.line(1))
    }

    @Test
    fun oscTitleBellProgressModesDsrAndBracketedPaste() {
        val sent = mutableListOf<ByteArray>()
        val bells = mutableListOf<Unit>()
        var progress: Pair<ProgressState, Int>? = null
        val e = VtTerminalEmulator(
            initialRows = 4, initialCols = 10,
            onKeyboardInput = { sent += it },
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
        // OSC 52 clipboard 忽略（不崩、不回應）
        e.feed("\u001B]52;c;aGVsbG8=\u0007")
        e.feed("ab\u001B[6n")
        assertEquals("\u001B[1;3R", sent.last().decodeToString())
        // 使用者鍵盤輸入真的送出（echo 路徑）
        e.sendKeyboardInput("echo-hello\r".encodeToByteArray())
        assertEquals("echo-hello\r", sent.last().decodeToString())
        // DECCKM / bracketed paste / cursor hide 模式旗標
        assertFalse(e.snapshot.value.applicationCursorKeys)
        assertFalse(e.snapshot.value.bracketedPaste)
        e.feed("\u001B[?1h\u001B[?2004h")
        assertTrue(e.snapshot.value.applicationCursorKeys)
        assertTrue(e.snapshot.value.bracketedPaste)
        // bracketed paste payload 加標記、換行正規化
        assertEquals(
            "\u001B[200~a\rb\u001B[201~",
            pastePayload("a\nb", bracketedPaste = true),
        )
        assertEquals("a\rb", pastePayload("a\r\nb", bracketedPaste = false))
        e.feed("\u001B[?1l\u001B[?2004l\u001B[?25l")
        assertFalse(e.snapshot.value.applicationCursorKeys)
        assertFalse(e.snapshot.value.bracketedPaste)
        assertFalse(e.snapshot.value.cursorVisible)
    }

    @Test
    fun selectionTextExtraction() {
        val e = emulator(rows = 2, cols = 10)
        e.feed("one\r\ntwo\r\nthree")
        val snap = e.snapshot.value
        val lines = snap.scrollback + snap.rows
        // 跨 scrollback 與畫面選取
        assertEquals("one\ntwo\nthr", selectedText(lines, 0, 0, 2, 2))
        // 順序顛倒自動正規化
        assertEquals("one\ntwo\nthr", selectedText(lines, 2, 2, 0, 0))
        // 單行部分選取、右側空白裁掉
        assertEquals("wo", selectedText(lines, 1, 1, 1, 9))
        // 寬字元不重複（續格 text 空）
        val e2 = emulator(rows = 2, cols = 10)
        e2.feed("a\u4E2Db")
        val lines2 = e2.snapshot.value.scrollback + e2.snapshot.value.rows
        assertEquals("a\u4E2Db", selectedText(lines2, 0, 0, 0, 3))
    }

    @Test
    fun decGraphicsInsertModeTabAndEraseScrollback() {
        val e = emulator(rows = 3, cols = 10)
        e.feed("\u001B(0lqk\u001B(B") // DEC special graphics：┌─
        assertEquals("\u250C\u2500\u2510", e.snapshot.value.line(0))
        // insert mode
        val e2 = emulator(rows = 2, cols = 10)
        e2.feed("ac\u001B[2D\u001B[4hb\u001B[4l")
        assertEquals("abc", e2.snapshot.value.line(0))
        // tab 到 8 的倍數
        val e3 = emulator(rows = 2, cols = 20)
        e3.feed("a\tb")
        assertEquals("b", e3.snapshot.value.rows[0][8].text)
        // ED 3 清 scrollback
        val e4 = emulator(rows = 2, cols = 10)
        e4.feed("one\r\ntwo\r\nthree")
        assertTrue(e4.snapshot.value.scrollback.isNotEmpty())
        e4.feed("\u001B[3J")
        assertTrue(e4.snapshot.value.scrollback.isEmpty())
        println("KOTLIN-TERMINAL-COMMON-OK")
    }
}
