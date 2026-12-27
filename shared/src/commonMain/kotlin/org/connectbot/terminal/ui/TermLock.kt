package org.connectbot.terminal.ui

/**
 * Emulator 狀態鎖：writeInput（transport thread）與 resize/snapshot
 * （UI thread）互斥。JVM/Android actual 用 synchronized，iOS actual
 * 用 NSLock。非遞迴：事件（bell/progress/鍵盤回應）先排隊，
 * 鎖外才 flush，避免 callback 內重入。
 */
internal expect class TermLock() {
    fun <T> withLock(block: () -> T): T
}
