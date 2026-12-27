package org.connectbot.terminal

import org.connectbot.terminal.ui.ProgressState
import org.connectbot.terminal.ui.TerminalEmulatorFactory
import org.connectbot.terminal.ui.VtTerminalEmulator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * iOS 純 Kotlin emulator 測試（kotlin-terminal-all）：simulator 上
 * 經 factory 建立、ANSI 顏色/bold 亮色/寬字元/scrollback/OSC 9;4/
 * DSR 回應/鍵盤 echo，與 Desktop/commonTest 同一套行為。
 * 真機/IME 手感未驗證。
 */
class IosKotlinTerminalTest {

    @Test
    fun ansiColorWideCharEchoAndSnapshot() {
        val keyboardOut = mutableListOf<ByteArray>()
        var bell = 0
        var progress: Pair<ProgressState, Int>? = null
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 4,
            initialCols = 20,
            onKeyboardInput = { keyboardOut += it },
            onBell = { bell++ },
            onProgressChange = { state, value -> progress = state to value },
        ) as VtTerminalEmulator
        val input = "\u001B[31mR\u001B[1;32mG\u001B[0m plain 中文\r\n" +
            "line2\u0007\u001B]0;MyTitle\u0007\u001B]9;4;1;50\u0007"
        val bytes = input.encodeToByteArray()
        emulator.writeInput(bytes, 0, bytes.size)

        val snap = emulator.snapshot.value
        println("IOS-KOTLIN-TERMINAL-SNAPSHOT:\n${snap.screenText()}")
        assertEquals("R", snap.rows[0][0].text)
        assertEquals(VtTerminalEmulator.PALETTE[1], snap.rows[0][0].fg)
        assertEquals("G", snap.rows[0][1].text)
        assertEquals(VtTerminalEmulator.PALETTE[10], snap.rows[0][1].fg)
        assertTrue(snap.rows[0][1].bold)
        assertEquals("中", snap.rows[0][9].text)
        assertEquals(2, snap.rows[0][9].width)
        assertEquals(0, snap.rows[0][10].width)
        assertEquals("MyTitle", snap.title)
        assertTrue(bell >= 1, "bell not delivered")
        assertEquals(ProgressState.DEFAULT to 50, progress)

        emulator.sendKeyboardInput("echo-ios\r".encodeToByteArray())
        assertEquals("echo-ios\r", keyboardOut.last().decodeToString())

        val dsr = "\u001B[6n".encodeToByteArray()
        emulator.writeInput(dsr, 0, dsr.size)
        assertTrue(
            keyboardOut.any { it.isNotEmpty() && it[0] == 0x1B.toByte() },
            "DSR response missing",
        )

        repeat(10) { i ->
            val line = "scroll-$i\r\n".encodeToByteArray()
            emulator.writeInput(line, 0, line.size)
        }
        assertTrue(
            emulator.snapshot.value.scrollback.isNotEmpty(),
            "scrollback empty",
        )

        val modes = "\u001B[?1049h\u001B[?2004h\u001B[?1h".encodeToByteArray()
        emulator.writeInput(modes, 0, modes.size)
        val modeSnap = emulator.snapshot.value
        assertTrue(modeSnap.alternateScreen, "alt screen mode missing")
        assertTrue(modeSnap.bracketedPaste, "bracketed paste mode missing")
        assertTrue(modeSnap.applicationCursorKeys, "DECCKM mode missing")

        emulator.close()
        println("IOS-KOTLIN-TERMINAL-OK")
    }
}
