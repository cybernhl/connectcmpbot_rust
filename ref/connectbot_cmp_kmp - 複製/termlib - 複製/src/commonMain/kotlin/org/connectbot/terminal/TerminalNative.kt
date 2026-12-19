/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

import java.nio.ByteBuffer

/**
 * Platform-independent interface for the native terminal emulator.
 */
internal expect class TerminalNative(callbacks: TerminalCallbacks) {
    fun writeInput(buffer: ByteBuffer, length: Int): Int
    fun writeInput(data: ByteArray, offset: Int, length: Int): Int
    fun resize(rows: Int, cols: Int): Int
    fun dispatchKey(modifiers: Int, key: Int): Boolean
    fun dispatchCharacter(modifiers: Int, character: Int): Boolean
    fun getCellRun(row: Int, col: Int, run: CellRun): Int
    fun setPaletteColors(colors: IntArray, count: Int): Int
    fun setDefaultColors(foreground: Int, background: Int): Int
    fun getLineContinuation(row: Int): Boolean
    fun setBoldHighbright(enabled: Boolean): Int
    fun close()
}
