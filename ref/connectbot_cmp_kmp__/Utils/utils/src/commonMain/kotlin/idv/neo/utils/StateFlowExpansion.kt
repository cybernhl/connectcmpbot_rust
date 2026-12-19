package idv.neo.utils

import kotlinx.coroutines.flow.MutableStateFlow

public fun <T> MutableStateFlow<T>.setState(reducer: T.() -> T) {
    this.value = this.value.reducer()
}