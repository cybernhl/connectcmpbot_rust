package idv.neo.communication.cbssh

import idv.neo.communication.ConnectionConfig
import idv.neo.communication.SshAgentProvider
import idv.neo.communication.SshCallbacks
import idv.neo.communication.SshCapability
import idv.neo.communication.SshChannel
import idv.neo.communication.SshConnectionConfig
import idv.neo.communication.SshConnectionInfo
import idv.neo.communication.SshEngine
import idv.neo.communication.SshExit
import idv.neo.communication.SftpClient
import idv.neo.communication.SftpResult
import idv.neo.communication.SshForwarding
import idv.neo.communication.SshPlatform
import idv.neo.communication.SshTransport
import idv.neo.communication.SshUnixForwarding
import idv.neo.communication.TransportState
import idv.neo.communication.UnsupportedSshFeature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * cbssh 在 iOS 的明確不支援實作：cbssh 是 ConnectBot sshlib 純 JVM jar，
 * iOS（Kotlin/Native）跑不了。capabilities 為空集合，任何連線/SSH 專屬
 * 呼叫一律拋 [UnsupportedSshFeature]（engine=CBSSH、platform=IOS），
 * 絕不假裝成功；iOS 請改用 russh 引擎（cinterop staticlib）。
 */
class CbsshUnsupportedTransport : SshTransport {

    override val engine: SshEngine = SshEngine.CBSSH
    override val platform: SshPlatform = SshPlatform.IOS
    override val capabilities: Set<SshCapability> = emptySet()

    private val _state = MutableStateFlow(TransportState.Disconnected)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    override val incoming: SharedFlow<ByteArray> = _incoming.asSharedFlow()

    private val _connectionInfo = MutableStateFlow<SshConnectionInfo?>(null)
    override val connectionInfo: StateFlow<SshConnectionInfo?> = _connectionInfo.asStateFlow()

    override val exitInfo: Deferred<SshExit?> = CompletableDeferred(null)

    private fun unsupported(feature: SshCapability): Nothing = throw UnsupportedSshFeature(
        feature = feature,
        engine = SshEngine.CBSSH,
        platform = SshPlatform.IOS,
        reason = "cbssh (ConnectBot sshlib) is a JVM jar and cannot run on iOS; use the russh engine",
    )

    override suspend fun connect(config: ConnectionConfig) {
        _state.value = TransportState.Error
        unsupported(SshCapability.AUTH_PASSWORD)
    }

    override suspend fun connect(config: SshConnectionConfig, callbacks: SshCallbacks) {
        _state.value = TransportState.Error
        unsupported(SshCapability.AUTH_PASSWORD)
    }

    override fun write(data: ByteArray) {
        // 未連線（永遠連不上）：與其他實作未連線 write 忽略的行為一致。
    }

    override fun resize(columns: Int, rows: Int, widthPx: Int, heightPx: Int) {
    }

    override fun close() {
        _state.value = TransportState.Closed
    }

    override suspend fun openChannel(): SshChannel = unsupported(SshCapability.MULTI_CHANNEL)

    override suspend fun forwardLocal(
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): SshForwarding = unsupported(SshCapability.FORWARD_LOCAL)

    override suspend fun forwardRemote(
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): SshForwarding = unsupported(SshCapability.FORWARD_REMOTE)

    override suspend fun forwardDynamic(bindAddress: String, bindPort: Int): SshForwarding =
        unsupported(SshCapability.FORWARD_DYNAMIC_SOCKS5)

    override suspend fun requestX11(
        singleConnection: Boolean,
        display: String?,
        authCookie: String?,
    ) {
        unsupported(SshCapability.X11_FORWARDING)
    }

    override suspend fun forwardUnixLocal(
        localSocketPath: String,
        remoteSocketPath: String,
    ): SshUnixForwarding = unsupported(SshCapability.FORWARD_UNIX_SOCKET)

    override suspend fun forwardUnixRemote(
        remoteSocketPath: String,
        localSocketPath: String,
    ): SshUnixForwarding = unsupported(SshCapability.FORWARD_UNIX_SOCKET)

    override suspend fun requestAgentForwarding(provider: SshAgentProvider) {
        unsupported(SshCapability.AGENT_FORWARDING)
    }

    override suspend fun openSftp(): SftpResult<SftpClient> =
        unsupported(SshCapability.SFTP)
}
