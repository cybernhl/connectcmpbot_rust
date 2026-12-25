package org.connectbot.terminal.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * libvterm 終端機渲染（libvtermMain：Desktop/JVM + iOS 共用，
 * actual 在各平台 Terminal.*.kt 委派本 composable）。
 *
 * - Emulator：[LibvtermTerminalEmulator] libvterm（JVM JNI / iOS
 *   cinterop staticlib，0.0.S 主線路線，純 Kotlin 版保留在
 *   kotlin-terminal branch），ANSI 顏色/cursor/alt screen/
 *   scrollback/resize 由 libvterm 處理，snapshot 逐格拉取渲染。
 * - 渲染：Canvas 依 cell 網格畫背景與文字 run，cursor 區塊 + 閃爍，
 *   未聚焦時 cursor 空心框；滑鼠滾輪捲 scrollback。
 * - 輸入分工（參照 docs/HISTORY.md 1.2 與 ref 焦點修法）：
 *   文字交平台 IME——隱藏 BasicTextField 承接組字，組字中不送出、
 *   完成才送 UTF-8；控制鍵（Ctrl/Alt/方向/F 鍵/特殊鍵）由
 *   onPreviewKeyEvent 先攔截轉 escape sequence，不進 IME。
 *   焦點：進畫面自動 requestFocus（延遲重試一次，Desktop 視窗
 *   尚未 active 時第一次常失敗）、點終端機任意處重新聚焦。
 * - 貼上：Ctrl+Shift+V / Shift+Insert（Desktop），iOS 雙擊貼上
 *   （[enableDoubleTapPaste]），bracketed paste 模式加標記，
 *   剪貼簿經 LocalClipboardManager（iOS UIPasteboard）。
 *   Selection 複製未做（已知取捨，見 emulator 檔頭）。
 * - iOS 軟體鍵盤：BasicTextField 保持 sentinel 前綴，退格刪到
 *   sentinel 以下時送 DEL（空欄位退格不會觸發 onValueChange，
 *   不做 sentinel 的話 iOS 退格永遠送不出去）；Return 送 CR；
 *   KeyboardOptions 關 autocorrect/大寫（shell 輸入不可被改字）。
 *   IME 手感未經真機驗證（simulator/真機待驗）。
 */

/**
 * 鍵盤事件轉終端機 bytes。回傳 null 表示不處理（交給 IME 文字路徑）。
 * 純函數，jvmTest 直接驗證 escape sequence。
 */
