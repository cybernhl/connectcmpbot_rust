package org.connectbot.terminal.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 全平台純 Kotlin VT/xterm emulator（kotlin-terminal-all branch，
 * 0.A.F-kt）。Desktop(JVM)/Android/iOS 共用同一份 commonMain 實作，
 * 取代主線的 libvterm JNI（Desktop）、真 termlib AAR（Android）與
 * libvterm cinterop staticlib（iOS）；主線 master 不受影響。
 *
 * 來源：kotlin-terminal branch @4dba931（0.0.R Desktop 純 Kotlin 版，
 * 該 branch 原樣保留未動）移入 commonMain 並去 JVM 專屬 API：
 * synchronized -> [TermLock] expect/actual（JVM/Android synchronized、
 * iOS NSLock）、Character.toChars -> 手寫 surrogate pair、
 * sortedSetOf -> 一般 Set + min/max。
 *
 * 已實作：ANSI 16/256/truecolor（含冒號形式）、bold 亮色、dim/
 * italic/underline/strike/inverse/hidden、cursor 移動/儲存還原、
 * alt screen（47/1047/1048/1049）、scroll region、scrollback
 * （上限 5000 行）、insert/delete lines/chars、erase、tab stops、
 * DECCKM、bracketed paste 模式旗標、origin/insert/newline mode、
 * DEC special graphics 字元集、OSC title / OSC 9;4 progress、
 * DSR/DA/視窗大小查詢回應、寬字元（East Asian Width 範圍表）與
 * combining mark 附加、跨 chunk 的 escape/UTF-8 增量解析。
 *
 * 與 libvterm 版的已知差異（誠實標，不假裝全等）：
 * - resize 不 reflow（保留左上內容；縮小列數且 cursor 會被切掉時
 *   上方行進 scrollback），libvterm 會 reflow 並與 scrollback 交換行。
 * - 不做 grapheme cluster shaping / bidi / inline image
 *   （kitty/sixel）、hyperlink 點擊、mouse reporting（1000/1002/1003
 *   只記錄模式不送出）、cursor style（DECSCUSR 忽略）。
 * - OSC 52 clipboard 忽略（安全，不回讀也不寫入剪貼簿）。
 * - dim 有實作（libvterm 版 snapshot dim 恆 false，此為差異非缺項）。
 * - 寬字元判定是精簡 East Asian Width 表，非完整 Unicode 資料庫；
 *   emoji ZWJ 序列不合併成一格。
 */

