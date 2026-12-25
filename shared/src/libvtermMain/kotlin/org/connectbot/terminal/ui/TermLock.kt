package org.connectbot.terminal.ui

/**
 * Emulator 狀態鎖：writeInput（transport thread）與 resize/snapshot
 * （UI thread）互斥。JVM actual 用 synchronized，iOS actual 用 NSLock。
 * 非遞迴：native callback 期間不得重入（事件先排隊，見 emulator 檔頭）。
 */
internal expect class TermLock() {
    fun <T> withLock(block: () -> T): T
}
