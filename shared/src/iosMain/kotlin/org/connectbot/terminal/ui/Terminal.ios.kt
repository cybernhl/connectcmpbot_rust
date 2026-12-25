package org.connectbot.terminal.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.TextUnit
import platform.Foundation.NSLock

/**
 * iOS actual：libvterm staticlib cinterop emulator（不用純 Kotlin
 * emulator）+ 共用渲染（libvtermMain LibvtermTerminal，與 Desktop
 * 同一份）。IME/剪貼簿：隱藏 BasicTextField 承接軟體鍵盤與組字，
 * 雙擊貼上（UIPasteboard 經 LocalClipboardManager）。
 */

actual fun createTerminalEmulator(
    initialRows: Int,
    initialCols: Int,
    onKeyboardInput: (ByteArray) -> Unit,
    onBell: () -> Unit,
    onProgressChange: (ProgressState, Int) -> Unit,
): TerminalEmulator = LibvtermTerminalEmulator(
    initialRows = initialRows,
    initialCols = initialCols,
    keyboardInputCallback = onKeyboardInput,
    onBell = onBell,
    onProgressChange = onProgressChange,
)

@Composable
actual fun Terminal(
    terminalEmulator: TerminalEmulator,
    modifier: Modifier,
    initialFontSize: TextUnit,
    modifierManager: ModifierManager?,
    delKeyMode: DelKeyMode,
    keyboardEnabled: Boolean,
) {
    LibvtermTerminal(
        terminalEmulator = terminalEmulator,
        modifier = modifier,
        initialFontSize = initialFontSize,
        modifierManager = modifierManager,
        delKeyMode = delKeyMode,
        keyboardEnabled = keyboardEnabled,
        enableDoubleTapPaste = true,
    )
}

internal actual class TermLock {
    private val lock = NSLock()

    actual fun <T> withLock(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }
}
