package org.connectbot.terminal.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

/**
 * Terminal 抽象層（階段 2）。
 *
 * 真 termlib（org.connectbot:termlib，Apache-2.0，libvterm native）目前只有
 * Android artifact，沒有 KMP variant（已同步的 connectbot fork 也是以
 * Maven 依賴 org.connectbot:termlib:0.4.0 引入，repo 內沒有 termlib 原始碼）。
 * 因此本層以 expect/actual 切分：
 * - Android：actual 接真 termlib（TerminalEmulatorFactory + Compose Terminal）。
 * - JVM/Desktop：actual 為 libvterm JNI（0.0.S 主線路線調整，見
 *   libvtermMain LibvtermTerminalEmulator 檔頭；0.0.P–0.0.R 的純
 *   Kotlin VT emulator 保留在 `kotlin-terminal` branch）：ANSI
 *   顏色/cursor/alt screen/scrollback/resize 由 libvterm 處理（與
 *   Android 同一 emulator 行為），Canvas 渲染，IME 文字與控制鍵
 *   分工。selection/inline image 等未接項標明於 emulator 檔頭。
 * - iOS（0.0.V）：actual 為 libvterm staticlib cinterop（cb_term
 *   C ABI，邏輯對齊 Terminal.cpp），emulator/渲染與 Desktop 共用
 *   libvtermMain，不用純 Kotlin emulator。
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
 * Terminal emulator 抽象。Android 實作委派真 termlib（libvterm）；
 * JVM 實作同為 libvterm 經 JNI（五 target native 進 JVM jar），
 * iOS 同為 libvterm 經 cinterop staticlib。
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

expect fun createTerminalEmulator(
    initialRows: Int,
    initialCols: Int,
    onKeyboardInput: (ByteArray) -> Unit,
    onBell: () -> Unit,
    onProgressChange: (ProgressState, Int) -> Unit,
): TerminalEmulator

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

/** Compose Terminal 元件。Android 為真 termlib 元件；JVM/iOS 為 Canvas 真終端機渲染（共用）。 */
@Composable
expect fun Terminal(
    terminalEmulator: TerminalEmulator,
    modifier: Modifier = Modifier,
    initialFontSize: TextUnit = 12.sp,
    modifierManager: ModifierManager? = null,
    delKeyMode: DelKeyMode = DelKeyMode.Delete,
    keyboardEnabled: Boolean = true,
)
