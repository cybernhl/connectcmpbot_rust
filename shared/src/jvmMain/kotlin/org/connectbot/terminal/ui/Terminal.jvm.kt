package org.connectbot.terminal.ui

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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * JVM/Desktop actual：純文字 fallback。
 *
 * 真 termlib 目前只有 Android artifact（libvterm native），Desktop 尚無
 * 真實作；本檔只做到「把收到的 bytes 以純文字顯示、把鍵盤輸入送回去」，
 * 不做 ANSI/VT 解析。
 * TODO(階段2後續): 以 ref 的 KMP termlib 移植（commonMain Compose +
 * libvterm JNI，host cmake 建置）換掉本 fallback，屆時細測 Desktop
 * 焦點/特殊鍵/IME（見 docs/PLAN.md 已知問題）。
 */
internal class JvmTerminalEmulator(
    initialRows: Int,
    initialCols: Int,
    private val onKeyboardInput: (ByteArray) -> Unit,
    private val onBell: () -> Unit,
) : TerminalEmulator {
    override var rows: Int = initialRows
        private set
    override var cols: Int = initialCols
        private set

    private val _text = MutableStateFlow("")
    val text: StateFlow<String> = _text.asStateFlow()

    override fun writeInput(buffer: ByteArray, offset: Int, length: Int) {
        val chunk = buffer.decodeToString(offset, offset + length)
        if (chunk.contains('\u0007')) onBell()
        _text.update { (it + chunk.replace("\r\n", "\n")).takeLast(MAX_TEXT_CHARS) }
    }

    override fun sendKeyboardInput(data: ByteArray) {
        onKeyboardInput(data)
    }

    override fun resize(columns: Int, rows: Int) {
        this.cols = columns
        this.rows = rows
    }

    private companion object {
        const val MAX_TEXT_CHARS = 64 * 1024
    }
}

actual fun createTerminalEmulator(
    initialRows: Int,
    initialCols: Int,
    onKeyboardInput: (ByteArray) -> Unit,
    onBell: () -> Unit,
    onProgressChange: (ProgressState, Int) -> Unit,
): TerminalEmulator = JvmTerminalEmulator(
    initialRows = initialRows,
    initialCols = initialCols,
    onKeyboardInput = onKeyboardInput,
    onBell = onBell,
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
    val jvmEmulator = terminalEmulator as JvmTerminalEmulator
    val text by jvmEmulator.text.collectAsState()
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
                    jvmEmulator.sendKeyboardInput(special)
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
                jvmEmulator.sendKeyboardInput(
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