internal fun terminalKeyBytes(
    key: Key,
    ctrl: Boolean,
    alt: Boolean,
    shift: Boolean,
    utf16CodePoint: Int,
    applicationCursorKeys: Boolean,
    delKeyMode: DelKeyMode,
    modifierCtrl: Boolean = false,
    modifierAlt: Boolean = false,
): ByteArray? {
    val effCtrl = ctrl || modifierCtrl
    val effAlt = alt || modifierAlt
    val mod = 1 + (if (shift) 1 else 0) + (if (effAlt) 2 else 0) + (if (effCtrl) 4 else 0)
    val esc = "\u001B"

    fun withAlt(bytes: ByteArray): ByteArray =
        if (effAlt) byteArrayOf(0x1B) + bytes else bytes

    val cursorFinal: Char? = when (key) {
        Key.DirectionUp -> 'A'
        Key.DirectionDown -> 'B'
        Key.DirectionRight -> 'C'
        Key.DirectionLeft -> 'D'
        Key.MoveHome -> 'H'
        Key.MoveEnd -> 'F'
        else -> null
    }
    if (cursorFinal != null) {
        return when {
            mod > 1 -> "$esc[1;$mod$cursorFinal".encodeToByteArray()
            applicationCursorKeys -> "${esc}O$cursorFinal".encodeToByteArray()
            else -> "$esc[$cursorFinal".encodeToByteArray()
        }
    }

    val fFinal: Char? = when (key) {
        Key.F1 -> 'P'; Key.F2 -> 'Q'; Key.F3 -> 'R'; Key.F4 -> 'S'
        else -> null
    }
    if (fFinal != null) {
        return if (mod > 1) "$esc[1;$mod$fFinal".encodeToByteArray()
        else "${esc}O$fFinal".encodeToByteArray()
    }
    val tildeCode: Int? = when (key) {
        Key.Insert -> 2
        Key.Delete -> 3
        Key.PageUp -> 5
        Key.PageDown -> 6
        Key.F5 -> 15; Key.F6 -> 17; Key.F7 -> 18; Key.F8 -> 19
        Key.F9 -> 20; Key.F10 -> 21; Key.F11 -> 23; Key.F12 -> 24
        else -> null
    }
    if (tildeCode != null) {
        return if (mod > 1) "$esc[$tildeCode;$mod~".encodeToByteArray()
        else "$esc[$tildeCode~".encodeToByteArray()
    }

    when (key) {
        Key.Enter, Key.NumPadEnter -> return withAlt("\r".encodeToByteArray())
        Key.Backspace -> return withAlt(
            byteArrayOf(if (delKeyMode == DelKeyMode.Backspace) 0x08 else 0x7F)
        )
        Key.Tab -> return if (shift) "$esc[Z".encodeToByteArray()
        else withAlt("\t".encodeToByteArray())
        Key.Escape -> return byteArrayOf(0x1B)
        else -> Unit
    }

    if (effCtrl) {
        if (utf16CodePoint in 1..26) return withAlt(byteArrayOf(utf16CodePoint.toByte()))
        val ch = when {
            utf16CodePoint in 32..126 -> utf16CodePoint.toChar()
            else -> keyLetter(key)
        } ?: return null
        val code = when (ch.uppercaseChar()) {
            in 'A'..'Z' -> ch.uppercaseChar().code - 'A'.code + 1
            ' ', '@' -> 0
            '[' -> 0x1B
            '\\' -> 0x1C
            ']' -> 0x1D
            '^' -> 0x1E
            '_', '/' -> 0x1F
            '?' -> 0x7F
            else -> return null
        }
        return withAlt(byteArrayOf(code.toByte()))
    }

    if (modifierAlt && utf16CodePoint >= 32) {
        return byteArrayOf(0x1B) + utf16CodePoint.toChar().toString().encodeToByteArray()
    }
    return null
}

