package idv.neo.utils

import kotlinx.coroutines.CoroutineScope

public interface CoroutineScopeProvider {
    val ui: CoroutineScope
    val default: CoroutineScope
    val io: CoroutineScope
    val unconfined: CoroutineScope
}