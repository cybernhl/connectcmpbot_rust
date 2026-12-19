package org.connectbot.ui

sealed class AppUiState {
    object Loading : AppUiState()
    object Ready : AppUiState()
}
