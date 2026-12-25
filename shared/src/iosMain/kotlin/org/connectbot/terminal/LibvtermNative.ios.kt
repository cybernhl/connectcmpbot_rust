@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.connectbot.terminal

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import org.connectbot.terminal.cinterop.CbTermCallbacks
import org.connectbot.terminal.cinterop.CbTermCell
import org.connectbot.terminal.cinterop.cb_term_create
import org.connectbot.terminal.cinterop.cb_term_destroy
import org.connectbot.terminal.cinterop.cb_term_get_cell
import org.connectbot.terminal.cinterop.cb_term_get_modes
import org.connectbot.terminal.cinterop.cb_term_resize
import org.connectbot.terminal.cinterop.cb_term_set_bold_highbright
import org.connectbot.terminal.cinterop.cb_term_set_default_colors
import org.connectbot.terminal.cinterop.cb_term_set_palette_colors
import org.connectbot.terminal.cinterop.cb_term_write_input

/**
 * iOS 版 [LibvtermNative]：Kotlin/Native cinterop 接 libvterm
 * staticlib C ABI（cb_term_*，見 iosMain/cpp/cb_term.h；邏輯對齊
 * Desktop JNI 的 Terminal.cpp，vendored libvterm 同一份原始碼）。
 * callback 在 native 呼叫期間同步觸發，不得重入（emulator 已排隊）。
 */
internal class CinteropLibvtermNative(
    private val callbacks: TerminalCallbacks,
) : LibvtermNative {

    private val stableRef = StableRef.create(callbacks)
    private var term: COpaquePointer? = null

    init {
        term = memScoped {
            val table = alloc<CbTermCallbacks>()
            table.damage = staticCFunction { user, startRow, endRow, startCol, endCol ->
                callbacksOf(user).damage(startRow, endRow, startCol, endCol)
            }
            table.moverect = staticCFunction { user, dsr, der, dsc, dec, ssr, ser, ssc, sec ->
                callbacksOf(user).moverect(
                    TermRect(dsr, der, dsc, dec),
                    TermRect(ssr, ser, ssc, sec),
                )
            }
            table.move_cursor = staticCFunction { user, row, col, oldRow, oldCol, visible ->
                callbacksOf(user).moveCursor(
                    CursorPosition(row, col),
                    CursorPosition(oldRow, oldCol),
                    visible != 0,
                )
            }
            table.set_term_prop_bool = staticCFunction { user, prop, value ->
                callbacksOf(user).setTermProp(prop, TerminalProperty.BoolValue(value != 0))
            }
            table.set_term_prop_int = staticCFunction { user, prop, value ->
                callbacksOf(user).setTermProp(prop, TerminalProperty.IntValue(value))
            }
            table.set_term_prop_string = staticCFunction { user, prop, value ->
                callbacksOf(user).setTermProp(
                    prop,
                    TerminalProperty.StringValue(value?.toKString() ?: ""),
                )
            }
            table.set_term_prop_color = staticCFunction { user, prop, red, green, blue ->
                callbacksOf(user).setTermProp(
                    prop,
                    TerminalProperty.ColorValue(red, green, blue),
                )
            }
            table.bell = staticCFunction { user ->
                callbacksOf(user).bell()
            }
            table.sb_pushline = staticCFunction { user, cols, cells, cellCount, softWrapped ->
                val screenCells = Array(cellCount) { i ->
                    screenCellOf(cells!![i])
                }
                callbacksOf(user).pushScrollbackLine(cols, screenCells, softWrapped != 0)
            }
            table.sb_popline = staticCFunction { user, cols, cells ->
                val screenCells = Array(cols) {
                    ScreenCell(
                        char = ' ',
                        fgRed = 0xD0, fgGreen = 0xD0, fgBlue = 0xD0,
                        bgRed = 0, bgGreen = 0, bgBlue = 0,
                        width = 1,
                    )
                }
                val result = callbacksOf(user).popScrollbackLine(cols, screenCells)
                if (result != 0 && cells != null) {
                    for (i in 0 until cols) {
                        fillCbCell((cells + i)!!.pointed, screenCells[i])
                    }
                }
                result
            }
            table.sb_clear = staticCFunction { user ->
                callbacksOf(user).clearScrollback()
            }
            table.keyboard_output = staticCFunction { user, data, len ->
                val bytes = if (data != null && len > 0) {
                    data.reinterpret<ByteVar>().readBytes(len)
                } else {
                    ByteArray(0)
                }
                callbacksOf(user).onKeyboardInput(bytes)
            }
            table.osc = staticCFunction { user, command, payload, cursorRow, cursorCol ->
                callbacksOf(user).onOscSequence(
                    command,
                    payload?.toKString() ?: "",
                    cursorRow,
                    cursorCol,
                )
            }
            // 與 JNI 版相同：先以 24x80 建立，emulator init 再 resize。
            cb_term_create(table.ptr, stableRef.asCPointer(), 24, 80)
        }
        if (term == null) {
            stableRef.dispose()
            throw RuntimeException("Failed to initialize native terminal (cb_term_create)")
        }
    }

    override fun writeInput(data: ByteArray, offset: Int, length: Int): Int {
        val t = checkTerm()
        if (length <= 0) return 0
        return data.usePinned { pinned ->
            cb_term_write_input(t, pinned.addressOf(offset).reinterpret(), length)
        }
    }

    override fun resize(rows: Int, cols: Int): Int = cb_term_resize(checkTerm(), rows, cols)

    override fun getCell(row: Int, col: Int, run: CellRun): Int = memScoped {
        val cell = alloc<CbTermCell>()
        val width = cb_term_get_cell(checkTerm(), row, col, cell.ptr)
        run.fgRed = cell.fg_red
        run.fgGreen = cell.fg_green
        run.fgBlue = cell.fg_blue
        run.bgRed = cell.bg_red
        run.bgGreen = cell.bg_green
        run.bgBlue = cell.bg_blue
        run.bold = cell.bold != 0
        run.underline = cell.underline
        run.italic = cell.italic != 0
        run.blink = cell.blink != 0
        run.reverse = cell.reverse != 0
        run.strike = cell.strike != 0
        run.conceal = cell.conceal != 0
        run.font = cell.font
        run.dwl = cell.dwl != 0
        run.dhl = cell.dhl
        val count = cell.char_count.coerceIn(0, run.chars.size)
        for (i in 0 until count) {
            run.chars[i] = cell.chars[i].toInt().toChar()
        }
        run.runLength = count
        width
    }

    override fun getModes(): Int = cb_term_get_modes(checkTerm())

    override fun setPaletteColors(colors: IntArray, count: Int): Int {
        val t = checkTerm()
        val uintColors = UIntArray(count) { colors[it].toUInt() }
        return uintColors.usePinned { pinned ->
            cb_term_set_palette_colors(t, pinned.addressOf(0), count)
        }
    }

    override fun setDefaultColors(foreground: Int, background: Int): Int =
        cb_term_set_default_colors(checkTerm(), foreground.toUInt(), background.toUInt())

    override fun setBoldHighbright(enabled: Boolean): Int =
        cb_term_set_bold_highbright(checkTerm(), if (enabled) 1 else 0)

    override fun close() {
        term?.let { cb_term_destroy(it) }
        term = null
        stableRef.dispose()
    }

    private fun checkTerm(): COpaquePointer =
        term ?: throw IllegalStateException("Terminal has been closed")
}

