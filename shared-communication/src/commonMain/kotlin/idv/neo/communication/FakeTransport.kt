package idv.neo.communication

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 假的 transport 實作：不連任何網路，connect 後送出 banner，
 * 之後 write 進來的 bytes 原樣 echo 回去。
 *
 * 用途：讓 shared UI 在沒有 russh / cbssh 的情況下先跑通
 * HostList → Console → 打字 echo 的流程，並保留給測試與 UI 預覽使用。
 *
 * 同時實作 [SshTransport]：capabilities 為空集合，所有 SSH 專屬呼叫
 * 一律拋 [UnsupportedSshFeature]（engine=FAKE），絕不假裝成功。
 */
class FakeTransport(
    private val banner: String = DEFAULT_BANNER,
) : SshTransport {

    override val engine: SshEngine = SshEngine.FAKE
    override val capabilities: Set<SshCapability> = emptySet()

    private val _connectionInfo = MutableStateFlow<SshConnectionInfo?>(null)
    override val connectionInfo: StateFlow<SshConnectionInfo?> = _connectionInfo.asStateFlow()

    override val exitInfo: Deferred<SshExit?> = completedExitInfo()

    private val _state = MutableStateFlow(TransportState.Disconnected)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    override val incoming: SharedFlow<ByteArray> = _incoming.asSharedFlow()

    private var config: ConnectionConfig? = null

    var columns: Int = 80
        private set
    var rows: Int = 24
        private set

    override suspend fun connect(config: ConnectionConfig) {
        this.config = config
        columns = config.columns
        rows = config.rows
        _state.value = TransportState.Connecting
        _state.value = TransportState.Connected
        val text = banner
            .replace("{host}", config.hostname)
            .replace("{user}", config.username)
        _incoming.emit(text.encodeToByteArray())
    }

    override fun write(data: ByteArray) {
        if (_state.value != TransportState.Connected) return
        // echo：原樣送回，讓 UI 能驗證輸入路徑。
        _incoming.tryEmit(data.copyOf())
    }

    override fun resize(columns: Int, rows: Int, widthPx: Int, heightPx: Int) {
        this.columns = columns
        this.rows = rows
    }

    override fun close() {
        if (_state.value == TransportState.Closed) return
        _state.value = TransportState.Closed
        config = null
    }

    // ---- SshTransport：SSH 專屬能力全不支援，明確拋例外 ----

    override suspend fun connect(config: SshConnectionConfig, callbacks: SshCallbacks) {
        // echo 路徑可走，但不假裝做了 SSH 認證/host key 驗證。
        connect(config.base)
    }

    override suspend fun openChannel(): SshChannel {
        requireCapability(SshCapability.MULTI_CHANNEL)
        error("unreachable")
    }

    override suspend fun forwardLocal(
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): SshForwarding {
        requireCapability(SshCapability.FORWARD_LOCAL)
        error("unreachable")
    }

    override suspend fun forwardRemote(
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): SshForwarding {
        requireCapability(SshCapability.FORWARD_REMOTE)
        error("unreachable")
    }

    override suspend fun forwardDynamic(bindAddress: String, bindPort: Int): SshForwarding {
        requireCapability(SshCapability.FORWARD_DYNAMIC_SOCKS5)
        error("unreachable")
    }

    override suspend fun requestX11(
        singleConnection: Boolean,
        display: String?,
        authCookie: String?,
    ) {
        requireCapability(SshCapability.X11_FORWARDING)
    }

    override suspend fun forwardUnixLocal(
        localSocketPath: String,
        remoteSocketPath: String,
    ): SshUnixForwarding {
        requireCapability(SshCapability.FORWARD_UNIX_SOCKET)
        error("unreachable")
    }

    override suspend fun forwardUnixRemote(
        remoteSocketPath: String,
        localSocketPath: String,
    ): SshUnixForwarding {
        requireCapability(SshCapability.FORWARD_UNIX_SOCKET)
        error("unreachable")
    }

    override suspend fun requestAgentForwarding(provider: SshAgentProvider) {
        requireCapability(SshCapability.AGENT_FORWARDING)
    }

    override suspend fun openSftp(): SftpResult<SftpClient> {
        requireCapability(SshCapability.SFTP)
        error("unreachable")
    }

    companion object {
        const val DEFAULT_BANNER: String =
            "FakeTransport: connected to {user}@{host} (no network, echo only)\r\n"
    }
}
