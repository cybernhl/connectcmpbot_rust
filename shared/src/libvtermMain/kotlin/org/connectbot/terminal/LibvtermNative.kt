package org.connectbot.terminal

/**
 * libvterm native 橋接（libvtermMain：JVM/Desktop + iOS 共用邏輯，
 * Android 用真 termlib AAR 不進此 source set）。
 *
 * - JVM actual：JNI（TerminalNative，cpp/Terminal.cpp + vendored libvterm）。
 * - iOS actual：Kotlin/Native cinterop 接 libvterm staticlib C ABI
 *   （iosMain/cpp/cb_term.h，邏輯對齊 Terminal.cpp）。
 *
 * callback 在 native 呼叫期間同步觸發（writeInput/resize 內），
 * 實作不得在 callback 內重入本介面方法（見 TerminalCallbacks 說明）。
 */
internal interface LibvtermNative {
    fun writeInput(data: ByteArray, offset: Int, length: Int): Int
    fun resize(rows: Int, cols: Int): Int

    /** 單格讀取，填入 [run]（runLength = UTF-16 字元數），回傳 cell 寬度（0/1/2）。 */
    fun getCell(row: Int, col: Int, run: CellRun): Int

    /** Mode bitmask：1 DECCKM、2 bracketed paste、4 alt screen、8 application keypad。 */
    fun getModes(): Int

    fun setPaletteColors(colors: IntArray, count: Int): Int
    fun setDefaultColors(foreground: Int, background: Int): Int
    fun setBoldHighbright(enabled: Boolean): Int
    fun close()
}

internal expect fun createLibvtermNative(callbacks: TerminalCallbacks): LibvtermNative
