package org.connectbot.transport

import idv.neo.communication.CommunicationProtocol
import idv.neo.communication.CommunicationTransport
import idv.neo.communication.ConnectionConfig
import idv.neo.communication.HostKeyInfo
import idv.neo.communication.KeyboardInteractivePrompt
import idv.neo.communication.SshCallbacks
import idv.neo.communication.SshConnectionConfig
import idv.neo.communication.SshTransport
import idv.neo.communication.TransportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.connectbot.data.entity.Host
import org.connectbot.service.DisconnectReason
import org.connectbot.service.PromptRequest
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager

/**
 * 把 shared-communication 的 [CommunicationTransport] 接到 shared 既有的
 * [AbsTransport] / [TerminalBridge] 形狀上。
 *
 * SSH 路徑（delegate 是 [SshTransport]，russh/cbssh）：以
 * [SshConnectionConfig] + [SshCallbacks] 真連線，callbacks 接
 * bridge 的 PromptManager（host key 確認、password、
 * keyboard-interactive 都跳 UI 對話框），已儲存密碼優先於 prompt。
 * 0.0.T 前這裡只呼叫 byte-stream connect(ConnectionConfig) 且
 * password=null、callbacks 未接，引擎預設回呼 host key 一律拒絕，
 * 加上 Transport.sshEngine 預設 FAKE，Desktop 永遠連不上真主機。
 *
 * 非 SSH（FakeTransport 等）走 byte-stream connect。
 * 連線例外不吞：往上拋給 TerminalBridge 顯示錯誤。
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
        val host = host
            ?: throw IllegalStateException("No host configured for transport")
        require(host.hostname.isNotBlank()) { "Hostname is empty" }
        if (protocol == CommunicationProtocol.SSH) {
            require(host.username.isNotBlank()) { "Username is empty" }
        }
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

        val config = ConnectionConfig(
            protocol = protocol,
            hostname = host.hostname,
            port = host.port,
            username = host.username,
            emulation = emulation ?: "xterm-256color",
            columns = columns,
            rows = rows,
            widthPx = width,
            heightPx = height,
        )

        val sshDelegate = delegate as? SshTransport
        if (sshDelegate != null && protocol == CommunicationProtocol.SSH) {
            sshDelegate.connect(
                SshConnectionConfig(
                    base = config,
                    compression = host.compression,
                ),
                bridgeCallbacks(host),
            )
        } else {
            delegate.connect(config)
        }
    }

    /** SSH callbacks 接 UI prompt；bridge 不存在時全拒絕（不假裝）。 */
    private fun bridgeCallbacks(host: Host): SshCallbacks = object : SshCallbacks {
        override suspend fun verifyHostKey(
            hostname: String,
            port: Int,
            key: HostKeyInfo,
        ): Boolean {
            // known-hosts 比對 + 首次/變更 prompt；除錯自動通過
            // 開關預設關（Transport.debugAutoAcceptHostKey）。
            val verifier = HostKeyVerifier(
                store = Transport.knownHostsStore,
                debugAutoAccept = { Transport.debugAutoAcceptHostKey },
            )
            return verifier.verify(host.id, hostname, port, key) { keyChanged ->
                val promptManager = bridge?.promptManager ?: return@verify false
                promptManager.requestHostKey(
                    hostname = hostname,
                    port = port,
                    algorithm = key.algorithm,
                    fingerprintSha256 = key.fingerprintSha256,
                    keyChanged = keyChanged,
                )
            }
        }

        override suspend fun onPasswordNeeded(hostname: String, username: String): String? {
            // 已儲存密碼優先；沒有才跳 prompt 問使用者。
            Transport.savedPasswordProvider?.invoke(host.id)?.let { return it }
            return bridge?.promptManager?.requestPassword(hostname, username)
        }

        override suspend fun onKeyboardInteractive(
            hostname: String,
            name: String?,
            instruction: String?,
            prompts: List<KeyboardInteractivePrompt>,
        ): List<String>? {
            // 單一 password 型 prompt 且有已儲存密碼時直接用，不跳 UI。
            val saved = Transport.savedPasswordProvider?.invoke(host.id)
            if (saved != null && prompts.size == 1 && !prompts[0].echo) {
                return listOf(saved)
            }
            return bridge?.promptManager?.requestKeyboardInteractive(
                hostname = hostname,
                name = name,
                instruction = instruction,
                prompts = prompts.map { PromptRequest.PromptField(it.text, it.echo) },
            )
        }

        override suspend fun onBanner(message: String) {
            val bytes = message.encodeToByteArray()
            bridge?.onDataReceived(bytes, 0, bytes.size)
        }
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
        // URI 參數解析未做（舊實作亦未做）。
    }

    override fun usesNetwork(): Boolean = protocol.usesNetwork

    override fun getLocalIpAddress(): String? = null
}
