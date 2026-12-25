package org.connectbot.ui.screens.console

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import org.connectbot.terminal.ui.ProgressState

data class ConsoleUiState(
    val bridges: List<TerminalBridge> = emptyList(),
    val currentBridgeIndex: Int = 0,
    val isLoading: Boolean = true,
    val error: String? = null,
    val revision: Int = 0,
    val progressState: ProgressState? = null,
    val progressValue: Int = 0,
)

class ConsoleViewModel(
    private val hostId: Long,
) : ViewModel() {
    private var terminalManager: TerminalManager? = null

    private val _uiState = MutableStateFlow(ConsoleUiState())
    val uiState: StateFlow<ConsoleUiState> = _uiState.asStateFlow()

    private val _networkStatusMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val networkStatusMessages: SharedFlow<String> = _networkStatusMessages.asSharedFlow()

    fun setTerminalManager(manager: TerminalManager) {
        if (terminalManager != manager) {
            terminalManager = manager
            viewModelScope.launch {
                manager.bridgesFlow.collect { bridges ->
                    updateBridges(bridges)
                    subscribeToActiveBridgeBells(bridges)
                    subscribeToActiveBridgeProgress(bridges)
                    subscribeToNetworkStatusMessages(bridges)
                }
            }

            viewModelScope.launch {
                manager.hostStatusChangedFlow.collect {
                    _uiState.update { it.copy(revision = it.revision + 1) }
                }
            }

            if (hostId != -1L) {
                viewModelScope.launch {
                    ensureBridgeExists()
                }
            }
        }
    }

    private fun subscribeToActiveBridgeBells(bridges: List<TerminalBridge>) {
        viewModelScope.launch {
            bridges.forEach { bridge ->
                launch {
                    bridge.bellEvents.collect {
                        val currentIndex = _uiState.value.currentBridgeIndex
                        val currentBridge = _uiState.value.bridges.getOrNull(currentIndex)

                        if (currentBridge == bridge) {
                            terminalManager?.playBeep()
                        } else {
                            currentBridge?.host?.let {
                                terminalManager?.sendActivityNotification(it)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun subscribeToActiveBridgeProgress(bridges: List<TerminalBridge>) {
        viewModelScope.launch {
            bridges.forEach { bridge ->
                launch {
                    bridge.progressState.collect { progressInfo ->
                        val currentIndex = _uiState.value.currentBridgeIndex
                        val currentBridge = _uiState.value.bridges.getOrNull(currentIndex)

                        if (currentBridge == bridge) {
                            _uiState.update {
                                if (progressInfo == null || progressInfo.state == ProgressState.HIDDEN) {
                                    it.copy(progressState = null, progressValue = 0)
                                } else {
                                    it.copy(
                                        progressState = progressInfo.state,
                                        progressValue = progressInfo.progress,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun subscribeToNetworkStatusMessages(bridges: List<TerminalBridge>) {
        viewModelScope.launch {
            bridges.forEach { bridge ->
                launch {
                    bridge.networkStatusMessages.collect { message ->
                        val currentBridge = _uiState.value.bridges.getOrNull(_uiState.value.currentBridgeIndex)
                        if (currentBridge == bridge) {
                            _networkStatusMessages.emit(message)
                        }
                    }
                }
            }
        }
    }

    private suspend fun ensureBridgeExists() {
        try {
            val allBridges = terminalManager?.bridgesFlow?.value ?: emptyList()
            val existingBridge = allBridges.find { it.host.id == hostId }

            if (existingBridge == null) {
                if (hostId >= 0L) {
                    // suspend：等 bridge 真的建好加入清單才回傳，
                    // null 只表示 host 不存在，不再競態誤判失敗。
                    val bridge = terminalManager?.openConnectionForHostId(hostId)
                    if (bridge == null) {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                error = "Host not found: $hostId",
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(isLoading = false, error = null)
                        }
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = "Temporary connection not found",
                        )
                    }
                }
            }
        } catch (e: Exception) {
            _uiState.update {
                it.copy(
                    isLoading = false,
                    error = e.message ?: "Failed to create connection",
                )
            }
        }
    }

    private fun updateBridges(allBridges: List<TerminalBridge>) {
        val filteredBridges = if (hostId != -1L) {
            allBridges.filter { it.host.id == hostId }
        } else {
            allBridges
        }

        _uiState.update {
            val newBridges = filteredBridges.ifEmpty { allBridges }
            val newIndex = if (it.currentBridgeIndex >= newBridges.size) {
                (newBridges.size - 1).coerceAtLeast(0)
            } else {
                it.currentBridgeIndex
            }

            val shouldStopLoading = if (hostId != -1L) {
                filteredBridges.isNotEmpty()
            } else {
                true
            }

            it.copy(
                bridges = newBridges,
                currentBridgeIndex = newIndex,
                isLoading = if (shouldStopLoading) false else it.isLoading,
                error = null,
            )
        }
    }

    fun selectBridge(index: Int) {
        if (index in _uiState.value.bridges.indices) {
            _uiState.update { it.copy(currentBridgeIndex = index) }
        }
    }

    fun refreshMenuState() {
        _uiState.update { it.copy(revision = it.revision + 1) }
    }

    fun reconnect(bridge: TerminalBridge) {
        terminalManager?.requestReconnect(bridge)
        _uiState.update { it.copy(revision = it.revision + 1) }
    }
}
