package org.connectbot.terminal.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

/**
 * Terminal 抽象層（kotlin-terminal-all branch，0.A.E-kt）。
 *
 * 本 branch 全平台純 Kotlin emulator：Desktop(JVM)/Android/iOS 共用
 * commonMain 的 [VtTerminalEmulator] + [KotlinTerminal] Canvas 渲染，
 * 取代主線 master 的 libvterm JNI（Desktop）、真 termlib AAR
 * （Android）、libvterm cinterop staticlib（iOS）。因此不再需要
 * expect/actual 切分 emulator/渲染；平台差異只剩 [TermLock] actual
 * （JVM/Android synchronized、iOS NSLock）與各平台 IME/剪貼簿由
 * Compose common API 承接（BasicTextField / LocalClipboardManager）。
 * libvterm/termlib 原始碼（cpp/）保留在 repo 但不參與建置，
 * 切回 master 即恢復主線路線。
 */

/** 對齊真 termlib 的 DelKeyMode（sealed class 的 Delete/Backspace）。 */
enum class DelKeyMode {
    Delete,
    Backspace,
}

/** 對齊真 termlib 的 ProgressState（OSC 9;4）。 */
enum class ProgressState {
    HIDDEN,
    DEFAULT,
    ERROR,
    INDETERMINATE,
    WARNING,
}

/** 修飾鍵狀態（Ctrl/Alt），由 UI 的 on-screen 按鍵與實體鍵盤共用。 */
interface ModifierManager {
    var ctrlActive: Boolean
    var altActive: Boolean
}

class DefaultModifierManager : ModifierManager {
    override var ctrlActive: Boolean = false
    override var altActive: Boolean = false
}

/**
 * Terminal emulator 抽象。本 branch 三平台實作皆為純 Kotlin
 * [VtTerminalEmulator]（commonMain 同一份）。
 */
interface TerminalEmulator {
    val rows: Int
    val cols: Int

    /** 遠端資料進來（transport → bridge → 這裡）。 */
    fun writeInput(buffer: ByteArray, offset: Int, length: Int)

    /** 使用者鍵盤輸入出去（UI → 這裡 → transport 的 onKeyboardInput）。 */
    fun sendKeyboardInput(data: ByteArray)

    fun resize(columns: Int, rows: Int)
}

fun createTerminalEmulator(
    initialRows: Int,
    initialCols: Int,
    onKeyboardInput: (ByteArray) -> Unit,
    onBell: () -> Unit,
    onProgressChange: (ProgressState, Int) -> Unit,
): TerminalEmulator = VtTerminalEmulator(
    initialRows = initialRows,
    initialCols = initialCols,
    onKeyboardInput = onKeyboardInput,
    onBell = onBell,
    onProgressChange = onProgressChange,
)

object TerminalEmulatorFactory {
    fun create(
        initialRows: Int,
        initialCols: Int,
        onKeyboardInput: (ByteArray) -> Unit,
        onBell: () -> Unit = {},
        onProgressChange: (ProgressState, Int) -> Unit = { _, _ -> },
    ): TerminalEmulator = createTerminalEmulator(
        initialRows = initialRows,
        initialCols = initialCols,
        onKeyboardInput = onKeyboardInput,
        onBell = onBell,
        onProgressChange = onProgressChange,
    )
}

/**
 * Compose Terminal 元件：三平台共用 Canvas 渲染（[KotlinTerminal]）。
 * 雙擊貼上三平台皆啟用（主線只有 iOS；Desktop/Android 另有
 * Ctrl+Shift+V / 長按貼上，雙擊貼上為本 branch 行為差異）。
 */
@Composable
fun Terminal(
    terminalEmulator: TerminalEmulator,
    modifier: Modifier = Modifier,
    initialFontSize: TextUnit = 12.sp,
    modifierManager: ModifierManager? = null,
    delKeyMode: DelKeyMode = DelKeyMode.Delete,
    keyboardEnabled: Boolean = true,
) {
    KotlinTerminal(
        terminalEmulator = terminalEmulator,
        modifier = modifier,
        initialFontSize = initialFontSize,
        modifierManager = modifierManager,
        delKeyMode = delKeyMode,
        keyboardEnabled = keyboardEnabled,
        enableDoubleTapPaste = true,
    )
}
