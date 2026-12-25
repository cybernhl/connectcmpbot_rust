package org.connectbot.terminal.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.connectbot.terminal.CellRun
import org.connectbot.terminal.CursorPosition
import org.connectbot.terminal.ScreenCell
import org.connectbot.terminal.TermRect
import org.connectbot.terminal.LibvtermNative
import org.connectbot.terminal.TerminalCallbacks
import org.connectbot.terminal.TerminalProperty
import org.connectbot.terminal.createLibvtermNative

/**
 * libvterm 終端機 emulator（libvtermMain：Desktop/JVM + iOS 共用，
 * 0.0.S 起主線，0.0.V 擴到 iOS）。
 *
 * 路線調整（2026-12-25 使用者定）：0.0.P–0.0.R 的純 Kotlin VT
 * emulator 抽到 `kotlin-terminal` branch 保留，主線改回
 * russh + termlib（libvterm）——Desktop、iOS 與 Android（真 termlib
 * 0.4.0，底層同為 libvterm）共用同一套 VT 行為，不用純 Kotlin
 * emulator。Native 橋接分平台：JVM 經 JNI（Terminal.cpp，五 target
 * 進 shared JVM jar），iOS 經 cinterop 接 libvterm staticlib C ABI
 * （cb_term，邏輯對齊 Terminal.cpp），見 [LibvtermNative]。
 *
 * 本層只做對接：common 抽象 [TerminalEmulator] ↔ [LibvtermNative]。
 * - 畫面：writeInput/resize 後以 nativeGetCell 逐格拉 snapshot
 *   （[TermSnapshot]）給 Canvas 渲染，資料來源是 libvterm screen。
 * - scrollback/cursor/title/alt screen：libvterm screen callbacks。
 * - DECCKM/bracketed paste：nativeGetModes（vendored libvterm 加的
 *   vterm_state_get_modes，上游無公開 getter）。
 * - bell/progress（OSC 9;4）/鍵盤回應（DSR/DA 等 libvterm output）：
 *   callback 先排隊，native 呼叫結束後才 flush，避免在 libvterm
 *   mutex 內同步回呼使用者程式碼（callback 內不得重入 native）。
 *
 * 已知取捨：selection/hyperlink 點擊、inline image 未接（OSC 8/52
 * 收到但忽略，52 不回讀剪貼簿）；dim（SGR 2）libvterm 無對應
 * attr，snapshot dim 恆 false；blink attr 有帶出但渲染不閃爍。
 */

/** 一格畫面內容。width=2 為寬字元首格，width=0 為其續格（text 空）。 */
internal data class TermCell(
    val text: String = " ",
    val fg: Int = DEFAULT_FG,
    val bg: Int = DEFAULT_BG,
    val bold: Boolean = false,
    val dim: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val inverse: Boolean = false,
    val hidden: Boolean = false,
    val width: Int = 1,
) {
    companion object {
        const val DEFAULT_FG: Int = 0xFFD0D0D0.toInt()
        const val DEFAULT_BG: Int = 0xFF000000.toInt()
    }
}

/** 給 Compose 渲染與測試看的不可變快照。 */
internal data class TermSnapshot(
    val cols: Int,
    val rowCount: Int,
    val rows: List<List<TermCell>>,
    val scrollback: List<List<TermCell>>,
    val cursorRow: Int,
    val cursorCol: Int,
    val cursorVisible: Boolean,
    val title: String,
    val applicationCursorKeys: Boolean,
    val bracketedPaste: Boolean,
    val alternateScreen: Boolean,
) {
    /** 目前畫面純文字（每列右側空白裁掉），測試與複製用。 */
    fun screenText(): String = rows.joinToString("\n") { row ->
        row.joinToString("") { it.text }.trimEnd()
    }

    fun scrollbackText(): String = scrollback.joinToString("\n") { row ->
        row.joinToString("") { it.text }.trimEnd()
    }
}