private fun keyLetter(key: Key): Char? = when (key) {
    Key.A -> 'a'; Key.B -> 'b'; Key.C -> 'c'; Key.D -> 'd'; Key.E -> 'e'
    Key.F -> 'f'; Key.G -> 'g'; Key.H -> 'h'; Key.I -> 'i'; Key.J -> 'j'
    Key.K -> 'k'; Key.L -> 'l'; Key.M -> 'm'; Key.N -> 'n'; Key.O -> 'o'
    Key.P -> 'p'; Key.Q -> 'q'; Key.R -> 'r'; Key.S -> 's'; Key.T -> 't'
    Key.U -> 'u'; Key.V -> 'v'; Key.W -> 'w'; Key.X -> 'x'; Key.Y -> 'y'
    Key.Z -> 'z'; Key.Spacebar -> ' '
    Key.LeftBracket -> '['; Key.RightBracket -> ']'; Key.Backslash -> '\\'
    else -> null
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun LibvtermTerminal(
    terminalEmulator: TerminalEmulator,
    modifier: Modifier,
    initialFontSize: TextUnit,
    modifierManager: ModifierManager?,
    delKeyMode: DelKeyMode,
    keyboardEnabled: Boolean,
    enableDoubleTapPaste: Boolean = false,
) {
    val emulator = terminalEmulator as LibvtermTerminalEmulator
    val snapshot by emulator.snapshot.collectAsState()
    val focusRequester = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var scrollOffset by remember { mutableIntStateOf(0) }
    // sentinel 前綴：iOS 軟體鍵盤在空欄位按退格不觸發 onValueChange，
    // 保持一個 sentinel 字元，退格刪掉它時才知道要送 DEL。
    // 游標必須在 sentinel 之後，否則打字插在 sentinel 前會被誤判
    // 為刪除送 DEL（AppDemo Xvfb smoke 實證，0.0.V 燒版原因）。
    var imeValue by remember { mutableStateOf(TextFieldValue(IME_SENTINEL, selection = TextRange(IME_SENTINEL.length))) }
    // 已送出的 IME 文字前綴（含 sentinel）：onValueChange 只送增量，
    // 不每字清空 TextField（清空重設在 Desktop 有 race，首字會重複
    // 送出，AppDemo Xvfb smoke 實測 echo-hello 變 eecho-hello）。
    var imeCommitted by remember { mutableStateOf(IME_SENTINEL) }
    var cursorBlinkOn by remember { mutableStateOf(true) }
    val clipboard = LocalClipboardManager.current
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current

    LaunchedEffect(keyboardEnabled) {
        if (keyboardEnabled) {
            runCatching { focusRequester.requestFocus() }
            delay(150)
            runCatching { focusRequester.requestFocus() }
        }
    }
    LaunchedEffect(focused) {
        cursorBlinkOn = true
        if (focused) {
            while (true) {
                delay(530)
                cursorBlinkOn = !cursorBlinkOn
            }
        }
    }
    var lastScrollbackSize by remember { mutableIntStateOf(0) }
    LaunchedEffect(snapshot.scrollback.size) {
        val delta = snapshot.scrollback.size - lastScrollbackSize
        if (delta > 0 && scrollOffset > 0) {
            scrollOffset = (scrollOffset + delta).coerceAtMost(snapshot.scrollback.size)
        }
        lastScrollbackSize = snapshot.scrollback.size
        scrollOffset = scrollOffset.coerceAtMost(snapshot.scrollback.size)
    }

    fun sendInput(bytes: ByteArray) {
        scrollOffset = 0
        emulator.sendKeyboardInput(bytes)
        modifierManager?.ctrlActive = false
        modifierManager?.altActive = false
    }

    fun paste() {
        val text = clipboard.getText()?.text ?: return
        val normalized = text.replace("\r\n", "\r").replace('\n', '\r')
        val payload = if (snapshot.bracketedPaste) {
            "\u001B[200~$normalized\u001B[201~"
        } else {
            normalized
        }
        sendInput(payload.encodeToByteArray())
    }

    BoxWithConstraints(
        modifier = modifier.background(Color.Black),
    ) {
        val cellMeasure = remember(initialFontSize, density) {
            textMeasurer.measure(
                text = AnnotatedString("M"),
                style = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = initialFontSize,
                ),
            )
        }
        val cellWidthPx = cellMeasure.size.width.coerceAtLeast(1)
        val cellHeightPx = (cellMeasure.size.height * 1.2f).toInt().coerceAtLeast(1)
        val maxWidthPx = with(density) { maxWidth.toPx() }.toInt()
        val maxHeightPx = with(density) { maxHeight.toPx() }.toInt()
        val fitCols = (maxWidthPx / cellWidthPx).coerceAtLeast(1)
        val fitRows = (maxHeightPx / cellHeightPx).coerceAtLeast(1)

        LaunchedEffect(fitCols, fitRows) {
            if (fitCols != emulator.cols || fitRows != emulator.rows) {
                emulator.resize(fitCols, fitRows)
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(keyboardEnabled) {
                    detectTapGestures(
                        onDoubleTap = {
                            if (enableDoubleTapPaste && keyboardEnabled) paste()
                        },
                    ) {
                        if (keyboardEnabled) {
                            runCatching { focusRequester.requestFocus() }
                        }
                    }
                }
                .onPointerEvent(PointerEventType.Scroll) { event ->
                    val deltaY = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                    if (deltaY != 0f) {
                        val lines = (deltaY * 3).toInt().let {
                            if (it == 0) if (deltaY > 0) 1 else -1 else it
                        }
                        scrollOffset = (scrollOffset - lines)
                            .coerceIn(0, snapshot.scrollback.size)
                    }
                },
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val allLines = snapshot.scrollback + snapshot.rows
                val end = (allLines.size - scrollOffset).coerceIn(0, allLines.size)
                val start = (end - snapshot.rowCount).coerceAtLeast(0)
                val visible = allLines.subList(start, end)
                val padTop = snapshot.rowCount - visible.size
                val cellW = cellWidthPx.toFloat()
                val cellH = cellHeightPx.toFloat()

                visible.forEachIndexed { vi, line ->
                    val rowIndex = vi + padTop
                    val y = rowIndex * cellH
                    line.forEachIndexed { col, cell ->
                        val bgColor = Color(if (cell.inverse) cell.fg else cell.bg)
                        if (bgColor != Color.Black) {
                            drawRect(
                                color = bgColor,
                                topLeft = Offset(col * cellW, y),
                                size = Size(cellW * cell.width.coerceAtLeast(1), cellH),
                            )
                        }
                    }
                    var col = 0
                    while (col < line.size) {
                        val cell = line[col]
                        if (cell.width == 0 || cell.text == " " || cell.hidden) {
                            col++
                            continue
                        }
                        val runStart = col
                        val sb = StringBuilder()
                        while (col < line.size) {
                            val c = line[col]
                            if (c.width == 0) { col++; continue }
                            if (c.text == " " || c.hidden || !sameStyle(c, cell)) break
                            sb.append(c.text)
                            if (c.width == 2) sb.append(' ')
                            col++
                        }
                        if (sb.isNotEmpty()) {
                            var fgColor = Color(if (cell.inverse) cell.bg else cell.fg)
                            if (cell.dim) fgColor = fgColor.copy(alpha = 0.55f)
                            val decorations = mutableListOf<TextDecoration>()
                            if (cell.underline) decorations += TextDecoration.Underline
                            if (cell.strike) decorations += TextDecoration.LineThrough
                            drawText(
                                textMeasurer = textMeasurer,
                                text = sb.toString(),
                                topLeft = Offset(runStart * cellW, y),
                                style = TextStyle(
                                    color = fgColor,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = initialFontSize,
                                    fontWeight = if (cell.bold) FontWeight.Bold
                                    else FontWeight.Normal,
                                    fontStyle = if (cell.italic) FontStyle.Italic
                                    else FontStyle.Normal,
                                    textDecoration = if (decorations.isEmpty()) null
                                    else TextDecoration.combine(decorations),
                                ),
                            )
                        }
                    }
                }

                if (scrollOffset == 0 && snapshot.cursorVisible) {
                    val cx = snapshot.cursorCol * cellW
                    val cy = snapshot.cursorRow * cellH
                    val cursorCell = snapshot.rows
                        .getOrNull(snapshot.cursorRow)
                        ?.getOrNull(snapshot.cursorCol)
                    val cursorWidth = cellW * (cursorCell?.width?.coerceAtLeast(1) ?: 1)
                    if (focused && cursorBlinkOn) {
                        drawRect(
                            color = Color(TermCell.DEFAULT_FG),
                            topLeft = Offset(cx, cy),
                            size = Size(cursorWidth, cellH),
                        )
                        val ch = cursorCell?.text?.takeIf { it != " " && it.isNotEmpty() }
                        if (ch != null && cursorCell.hidden != true) {
                            drawText(
                                textMeasurer = textMeasurer,
                                text = ch,
                                topLeft = Offset(cx, cy),
                                style = TextStyle(
                                    color = Color.Black,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = initialFontSize,
                                    fontWeight = if (cursorCell.bold) FontWeight.Bold
                                    else FontWeight.Normal,
                                ),
                            )
                        }
                    } else if (!focused) {
                        drawRect(
                            color = Color(TermCell.DEFAULT_FG),
                            topLeft = Offset(cx, cy),
                            size = Size(cursorWidth, cellH),
                            style = Stroke(width = 1f),
                        )
                    }
                }

                val composing = imeValue.composition?.let {
                    imeValue.text.substring(it.start, it.end)
                }
                if (!composing.isNullOrEmpty() && scrollOffset == 0) {
                    drawText(
                        textMeasurer = textMeasurer,
                        text = composing,
                        topLeft = Offset(
                            snapshot.cursorCol * cellW,
                            snapshot.cursorRow * cellH,
                        ),
                        style = TextStyle(
                            color = Color.White,
                            fontFamily = FontFamily.Monospace,
                            fontSize = initialFontSize,
                            textDecoration = TextDecoration.Underline,
                        ),
                    )
                }
            }

            BasicTextField(
                value = imeValue,
                onValueChange = { newValue ->
                    if (!keyboardEnabled) return@BasicTextField
                    if (newValue.composition != null) {
                        imeValue = newValue
                    } else {
                        val text = newValue.text
                        if (text.startsWith(imeCommitted)) {
                            val delta = text.substring(imeCommitted.length)
                            imeCommitted = text
                            imeValue = newValue
                            if (delta.isNotEmpty()) {
                                // iOS Return 在欄位裡是 '\n'，終端機要 CR。
                                sendInput(
                                    delta.replace('\n', '\r').encodeToByteArray()
                                )
                            }
                            if (text.length > 1024) {
                                imeCommitted = IME_SENTINEL
                                imeValue = TextFieldValue(IME_SENTINEL, selection = TextRange(IME_SENTINEL.length))
                            }
                        } else {
                            // 文字變短/前綴被刪：iOS 軟體鍵盤退格（Desktop
                            // 實體 Backspace 走 onPreviewKeyEvent 先攔，
                            // 不進這裡）。刪幾字送幾個 DEL，重設 sentinel。
                            val deleted = (imeCommitted.length - text.length)
                                .coerceAtLeast(1)
                            val delByte: Byte =
                                if (delKeyMode == DelKeyMode.Backspace) 0x08 else 0x7F
                            sendInput(ByteArray(deleted) { delByte })
                            imeCommitted = IME_SENTINEL
                            imeValue = TextFieldValue(IME_SENTINEL, selection = TextRange(IME_SENTINEL.length))
                        }
                    }
                },
                modifier = Modifier
                    .offset { IntOffset(0, 0) }
                    .size(1.dp)
                    .graphicsLayer { alpha = 0f }
                    .focusRequester(focusRequester)
                    .onFocusChanged { focused = it.isFocused }
                    .onPreviewKeyEvent { event ->
                        if (!keyboardEnabled || event.type != KeyEventType.KeyDown) {
                            return@onPreviewKeyEvent false
                        }
                        val isPaste = (event.isCtrlPressed && event.isShiftPressed &&
                            event.key == Key.V) ||
                            (event.isShiftPressed && event.key == Key.Insert)
                        if (isPaste) {
                            paste()
                            return@onPreviewKeyEvent true
                        }
                        if (event.isShiftPressed &&
                            (event.key == Key.PageUp || event.key == Key.PageDown)
                        ) {
                            val page = (snapshot.rowCount - 1).coerceAtLeast(1)
                            scrollOffset = if (event.key == Key.PageUp) {
                                (scrollOffset + page).coerceAtMost(snapshot.scrollback.size)
                            } else {
                                (scrollOffset - page).coerceAtLeast(0)
                            }
                            return@onPreviewKeyEvent true
                        }
                        val bytes = terminalKeyBytes(
                            key = event.key,
                            ctrl = event.isCtrlPressed,
                            alt = event.isAltPressed,
                            shift = event.isShiftPressed,
                            utf16CodePoint = event.utf16CodePoint,
                            applicationCursorKeys = snapshot.applicationCursorKeys,
                            delKeyMode = delKeyMode,
                            modifierCtrl = modifierManager?.ctrlActive == true,
                            modifierAlt = modifierManager?.altActive == true,
                        ) ?: return@onPreviewKeyEvent false
                        sendInput(bytes)
                        true
                    },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Ascii,
                ),
                textStyle = TextStyle(color = Color.Transparent, fontSize = initialFontSize),
                cursorBrush = SolidColor(Color.Transparent),
                singleLine = true,
            )
        }
    }
}

private fun sameStyle(a: TermCell, b: TermCell): Boolean =
    a.fg == b.fg && a.bg == b.bg && a.bold == b.bold && a.dim == b.dim &&
        a.italic == b.italic && a.underline == b.underline &&
        a.strike == b.strike && a.inverse == b.inverse && a.hidden == b.hidden

/** IME sentinel 前綴（見 LibvtermTerminal 檔頭 iOS 軟體鍵盤說明）。 */
private const val IME_SENTINEL = " "
