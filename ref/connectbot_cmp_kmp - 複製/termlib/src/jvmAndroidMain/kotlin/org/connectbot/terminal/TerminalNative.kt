/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

import java.io.File
import java.nio.ByteBuffer

internal actual class TerminalNative actual constructor(callbacks: TerminalCallbacks) {
    private var nativePtr: Long = 0

    init {
        nativePtr = nativeInit(callbacks)
        if (nativePtr == 0L) {
            throw RuntimeException("Failed to initialize native terminal")
        }
    }

    actual fun writeInput(buffer: ByteBuffer, length: Int): Int {
        checkNotClosed()
        return nativeWriteInputBuffer(nativePtr, buffer, length)
    }

    actual fun writeInput(data: ByteArray, offset: Int, length: Int): Int {
        checkNotClosed()
        return nativeWriteInputArray(nativePtr, data, offset, length)
    }

    actual fun resize(rows: Int, cols: Int): Int {
        checkNotClosed()
        return nativeResize(nativePtr, rows, cols)
    }

    actual fun dispatchKey(modifiers: Int, key: Int): Boolean {
        checkNotClosed()
        return nativeDispatchKey(nativePtr, modifiers, key)
    }

    actual fun dispatchCharacter(modifiers: Int, character: Int): Boolean {
        checkNotClosed()
        return nativeDispatchCharacter(nativePtr, modifiers, character)
    }

    actual fun getCellRun(row: Int, col: Int, run: CellRun): Int {
        checkNotClosed()
        return nativeGetCellRun(nativePtr, row, col, run)
    }

    actual fun setPaletteColors(colors: IntArray, count: Int): Int {
        checkNotClosed()
        return nativeSetPaletteColors(nativePtr, colors, count)
    }

    actual fun setDefaultColors(foreground: Int, background: Int): Int {
        checkNotClosed()
        return nativeSetDefaultColors(nativePtr, foreground, background)
    }

    actual fun getLineContinuation(row: Int): Boolean {
        checkNotClosed()
        return nativeGetLineContinuation(nativePtr, row)
    }

    actual fun setBoldHighbright(enabled: Boolean): Int {
        checkNotClosed()
        return nativeSetBoldHighbright(nativePtr, enabled)
    }

    actual fun close() {
        if (nativePtr != 0L) {
            nativeDestroy(nativePtr)
            nativePtr = 0
        }
    }

    private fun checkNotClosed() {
        if (nativePtr == 0L) {
            throw IllegalStateException("Terminal has been closed")
        }
    }

    // Native method declarations
    private external fun nativeInit(callbacks: TerminalCallbacks): Long
    private external fun nativeDestroy(ptr: Long): Int
    private external fun nativeWriteInputBuffer(ptr: Long, buffer: ByteBuffer, length: Int): Int
    private external fun nativeWriteInputArray(ptr: Long, data: ByteArray, offset: Int, length: Int): Int
    private external fun nativeResize(ptr: Long, rows: Int, cols: Int): Int
    private external fun nativeDispatchKey(ptr: Long, modifiers: Int, key: Int): Boolean
    private external fun nativeDispatchCharacter(ptr: Long, modifiers: Int, character: Int): Boolean
    private external fun nativeGetCellRun(ptr: Long, row: Int, col: Int, run: CellRun): Int
    private external fun nativeSetPaletteColors(ptr: Long, colors: IntArray, count: Int): Int
    private external fun nativeSetDefaultColors(ptr: Long, fgColor: Int, bgColor: Int): Int
    private external fun nativeGetLineContinuation(ptr: Long, row: Int): Boolean
    private external fun nativeSetBoldHighbright(ptr: Long, enabled: Boolean): Int

    companion object {
        private const val LIBRARY_NAME = "jni_cb_term"

        init {
            loadNativeLibrary()
        }

        private fun loadNativeLibrary() {
            try {
                System.loadLibrary(LIBRARY_NAME)
            } catch (e: UnsatisfiedLinkError) {
                if (e.message.orEmpty().contains("already loaded in another classloader")) {
                    return
                }

                try {
                    loadFromResources()
                } catch (e2: Exception) {
                    try {
                        loadCopiedNativeLibrary(e)
                    } catch (e3: Exception) {
                        throw e
                    }
                }
            }
        }

        private fun loadFromResources() {
            val mappedName = System.mapLibraryName(LIBRARY_NAME)
            val resourcePath = "/$mappedName"
            val inputStream = TerminalNative::class.java.getResourceAsStream(resourcePath)
                ?: throw RuntimeException("Resource not found: $resourcePath")

            val target = File.createTempFile("${LIBRARY_NAME}-", "-$mappedName")
            target.deleteOnExit()
            inputStream.use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            System.load(target.absolutePath)
        }

        private fun loadCopiedNativeLibrary(cause: UnsatisfiedLinkError) {
            val mappedName = System.mapLibraryName(LIBRARY_NAME)
            val source = System.getProperty("java.library.path")
                .orEmpty()
                .split(File.pathSeparator)
                .asSequence()
                .filter { it.isNotBlank() }
                .map { File(it, mappedName) }
                .firstOrNull { it.isFile }
                ?: throw cause

            val target = File.createTempFile("${LIBRARY_NAME}-", "-$mappedName")
            target.deleteOnExit()
            source.copyTo(target, overwrite = true)
            System.load(target.absolutePath)
        }
    }
}