internal class LibvtermTerminalEmulator(
    initialRows: Int,
    initialCols: Int,
    // 注意不可命名 onKeyboardInput：與 TerminalCallbacks 的
    // override fun onKeyboardInput 同名時，呼叫會解析到 override
    // 自己遞迴，鍵盤輸出送不出去（CI run 93 DSR 測試抓到）。
    private val keyboardInputCallback: (ByteArray) -> Unit,
    private val onBell: () -> Unit,
    private val onProgressChange: (ProgressState, Int) -> Unit = { _, _ -> },
) : TerminalEmulator, TerminalCallbacks {

    private val lock = TermLock()

    override var rows: Int = initialRows.coerceAtLeast(1)
        private set
    override var cols: Int = initialCols.coerceAtLeast(1)
        private set

    // 狀態欄位必須宣告在 native 之前：native 建構期間
    // libvterm reset 就可能同步觸發 callbacks。
    private val scrollback = ArrayDeque<List<TermCell>>()
    private var cursorRow = 0
    private var cursorCol = 0
    private var cursorVisible = true
    private var title = ""
    private var alternateScreen = false

    // native callback 期間排隊的事件（bell/progress/鍵盤回應），
    // native 呼叫返回後才執行，見檔頭。
    private val pendingEvents = mutableListOf<() -> Unit>()

    private val native: LibvtermNative = createLibvtermNative(this)
    private val cellRun = CellRun()

    private val _snapshot: MutableStateFlow<TermSnapshot>
    val snapshot: StateFlow<TermSnapshot>

    init {
        // 與純 Kotlin 路線相同的 xterm 16 色 + 預設色，bold 走
        // libvterm bold-highbright（bold 的 palette 0–7 升亮色）。
        native.setPaletteColors(PALETTE, PALETTE.size)
        native.setDefaultColors(TermCell.DEFAULT_FG, TermCell.DEFAULT_BG)
        native.setBoldHighbright(true)
        native.resize(rows, cols)
        _snapshot = MutableStateFlow(snapshotLocked())
        snapshot = _snapshot.asStateFlow()
    }

    override fun writeInput(buffer: ByteArray, offset: Int, length: Int) {
        val safeOffset = offset.coerceIn(0, buffer.size)
        val safeLength = length.coerceIn(0, buffer.size - safeOffset)
        val events = lock.withLock {
            native.writeInput(buffer, safeOffset, safeLength)
            _snapshot.value = snapshotLocked()
            val queued = pendingEvents.toList()
            pendingEvents.clear()
            queued
        }
        events.forEach { it() }
    }

    override fun sendKeyboardInput(data: ByteArray) {
        keyboardInputCallback(data)
    }

    override fun resize(columns: Int, rows: Int) {
        val newCols = columns.coerceAtLeast(1)
        val newRows = rows.coerceAtLeast(1)
        val events = lock.withLock {
            if (newCols != cols || newRows != this.rows) {
                cols = newCols
                this.rows = newRows
                // libvterm resize 會 reflow，並經 sb_pushline/sb_popline
                // 與 scrollback 交換行（callbacks 在此期間同步觸發）。
                native.resize(newRows, newCols)
                cursorRow = cursorRow.coerceIn(0, newRows - 1)
                cursorCol = cursorCol.coerceIn(0, newCols - 1)
                _snapshot.value = snapshotLocked()
            }
            val queued = pendingEvents.toList()
            pendingEvents.clear()
            queued
        }
        events.forEach { it() }
    }

    fun close() {
        lock.withLock {
            native.close()
        }
    }

    private fun snapshotLocked(): TermSnapshot {
        val modes = native.getModes()
        val grid = List(rows) { row ->
            List(cols) { col ->
                val width = native.getCell(row, col, cellRun)
                TermCell(
                    text = if (width == 0) "" else cellRun.chars.concatToString(0, cellRun.runLength),
                    fg = argb(cellRun.fgRed, cellRun.fgGreen, cellRun.fgBlue),
                    bg = argb(cellRun.bgRed, cellRun.bgGreen, cellRun.bgBlue),
                    bold = cellRun.bold,
                    italic = cellRun.italic,
                    underline = cellRun.underline != 0,
                    strike = cellRun.strike,
                    inverse = cellRun.reverse,
                    hidden = cellRun.conceal,
                    width = width,
                )
            }
        }
        return TermSnapshot(
            cols = cols,
            rowCount = rows,
            rows = grid,
            scrollback = scrollback.toList(),
            cursorRow = cursorRow.coerceIn(0, rows - 1),
            cursorCol = cursorCol.coerceIn(0, cols - 1),
            cursorVisible = cursorVisible,
            title = title,
            applicationCursorKeys = modes and MODE_CURSOR_KEYPAD != 0,
            bracketedPaste = modes and MODE_BRACKETED_PASTE != 0,
            alternateScreen = modes and MODE_ALT_SCREEN != 0 || alternateScreen,
        )
    }

    // ------------------------------------------------------ libvterm callbacks
    // 全部在 native 呼叫期間同步觸發（writeInput/resize 的 lock 內），
    // 只改 Kotlin 狀態或排隊事件，不重入 native。

    override fun damage(startRow: Int, endRow: Int, startCol: Int, endCol: Int): Int = 0

    override fun moverect(dest: TermRect, src: TermRect): Int = 0

    override fun moveCursor(pos: CursorPosition, oldPos: CursorPosition, visible: Boolean): Int {
        cursorRow = pos.row
        cursorCol = pos.col
        cursorVisible = visible
        return 0
    }

    override fun setTermProp(prop: Int, value: TerminalProperty): Int {
        when (prop) {
            PROP_CURSOR_VISIBLE -> (value as? TerminalProperty.BoolValue)?.let {
                cursorVisible = it.value
            }
            PROP_ALT_SCREEN -> (value as? TerminalProperty.BoolValue)?.let {
                alternateScreen = it.value
            }
            PROP_TITLE -> (value as? TerminalProperty.StringValue)?.let {
                title = it.value
            }
        }
        return 0
    }

    override fun bell(): Int {
        pendingEvents += { onBell() }
        return 0
    }

    override fun pushScrollbackLine(cols: Int, cells: Array<ScreenCell>, softWrapped: Boolean): Int {
        // cells 已跳過寬字元續格，依 width 還原成完整 grid 列。
        val line = mutableListOf<TermCell>()
        for (cell in cells) {
            val text = buildString {
                append(cell.char)
                cell.combiningChars.forEach { append(it) }
            }
            val termCell = TermCell(
                text = text,
                fg = argb(cell.fgRed, cell.fgGreen, cell.fgBlue),
                bg = argb(cell.bgRed, cell.bgGreen, cell.bgBlue),
                bold = cell.bold,
                italic = cell.italic,
                underline = cell.underline != 0,
                strike = cell.strike,
                inverse = cell.reverse,
                width = cell.width.coerceIn(1, 2),
            )
            line += termCell
            if (termCell.width == 2) {
                line += termCell.copy(text = "", width = 0)
            }
        }
        while (line.size < cols) line += TermCell()
        scrollback.addLast(line.take(cols.coerceAtLeast(line.size)))
        while (scrollback.size > MAX_SCROLLBACK) scrollback.removeFirst()
        return 0
    }

    override fun popScrollbackLine(cols: Int, cells: Array<ScreenCell>): Int {
        if (scrollback.isEmpty()) return 0
        val line = scrollback.removeLast()
        for (i in 0 until minOf(cols, cells.size)) {
            val cell = line.getOrNull(i)
            cells[i] = if (cell == null || cell.width == 0) {
                // 續格/缺格以空白佔位（寬字元首格已帶 width=2）。
                ScreenCell(
                    char = ' ',
                    fgRed = 0xD0, fgGreen = 0xD0, fgBlue = 0xD0,
                    bgRed = 0, bgGreen = 0, bgBlue = 0,
                    width = 1,
                )
            } else {
                ScreenCell(
                    char = cell.text.firstOrNull() ?: ' ',
                    combiningChars = cell.text.drop(1).toList(),
                    fgRed = (cell.fg shr 16) and 0xFF,
                    fgGreen = (cell.fg shr 8) and 0xFF,
                    fgBlue = cell.fg and 0xFF,
                    bgRed = (cell.bg shr 16) and 0xFF,
                    bgGreen = (cell.bg shr 8) and 0xFF,
                    bgBlue = cell.bg and 0xFF,
                    bold = cell.bold,
                    italic = cell.italic,
                    underline = if (cell.underline) 1 else 0,
                    reverse = cell.inverse,
                    strike = cell.strike,
                    width = cell.width,
                )
            }
        }
        return 1
    }

    override fun clearScrollback(): Int {
        scrollback.clear()
        return 0
    }

    override fun onKeyboardInput(data: ByteArray): Int {
        // libvterm 產生的回應（DSR/DA/DECRQM 等）送回 transport。
        pendingEvents += { keyboardInputCallback(data) }
        return 0
    }

    override fun onOscSequence(command: Int, payload: String, cursorRow: Int, cursorCol: Int): Int {
        if (command == 9) {
            // OSC 9;4;<state>;<progress>（對齊 Android termlib ProgressState）
            val parts = payload.split(';')
            if (parts.getOrNull(0) == "4") {
                val stateCode = parts.getOrNull(1)?.toIntOrNull() ?: 0
                val progress = parts.getOrNull(2)?.toIntOrNull() ?: 0
                val mapped = when (stateCode) {
                    0 -> ProgressState.HIDDEN
                    1 -> ProgressState.DEFAULT
                    2 -> ProgressState.ERROR
                    3 -> ProgressState.INDETERMINATE
                    4 -> ProgressState.WARNING
                    else -> ProgressState.HIDDEN
                }
                pendingEvents += { onProgressChange(mapped, progress) }
                return 1
            }
        }
        // OSC 8 hyperlink / 52 clipboard 等：收到但不處理（52 不回讀）。
        return 0
    }

    companion object {
        const val MAX_SCROLLBACK = 5000

        // vterm_state_get_modes bitmask（vendored libvterm 本地擴充）
        private const val MODE_CURSOR_KEYPAD = 1
        private const val MODE_BRACKETED_PASTE = 2
        private const val MODE_ALT_SCREEN = 4

        // VTermProp（libvterm/include/vterm.h）
        private const val PROP_CURSOR_VISIBLE = 1
        private const val PROP_ALT_SCREEN = 3
        private const val PROP_TITLE = 4

        // xterm 16 色（與 kotlin-terminal branch 的純 Kotlin 版相同）
        val PALETTE: IntArray = intArrayOf(
            0xFF000000.toInt(), 0xFFCD0000.toInt(), 0xFF00CD00.toInt(), 0xFFCDCD00.toInt(),
            0xFF0000EE.toInt(), 0xFFCD00CD.toInt(), 0xFF00CDCD.toInt(), 0xFFE5E5E5.toInt(),
            0xFF7F7F7F.toInt(), 0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFFFFFF00.toInt(),
            0xFF5C5CFF.toInt(), 0xFFFF00FF.toInt(), 0xFF00FFFF.toInt(), 0xFFFFFFFF.toInt(),
        )

        fun argb(r: Int, g: Int, b: Int): Int =
            (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
    }
}
