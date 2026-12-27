package org.connectbot.terminal.ui

import androidx.compose.ui.Modifier

/**
 * Android 平台差異只剩鎖：emulator/渲染已移 commonMain
 * （純 Kotlin，不再接真 termlib AAR，見 Terminal.kt 檔頭）。
 */
internal actual class TermLock {
    private val lock = Any()

    actual fun <T> withLock(block: () -> T): T = synchronized(lock, block)
}


/** Android 無 onPointerEvent API，滾輪捲動未接（見 KotlinTerminal 檔尾說明）。 */
internal actual fun Modifier.terminalScrollWheel(
    onScroll: (Float) -> Unit,
): Modifier = this
