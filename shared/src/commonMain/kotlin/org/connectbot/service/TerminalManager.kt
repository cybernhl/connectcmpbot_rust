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

    /**
     * 開啟（或取得既有）連線 bridge。suspend：協程內完成
     * host 查詢、bridge 創建、Transport 綁定、加入 _bridges，
     * 之後才啟動連線並回傳 bridge；回傳 null 只表示 host
     * 不存在。0.0.U 前是同步函式內 scope.launch 異步建 bridge
     * 並永遠回傳 null，ConsoleViewModel 立刻判定失敗、
     * isLoading=false 中止（競態，使用者清單第 1 項）。
     */
    suspend fun openConnectionForHostId(hostId: Long): TerminalBridge? {
        _bridges.value.find { it.host.id == hostId }?.let { return it }

        val host = hostRepository.getHostById(hostId) ?: return null
        val transport =
            org.connectbot.transport.Transport.fromProtocol(host.protocol)?.createInstance()
        val bridge = TerminalBridge(host) { data ->
            transport?.write(data)
        }
        if (transport != null) {
            transport.host = host
            transport.manager = this
            bridge.setTransport(transport)
        }
        _bridges.value += bridge
        notifyBridgeStateChanged()
        bridge.startConnection()
        notifyBridgeStateChanged()
        return bridge
    }

    fun requestReconnect(bridge: TerminalBridge) {
        // 關舊連線、移除舊 bridge，重新走 openConnection 流程
        // （新 transport + 新 prompt，錯誤一樣會顯示）。
        bridge.closeTransport()
        bridge.dispatchDisconnect(DisconnectReason.USER_REQUESTED)
        _bridges.value = _bridges.value - bridge
        notifyBridgeStateChanged()
        scope.launch { openConnectionForHostId(bridge.host.id) }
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
