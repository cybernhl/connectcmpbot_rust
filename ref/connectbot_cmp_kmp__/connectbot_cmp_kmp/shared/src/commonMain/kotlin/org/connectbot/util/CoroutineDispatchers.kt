package org.connectbot.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

data class CoroutineDispatchers(
    val main: CoroutineDispatcher = Dispatchers.Main,
    val io: CoroutineDispatcher = Dispatchers.Default, // KMP Dispatchers.IO is usually Default or a limited pool
    val default: CoroutineDispatcher = Dispatchers.Default,
)