internal actual fun createLibvtermNative(callbacks: TerminalCallbacks): LibvtermNative =
    CinteropLibvtermNative(callbacks)

// staticCFunction lambda 不得 capture，故 helper 皆 top-level。

private fun callbacksOf(user: COpaquePointer?): TerminalCallbacks =
    user!!.asStableRef<TerminalCallbacks>().get()

private fun screenCellOf(cell: CbTermCell): ScreenCell {
    val count = cell.char_count.coerceIn(0, 64)
    val primary = if (count > 0) cell.chars[0].toInt().toChar() else ' '
    val combining = (1 until count).map { cell.chars[it].toInt().toChar() }
    return ScreenCell(
        char = primary,
        combiningChars = combining,
        fgRed = cell.fg_red,
        fgGreen = cell.fg_green,
        fgBlue = cell.fg_blue,
        bgRed = cell.bg_red,
        bgGreen = cell.bg_green,
        bgBlue = cell.bg_blue,
        bold = cell.bold != 0,
        italic = cell.italic != 0,
        underline = cell.underline,
        reverse = cell.reverse != 0,
        strike = cell.strike != 0,
        width = cell.width.coerceIn(1, 2),
    )
}

private fun fillCbCell(out: CbTermCell, cell: ScreenCell) {
    out.fg_red = cell.fgRed
    out.fg_green = cell.fgGreen
    out.fg_blue = cell.fgBlue
    out.bg_red = cell.bgRed
    out.bg_green = cell.bgGreen
    out.bg_blue = cell.bgBlue
    out.bold = if (cell.bold) 1 else 0
    out.underline = cell.underline
    out.italic = if (cell.italic) 1 else 0
    out.blink = 0
    out.reverse = if (cell.reverse) 1 else 0
    out.strike = if (cell.strike) 1 else 0
    out.conceal = 0
    out.font = 0
    out.dwl = 0
    out.dhl = 0
    out.width = cell.width
    val units = mutableListOf<Char>()
    units += cell.char
    units += cell.combiningChars
    val count = units.size.coerceAtMost(64)
    for (i in 0 until count) {
        out.chars[i] = units[i].code.toUShort()
    }
    out.char_count = count
}
