/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 */

package org.connectbot.terminal

import android.icu.lang.UCharacter
import android.icu.lang.UProperty
import android.os.Handler
import android.os.Looper
import androidx.annotation.VisibleForTesting
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer

actual class TerminalEmulatorFactory {
    actual companion object {
        actual fun create(
            initialRows: Int,
            initialCols: Int,
            defaultForeground: Color,
            defaultBackground: Color,
            onKeyboardInput: (ByteArray) -> Unit,
            onBell: (() -> Unit)?,
            onResize: ((TerminalDimensions) -> Unit)?,
            onClipboardCopy: ((String) -> Unit)?
        ): TerminalEmulator {
            return TerminalEmulatorImpl(
                looper = Looper.getMainLooper(),
                initialRows = initialRows,
                initialCols = initialCols,
                defaultForeground = defaultForeground,
                defaultBackground = defaultBackground,
                onKeyboardInput = onKeyboardInput,
                onBell = onBell,
                onResize = onResize,
                onClipboardCopy = onClipboardCopy
            )
        }
    }
}

internal class TerminalEmulatorImpl(
    private val looper: Looper = Looper.getMainLooper(),
    initialRows: Int = 24,
    initialCols: Int = 80,
    defaultForeground: Color = Color.White,
    defaultBackground: Color = Color.Black,
    private val onKeyboardInput: (ByteArray) -> Unit = {},
    private val onBell: (() -> Unit)? = null,
    private val onResize: ((TerminalDimensions) -> Unit)? = null,
    private val onClipboardCopy: ((String) -> Unit)? = null
) : TerminalEmulator, TerminalCallbacks {

    private val handler = Handler(looper)
    private var currentDefaultForeground: Color = defaultForeground
    private var currentDefaultBackground: Color = defaultBackground
    private val damageLock = Object()
    private val pendingDamageRegions = mutableListOf<DamageRegion>()
    private var damagePosted = false
    private var cursorMoved = false
    private var propertyChanged = false
    private val pendingSemanticSegments = mutableListOf<PendingSemanticSegment>()

    private val _snapshot = MutableStateFlow(
        TerminalSnapshot.empty(initialRows, initialCols, currentDefaultForeground, currentDefaultBackground)
    )
    override val snapshot: StateFlow<TerminalSnapshot> = _snapshot.asStateFlow()

    private var sequenceNumber = 0L

    override val dimensions: TerminalDimensions
        get() = TerminalDimensions(rows = rows, columns = cols)

    private var rows = initialRows
    private var cols = initialCols
    private var cursorRow = 0
    private var cursorCol = 0
    private var cursorVisible = true
    private var cursorShape = CursorShape.BLOCK
    private var cursorBlink = false
    private var terminalTitle = ""
    private val scrollback = mutableListOf<TerminalLine>()
    private val maxScrollbackLines = 1000
    private var scrollbackSnapshot: List<TerminalLine> = emptyList()
    private var scrollbackDirty = false
    private val cellRun = CellRun()

    private var currentLines = List(initialRows) { row ->
        TerminalLine.empty(row, initialCols, currentDefaultForeground, currentDefaultBackground)
    }

    private val terminalNative by lazy {
        TerminalNative(this).apply {
            resize(initialRows, initialCols)
        }
    }

    private val oscParser = OscParser()

    override fun writeInput(data: ByteArray, offset: Int, length: Int) {
        terminalNative.writeInput(data, offset, length)
    }

    override fun writeInput(buffer: ByteBuffer, length: Int) {
        terminalNative.writeInput(buffer, length)
    }

    override fun resize(newRows: Int, newCols: Int) {
        rows = newRows
        cols = newCols
        terminalNative.resize(newRows, newCols)

        val currentDefaultFg: Color
        val currentDefaultBg: Color
        synchronized(damageLock) {
            currentDefaultFg = currentDefaultForeground
            currentDefaultBg = currentDefaultBackground
        }

        currentLines = List(newRows) { row ->
            TerminalLine.empty(row, newCols, currentDefaultFg, currentDefaultBg)
        }

        invalidateDisplay()
        handler.post {
            onResize?.invoke(TerminalDimensions(rows = rows, columns = cols))
        }
    }

    override fun dispatchKey(modifiers: Int, key: Int) {
        terminalNative.dispatchKey(modifiers, key)
    }

    override fun dispatchCharacter(modifiers: Int, character: Char) {
        terminalNative.dispatchCharacter(modifiers, character.code)
    }

    override fun clearScreen() = writeInput("\u001B[2J\u001B[H".toByteArray())

    override fun setAnsiPalette(ansiColors: IntArray): Int {
        require(ansiColors.size >= 16) { "ANSI palette must contain 16 colors" }
        val result = terminalNative.setPaletteColors(ansiColors, 16)
        invalidateDisplay()
        return result
    }

    override fun setDefaultColors(foreground: Int, background: Int): Int {
        synchronized(damageLock) {
            currentDefaultForeground = Color(foreground)
            currentDefaultBackground = Color(background)
        }
        val result = terminalNative.setDefaultColors(foreground, background)
        invalidateDisplay()
        return result
    }

    override fun applyColorScheme(
        ansiColors: IntArray,
        defaultForeground: Int,
        defaultBackground: Int
    ) {
        setAnsiPalette(ansiColors)
        setDefaultColors(defaultForeground, defaultBackground)
    }

    override fun damage(startRow: Int, endRow: Int, startCol: Int, endCol: Int): Int {
        synchronized(damageLock) {
            addDamageRegion(startRow, endRow, startCol, endCol)
            if (!damagePosted) {
                handler.post { processPendingUpdates() }
                damagePosted = true
            }
        }
        return 0
    }

    override fun moverect(dest: TermRect, src: TermRect): Int {
        return damage(dest.startRow, dest.endRow, dest.startCol, dest.endCol)
    }

    override fun moveCursor(pos: CursorPosition, oldPos: CursorPosition, visible: Boolean): Int {
        synchronized(damageLock) {
            cursorRow = pos.row
            cursorCol = pos.col
            cursorVisible = visible
            cursorMoved = true
            if (!damagePosted) {
                handler.post { processPendingUpdates() }
                damagePosted = true
            }
        }
        return 0
    }

    override fun setTermProp(prop: Int, value: TerminalProperty): Int {
        synchronized(damageLock) {
            when (value) {
                is TerminalProperty.StringValue -> {
                    if (prop == 7) {
                        terminalTitle = value.value
                        propertyChanged = true
                    }
                }
                is TerminalProperty.BoolValue -> {
                    when (prop) {
                        1 -> {
                            cursorVisible = value.value
                            propertyChanged = true
                        }
                        2 -> {
                            cursorBlink = value.value
                            propertyChanged = true
                        }
                    }
                }
                is TerminalProperty.IntValue -> {
                    if (prop == 6) {
                        cursorShape = when (value.value) {
                            1 -> CursorShape.BLOCK
                            2 -> CursorShape.UNDERLINE
                            3 -> CursorShape.BAR_LEFT
                            else -> CursorShape.BLOCK
                        }
                        propertyChanged = true
                    }
                }
                else -> {}
            }
            if (propertyChanged && !damagePosted) {
                handler.post { processPendingUpdates() }
                damagePosted = true
            }
        }
        return 0
    }

    override fun bell(): Int {
        handler.post { onBell?.invoke() }
        return 0
    }

    override fun pushScrollbackLine(cols: Int, cells: Array<ScreenCell>): Int {
        val cellList = cells.take(cols).map { screenCell ->
            TerminalLine.Cell(
                char = screenCell.char,
                combiningChars = screenCell.combiningChars.filter { it != '\u0000' },
                fgColor = Color(screenCell.fgRed, screenCell.fgGreen, screenCell.fgBlue),
                bgColor = Color(screenCell.bgRed, screenCell.bgGreen, screenCell.bgBlue),
                bold = screenCell.bold,
                italic = screenCell.italic,
                underline = screenCell.underline,
                reverse = screenCell.reverse,
                strike = screenCell.strike,
                width = screenCell.width
            )
        }
        val line = TerminalLine(row = -1, cells = cellList)

        synchronized(damageLock) {
            scrollback.add(line)
            if (scrollback.size > maxScrollbackLines) {
                scrollback.removeAt(0)
            }
            scrollbackDirty = true
            propertyChanged = true
            if (!damagePosted) {
                handler.post { processPendingUpdates() }
                damagePosted = true
            }
        }
        return 0
    }

    override fun popScrollbackLine(cols: Int, cells: Array<ScreenCell>): Int {
        return 0
    }

    override fun onKeyboardInput(data: ByteArray): Int {
        handler.post { onKeyboardInput.invoke(data) }
        return 0
    }

    override fun onOscSequence(command: Int, payload: String): Int {
        val actions = synchronized(damageLock) {
            oscParser.parse(command, payload, cursorRow, cursorCol, cols)
        }

        synchronized(damageLock) {
            for (action in actions) {
                when (action) {
                    is OscParser.Action.AddSegment -> {
                        addSemanticSegment(
                            action.row,
                            action.startCol,
                            action.endCol,
                            action.type,
                            action.metadata,
                            action.promptId
                        )
                    }
                    is OscParser.Action.SetCursorShape -> {
                        cursorShape = action.shape
                        propertyChanged = true
                        if (!damagePosted) {
                            handler.post { processPendingUpdates() }
                            damagePosted = true
                        }
                    }
                    is OscParser.Action.ClipboardCopy -> {
                        handler.post { onClipboardCopy?.invoke(action.data) }
                    }
                }
            }
        }
        return 1
    }

    private fun addSemanticSegment(
        row: Int,
        startCol: Int,
        endCol: Int,
        semanticType: SemanticType,
        metadata: String?,
        promptId: Int
    ) {
        synchronized(damageLock) {
            pendingSemanticSegments.add(
                PendingSemanticSegment(
                    row = row,
                    startCol = startCol,
                    endCol = endCol,
                    semanticType = semanticType,
                    metadata = metadata,
                    promptId = promptId
                )
            )
        }
    }

    @VisibleForTesting
    fun processPendingUpdates() {
        val damageRegions: List<DamageRegion>
        val needsUpdate: Boolean
        synchronized(damageLock) {
            damageRegions = pendingDamageRegions.toList()
            pendingDamageRegions.clear()
            damagePosted = false
            needsUpdate = damageRegions.isNotEmpty() || cursorMoved || propertyChanged
            cursorMoved = false
            propertyChanged = false
        }

        if (!needsUpdate) return

        for (region in damageRegions) {
            val startRow = region.startRow.coerceIn(0, rows - 1)
            val endRow = region.endRow.coerceIn(startRow, rows)
            for (row in startRow until endRow) {
                updateLine(row)
            }
        }

        val segmentsToApply: List<PendingSemanticSegment>
        synchronized(damageLock) {
            segmentsToApply = pendingSemanticSegments.toList()
            pendingSemanticSegments.clear()
        }

        for (segment in segmentsToApply) {
            applySemanticSegment(segment)
        }

        val newSnapshot = buildSnapshot()
        _snapshot.value = newSnapshot
    }

    private fun applySemanticSegment(segment: PendingSemanticSegment) {
        val row = segment.row
        if (row < 0 || row >= currentLines.size) return
        val line = currentLines[row]
        val newSegment = SemanticSegment(
            startCol = segment.startCol,
            endCol = segment.endCol,
            semanticType = segment.semanticType,
            metadata = segment.metadata,
            promptId = segment.promptId
        )
        val updatedSegments = (line.semanticSegments + newSegment).sortedBy { it.startCol }
        currentLines = currentLines.toMutableList().apply {
            this[row] = line.copy(semanticSegments = updatedSegments)
        }
    }

    private fun updateLine(row: Int) {
        if (row !in 0..<rows) return
        val currentDefaultFg: Color
        val currentDefaultBg: Color
        synchronized(damageLock) {
            currentDefaultFg = currentDefaultForeground
            currentDefaultBg = currentDefaultBackground
        }

        val cells = mutableListOf<TerminalLine.Cell>()
        var col = 0

        while (col < cols) {
            cellRun.reset()
            val runLength = terminalNative.getCellRun(row, col, cellRun)

            if (runLength <= 0) {
                while (col < cols) {
                    cells.add(TerminalLine.Cell(char = ' ', fgColor = currentDefaultFg, bgColor = currentDefaultBg))
                    col++
                }
                break
            }

            val fgColor = Color(cellRun.fgRed, cellRun.fgGreen, cellRun.fgBlue)
            val bgColor = Color(cellRun.bgRed, cellRun.bgGreen, cellRun.bgBlue)
            var charIndex = 0
            var cellsInRun = 0

            while (charIndex < cellRun.chars.size && cellsInRun < runLength) {
                val char = cellRun.chars[charIndex]
                if (char == 0.toChar()) break
                val combiningChars = mutableListOf<Char>()
                charIndex++
                if (char.isHighSurrogate() && charIndex < cellRun.chars.size) {
                    val nextChar = cellRun.chars[charIndex]
                    if (nextChar.isLowSurrogate()) {
                        combiningChars.add(nextChar)
                        charIndex++
                    }
                }
                while (charIndex < cellRun.chars.size && isCombiningCharacter(cellRun.chars[charIndex])) {
                    combiningChars.add(cellRun.chars[charIndex])
                    charIndex++
                }
                val width = if (combiningChars.isNotEmpty() && combiningChars[0].isLowSurrogate()) {
                    val codepoint = Character.toCodePoint(char, combiningChars[0])
                    if (isFullwidthCodepoint(codepoint)) 2 else 1
                } else {
                    if (isFullwidthCharacter(char)) 2 else 1
                }

                cells.add(
                    TerminalLine.Cell(
                        char = char,
                        combiningChars = combiningChars,
                        fgColor = fgColor,
                        bgColor = bgColor,
                        bold = cellRun.bold,
                        italic = cellRun.italic,
                        underline = cellRun.underline,
                        blink = cellRun.blink,
                        reverse = cellRun.reverse,
                        strike = cellRun.strike,
                        width = width
                    )
                )
                cellsInRun++
                if (width == 2) cellsInRun++
            }
            col += cellsInRun
        }
        currentLines = currentLines.toMutableList().apply {
            this[row] = TerminalLine(row, cells)
        }
    }

    private fun buildSnapshot(): TerminalSnapshot {
        synchronized(damageLock) {
            if (scrollbackDirty) {
                scrollbackSnapshot = scrollback.toList()
                scrollbackDirty = false
            }
        }

        return TerminalSnapshot(
            lines = currentLines.toList(),
            scrollback = scrollbackSnapshot,
            cursorRow = cursorRow,
            cursorCol = cursorCol,
            cursorVisible = cursorVisible,
            cursorShape = cursorShape,
            cursorBlink = cursorBlink,
            terminalTitle = terminalTitle,
            rows = rows,
            cols = cols,
            timestamp = System.currentTimeMillis(),
            sequenceNumber = sequenceNumber++
        )
    }

    private fun invalidateDisplay() {
        synchronized(damageLock) {
            pendingDamageRegions.clear()
            pendingDamageRegions.add(DamageRegion(0, rows, 0, cols))
            if (!damagePosted) {
                handler.post { processPendingUpdates() }
                damagePosted = true
            }
        }
    }

    private fun addDamageRegion(startRow: Int, endRow: Int, startCol: Int, endCol: Int) {
        if (pendingDamageRegions.size > 100) {
            pendingDamageRegions.clear()
            pendingDamageRegions.add(DamageRegion(0, rows, 0, cols))
            return
        }
        var merged = false
        for (i in pendingDamageRegions.indices) {
            val existing = pendingDamageRegions[i]
            val rowsOverlap = !(endRow < existing.startRow || startRow > existing.endRow)
            if (rowsOverlap) {
                val newStartRow = minOf(startRow, existing.startRow)
                val newEndRow = maxOf(endRow, existing.endRow)
                val newStartCol = minOf(startCol, existing.startCol)
                val newEndCol = maxOf(endCol, existing.endCol)
                pendingDamageRegions[i] = DamageRegion(newStartRow, newEndRow, newStartCol, newEndCol)
                merged = true
                break
            }
        }
        if (!merged) {
            pendingDamageRegions.add(DamageRegion(startRow, endRow, startCol, endCol))
        }
    }

    private fun isCombiningCharacter(char: Char): Boolean {
        return UCharacter.hasBinaryProperty(char.code, UProperty.GRAPHEME_EXTEND)
    }

    private fun isFullwidthCharacter(char: Char): Boolean {
        val eastAsianWidth = UCharacter.getIntPropertyValue(char.code, UProperty.EAST_ASIAN_WIDTH)
        return eastAsianWidth == UCharacter.EastAsianWidth.FULLWIDTH ||
               eastAsianWidth == UCharacter.EastAsianWidth.WIDE
    }

    private fun isFullwidthCodepoint(codepoint: Int): Boolean {
        val eastAsianWidth = UCharacter.getIntPropertyValue(codepoint, UProperty.EAST_ASIAN_WIDTH)
        return eastAsianWidth == UCharacter.EastAsianWidth.FULLWIDTH ||
               eastAsianWidth == UCharacter.EastAsianWidth.WIDE
    }
}

private data class DamageRegion(
    val startRow: Int,
    val endRow: Int,
    val startCol: Int,
    val endCol: Int
)

private data class PendingSemanticSegment(
    val row: Int,
    val startCol: Int,
    val endCol: Int,
    val semanticType: SemanticType,
    val metadata: String?,
    val promptId: Int
)
