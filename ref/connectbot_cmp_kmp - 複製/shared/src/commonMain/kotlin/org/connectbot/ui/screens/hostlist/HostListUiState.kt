package org.connectbot.ui.screens.hostlist

import org.connectbot.data.entity.Host

enum class ConnectionState {
    UNKNOWN,
    CONNECTED,
    DISCONNECTED,
}

data class HostListUiState(
    val hosts: List<Host> = emptyList(),
    val connectionStates: Map<Long, ConnectionState> = emptyMap(),
    val isLoading: Boolean = false,
    val error: String? = null,
    val sortedByColor: Boolean = false,
)
