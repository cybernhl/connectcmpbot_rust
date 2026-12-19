package org.connectbot.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * TODO(階段2): 本檔是 termlib 的暫時 stub，形狀對齊 shared 現有引用
 * （TerminalBridge / ConsoleScreen / ConsoleViewModel），行為只做到
 * 「把收到的 bytes 以純文字顯示、把鍵盤輸入送回去」。
 * 階段 2 從已同步的 connectbot fork 移植真 termlib 後整檔換掉，
 * 不要在這裡繼續加 ANSI 解析邏輯。
 */

/** 對應 termlib 的 DelKeyMode（stub）。 */
enum class DelKeyMode {
    Delete,
    Backspace,
}

/** 對應 termlib 的 ProgressState（stub）。ConsoleViewModel 只用到 [HIDDEN] 判斷。 */
enum class ProgressState {
    HIDDEN,
    INDETERMINATE,
    DETERMINATE,
}

/** 對應 termlib 的 ModifierManager（stub）：Ctrl/Alt 等修飾鍵狀態。 */
interface ModifierManager {
    var ctrlActive: Boolean
    var altActive: Boolean
}

class DefaultModifierManager : ModifierManager {
    override var ctrlActive: Boolean = false
    override var altActive: Boolean = false
}

/**
 * 對應 termlib 的 TerminalEmulator（stub）。
 * 真實作負責 VT 解析與畫面模型；stub 只累積純文字供顯示。
 */
class TerminalEmulator internal constructor(
    initialRows: Int,
    initialCols: Int,
    private val onKeyboardInput: (ByteArray) -> Unit,
    private val onBell: () -> Unit,
) {
    var rows: Int = initialRows
        private set
    var cols: Int = initialCols
        private set

    private val _text = MutableStateFlow("")
    val text: StateFlow<String> = _text.asStateFlow()

    /** 遠端資料進來（transport → bridge → 這裡）。 */
    fun writeInput(buffer: ByteArray, offset: Int, length: Int) {
        val chunk = buffer.decodeToString(offset, offset + length)
        if (chunk.contains('\u0007')) onBell()
        _text.update { (it + chunk.replace("\r\n", "\n")).takeLast(MAX_TEXT_CHARS) }
    }

    /** 使用者鍵盤輸入出去（UI → 這裡 → transport）。 */
    fun sendKeyboardInput(data: ByteArray) {
        onKeyboardInput(data)
    }

    fun resize(columns: Int, rows: Int) {
        this.cols = columns
        this.rows = rows
    }

    private companion object {
        const val MAX_TEXT_CHARS = 64 * 1024
    }
}

object TerminalEmulatorFactory {
    fun create(
        initialRows: Int,
        initialCols: Int,
        onKeyboardInput: (ByteArray) -> Unit,
        onBell: () -> Unit = {},
    ): TerminalEmulator = TerminalEmulator(
        initialRows = initialRows,
        initialCols = initialCols,
        onKeyboardInput = onKeyboardInput,
        onBell = onBell,
    )
}

/**
 * 對應 termlib 的 Compose Terminal 元件（stub）。
 * 簽名對齊 ConsoleScreen 的呼叫；顯示純文字並轉送鍵盤輸入。
 * TODO(階段2): 換真 termlib 後，Desktop 焦點行為須細測（見 docs/PLAN.md 已知問題）。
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
    val text by terminalEmulator.text.collectAsState()
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (keyboardEnabled) {
            runCatching { focusRequester.requestFocus() }
        }
    }
    Box(
        modifier = modifier
            .background(Color.Black)
            .focusRequester(focusRequester)
            .focusable(enabled = keyboardEnabled)
            .onKeyEvent { event ->
                if (!keyboardEnabled || event.type != KeyEventType.KeyDown) {
                    return@onKeyEvent false
                }
                val special: ByteArray? = when (event.key) {
                    Key.Enter, Key.NumPadEnter -> "\r".encodeToByteArray()
                    Key.Backspace -> byteArrayOf(0x7F)
                    Key.Tab -> "\t".encodeToByteArray()
                    Key.Escape -> byteArrayOf(0x1B)
                    else -> null
                }
                if (special != null) {
                    terminalEmulator.sendKeyboardInput(special)
                    return@onKeyEvent true
                }
                val codePoint = event.utf16CodePoint
                if (codePoint == 0) return@onKeyEvent false
                var ch = codePoint.toChar()
                if (modifierManager?.ctrlActive == true && ch.isLetter()) {
                    ch = (ch.uppercaseChar().code - 'A'.code + 1).toChar()
                }
                if (ch == '\u007F' && delKeyMode == DelKeyMode.Backspace) {
                    ch = '\b'
                }
                terminalEmulator.sendKeyboardInput(
                    ch.toString().encodeToByteArray()
                )
                true
            }
            .padding(8.dp),
    ) {
        Text(
            text = text.ifEmpty { " " },
            color = Color.White,
            fontFamily = FontFamily.Monospace,
            fontSize = initialFontSize,
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
        )
    }
}
