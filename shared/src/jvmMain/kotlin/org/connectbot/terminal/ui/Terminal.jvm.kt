package org.connectbot.terminal.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.TextUnit

/**
 * JVM/Desktop actual：libvterm JNI emulator + 共用渲染
 * （libvtermMain LibvtermTerminal，iOS 同一份渲染邏輯）。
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
        enableDoubleTapPaste = false,
    )
}

internal actual class TermLock {
    private val lock = Any()

    actual fun <T> withLock(block: () -> T): T = synchronized(lock, block)
}