/** 一格畫面內容。width=2 為寬字元首格，width=0 為其續格（text 空）。公開型別供各平台測試與宿主 app 讀 snapshot。 */
data class VtCell(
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
data class VtSnapshot(
    val cols: Int,
    val rowCount: Int,
    val rows: List<List<VtCell>>,
    val scrollback: List<List<VtCell>>,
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

class VtTerminalEmulator(
    initialRows: Int,
    initialCols: Int,
    private val onKeyboardInput: (ByteArray) -> Unit,
    private val onBell: () -> Unit,
    private val onProgressChange: (ProgressState, Int) -> Unit = { _, _ -> },
) : TerminalEmulator {

    private val lock = TermLock()

    override var rows: Int = initialRows.coerceAtLeast(1)
        private set
    override var cols: Int = initialCols.coerceAtLeast(1)
        private set

    private var grid: MutableList<MutableList<VtCell>> = blankGrid(rows, cols)
    private var mainGrid: MutableList<MutableList<VtCell>>? = null
    private var mainCursor: SavedCursor? = null
    private val scrollback = ArrayDeque<List<VtCell>>()

    private var cursorRow = 0
    private var cursorCol = 0
    private var pendingWrap = false
    private var cursorVisible = true
    private var title = ""

    // SGR 目前屬性
    private var fg = VtCell.DEFAULT_FG
    private var bg = VtCell.DEFAULT_BG
    private var bold = false
    private var dim = false
    private var italic = false
    private var underline = false
    private var strike = false
    private var inverse = false
    private var hidden = false

    // 模式
    private var insertMode = false
    private var newlineMode = false
    private var originMode = false
    private var autoWrap = true
    private var applicationCursorKeys = false
    private var bracketedPaste = false
    private var alternateScreen = false
    private var mouseMode = 0

    private var scrollTop = 0
    private var scrollBottom = rows - 1
    private val tabStops = mutableSetOf<Int>()

    // 字元集：G0/G1 指定與目前啟用（SI/SO）
    private var g0Charset = 'B'
    private var g1Charset = 'B'
    private var activeCharset = 0

    private data class SavedCursor(
        val row: Int, val col: Int, val fg: Int, val bg: Int,
        val bold: Boolean, val dim: Boolean, val italic: Boolean,
        val underline: Boolean, val strike: Boolean, val inverse: Boolean,
        val hidden: Boolean, val g0: Char, val g1: Char, val active: Int,
        val origin: Boolean, val pendingWrap: Boolean,
    )

    private var savedCursor: SavedCursor? = null
    private var lastPrinted: Int = -1

    // 解析器狀態（跨 chunk 保留）
    private enum class State { GROUND, ESC, CSI, OSC, CHARSET, STRING, ESC_INTERMEDIATE }
    private var state = State.GROUND
    private val csiParams = StringBuilder()
    private var csiPrivate = false
    private var csiPrefix = ' '
    private var csiIntermediate = ' '
    private val oscBuffer = StringBuilder()
    private var charsetTarget = 0
    private var escIntermediate = ' '

    // UTF-8 增量解碼
    private var utf8Remaining = 0
    private var utf8Codepoint = 0
    private var utf8Min = 0

    private val _snapshot = MutableStateFlow(snapshotLocked())
    val snapshot: StateFlow<VtSnapshot> = _snapshot.asStateFlow()

    override fun writeInput(buffer: ByteArray, offset: Int, length: Int) {
        val events = mutableListOf<() -> Unit>()
        lock.withLock {
            val end = (offset + length).coerceAtMost(buffer.size)
            var i = offset.coerceAtLeast(0)
            while (i < end) {
                val b = buffer[i].toInt() and 0xFF
                i++
                feed(b, events)
            }
            _snapshot.value = snapshotLocked()
        }
        events.forEach { it() }
    }

    override fun sendKeyboardInput(data: ByteArray) {
        onKeyboardInput(data)
    }

    override fun resize(columns: Int, rows: Int) {
        lock.withLock {
            val newCols = columns.coerceAtLeast(1)
            val newRows = rows.coerceAtLeast(1)
            if (newCols != cols || newRows != this.rows) {
                grid = resizedGrid(grid, newRows, newCols, pushToScrollback = !alternateScreen)
                mainGrid?.let { mainGrid = resizedGrid(it, newRows, newCols, pushToScrollback = false) }
                cols = newCols
                this.rows = newRows
                scrollTop = 0
                scrollBottom = newRows - 1
                cursorRow = cursorRow.coerceIn(0, newRows - 1)
                cursorCol = cursorCol.coerceIn(0, newCols - 1)
                pendingWrap = false
                _snapshot.value = snapshotLocked()
            }
        }
    }

    /** 無 native 資源要釋放；保留與 libvterm 版相同的 close 形狀供呼叫端共用。 */
    fun close() = Unit

    private fun resizedGrid(
        old: MutableList<MutableList<VtCell>>,
        newRows: Int,
        newCols: Int,
        pushToScrollback: Boolean,
    ): MutableList<MutableList<VtCell>> {
        // 列數縮小且 cursor 會被切掉時，把上方行推進 scrollback 保住 cursor 行。
        var startRow = 0
        if (newRows < old.size && cursorRow >= newRows) {
            startRow = (cursorRow - newRows + 1).coerceAtMost(old.size - newRows)
            if (pushToScrollback) {
                for (r in 0 until startRow) pushScrollback(old[r].toList())
            }
            if (old === grid) cursorRow -= startRow
        }
        val out = blankGrid(newRows, newCols)
        for (r in 0 until minOf(newRows, old.size - startRow)) {
            val src = old[startRow + r]
            for (c in 0 until minOf(newCols, src.size)) {
                out[r][c] = src[c]
            }
            // 寬字元被右邊界切一半時清掉殘格
            if (newCols > 0 && out[r][newCols - 1].width == 2) {
                out[r][newCols - 1] = blankCell()
            }
        }
        return out
    }

    private fun blankGrid(r: Int, c: Int): MutableList<MutableList<VtCell>> =
        MutableList(r) { MutableList(c) { VtCell() } }

    private fun blankCell(): VtCell = VtCell(text = " ", fg = fg, bg = bg)

    private fun snapshotLocked(): VtSnapshot = VtSnapshot(
        cols = cols,
        rowCount = rows,
        rows = grid.map { it.toList() },
        scrollback = scrollback.toList(),
        cursorRow = cursorRow,
        cursorCol = cursorCol,
        cursorVisible = cursorVisible,
        title = title,
        applicationCursorKeys = applicationCursorKeys,
        bracketedPaste = bracketedPaste,
        alternateScreen = alternateScreen,
    )

    // ------------------------------------------------------------------ 解析

    private fun feed(b: Int, events: MutableList<() -> Unit>) {
        // UTF-8 續位元組優先（只在 GROUND 出現）
        if (utf8Remaining > 0) {
            if (b in 0x80..0xBF) {
                utf8Codepoint = (utf8Codepoint shl 6) or (b and 0x3F)
                utf8Remaining--
                if (utf8Remaining == 0) {
                    val cp = if (utf8Codepoint < utf8Min || utf8Codepoint > 0x10FFFF ||
                        utf8Codepoint in 0xD800..0xDFFF
                    ) 0xFFFD else utf8Codepoint
                    printCodepoint(cp)
                }
                return
            }
            utf8Remaining = 0
            printCodepoint(0xFFFD)
            // fall through 重新處理這個 byte
        }

        when (state) {
            State.GROUND -> feedGround(b, events)
            State.ESC -> feedEsc(b, events)
            State.CSI -> feedCsi(b, events)
            State.OSC -> {
                when {
                    b == 0x07 -> { handleOsc(events); state = State.GROUND }
                    // ST (ESC \) 或新 escape：OSC 到此結束，先結算再交給 feedEsc
                    b == 0x1B -> { handleOsc(events); state = State.ESC }
                    b < 0x20 -> Unit
                    else -> if (oscBuffer.length < 4096) oscBuffer.append(b.toChar())
                }
            }
            State.CHARSET -> {
                when (charsetTarget) {
                    0 -> g0Charset = b.toChar()
                    1 -> g1Charset = b.toChar()
                }
                state = State.GROUND
            }
            State.STRING -> {
                // DCS/APC/PM/SOS：吃到 ST (ESC \) 或 BEL 為止
                if (b == 0x1B) state = State.ESC
                if (b == 0x07) state = State.GROUND
            }
            State.ESC_INTERMEDIATE -> {
                // ESC # 8 (DECALN) 等
                if (escIntermediate == '#' && b == '8'.code) {
                    for (r in 0 until rows) for (c in 0 until cols) {
                        grid[r][c] = VtCell(text = "E", fg = fg, bg = bg)
                    }
                }
                state = State.GROUND
            }
        }
    }

    private fun feedGround(b: Int, events: MutableList<() -> Unit>) {
        when {
            b == 0x1B -> state = State.ESC
            b == 0x07 -> events += { onBell() }
            b == 0x08 -> { cursorCol = (cursorCol - 1).coerceAtLeast(0); pendingWrap = false }
            b == 0x09 -> tabForward(1)
            b == 0x0A || b == 0x0B || b == 0x0C -> {
                lineFeed()
                if (newlineMode) cursorCol = 0
            }
            b == 0x0D -> { cursorCol = 0; pendingWrap = false }
            b == 0x0E -> activeCharset = 1
            b == 0x0F -> activeCharset = 0
            b < 0x20 || b == 0x7F -> Unit
            b < 0x80 -> printCodepoint(mapCharset(b))
            b in 0xC2..0xDF -> { utf8Remaining = 1; utf8Codepoint = b and 0x1F; utf8Min = 0x80 }
            b in 0xE0..0xEF -> { utf8Remaining = 2; utf8Codepoint = b and 0x0F; utf8Min = 0x800 }
            b in 0xF0..0xF4 -> { utf8Remaining = 3; utf8Codepoint = b and 0x07; utf8Min = 0x10000 }
            else -> printCodepoint(0xFFFD)
        }
    }

    private fun feedEsc(b: Int, events: MutableList<() -> Unit>) {
        state = State.GROUND
        when (b.toChar()) {
            '[' -> { state = State.CSI; csiParams.setLength(0); csiPrivate = false; csiPrefix = ' '; csiIntermediate = ' ' }
            ']' -> { state = State.OSC; oscBuffer.setLength(0) }
            'P', 'X', '^', '_' -> state = State.STRING
            '(', ')', '*', '+' -> {
                charsetTarget = when (b.toChar()) { '(' -> 0; ')' -> 1; else -> 2 }
                state = State.CHARSET
            }
            '#' -> { escIntermediate = '#'; state = State.ESC_INTERMEDIATE }
            '7' -> savedCursor = saveCursor()
            '8' -> savedCursor?.let { restoreCursor(it) }
            'D' -> lineFeed()
            'E' -> { cursorCol = 0; lineFeed() }
            'H' -> tabStops += cursorCol
            'M' -> reverseIndex()
            'c' -> fullReset()
            '=', '>' -> Unit // keypad application/numeric：鍵盤映射不區分
            '\\' -> Unit // ST
            else -> Unit
        }
    }

    private fun feedCsi(b: Int, events: MutableList<() -> Unit>) {
        when {
            b in 0x30..0x3F -> {
                if (b == '?'.code && csiParams.isEmpty() && csiPrefix == ' ') csiPrivate = true
                else if (b.toChar() in "<=>" && csiParams.isEmpty() && csiPrefix == ' ') csiPrefix = b.toChar()
                else if (csiParams.length < 128) csiParams.append(b.toChar())
            }
            b in 0x20..0x2F -> csiIntermediate = b.toChar()
            b in 0x40..0x7E -> {
                state = State.GROUND
                handleCsi(b.toChar(), events)
            }
            b == 0x1B -> state = State.ESC
            else -> Unit
        }
    }

    private fun params(): List<Int?> =
        if (csiParams.isEmpty()) emptyList()
        else csiParams.toString().split(';', ':').map { it.toIntOrNull() }

    private fun param(list: List<Int?>, index: Int, default: Int): Int =
        list.getOrNull(index)?.takeIf { it != 0 } ?: default

    private fun handleCsi(final: Char, events: MutableList<() -> Unit>) {
        val p = params()
        val n = param(p, 0, 1)
        when (final) {
            'A' -> moveCursor(cursorRow - n, cursorCol)
            'B' -> moveCursor(cursorRow + n, cursorCol)
            'C', 'a' -> moveCursor(cursorRow, cursorCol + n)
            'D' -> moveCursor(cursorRow, cursorCol - n)
            'E' -> moveCursor(cursorRow + n, 0)
            'F' -> moveCursor(cursorRow - n, 0)
            'G', '`' -> moveCursor(cursorRow, n - 1)
            'd' -> moveCursor(n - 1 + if (originMode) scrollTop else 0, cursorCol)
            'e' -> moveCursor(cursorRow + n, cursorCol)
            'H', 'f' -> {
                val r = param(p, 0, 1) - 1 + if (originMode) scrollTop else 0
                val c = param(p, 1, 1) - 1
                moveCursor(r, c)
            }
            'I' -> tabForward(n)
            'Z' -> tabBackward(n)
            'J' -> eraseInDisplay(p.getOrNull(0) ?: 0)
            'K' -> eraseInLine(p.getOrNull(0) ?: 0)
            'X' -> eraseChars(n)
            'P' -> deleteChars(n)
            '@' -> insertChars(n)
            'L' -> insertLines(n)
            'M' -> deleteLines(n)
            'S' -> scrollUpRegion(scrollTop, scrollBottom, n)
            'T' -> scrollDownRegion(scrollTop, scrollBottom, n)
            'b' -> if (lastPrinted >= 0) repeat(n) { printCodepoint(lastPrinted, record = false) }
            'g' -> if ((p.getOrNull(0) ?: 0) == 3) tabStops.clear() else tabStops.remove(cursorCol)
            'm' -> applySgr(p)
            'r' -> {
                val top = param(p, 0, 1) - 1
                val bottom = param(p, 1, rows) - 1
                if (top < bottom && bottom < rows) {
                    scrollTop = top.coerceAtLeast(0)
                    scrollBottom = bottom
                }
                moveCursor(if (originMode) scrollTop else 0, 0)
            }
            's' -> if (!csiPrivate) savedCursor = saveCursor()
            'u' -> if (!csiPrivate && csiPrefix == ' ') savedCursor?.let { restoreCursor(it) }
            'h', 'l' -> applyMode(final == 'h', p)
            'n' -> when (p.getOrNull(0)) {
                5 -> events += { onKeyboardInput("\u001B[0n".encodeToByteArray()) }
                6 -> {
                    val r = cursorRow + 1
                    val c = cursorCol + 1
                    events += { onKeyboardInput("\u001B[$r;${c}R".encodeToByteArray()) }
                }
            }
            'c' -> {
                if (csiPrefix == '>') {
                    events += { onKeyboardInput("\u001B[>62;0c".encodeToByteArray()) }
                } else {
                    events += { onKeyboardInput("\u001B[?62;22c".encodeToByteArray()) }
                }
            }
            't' -> if (p.getOrNull(0) == 18) {
                val r = rows
                val c = cols
                events += { onKeyboardInput("\u001B[8;$r;${c}t".encodeToByteArray()) }
            }
            'q' -> Unit // cursor style（中間字元 SP）/ LED：忽略
            'p' -> if (csiIntermediate == '!') softReset()
            else -> Unit
        }
        pendingWrap = false.takeIf { final !in "m" } ?: pendingWrap
    }

    private fun applyMode(set: Boolean, p: List<Int?>) {
        for (mode in p.filterNotNull()) {
            if (csiPrivate) {
                when (mode) {
                    1 -> applicationCursorKeys = set
                    6 -> { originMode = set; moveCursor(if (set) scrollTop else 0, 0) }
                    7 -> autoWrap = set
                    25 -> cursorVisible = set
                    47, 1047 -> if (set) enterAltScreen(saveCursorFirst = false) else exitAltScreen()
                    1048 -> if (set) savedCursor = saveCursor() else savedCursor?.let { restoreCursor(it) }
                    1049 -> if (set) enterAltScreen(saveCursorFirst = true) else exitAltScreen()
                    1000, 1002, 1003 -> mouseMode = if (set) mode else 0
                    2004 -> bracketedPaste = set
                    else -> Unit // 12 blink、1006 SGR mouse、2026 sync 等忽略
                }
            } else {
                when (mode) {
                    4 -> insertMode = set
                    20 -> newlineMode = set
                    else -> Unit
                }
            }
        }
    }

    private fun enterAltScreen(saveCursorFirst: Boolean) {
        if (alternateScreen) return
        if (saveCursorFirst) mainCursor = saveCursor()
        mainGrid = grid
        grid = blankGrid(rows, cols)
        alternateScreen = true
        cursorRow = 0
        cursorCol = 0
        pendingWrap = false
    }

    private fun exitAltScreen() {
        if (!alternateScreen) return
        mainGrid?.let { grid = it }
        mainGrid = null
        alternateScreen = false
        mainCursor?.let { restoreCursor(it) }
        mainCursor = null
        pendingWrap = false
    }

    private fun handleOsc(events: MutableList<() -> Unit>) {
        val s = oscBuffer.toString()
        val semi = s.indexOf(';')
        val code = (if (semi >= 0) s.substring(0, semi) else s).toIntOrNull() ?: return
        val rest = if (semi >= 0) s.substring(semi + 1) else ""
        when (code) {
            0, 1, 2 -> title = rest
            9 -> {
                // OSC 9;4;<state>;<progress> 進度（對齊 Android termlib ProgressState）
                val parts = rest.split(';')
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
                    events += { onProgressChange(mapped, progress) }
                }
            }
            else -> Unit // 7 cwd、8 hyperlink、52 clipboard（安全忽略）等
        }
    }

    // ------------------------------------------------------------------ SGR

    private fun applySgr(p: List<Int?>) {
        if (p.isEmpty()) {
            resetAttrs()
            return
        }
        var i = 0
        while (i < p.size) {
            when (val code = p[i] ?: 0) {
                0 -> resetAttrs()
                1 -> bold = true
                2 -> dim = true
                3 -> italic = true
                4 -> underline = true
                7 -> inverse = true
                8 -> hidden = true
                9 -> strike = true
                22 -> { bold = false; dim = false }
                23 -> italic = false
                24 -> underline = false
                27 -> inverse = false
                28 -> hidden = false
                29 -> strike = false
                in 30..37 -> fg = PALETTE[code - 30]
                38 -> i += extendedColor(p, i) { fg = it }
                39 -> fg = VtCell.DEFAULT_FG
                in 40..47 -> bg = PALETTE[code - 40]
                48 -> i += extendedColor(p, i) { bg = it }
                49 -> bg = VtCell.DEFAULT_BG
                58 -> i += extendedColor(p, i) { /* underline color 忽略 */ }
                in 90..97 -> fg = PALETTE[code - 90 + 8]
                in 100..107 -> bg = PALETTE[code - 100 + 8]
                else -> Unit
            }
            i++
        }
    }

    /** 回傳額外消耗的參數個數（38;5;n 或 38;2;r;g;b）。 */
    private fun extendedColor(p: List<Int?>, start: Int, apply: (Int) -> Unit): Int {
        return when (p.getOrNull(start + 1)) {
            5 -> {
                p.getOrNull(start + 2)?.let { apply(palette256(it)) }
                2
            }
            2 -> {
                // 38;2;r;g;b，容忍 38;2;<colorspace>;r;g;b 的冒號形式已攤平
                // 冒號形式 38:2::r:g:b 攤平後 start+2 為 null，跳過 colorspace 欄
                val base = if (p.getOrNull(start + 2) == null) start + 3 else start + 2
                val r = p.getOrNull(base) ?: 0
                val g = p.getOrNull(base + 1) ?: 0
                val b = p.getOrNull(base + 2) ?: 0
                apply(argb(r, g, b))
                (base - start) + 2
            }
            else -> 0
        }
    }

    private fun resetAttrs() {
        fg = VtCell.DEFAULT_FG
        bg = VtCell.DEFAULT_BG
        bold = false; dim = false; italic = false; underline = false
        strike = false; inverse = false; hidden = false
    }

    private fun softReset() {
        resetAttrs()
        insertMode = false
        originMode = false
        autoWrap = true
        cursorVisible = true
        scrollTop = 0
        scrollBottom = rows - 1
    }

    private fun fullReset() {
        softReset()
        grid = blankGrid(rows, cols)
        mainGrid = null
        alternateScreen = false
        scrollback.clear()
        cursorRow = 0
        cursorCol = 0
        pendingWrap = false
        title = ""
        applicationCursorKeys = false
        bracketedPaste = false
        g0Charset = 'B'; g1Charset = 'B'; activeCharset = 0
    }

    // ------------------------------------------------------------------ 畫面操作

    private fun saveCursor() = SavedCursor(
        cursorRow, cursorCol, fg, bg, bold, dim, italic, underline, strike,
        inverse, hidden, g0Charset, g1Charset, activeCharset, originMode, pendingWrap,
    )

    private fun restoreCursor(s: SavedCursor) {
        cursorRow = s.row.coerceIn(0, rows - 1)
        cursorCol = s.col.coerceIn(0, cols - 1)
        fg = s.fg; bg = s.bg; bold = s.bold; dim = s.dim; italic = s.italic
        underline = s.underline; strike = s.strike; inverse = s.inverse; hidden = s.hidden
        g0Charset = s.g0; g1Charset = s.g1; activeCharset = s.active
        originMode = s.origin; pendingWrap = s.pendingWrap
    }

    private fun moveCursor(r: Int, c: Int) {
        val top = if (originMode) scrollTop else 0
        val bottom = if (originMode) scrollBottom else rows - 1
        cursorRow = r.coerceIn(top, bottom)
        cursorCol = c.coerceIn(0, cols - 1)
        pendingWrap = false
    }

    private fun lineFeed() {
        pendingWrap = false
        if (cursorRow == scrollBottom) {
            scrollUpRegion(scrollTop, scrollBottom, 1)
        } else if (cursorRow < rows - 1) {
            cursorRow++
        }
    }

    private fun reverseIndex() {
        pendingWrap = false
        if (cursorRow == scrollTop) {
            scrollDownRegion(scrollTop, scrollBottom, 1)
        } else if (cursorRow > 0) {
            cursorRow--
        }
    }

    private fun pushScrollback(line: List<VtCell>) {
        scrollback.addLast(line)
        while (scrollback.size > MAX_SCROLLBACK) scrollback.removeFirst()
    }

    private fun scrollUpRegion(top: Int, bottom: Int, n: Int) {
        val count = n.coerceIn(0, bottom - top + 1)
        if (count == 0) return
        val fullScreen = top == 0 && bottom == rows - 1 && !alternateScreen
        repeat(count) {
            val removed = grid.removeAt(top)
            if (fullScreen) pushScrollback(removed.toList())
            grid.add(bottom, MutableList(cols) { blankCell() })
        }
    }

    private fun scrollDownRegion(top: Int, bottom: Int, n: Int) {
        val count = n.coerceIn(0, bottom - top + 1)
        repeat(count) {
            grid.removeAt(bottom)
            grid.add(top, MutableList(cols) { blankCell() })
        }
    }

    private fun insertLines(n: Int) {
        if (cursorRow !in scrollTop..scrollBottom) return
        scrollDownRegion(cursorRow, scrollBottom, n)
    }

    private fun deleteLines(n: Int) {
        if (cursorRow !in scrollTop..scrollBottom) return
        val count = n.coerceIn(0, scrollBottom - cursorRow + 1)
        repeat(count) {
            grid.removeAt(cursorRow)
            grid.add(scrollBottom, MutableList(cols) { blankCell() })
        }
    }

    private fun eraseInDisplay(mode: Int) {
        when (mode) {
            0 -> {
                eraseInLine(0)
                for (r in cursorRow + 1 until rows) grid[r] = MutableList(cols) { blankCell() }
            }
            1 -> {
                eraseInLine(1)
                for (r in 0 until cursorRow) grid[r] = MutableList(cols) { blankCell() }
            }
            2 -> for (r in 0 until rows) grid[r] = MutableList(cols) { blankCell() }
            3 -> {
                for (r in 0 until rows) grid[r] = MutableList(cols) { blankCell() }
                scrollback.clear()
            }
        }
    }

    private fun eraseInLine(mode: Int) {
        val range = when (mode) {
            0 -> cursorCol until cols
            1 -> 0..cursorCol
            else -> 0 until cols
        }
        for (c in range) grid[cursorRow][c] = blankCell()
    }

    private fun eraseChars(n: Int) {
        for (c in cursorCol until minOf(cols, cursorCol + n)) {
            grid[cursorRow][c] = blankCell()
        }
    }

    private fun deleteChars(n: Int) {
        val line = grid[cursorRow]
        repeat(n.coerceIn(0, cols - cursorCol)) {
            line.removeAt(cursorCol)
            line.add(blankCell())
        }
    }

    private fun insertChars(n: Int) {
        val line = grid[cursorRow]
        repeat(n.coerceIn(0, cols - cursorCol)) {
            line.add(cursorCol, blankCell())
            line.removeAt(cols)
        }
    }

    private fun tabForward(n: Int) {
        pendingWrap = false
        repeat(n) {
            var next = ((cursorCol / 8) + 1) * 8
            val custom = tabStops.filter { it > cursorCol }.minOrNull()
            if (custom != null && custom < next) next = custom
            cursorCol = next.coerceAtMost(cols - 1)
        }
    }

    private fun tabBackward(n: Int) {
        pendingWrap = false
        repeat(n) {
            var prev = ((cursorCol - 1) / 8) * 8
            if (cursorCol == 0) prev = 0
            val custom = tabStops.filter { it < cursorCol }.maxOrNull()
            if (custom != null && custom > prev) prev = custom
            cursorCol = prev.coerceAtLeast(0)
        }
    }

    private fun mapCharset(b: Int): Int {
        val charset = if (activeCharset == 0) g0Charset else g1Charset
        return when (charset) {
            '0' -> DEC_GRAPHICS[b] ?: b
            'A' -> if (b == '#'.code) 0x00A3 else b
            else -> b
        }
    }

    private fun printCodepoint(cp: Int, record: Boolean = true) {
        if (record) lastPrinted = cp
        if (isCombining(cp)) {
            // 附加到前一格（cursor 左邊或 pendingWrap 時的最後一格）
            val col = when {
                pendingWrap -> cols - 1
                cursorCol > 0 -> cursorCol - 1
                else -> return
            }
            var target = col
            if (grid[cursorRow][target].width == 0 && target > 0) target--
            val cell = grid[cursorRow][target]
            grid[cursorRow][target] = cell.copy(text = cell.text + codepointToString(cp))
            return
        }
        val width = charWidth(cp)
        if (pendingWrap && autoWrap) {
            cursorCol = 0
            lineFeed()
        }
        pendingWrap = false
        if (width == 2 && cursorCol == cols - 1) {
            if (autoWrap) {
                grid[cursorRow][cursorCol] = blankCell()
                cursorCol = 0
                lineFeed()
            } else {
                return
            }
        }
        if (insertMode) insertChars(width)
        val cellFg = if (bold) brighten(fg) else fg
        grid[cursorRow][cursorCol] = VtCell(
            text = codepointToString(cp),
            fg = cellFg, bg = bg, bold = bold, dim = dim, italic = italic,
            underline = underline, strike = strike, inverse = inverse,
            hidden = hidden, width = width,
        )
        if (width == 2 && cursorCol + 1 < cols) {
            grid[cursorRow][cursorCol + 1] = VtCell(
                text = "", fg = cellFg, bg = bg, bold = bold, dim = dim,
                italic = italic, underline = underline, strike = strike,
                inverse = inverse, hidden = hidden, width = 0,
            )
        }
        val advance = width
        if (cursorCol + advance >= cols) {
            cursorCol = cols - 1
            if (autoWrap) pendingWrap = true
        } else {
            cursorCol += advance
        }
    }

    private fun brighten(color: Int): Int {
        val idx = PALETTE.indexOf(color)
        return if (idx in 0..7) PALETTE[idx + 8] else color
    }

    companion object {
        const val MAX_SCROLLBACK = 5000

        // xterm 16 色
        val PALETTE: IntArray = intArrayOf(
            0xFF000000.toInt(), 0xFFCD0000.toInt(), 0xFF00CD00.toInt(), 0xFFCDCD00.toInt(),
            0xFF0000EE.toInt(), 0xFFCD00CD.toInt(), 0xFF00CDCD.toInt(), 0xFFE5E5E5.toInt(),
            0xFF7F7F7F.toInt(), 0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFFFFFF00.toInt(),
            0xFF5C5CFF.toInt(), 0xFFFF00FF.toInt(), 0xFF00FFFF.toInt(), 0xFFFFFFFF.toInt(),
        )

        fun argb(r: Int, g: Int, b: Int): Int =
            (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

        fun palette256(index: Int): Int {
            val i = index.coerceIn(0, 255)
            if (i < 16) return PALETTE[i]
            if (i >= 232) {
                val v = 8 + (i - 232) * 10
                return argb(v, v, v)
            }
            val n = i - 16
            fun level(v: Int) = if (v == 0) 0 else 55 + v * 40
            return argb(level(n / 36), level((n % 36) / 6), level(n % 6))
        }

        // DEC special graphics（ESC ( 0）
        val DEC_GRAPHICS: Map<Int, Int> = mapOf(
            0x5F to 0x00A0, 0x60 to 0x25C6, 0x61 to 0x2592, 0x62 to 0x2409,
            0x63 to 0x240C, 0x64 to 0x240D, 0x65 to 0x240A, 0x66 to 0x00B0,
            0x67 to 0x00B1, 0x68 to 0x2424, 0x69 to 0x240B, 0x6A to 0x2518,
            0x6B to 0x2510, 0x6C to 0x250C, 0x6D to 0x2514, 0x6E to 0x253C,
            0x6F to 0x23BA, 0x70 to 0x23BB, 0x71 to 0x2500, 0x72 to 0x23BC,
            0x73 to 0x23BD, 0x74 to 0x251C, 0x75 to 0x2524, 0x76 to 0x2534,
            0x77 to 0x252C, 0x78 to 0x2502, 0x79 to 0x2264, 0x7A to 0x2265,
            0x7B to 0x03C0, 0x7C to 0x2260, 0x7D to 0x00A3, 0x7E to 0x00B7,
        )

        fun isCombining(cp: Int): Boolean =
            cp in 0x0300..0x036F || cp in 0x0483..0x0489 || cp in 0x0591..0x05BD ||
                cp in 0x0610..0x061A || cp in 0x064B..0x065F || cp == 0x0670 ||
                cp in 0x06D6..0x06DC || cp in 0x0E31..0x0E3A || cp in 0x0E47..0x0E4E ||
                cp in 0x1AB0..0x1AFF || cp in 0x1DC0..0x1DFF || cp in 0x20D0..0x20FF ||
                cp in 0x3099..0x309A || cp in 0xFE00..0xFE0F || cp in 0xFE20..0xFE2F ||
                cp == 0x200D

        /** East Asian Wide/Fullwidth 範圍（精簡表，涵蓋 CJK 與全形）。 */
        fun charWidth(cp: Int): Int = when {
            cp < 0x1100 -> 1
            cp in 0x1100..0x115F || cp in 0x2E80..0x303E || cp in 0x3041..0x33FF ||
                cp in 0x3400..0x4DBF || cp in 0x4E00..0x9FFF || cp in 0xA000..0xA4CF ||
                cp in 0xAC00..0xD7A3 || cp in 0xF900..0xFAFF || cp in 0xFE10..0xFE19 ||
                cp in 0xFE30..0xFE6F || cp in 0xFF00..0xFF60 || cp in 0xFFE0..0xFFE6 ||
                cp in 0x1F300..0x1F64F || cp in 0x1F900..0x1F9FF ||
                cp in 0x20000..0x2FFFD || cp in 0x30000..0x3FFFD -> 2
            else -> 1
        }
    }
}

/** codepoint -> String（commonMain 無 Character.toChars，手寫 surrogate pair）。 */
internal fun codepointToString(cp: Int): String =
    if (cp < 0x10000) {
        cp.toChar().toString()
    } else {
        val v = cp - 0x10000
        charArrayOf(
            (0xD800 + (v shr 10)).toChar(),
            (0xDC00 + (v and 0x3FF)).toChar(),
        ).concatToString()
    }

/**
 * Selection 文字擷取（純函數，commonTest 驗證）：[lines] 為
 * scrollback + 目前畫面，起訖為 (lineIndex, col) 含端點，順序可顛倒。
 * 每列右側空白裁掉，寬字元續格（text 空）自然不重複。
 */
internal fun selectedText(
    lines: List<List<VtCell>>,
    startLine: Int,
    startCol: Int,
    endLine: Int,
    endCol: Int,
): String {
    if (lines.isEmpty()) return ""
    var (sl, sc) = startLine to startCol
    var (el, ec) = endLine to endCol
    if (sl > el || (sl == el && sc > ec)) {
        val tl = sl; sl = el; el = tl
        val tc = sc; sc = ec; ec = tc
    }
    sl = sl.coerceIn(0, lines.lastIndex)
    el = el.coerceIn(0, lines.lastIndex)
    val out = StringBuilder()
    for (line in sl..el) {
        val cells = lines[line]
        val from = if (line == sl) sc.coerceIn(0, cells.size) else 0
        val to = if (line == el) (ec + 1).coerceIn(0, cells.size) else cells.size
        if (line > sl) out.append('\n')
        out.append(
            cells.subList(from, to).joinToString("") { it.text }.trimEnd()
        )
    }
    return out.toString().trimEnd('\n')
}

/** 貼上 payload：換行正規化為 CR，bracketed paste 模式加標記（純函數）。 */
internal fun pastePayload(text: String, bracketedPaste: Boolean): String {
    val normalized = text.replace("\r\n", "\r").replace('\n', '\r')
    return if (bracketedPaste) "\u001B[200~$normalized\u001B[201~" else normalized
}
