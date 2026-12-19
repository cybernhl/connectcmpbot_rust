package idv.neo.utils

import kotlinx.coroutines.CoroutineDispatcher

public interface DispatcherProvider {
    // val main: CoroutineDispatcher
    val ui: CoroutineDispatcher
    val default: CoroutineDispatcher
    val io: CoroutineDispatcher
    val unconfined: CoroutineDispatcher
}