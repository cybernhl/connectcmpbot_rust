package org.connectbot.ui.screens.hosteditor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import org.connectbot.data.entity.Host
import org.connectbot.data.repository.HostRepository
import org.connectbot.data.repository.ProfileRepository
import org.connectbot.data.repository.PubkeyRepository
import org.connectbot.transport.Transport
import org.connectbot.util.SecurePasswordStorage

class HostEditorViewModel(
    private val hostId: Long,
    private val repository: HostRepository,
    private val pubkeyRepository: PubkeyRepository,
    private val profileRepository: ProfileRepository,
    private val securePasswordStorage: SecurePasswordStorage? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(HostEditorUiState(hostId = hostId))
    val uiState: StateFlow<HostEditorUiState> = _uiState.asStateFlow()

    init {
        observePubkeys()
        observeJumpHosts()
        observeProfiles()
        if (hostId != -1L) {
            loadHost()
        }
    }

    private fun observePubkeys() {
        viewModelScope.launch {
            pubkeyRepository.observeAll()
                .catch { _uiState.update { it.copy(availablePubkeys = emptyList()) } }
                .collect { pubkeys ->
                    _uiState.update { it.copy(availablePubkeys = pubkeys) }
                }
        }
    }

    private fun observeJumpHosts() {
        viewModelScope.launch {
            repository.observeSshHosts()
                .catch { _uiState.update { it.copy(availableJumpHosts = emptyList()) } }
                .collect { sshHosts ->
                    val filteredHosts = sshHosts.filter { it.id != hostId }
                    _uiState.update { it.copy(availableJumpHosts = filteredHosts) }
                }
        }
    }

    private fun observeProfiles() {
        viewModelScope.launch {
            profileRepository.observeAll()
                .catch { _uiState.update { it.copy(availableProfiles = emptyList()) } }
                .collect { profiles ->
                    _uiState.update { it.copy(availableProfiles = profiles) }
                }
        }
    }

    private fun getDefaultPort(protocol: String): String = (Transport.fromProtocol(protocol)?.defaultPort ?: 0).toString()

    private fun getHostRepresentation(username: String, hostname: String, port: String, protocol: String): String {
        if (protocol == "local") return ""
        val defaultPort = getDefaultPort(protocol)
        return buildString {
            if (username.isNotEmpty() && protocol == "ssh") {
                append(username)
                append('@')
            }
            append(hostname)
            if (port.isNotEmpty() && port != defaultPort) {
                append(':')
                append(port)
            }
        }
    }

    private fun updateNicknameIfMatching(
        oldState: HostEditorUiState,
        newState: HostEditorUiState,
    ): HostEditorUiState {
        if (newState.protocol == "local") return newState
        val newRep = getHostRepresentation(newState.username, newState.hostname, newState.port, newState.protocol)
        return if (oldState.isNicknameMatching) {
            newState.copy(nickname = newRep, quickConnect = newRep)
        } else {
            newState.copy(quickConnect = newRep)
        }
    }

    private fun loadHost() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            try {
                val host = repository.getHostById(hostId)
                if (host != null) {
                    val hasPassword = securePasswordStorage?.hasPassword(hostId) ?: false
                    val tempState = HostEditorUiState(
                        nickname = host.nickname,
                        protocol = host.protocol,
                        username = host.username,
                        hostname = host.hostname,
                        port = host.port.toString(),
                    )
                    val quickConnect = if (tempState.isNicknameMatching) {
                        host.nickname
                    } else {
                        getHostRepresentation(
                            host.username,
                            host.hostname,
                            host.port.toString(),
                            host.protocol,
                        )
                    }
                    _uiState.update {
                        it.copy(
                            nickname = host.nickname,
                            protocol = host.protocol,
                            username = host.username,
                            hostname = host.hostname,
                            port = host.port.toString(),
                            quickConnect = quickConnect,
                            color = host.color ?: "gray",
                            pubkeyId = host.pubkeyId,
                            profileId = host.profileId,
                            useAuthAgent = host.useAuthAgent ?: "no",
                            compression = host.compression,
                            wantSession = host.wantSession,
                            stayConnected = host.stayConnected,
                            quickDisconnect = host.quickDisconnect,
                            postLogin = host.postLogin ?: "",
                            jumpHostId = host.jumpHostId,
                            ipVersion = host.ipVersion,
                            hasExistingPassword = hasPassword,
                            isLoading = false,
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(isLoading = false, error = "Host not found")
                    }
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(isLoading = false, error = e.message ?: "Failed to load host")
                }
            }
        }
    }

    private fun parseQuickConnect(value: String): Triple<String, String, String>? {
        val regex = Regex("^(?:([^@]+)@)?((?:[0-9a-zA-Z._-]+)|(?:\\[[a-fA-F:0-9]+(?:%[-_.a-zA-Z0-9]+)?\\]))(?::(\\d+))?$")
        val match = regex.find(value) ?: return null
        val (username, hostname, port) = match.destructured
        val isValid = hostname.isNotBlank() && (
            (hostname.startsWith("[") && hostname.endsWith("]")) ||
                hostname.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }
            )
        return if (isValid) {
            Triple(username.ifBlank { "" }, hostname, port)
        } else {
            null
        }
    }

    fun updateNickname(value: String, isExpanded: Boolean = false) {
        _uiState.update { it.copy(nickname = value) }

        if (isExpanded) {
            return
        }

        if (_uiState.value.protocol == "local") {
            _uiState.update { it.copy(quickConnect = value) }
            return
        }

        val parsed = parseQuickConnect(value)
        if (parsed != null) {
            val (username, hostname, port) = parsed
            _uiState.update { state ->
                val parsedPort = port.ifBlank { getDefaultPort(state.protocol) }
                val newRep = getHostRepresentation(username, hostname, parsedPort, state.protocol)
                state.copy(
                    username = username,
                    hostname = hostname,
                    port = parsedPort,
                    quickConnect = newRep,
                )
            }
        }
    }

    fun updateProtocol(value: String) {
        _uiState.update { old ->
            val updated = old.copy(protocol = value)
            updateNicknameIfMatching(old, updated)
        }
    }

    fun updateUsername(value: String) {
        _uiState.update { old ->
            val updated = old.copy(username = value)
            updateNicknameIfMatching(old, updated)
        }
    }

    fun updateHostname(value: String) {
        _uiState.update { old ->
            val updated = old.copy(hostname = value)
            updateNicknameIfMatching(old, updated)
        }
    }

    fun updatePort(value: String) {
        // Only allow numeric input
        if (value.isEmpty() || value.all { it.isDigit() }) {
            _uiState.update { old ->
                val updated = old.copy(port = value)
                updateNicknameIfMatching(old, updated)
            }
        }
    }

    fun updateQuickConnect(value: String) {
        _uiState.update { it.copy(quickConnect = value, nickname = value) }

        if (_uiState.value.protocol == "local") return

        val parsed = parseQuickConnect(value)
        if (parsed != null) {
            val (username, hostname, port) = parsed
            _uiState.update { state ->
                state.copy(
                    username = username,
                    hostname = hostname,
                    port = port.ifBlank { getDefaultPort(state.protocol) },
                )
            }
        }
    }

    fun updateColor(value: String) {
        _uiState.update { it.copy(color = value) }
    }

    fun updatePubkeyId(value: Long) {
        _uiState.update { it.copy(pubkeyId = value) }
    }

    fun updateProfileId(value: Long?) {
        _uiState.update { it.copy(profileId = value) }
    }

    fun updateUseAuthAgent(value: String) {
        _uiState.update { it.copy(useAuthAgent = value) }
    }

    fun updateCompression(value: Boolean) {
        _uiState.update { it.copy(compression = value) }
    }

    fun updateWantSession(value: Boolean) {
        _uiState.update { it.copy(wantSession = value) }
    }

    fun updateStayConnected(value: Boolean) {
        _uiState.update { it.copy(stayConnected = value) }
    }

    fun updateQuickDisconnect(value: Boolean) {
        _uiState.update { it.copy(quickDisconnect = value) }
    }

    fun updatePostLogin(value: String) {
        _uiState.update { it.copy(postLogin = value) }
    }

    fun updateJumpHostId(value: Long?) {
        _uiState.update { it.copy(jumpHostId = value) }
    }

    fun updateIpVersion(value: String) {
        _uiState.update { it.copy(ipVersion = value) }
    }

    fun updatePassword(value: String) {
        _uiState.update { it.copy(password = value) }
    }

    fun clearSavedPassword() {
        _uiState.update { it.copy(password = "", hasExistingPassword = false) }
    }

    fun saveHost(useExpandedMode: Boolean) {
        viewModelScope.launch {
            try {
                val state = _uiState.value
                val existingHost = if (hostId != -1L) {
                    repository.getHostById(hostId)
                } else {
                    null
                }

                // In quick connect mode, use the quickConnect string as the nickname
                val nickname = if (!useExpandedMode && state.quickConnect.isNotBlank()) {
                    state.quickConnect
                } else {
                    state.nickname
                }

                // Only SSH hosts can have a jump host
                val jumpHostId = if (state.protocol == "ssh") state.jumpHostId else null

                val host = Host(
                    id = existingHost?.id ?: 0L,
                    nickname = nickname,
                    protocol = state.protocol,
                    username = state.username,
                    hostname = state.hostname,
                    port = state.port.toIntOrNull() ?: getDefaultPort(state.protocol).toIntOrNull() ?: 22,
                    color = state.color.takeIf { it != "gray" },
                    pubkeyId = state.pubkeyId,
                    profileId = state.profileId,
                    useAuthAgent = state.useAuthAgent.takeIf { it != "no" },
                    compression = state.compression,
                    wantSession = state.wantSession,
                    stayConnected = state.stayConnected,
                    quickDisconnect = state.quickDisconnect,
                    postLogin = state.postLogin.ifBlank { null },
                    lastConnect = existingHost?.lastConnect ?: 0L,
                    hostKeyAlgo = existingHost?.hostKeyAlgo,
                    useKeys = existingHost?.useKeys ?: true,
                    scrollbackLines = existingHost?.scrollbackLines ?: 140,
                    useCtrlAltAsMetaKey = existingHost?.useCtrlAltAsMetaKey ?: false,
                    jumpHostId = jumpHostId,
                    ipVersion = state.ipVersion,
                )

                val savedHostId = if (host.id == 0L) {
                    repository.insertHost(host)
                } else {
                    repository.updateHost(host)
                    host.id
                }

                // Handle password storage (only for SSH protocol)
                if (state.protocol == "ssh" && securePasswordStorage != null) {
                    if (state.password.isNotEmpty()) {
                        // Save or update the password
                        securePasswordStorage.savePassword(savedHostId, state.password)
                    } else if (!state.hasExistingPassword) {
                        // No password entered and no existing password - ensure it's cleared
                        securePasswordStorage.deletePassword(savedHostId)
                    }
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(error = e.message ?: "Failed to save host")
                }
            }
        }
    }
}
