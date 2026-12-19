package org.connectbot.ui.screens.hosteditor

import org.connectbot.data.entity.Host
import org.connectbot.data.entity.Profile
import org.connectbot.data.entity.Pubkey
import org.connectbot.transport.Transport

data class HostEditorUiState(
    val hostId: Long = -1L,
    val quickConnect: String = "",
    val nickname: String = "",
    val protocol: String = "ssh",
    val username: String = "",
    val hostname: String = "",
    val port: String = "22",
    val color: String = "gray",
    val pubkeyId: Long = -1L,
    val availablePubkeys: List<Pubkey> = emptyList(),
    val profileId: Long? = 1L,
    val availableProfiles: List<Profile> = emptyList(),
    val useAuthAgent: String = "no",
    val compression: Boolean = false,
    val wantSession: Boolean = true,
    val stayConnected: Boolean = false,
    val quickDisconnect: Boolean = false,
    val postLogin: String = "",
    val jumpHostId: Long? = null,
    val availableJumpHosts: List<Host> = emptyList(),
    val ipVersion: String = "IPV4_AND_IPV6",
    val password: String = "",
    val hasExistingPassword: Boolean = false,
    val isLoading: Boolean = false,
    val error: String? = null,
) {
    val isNicknameMatching: Boolean
        get() {
            if (nickname.isBlank()) return true
            if (protocol == "local") return false
            val defaultPort = (Transport.fromProtocol(protocol)?.defaultPort ?: 0).toString()
            val effectivePort = port.ifBlank { defaultPort }
            val repWithPort = if (username.isNotEmpty() && protocol == "ssh") "$username@$hostname:$effectivePort" else "$hostname:$effectivePort"
            val repWithoutPort = if (username.isNotEmpty() && protocol == "ssh") "$username@$hostname" else hostname
            return nickname == repWithPort || (effectivePort == defaultPort && nickname == repWithoutPort)
        }
}
