package org.connectbot.terminal

import org.connectbot.terminal.ui.LibvtermTerminalEmulator
import org.connectbot.terminal.ui.ProgressState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * iOS libvterm emulator 測試（0.0.V）：cinterop staticlib 真解析
 * ANSI 顏色/bold-highbright/寬字元/scrollback/OSC 9;4/DSR 回應，
 * 與 Desktop JVM 測試同一套行為斷言。真機/IME 手感未驗證。
 */
class IosLibvtermTest {

    @Test
    fun ansiColorWideCharAndSnapshot() {
        val keyboardOut = mutableListOf<ByteArray>()
        var bell = 0
        var progress: Pair<ProgressState, Int>? = null
        val emulator = LibvtermTerminalEmulator(
            initialRows = 4,
            initialCols = 20,
            keyboardInputCallback = { keyboardOut += it },
            onBell = { bell++ },
            onProgressChange = { state, value -> progress = state to value },
        )
        val input = "\u001B[31mR\u001B[1;32mG\u001B[0m plain 中文\r\n" +
            "line2\u0007\u001B]0;MyTitle\u0007\u001B]9;4;1;50\u0007"
        val bytes = input.encodeToByteArray()
        emulator.writeInput(bytes, 0, bytes.size)

        val snap = emulator.snapshot.value
        println("IOS-LIBVTERM-SNAPSHOT:\n${snap.screenText()}")
        assertEquals("R", snap.rows[0][0].text)
        assertEquals(LibvtermTerminalEmulator.PALETTE[1], snap.rows[0][0].fg)
        assertEquals("G", snap.rows[0][1].text)
        // bold + palette 2 -> bold-highbright 亮綠 palette[10]
        assertEquals(LibvtermTerminalEmulator.PALETTE[10], snap.rows[0][1].fg)
        assertTrue(snap.rows[0][1].bold)
        // 寬字元：首格 width=2、續格 width=0
        assertEquals("中", snap.rows[0][9].text)
        assertEquals(2, snap.rows[0][9].width)
        assertEquals(0, snap.rows[0][10].width)
        assertEquals("MyTitle", snap.title)
        assertTrue(bell >= 1, "bell not delivered")
        assertEquals(ProgressState.DEFAULT to 50, progress)

        // DSR 查詢 -> libvterm 經 keyboard output 回應 ESC[..R
        val dsr = "\u001B[6n".encodeToByteArray()
        emulator.writeInput(dsr, 0, dsr.size)
        assertTrue(
            keyboardOut.any { it.isNotEmpty() && it[0] == 0x1B.toByte() },
            "DSR response missing",
        )

        // scrollback：餵超過畫面列數的行
        repeat(10) { i ->
            val line = "scroll-$i\r\n".encodeToByteArray()
            emulator.writeInput(line, 0, line.size)
        }
        assertTrue(
            emulator.snapshot.value.scrollback.isNotEmpty(),
            "scrollback empty",
        )
        println("IOS-LIBVTERM-SCROLLBACK-OK size=${emulator.snapshot.value.scrollback.size}")

        // alt screen + bracketed paste + DECCKM modes
        val modes = "\u001B[?1049h\u001B[?2004h\u001B[?1h".encodeToByteArray()
        emulator.writeInput(modes, 0, modes.size)
        val modeSnap = emulator.snapshot.value
        assertTrue(modeSnap.alternateScreen, "alt screen mode missing")
        assertTrue(modeSnap.bracketedPaste, "bracketed paste mode missing")
        assertTrue(modeSnap.applicationCursorKeys, "DECCKM mode missing")

        emulator.close()
        println("IOS-LIBVTERM-TEST-OK")
    }
}
