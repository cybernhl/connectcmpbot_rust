package org.connectbot.util

import kotlinx.coroutines.CoroutineDispatcher

/**
 * IO 型 dispatcher：Android/JVM 為 Dispatchers.IO；iOS 無 IO
 * （Kotlin/Native 上為 internal），用 Dispatchers.Default。
 * commonMain 不可直接引用 Dispatchers.IO（iOS 編譯失敗，0.0.V 實測）。
 */
expect val platformIoDispatcher: CoroutineDispatcher
