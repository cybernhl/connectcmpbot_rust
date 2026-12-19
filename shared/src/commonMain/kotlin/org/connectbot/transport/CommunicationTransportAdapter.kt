package org.connectbot.transport

import idv.neo.communication.CommunicationProtocol
import idv.neo.communication.CommunicationTransport
import idv.neo.communication.ConnectionConfig
import idv.neo.communication.TransportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.connectbot.data.entity.Host
import org.connectbot.service.DisconnectReason
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager

/**
 * 把 shared-communication 的 [CommunicationTransport] 接到 shared 既有的
 * [AbsTransport] / [TerminalBridge] 形狀上。
 *
 * 階段 1 delegate 是 FakeTransport；階段 2 換 russh 實作時只換 delegate，
 * UI/service 層不用改。
 */
internal class CommunicationTransportAdapter(
    private val delegate: CommunicationTransport,
    private val protocol: CommunicationProtocol,
) : AbsTransport() {

    constructor(
        delegate: CommunicationTransport,
        protocol: CommunicationProtocol,
        host: Host?,
        bridge: TerminalBridge?,
        manager: TerminalManager?,
    ) : this(delegate, protocol) {
        this.host = host
        this.bridge = bridge
        this.manager = manager
    }

    private var scope: CoroutineScope? = null
    private var columns: Int = 80
    private var rows: Int = 24
    private var width: Int = 0
    private var height: Int = 0
    private var emulation: String? = null

    override suspend fun connect() {
        val host = host ?: return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        this.scope = scope

        // 先訂閱 incoming / state 再 connect，避免漏掉 banner 與 Connected 事件。
        scope.launch {
            delegate.incoming.collect { data ->
                bridge?.onDataReceived(data, 0, data.size)
            }
        }
        scope.launch {
            delegate.state.collect { state ->
                when (state) {
                    TransportState.Connected -> bridge?.onConnected()
                    TransportState.Closed ->
                        bridge?.dispatchDisconnect(DisconnectReason.HOST_DISCONNECTED)
                    TransportState.Error ->
                        bridge?.dispatchDisconnect(DisconnectReason.IO_ERROR)
                    else -> Unit
                }
            }
        }

        delegate.connect(
            ConnectionConfig(
                protocol = protocol,
                hostname = host.hostname,
                port = host.port,
                username = host.username,
                // TODO(階段2): 認證改走 provider / 密碼提示，不在這裡塞空密碼。
                password = null,
                emulation = emulation ?: "xterm-256color",
                columns = columns,
                rows = rows,
                widthPx = width,
                heightPx = height,
            )
        )
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        // 資料走 incoming flow 推播，不走 pull 式 read（舊 SSH/RusshSSH 亦回傳 0）。
        return 0
    }

    override fun write(buffer: ByteArray) {
        delegate.write(buffer)
    }

    override fun write(c: Int) {
        delegate.write(c)
    }

    override fun flush() {
        delegate.flush()
    }

    override fun close() {
        delegate.close()
        scope?.cancel()
        scope = null
    }

    override fun setDimensions(columns: Int, rows: Int, width: Int, height: Int) {
        this.columns = columns
        this.rows = rows
        this.width = width
        this.height = height
        delegate.resize(columns, rows, width, height)
    }

    override fun setEmulation(emulation: String?) {
        this.emulation = emulation
        super.setEmulation(emulation)
    }

    override fun isConnected(): Boolean = delegate.isConnected

    override fun isSessionOpen(): Boolean = delegate.isSessionOpen

    override fun getDefaultPort(): Int = protocol.defaultPort

    override fun getDefaultNickname(username: String?, hostname: String?, port: Int): String {
        return "$username@$hostname:$port"
    }

    override fun getSelectionArgs(uri: String, selection: MutableMap<String, String>) {
        // TODO(階段2): URI 參數解析（舊實作亦未做）。
    }

    override fun usesNetwork(): Boolean = protocol.usesNetwork

    override fun getLocalIpAddress(): String? = null
}
