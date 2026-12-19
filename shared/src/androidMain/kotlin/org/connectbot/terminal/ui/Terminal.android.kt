package org.connectbot.terminal.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.TextUnit
import org.connectbot.terminal.DelKeyMode as RealDelKeyMode
import org.connectbot.terminal.ModifierManager as RealModifierManager
import org.connectbot.terminal.ProgressState as RealProgressState
import org.connectbot.terminal.Terminal as RealTerminal
import org.connectbot.terminal.TerminalEmulator as RealTerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory as RealTerminalEmulatorFactory

/**
 * Android actual：接真 termlib（org.connectbot:termlib:0.4.0，Apache-2.0，
 * libvterm native），版本與已同步的 connectbot fork 相同。
 * 本檔只做型別轉接，不含 VT 解析邏輯。
 */
internal class AndroidTerminalEmulator(
    val real: RealTerminalEmulator,
    private val onKeyboardInput: (ByteArray) -> Unit,
) : TerminalEmulator {
    override val rows: Int get() = real.dimensions.rows
    override val cols: Int get() = real.dimensions.columns

    override fun writeInput(buffer: ByteArray, offset: Int, length: Int) {
        real.writeInput(buffer, offset, length)
    }

    override fun sendKeyboardInput(data: ByteArray) {
        // 真 termlib 的鍵盤路徑由其 Compose 元件處理；程式注入的 bytes
        // 直接走 onKeyboardInput，與 transport 輸出同路徑。
        onKeyboardInput(data)
    }

    override fun resize(columns: Int, rows: Int) {
        real.resize(rows, columns)
    }
}

actual fun createTerminalEmulator(
    initialRows: Int,
    initialCols: Int,
    onKeyboardInput: (ByteArray) -> Unit,
    onBell: () -> Unit,
    onProgressChange: (ProgressState, Int) -> Unit,
): TerminalEmulator {
    val real = RealTerminalEmulatorFactory.create(
        initialRows = initialRows,
        initialCols = initialCols,
        onKeyboardInput = onKeyboardInput,
        onBell = onBell,
        onProgressChange = { state, progress ->
            onProgressChange(state.toCommon(), progress)
        },
    )
    return AndroidTerminalEmulator(real, onKeyboardInput)
}

private fun RealProgressState.toCommon(): ProgressState = when (this) {
    RealProgressState.HIDDEN -> ProgressState.HIDDEN
    RealProgressState.DEFAULT -> ProgressState.DEFAULT
    RealProgressState.ERROR -> ProgressState.ERROR
    RealProgressState.INDETERMINATE -> ProgressState.INDETERMINATE
    RealProgressState.WARNING -> ProgressState.WARNING
}

private fun DelKeyMode.toReal(): RealDelKeyMode = when (this) {
    DelKeyMode.Delete -> RealDelKeyMode.Delete
    DelKeyMode.Backspace -> RealDelKeyMode.Backspace
}

/** 把 common 的修飾鍵狀態轉接給真 termlib 的 ModifierManager 介面。 */
private class ModifierManagerAdapter(
    private val delegate: ModifierManager,
) : RealModifierManager {
    override fun isCtrlActive(): Boolean = delegate.ctrlActive
    override fun isAltActive(): Boolean = delegate.altActive
    override fun isShiftActive(): Boolean = false
    override fun clearTransients() {
        delegate.ctrlActive = false
        delegate.altActive = false
    }
}

@Composable
actual fun Terminal(
    terminalEmulator: TerminalEmulator,
    modifier: Modifier,
    initialFontSize: TextUnit,
    modifierManager: ModifierManager?,
    delKeyMode: DelKeyMode,
    keyboardEnabled: Boolean,
) {
    val androidEmulator = terminalEmulator as AndroidTerminalEmulator
    val realModifierManager = remember(modifierManager) {
        modifierManager?.let { ModifierManagerAdapter(it) }
    }
    RealTerminal(
        terminalEmulator = androidEmulator.real,
        modifier = modifier,
        initialFontSize = initialFontSize,
        modifierManager = realModifierManager,
        delKeyMode = delKeyMode.toReal(),
        keyboardEnabled = keyboardEnabled,
    )
}
