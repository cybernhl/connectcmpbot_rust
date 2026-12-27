package org.connectbot.terminal.ui

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent

import platform.Foundation.NSLock

/**
 * iOS 平台差異只剩鎖：emulator/渲染已移 commonMain
 * （純 Kotlin，不再接 libvterm cinterop staticlib，見 Terminal.kt 檔頭）。
 */
internal actual class TermLock {
    private val lock = NSLock()

    actual fun <T> withLock(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }
}


@OptIn(ExperimentalComposeUiApi::class)
internal actual fun Modifier.terminalScrollWheel(
    onScroll: (Float) -> Unit,
): Modifier = onPointerEvent(PointerEventType.Scroll) { event ->
    val deltaY = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
    if (deltaY != 0f) onScroll(deltaY)
}
