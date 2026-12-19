package org.connectbot.ui.screens.hostlist

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import org.connectbot.data.entity.Host
import org.connectbot.data.repository.HostRepository

class HostListViewModel(
    private val repository: HostRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(HostListUiState(isLoading = true))
    val uiState: StateFlow<HostListUiState> = _uiState.asStateFlow()

    init {
        observeHosts()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeHosts() {
        viewModelScope.launch {
            _uiState
                .map { it.sortedByColor }
                .distinctUntilChanged()
                .flatMapLatest { sortedByColor ->
                    if (sortedByColor) {
                        repository.getHostsSortedByColor()
                    } else {
                        repository.getHostsSortedByName()
                    }
                }
                .collect { hosts ->
                    _uiState.update {
                        it.copy(hosts = hosts, isLoading = false, error = null)
                    }
                }
        }
    }

    fun toggleSortOrder() {
        _uiState.update { it.copy(sortedByColor = !it.sortedByColor) }
    }

    fun deleteHost(host: Host) {
        viewModelScope.launch {
            repository.deleteHost(host)
        }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }
}
