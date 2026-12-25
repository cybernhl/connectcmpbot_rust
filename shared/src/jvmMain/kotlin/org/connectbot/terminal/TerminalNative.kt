/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.connectbot.terminal

import java.io.File
import java.nio.ByteBuffer

/**
 * Desktop (JVM) libvterm JNI 入口（0.0.S 路線調整：主線改回
 * russh + termlib/libvterm JNI，純 Kotlin VT emulator 保留在
 * `kotlin-terminal` branch）。
 *
 * 形狀來自 ref 的 KMP termlib 移植（jvmAndroidMain TerminalNative，
 * 使用者舊 Windows MinGW 版可動的那條路線），差異：
 * - 只放 jvmMain（Android 用真 termlib 0.4.0 AAR，package 同為
 *   org.connectbot.terminal，兩邊 variant 不共存故不衝突）。
 * - loader 改 arch 目錄：jar 內 `/native/<os>-<arch>/` 五 target
 *   （linux/windows/macos × x86_64/aarch64，windows 只有 x86_64），
 *   比照 russh-ffi loader；ref 原版是扁平 resource，五份進同一 jar
 *   會互相覆蓋。
 * - 新增 nativeGetCell（單格 snapshot）與 nativeGetModes
 *   （DECCKM/bracketed paste/alt screen bitmask）。
 *
 * Native 原始碼在 shared/src/jvmMain/cpp（Terminal.cpp JNI wrapper +
 * vendored libvterm MIT），建置見 shared/build.gradle.kts 的
 * buildCbTermNativeJvm task。
 */
internal class TerminalNative(callbacks: TerminalCallbacks) {
    private var nativePtr: Long = 0

    init {
        ensureLoaded()
        nativePtr = nativeInit(callbacks)
        if (nativePtr == 0L) {
            throw RuntimeException("Failed to initialize native terminal")
        }
    }

    fun writeInput(buffer: ByteBuffer, length: Int): Int {
        checkNotClosed()
        return nativeWriteInputBuffer(nativePtr, buffer, length)
    }

    fun writeInput(data: ByteArray, offset: Int, length: Int): Int {
        checkNotClosed()
        return nativeWriteInputArray(nativePtr, data, offset, length)
    }

    fun resize(rows: Int, cols: Int): Int {
        checkNotClosed()
        return nativeResize(nativePtr, rows, cols)
    }

    fun dispatchKey(modifiers: Int, key: Int): Boolean {
        checkNotClosed()
        return nativeDispatchKey(nativePtr, modifiers, key)
    }

    fun dispatchCharacter(modifiers: Int, character: Int): Boolean {
        checkNotClosed()
        return nativeDispatchCharacter(nativePtr, modifiers, character)
    }

    fun getCellRun(row: Int, col: Int, run: CellRun): Int {
        checkNotClosed()
        return nativeGetCellRun(nativePtr, row, col, run)
    }

    /** 單格讀取，填入 [run]（runLength = UTF-16 字元數），回傳 cell 寬度（0/1/2）。 */
    fun getCell(row: Int, col: Int, run: CellRun): Int {
        checkNotClosed()
        return nativeGetCell(nativePtr, row, col, run)
    }

    /** Mode bitmask：1 DECCKM、2 bracketed paste、4 alt screen、8 application keypad。 */
    fun getModes(): Int {
        checkNotClosed()
        return nativeGetModes(nativePtr)
    }

    fun setPaletteColors(colors: IntArray, count: Int): Int {
        checkNotClosed()
        return nativeSetPaletteColors(nativePtr, colors, count)
    }

    fun setDefaultColors(foreground: Int, background: Int): Int {
        checkNotClosed()
        return nativeSetDefaultColors(nativePtr, foreground, background)
    }

    fun getLineContinuation(row: Int): Boolean {
        checkNotClosed()
        return nativeGetLineContinuation(nativePtr, row)
    }

    fun setBoldHighbright(enabled: Boolean): Int {
        checkNotClosed()
        return nativeSetBoldHighbright(nativePtr, enabled)
    }

