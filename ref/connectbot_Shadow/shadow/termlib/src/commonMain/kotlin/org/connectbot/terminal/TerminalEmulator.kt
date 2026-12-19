/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 */

package org.connectbot.terminal

import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer

/**
 * Terminal emulator interface.
 */
interface TerminalEmulator {
    fun writeInput(data: ByteArray, offset: Int = 0, length: Int = data.size)
    fun writeInput(buffer: ByteBuffer, length: Int)
    fun resize(newRows: Int, newCols: Int)
    fun dispatchKey(modifiers: Int, key: Int)
    fun dispatchCharacter(modifiers: Int, character: Char)
    fun clearScreen()
    fun setAnsiPalette(ansiColors: IntArray): Int
    fun setDefaultColors(foreground: Int, background: Int): Int
    fun applyColorScheme(
        ansiColors: IntArray,
        defaultForeground: Int,
        defaultBackground: Int
    )
    val dimensions: TerminalDimensions
    val snapshot: StateFlow<TerminalSnapshot>
}

/**
 * Represents the size of the terminal in characters.
 */
data class TerminalDimensions(
    val rows: Int,
    val columns: Int
)

expect class TerminalEmulatorFactory {
    companion object {
        fun create(
            initialRows: Int = 24,
            initialCols: Int = 80,
            defaultForeground: Color = Color.White,
            defaultBackground: Color = Color.Black,
            onKeyboardInput: (ByteArray) -> Unit = {},
            onBell: (() -> Unit)? = null,
            onResize: ((TerminalDimensions) -> Unit)? = null,
            onClipboardCopy: ((String) -> Unit)? = null
        ): TerminalEmulator
    }
}
