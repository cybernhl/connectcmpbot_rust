package org.connectbot.service

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.connectbot.data.entity.Host
import org.connectbot.data.repository.HostRepository

val LocalTerminalManager = staticCompositionLocalOf<TerminalManager?> { null }

class TerminalManager(
    private val hostRepository: HostRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _bridges = MutableStateFlow<List<TerminalBridge>>(emptyList())
    val bridgesFlow: StateFlow<List<TerminalBridge>> = _bridges.asStateFlow()

    private val _hostStatusChanged = MutableStateFlow(0)
    val hostStatusChangedFlow: StateFlow<Int> = _hostStatusChanged.asStateFlow()

    fun openConnectionForHostId(hostId: Long): TerminalBridge? {
        val existingBridge = _bridges.value.find { it.host.id == hostId }
        if (existingBridge != null) return existingBridge

        scope.launch {
            val host = hostRepository.getHostById(hostId) ?: return@launch
            
            var bridge: TerminalBridge? = null
            val transport = org.connectbot.transport.Transport.fromProtocol(host.protocol)?.createInstance()
            
            bridge = TerminalBridge(host) { data ->
                transport?.write(data)
            }

            if (transport != null) {
                transport.host = host
                bridge.setTransport(transport)
            }
            
            _bridges.value += bridge
            notifyBridgeStateChanged()
            
            bridge.startConnection()
            notifyBridgeStateChanged()
        }
        
        return null
    }

    fun requestReconnect(bridge: TerminalBridge) {
        // 關舊連線、移除舊 bridge，重新走 openConnection 流程
        // （新 transport + 新 prompt，錯誤一樣會顯示）。
        bridge.closeTransport()
        bridge.dispatchDisconnect(DisconnectReason.USER_REQUESTED)
        _bridges.value = _bridges.value - bridge
        notifyBridgeStateChanged()
        openConnectionForHostId(bridge.host.id)
    }

    fun playBeep() {
        // TODO: Implement platform-specific beep
    }

    fun sendActivityNotification(host: Host) {
        // TODO: Implement platform-specific notification
    }

    fun notifyBridgeStateChanged() {
        _hostStatusChanged.value++
    }
}