    fun close() {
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

    // Native method declarations（對應 cpp/Terminal.cpp 的 JNIEXPORT）
    private external fun nativeInit(callbacks: TerminalCallbacks): Long
    private external fun nativeDestroy(ptr: Long): Int
    private external fun nativeWriteInputBuffer(ptr: Long, buffer: ByteBuffer, length: Int): Int
    private external fun nativeWriteInputArray(ptr: Long, data: ByteArray, offset: Int, length: Int): Int
    private external fun nativeResize(ptr: Long, rows: Int, cols: Int): Int
    private external fun nativeDispatchKey(ptr: Long, modifiers: Int, key: Int): Boolean
    private external fun nativeDispatchCharacter(ptr: Long, modifiers: Int, character: Int): Boolean
    private external fun nativeGetCellRun(ptr: Long, row: Int, col: Int, run: CellRun): Int
    private external fun nativeGetCell(ptr: Long, row: Int, col: Int, run: CellRun): Int
    private external fun nativeGetModes(ptr: Long): Int
    private external fun nativeSetPaletteColors(ptr: Long, colors: IntArray, count: Int): Int
    private external fun nativeSetDefaultColors(ptr: Long, fgColor: Int, bgColor: Int): Int
    private external fun nativeGetLineContinuation(ptr: Long, row: Int): Boolean
    private external fun nativeSetBoldHighbright(ptr: Long, enabled: Boolean): Int

    companion object {
        private const val LIBRARY_NAME = "jni_cb_term"

        @Volatile
        private var loaded = false

        @Synchronized
        private fun ensureLoaded() {
            if (loaded) return
            try {
                // 已安裝到 java.library.path 時（本機開發）。
                System.loadLibrary(LIBRARY_NAME)
            } catch (e: UnsatisfiedLinkError) {
                if (e.message.orEmpty().contains("already loaded in another classloader")) {
                    loaded = true
                    return
                }
                // JVM jar 內嵌資源：/native/<os>-<arch>/libjni_cb_term.so 等。
                val resource = nativeResourcePath()
                    ?: throw IllegalStateException(
                        "cb_term native library not available for " +
                            "${System.getProperty("os.name")}/${System.getProperty("os.arch")}",
                        e,
                    )
                val stream = TerminalNative::class.java.getResourceAsStream(resource)
                    ?: throw IllegalStateException(
                        "cb_term native library resource missing: $resource " +
                            "(built without cbTerm native?)",
                        e,
                    )
                val suffix = "." + resource.substringAfterLast('.')
                val tmp = File.createTempFile("lib$LIBRARY_NAME", suffix)
                tmp.deleteOnExit()
                stream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                System.load(tmp.absolutePath)
            }
            loaded = true
        }

        private fun nativeResourcePath(): String? {
            val os = System.getProperty("os.name")?.lowercase() ?: return null
            val arch = when (System.getProperty("os.arch")?.lowercase()) {
                "amd64", "x86_64" -> "x86_64"
                "aarch64", "arm64" -> "aarch64"
                else -> return null
            }
            return when {
                os.contains("linux") -> "/native/linux-$arch/libjni_cb_term.so"
                os.contains("mac") -> "/native/macos-$arch/libjni_cb_term.dylib"
                os.contains("windows") -> "/native/windows-$arch/jni_cb_term.dll"
                else -> null
            }
        }
    }
}

/** JNI 版 [LibvtermNative]（Desktop）。 */
internal class JniLibvtermNative(callbacks: TerminalCallbacks) : LibvtermNative {
    private val native = TerminalNative(callbacks)

    override fun writeInput(data: ByteArray, offset: Int, length: Int): Int =
        native.writeInput(data, offset, length)

    override fun resize(rows: Int, cols: Int): Int = native.resize(rows, cols)

    override fun getCell(row: Int, col: Int, run: CellRun): Int =
        native.getCell(row, col, run)

    override fun getModes(): Int = native.getModes()

    override fun setPaletteColors(colors: IntArray, count: Int): Int =
        native.setPaletteColors(colors, count)

    override fun setDefaultColors(foreground: Int, background: Int): Int =
        native.setDefaultColors(foreground, background)

    override fun setBoldHighbright(enabled: Boolean): Int =
        native.setBoldHighbright(enabled)

    override fun close() = native.close()
}

internal actual fun createLibvtermNative(callbacks: TerminalCallbacks): LibvtermNative =
    JniLibvtermNative(callbacks)
