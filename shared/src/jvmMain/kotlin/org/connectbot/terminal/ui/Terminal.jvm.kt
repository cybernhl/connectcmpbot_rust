package org.connectbot.terminal.ui

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent

/**
 * JVM/Desktop 平台差異只剩鎖：emulator/渲染已移 commonMain
 * （純 Kotlin，三平台共用，見 Terminal.kt 檔頭）。
 */
internal actual class TermLock {
    private val lock = Any()

    actual fun <T> withLock(block: () -> T): T = synchronized(lock, block)
}


@OptIn(ExperimentalComposeUiApi::class)
internal actual fun Modifier.terminalScrollWheel(
    onScroll: (Float) -> Unit,
): Modifier = onPointerEvent(PointerEventType.Scroll) { event ->
    val deltaY = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
    if (deltaY != 0f) onScroll(deltaY)
}
