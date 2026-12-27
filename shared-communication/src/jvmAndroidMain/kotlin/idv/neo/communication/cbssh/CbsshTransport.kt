package idv.neo.communication.cbssh

import idv.neo.communication.AlgorithmOrder
import idv.neo.communication.AuthKey
import idv.neo.communication.CommunicationProtocol
import idv.neo.communication.ConnectionConfig
import idv.neo.communication.CryptoPolicyPreset
import idv.neo.communication.HostKeyInfo
import idv.neo.communication.IpVersion
import idv.neo.communication.KeyboardInteractivePrompt
import idv.neo.communication.PolicyWarning
import idv.neo.communication.SshAgentProvider
import idv.neo.communication.SshCallbacks
import idv.neo.communication.SshCapability
import idv.neo.communication.SshChannel
import idv.neo.communication.SshConnectionConfig
import idv.neo.communication.SshConnectionInfo
import idv.neo.communication.SshEngine
import idv.neo.communication.SshEngineCapabilities
import idv.neo.communication.SshExit
import idv.neo.communication.SshForwarding
import idv.neo.communication.SftpAttributes
import idv.neo.communication.SftpClient
import idv.neo.communication.SftpDirectoryEntry
import idv.neo.communication.SftpFileHandle
import idv.neo.communication.SftpOpenFlag
import idv.neo.communication.SftpResult
import idv.neo.communication.SftpStatusCode
import idv.neo.communication.SshProxy
import idv.neo.communication.SshTransport
import idv.neo.communication.SshUnixForwarding
import idv.neo.communication.TransportState
import idv.neo.communication.UnsupportedSshFeature
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.connectbot.sshlib.AgentIdentity
import org.connectbot.sshlib.AgentProvider
import org.connectbot.sshlib.AgentResult
import org.connectbot.sshlib.AgentSigningContext
import org.connectbot.sshlib.AlgorithmPolicyWarning
import org.connectbot.sshlib.AuthHandler
import org.connectbot.sshlib.AuthPublicKey
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.KeyFingerprint
import org.connectbot.sshlib.KeyboardInteractiveCallback
import org.connectbot.sshlib.PortForwarder
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.SessionExit
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshClientConfig
import org.connectbot.sshlib.SshCryptoPolicy
import org.connectbot.sshlib.SshSession
import org.connectbot.sshlib.SftpAttributes as CbSftpAttributes
import org.connectbot.sshlib.SftpClient as CbSftpClient
import org.connectbot.sshlib.SftpFileHandle as CbSftpFileHandle
import org.connectbot.sshlib.SftpOpenFlag as CbSftpOpenFlag
import org.connectbot.sshlib.SftpResult as CbSftpResult
import org.connectbot.sshlib.CryptoPolicyPreset as CbCryptoPolicyPreset
import org.connectbot.sshlib.transport.IpVersion as CbIpVersion
import org.connectbot.sshlib.transport.TransportFactory

/** cbssh 引擎連線/認證失敗。訊息帶主機與 sshlib 回報的原因，不假裝成功。 */
class CbsshException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * cbssh 引擎實作（ConnectBot sshlib `org.connectbot.sshlib:sshlib:0.6.15`）。
 *
 * sshlib 是純 JVM jar（standard-jvm、JVM 17、無 Android variant，
 * 唯一 android 參照是 Base64Compat 反射 fallback），所以同一份實作
 * 同時跑 Android 與 Desktop/JVM（Desktop 經 CI JVM smoke 真連線驗證）。
 *
 * 已接通（capabilities 見 [SshEngineCapabilities.CBSSH]）：
 * byte-stream shell/PTY + host key 驗證（含 hostkeys 更新學習、
 * cert host key opt-in，見下）+ password / publickey（簽名外包，
 * 含 OpenSSH cert 與 FIDO2 sk- 金鑰，app 負責實際簽名）/
 * keyboard-interactive / banner / auth methods 回呼 + jump chain
 * （openDirectTcpipTransport 逐跳）+ IP version + crypto policy preset
 * 與演算法順序 + compression / keepalive / rekey + 多 channel
 * （exec / subsystem / env）+ local / remote / SOCKS5 dynamic
 * forwarding + agent forwarding。
 *
 * 未接通、呼叫明確拋 [UnsupportedSshFeature]（engine=CBSSH）：
 * X11（sshlib 無 API）、channel signal（sshlib 無 send-signal）、
 * 外部 ssh-agent 認證、PIV、GSSAPI（sshlib 無 API）、unix socket
 * forwarding（sshlib 無 streamlocal API）。SFTP 批五（0.A.C）接
 * sshlib SshClient.openSftp，形狀即介面形狀的來源（見 Sftp.kt）。
 * proxy 連出 SOCKS5/HTTP CONNECT 批六以自備 TransportFactory
 * 接通（只套第一跳、目標交 proxy 解析，與 russh 形狀一致）。
 *
 * 細節與限制：
 * - cert host key 預設不廣告（比照 ConnectBot app，避免只 pin
 *   plain key 的 app 被 cert 協商卡住）；以
 *   [SshConnectionConfig.hostKeyCertificates]（或舊
 *   `base.options["cbssh.hostKeyCertificates"]="true"`）開啟，
 *   開啟後 verifyHostKey 收到 isCertificate=true 的 key，
 *   CA 信任判斷由 app 在回呼內做。
 * - agent forwarding 在 [requestAgentForwarding] 後對「之後開啟」
 *   的 channel 生效（sshlib 在開 session 時送 auth-agent-req），
 *   connect 時已開啟的主 shell 不含此請求；incoming agent channel
 *   由 provider 處理。provider 的 add/remove/lock 介面層未定義，
 *   一律回報不支援（false），不假裝成功。
 * - connectTimeoutMs 對映 sshlib handshakeTimeoutMs（只限 kex +
 *   host key 驗證，不含 TCP 與認證）；null 表示不設 deadline
 *   （callbacks 可能等使用者確認 host key，比照 ConnectBot app 設 0），
 *   明確給值才啟用。
 * - jump chain 每跳獨立認證與 host key 驗證，回呼以 hostname/port
 *   區分；crypto/compression/keepalive/rekey 設定套用到每一跳，
 *   ipVersion 只影響第一跳的 TCP 連線（後續由跳板解析）。
 * - 單次使用：close 後請建立新實例再連（與 RusshTransport 一致）。
 *
 * @param defaultCallbacks 以 byte-stream [connect] 連線時用的回呼；
 *   預設全拒絕 host key（安全預設），app 應傳入自己的驗證邏輯，
 *   或改用 [connect] 的 SSH 參數版。
 */
class CbsshTransport(
    private val defaultCallbacks: SshCallbacks? = null,
) : SshTransport {

    override val engine: SshEngine = SshEngine.CBSSH
    override val capabilities: Set<SshCapability> = SshEngineCapabilities.CBSSH

    private val _state = MutableStateFlow(TransportState.Disconnected)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 256)
    override val incoming: SharedFlow<ByteArray> = _incoming.asSharedFlow()

    private val _connectionInfo = MutableStateFlow<SshConnectionInfo?>(null)
    override val connectionInfo: StateFlow<SshConnectionInfo?> = _connectionInfo.asStateFlow()

    private val _exitInfo = CompletableDeferred<SshExit?>()
    override val exitInfo: Deferred<SshExit?> = _exitInfo

    private var scope: CoroutineScope = newScope()

    /** jump chain 全部 client（含最終目標），close 時逆序 disconnect。 */
    private val clients = mutableListOf<SshClient>()
    private var mainSession: SshSession? = null
    private val policyWarnings = CopyOnWriteArrayList<PolicyWarning>()

    private fun newScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun connect(config: ConnectionConfig) {
        val callbacks = defaultCallbacks ?: object : SshCallbacks {
            override suspend fun verifyHostKey(
                hostname: String,
                port: Int,
                key: HostKeyInfo,
            ): Boolean = false

            override suspend fun onPasswordNeeded(hostname: String, username: String): String? =
                config.password
        }
        connect(SshConnectionConfig(base = config), callbacks)
    }

    override suspend fun connect(config: SshConnectionConfig, callbacks: SshCallbacks) {
        validateConfig(config)
        scope = newScope()
        _state.value = TransportState.Connecting
        try {
            val hops = config.jumpHosts.map { Hop(it.hostname, it.port, it.username) } +
                Hop(config.base.hostname, config.base.port, config.base.username)
            var transportFactory: TransportFactory? = null
            var client: SshClient? = null
            for ((index, hop) in hops.withIndex()) {
                val isFinal = index == hops.lastIndex
                // 批六 proxy 只套第一跳（transportFactory 尚為 null 時）；
                // 之後跳走前一跳 direct-tcpip，不再經 proxy。
                val hopFactory = transportFactory ?: if (config.proxy != SshProxy.None) {
                    CbsshProxyTransportFactory(
                        proxy = config.proxy,
                        targetHost = hop.hostname,
                        targetPort = hop.port,
                        ipVersion = config.ipVersion,
                    )
                } else {
                    null
                }
                val hopClient = SshClient(buildClientConfig(config, callbacks, hop, hopFactory))
                clients += hopClient
                when (val result = hopClient.connect()) {
                    is ConnectResult.Success -> Unit
                    is ConnectResult.HostKeyRejected -> throw CbsshException(
                        "cbssh host key rejected for ${hop.hostname}:${hop.port} " +
                            "(${result.key.type} ${KeyFingerprint.sha256(result.key.encoded)})"
                    )
                    is ConnectResult.AlgorithmMismatch -> throw CbsshException(
                        "cbssh algorithm mismatch for ${hop.hostname}:${hop.port}: ${result.message}"
                    )
                    is ConnectResult.TransportError -> throw CbsshException(
                        "cbssh transport error for ${hop.hostname}:${hop.port}: ${result.cause.message}",
                        result.cause,
                    )
                    is ConnectResult.ProtocolError -> throw CbsshException(
                        "cbssh protocol error for ${hop.hostname}:${hop.port}: ${result.message}",
                        result.cause,
                    )
                }
                when (val auth = hopClient.authenticate(hop.username, AuthBridge(hop, callbacks))) {
                    is AuthResult.Success -> Unit
                    is AuthResult.Failure -> throw CbsshException(
                        "cbssh authentication failed for ${hop.username}@${hop.hostname}:${hop.port} " +
                            "(allowed methods: ${auth.allowedMethods})"
                    )
                    is AuthResult.Error -> throw CbsshException(
                        "cbssh authentication error for ${hop.username}@${hop.hostname}:${hop.port}: ${auth.message}",
                        auth.cause,
                    )
                }
                client = hopClient
                if (!isFinal) {
                    val next = hops[index + 1]
                    transportFactory = hopClient.openDirectTcpipTransport(next.hostname, next.port)
                        ?: throw CbsshException(
                            "cbssh jump host ${hop.hostname}:${hop.port} could not open " +
                                "direct-tcpip channel to ${next.hostname}:${next.port}"
                        )
                }
            }
            val finalClient = client ?: error("unreachable: hops is never empty")
            val session = finalClient.openSession()
                ?: throw CbsshException("cbssh could not open session channel")
            mainSession = session
            val base = config.base
            if (!session.requestPty(base.emulation, base.columns, base.rows, base.widthPx, base.heightPx)) {
                throw CbsshException("cbssh PTY request rejected by server")
            }
            if (!session.requestShell()) {
                throw CbsshException("cbssh shell request rejected by server")
            }
            _connectionInfo.value = finalClient.connectionInfo?.let { info ->
                SshConnectionInfo(
                    engine = SshEngine.CBSSH,
                    platform = platform,
                    kexAlgorithm = info.kexAlgorithm,
                    hostKeyAlgorithm = info.serverHostKeyAlgorithm,
                    cipherAlgorithm = info.encryptionAlgorithmC2S,
                    macAlgorithm = info.macAlgorithmC2S,
                    compressionAlgorithm = if (config.compression) "zlib@openssh.com" else "none",
                    postQuantumKex = info.isPostQuantumSecure,
                    policyWarnings = policyWarnings.toList(),
                )
            }
            pumpSession(session, _incoming)
            scope.launch {
                if (!_exitInfo.isCompleted) {
                    _exitInfo.complete(session.exitInfo.await()?.toSshExit())
                }
            }
            scope.launch {
                finalClient.disconnectedFlow.collect { cause ->
                    if (_state.value == TransportState.Connected) {
                        _state.value = if (cause != null) TransportState.Error else TransportState.Closed
                    }
                    if (!_exitInfo.isCompleted) _exitInfo.complete(null)
                }
            }
            _state.value = TransportState.Connected
        } catch (e: CancellationException) {
            disconnectAll()
            _state.value = TransportState.Closed
            throw e
        } catch (e: Exception) {
            disconnectAll()
            _state.value = TransportState.Error
            throw e
        }
    }

    private fun validateConfig(config: SshConnectionConfig) {
        // 不支援的設定明確回報，不默默忽略。
        // 批六 proxy 連出已接通，設定驗證明確拋錯（形狀同 russh）。
        when (val proxy = config.proxy) {
            is SshProxy.Socks5 -> {
                requireCapability(SshCapability.PROXY_SOCKS)
                validateProxy(proxy.host, proxy.port, proxy.username, proxy.password)
            }
            is SshProxy.HttpConnect -> {
                requireCapability(SshCapability.PROXY_HTTP)
                validateProxy(proxy.host, proxy.port, proxy.username, proxy.password)
            }
            SshProxy.None -> Unit
        }
        // 批六 GSSAPI 誠實標不支援：sshlib 無 GSSAPI API。
        if (config.gssapi) {
            throw UnsupportedSshFeature(
                SshCapability.AUTH_GSSAPI, engine, platform,
                "sshlib has no GSSAPI API",
            )
        }
        require(config.jumpHosts.size <= MAX_JUMP_HOSTS) {
            "jump chain too long: ${config.jumpHosts.size} > $MAX_JUMP_HOSTS"
        }
        val endpoints = config.jumpHosts.map { "${it.hostname}:${it.port}" } +
            "${config.base.hostname}:${config.base.port}"
        require(endpoints.distinct().size == endpoints.size) {
            "jump chain contains a cycle: $endpoints"
        }
        require((config.keepaliveIntervalMs ?: 0) >= 0) { "keepaliveIntervalMs must be >= 0" }
        require((config.rekeyAfterMs ?: 0) >= 0) { "rekeyAfterMs must be >= 0" }
        require((config.rekeyAfterBytes ?: 0) >= 0) { "rekeyAfterBytes must be >= 0" }
        require((config.connectTimeoutMs ?: 0) >= 0) { "connectTimeoutMs must be >= 0" }
        val compressionOrder = config.algorithmOrder.compression
        require(
            compressionOrder.all { it in setOf("zlib@openssh.com", "zlib", "none") }
        ) { "unsupported compression algorithms: $compressionOrder" }
        // 外部 ssh-agent 認證 cbssh 未接（批四 russh Desktop 限定），
        // 開啟明確拋不支援，不默默忽略。
        if (config.externalAgent) {
            requireCapability(SshCapability.AUTH_EXTERNAL_AGENT)
        }
        val unknownOptions = config.base.options.keys.filter {
            it.startsWith("cbssh.") && it != OPTION_HOST_KEY_CERTIFICATES
        }
        require(unknownOptions.isEmpty()) { "unknown cbssh options: $unknownOptions" }
    }

    private fun validateProxy(host: String, port: Int, username: String?, password: String?) {
        require(host.isNotBlank()) { "proxy host is blank" }
        require(port in 1..65535) { "proxy port out of range: $port" }
        require((username?.length ?: 0) <= 255) { "proxy username too long" }
        require((password?.length ?: 0) <= 255) { "proxy password too long" }
        require(password == null || username != null) {
            "proxy password without username"
        }
    }

    private fun buildClientConfig(
        config: SshConnectionConfig,
        callbacks: SshCallbacks,
        hop: Hop,
        transportFactory: TransportFactory?,
    ): SshClientConfig = SshClientConfig {
        if (transportFactory == null) {
            host = hop.hostname
            port = hop.port
            ipVersion = when (config.ipVersion) {
                IpVersion.AUTO -> CbIpVersion.AUTO
                IpVersion.V4 -> CbIpVersion.IPV4_ONLY
                IpVersion.V6 -> CbIpVersion.IPV6_ONLY
            }
        } else {
            this.transportFactory = transportFactory
        }
        hostKeyVerifier = VerifierBridge(hop, callbacks)
        enableCompression = compressionEnabled(config)
        keepAliveIntervalMs = config.keepaliveIntervalMs ?: 0L
        config.rekeyAfterMs?.let { rekeyIntervalMs = it }
        config.rekeyAfterBytes?.let { rekeyBytesLimit = it }
        // null = 不設 handshake deadline（等使用者確認 host key）。
        handshakeTimeoutMs = config.connectTimeoutMs ?: 0L
        // 主 shell 結束不自動斷線，讓 forwarding / 額外 channel 繼續可用。
        autoDisconnectOnLastChannelClose = false
        algorithmWarningHandler = { warning -> recordWarning(warning, callbacks) }
        config.cryptoPolicy?.let { preset ->
            val policy = SshCryptoPolicy.resolve(
                when (preset) {
                    CryptoPolicyPreset.DEFAULT -> CbCryptoPolicyPreset.DEFAULT
                    CryptoPolicyPreset.FUTURE -> CbCryptoPolicyPreset.FUTURE
                    CryptoPolicyPreset.FIPS -> CbCryptoPolicyPreset.FIPS
                    CryptoPolicyPreset.LEGACY -> CbCryptoPolicyPreset.LEGACY
                }
            )
            policy.warnings.forEach { recordWarning(it, callbacks) }
            cryptoPolicy(policy)
        }
        // 演算法順序在 policy 之後套用；與 policy 衝突時 sshlib build() 明確拋錯。
        val order: AlgorithmOrder = config.algorithmOrder
        if (order.kex.isNotEmpty()) kexAlgorithms = order.kex.joinToString(",")
        if (order.hostKey.isNotEmpty()) hostKeyAlgorithms = order.hostKey.joinToString(",")
        if (order.cipher.isNotEmpty()) encryptionAlgorithms = order.cipher.joinToString(",")
        if (order.mac.isNotEmpty()) macAlgorithms = order.mac.joinToString(",")
        if (config.hostKeyCertificates ||
            config.base.options[OPTION_HOST_KEY_CERTIFICATES] == "true"
        ) {
            enableCertificateHostKeys(true)
        }
    }

    private fun compressionEnabled(config: SshConnectionConfig): Boolean {
        val order = config.algorithmOrder.compression
        if (order.isEmpty()) return config.compression
        // sshlib 只有 enableCompression 開關（zlib@openssh.com,zlib,none）；
        // 順序表達不了的形狀明確拋錯，不默默改義。
        return when {
            order == listOf("none") -> false
            order.first() != "none" -> true
            else -> throw IllegalArgumentException(
                "cbssh compression order $order cannot be expressed " +
                    "(sshlib offers zlib@openssh.com,zlib,none or none only)"
            )
        }
    }

    private fun recordWarning(warning: AlgorithmPolicyWarning, callbacks: SshCallbacks) {
        val mapped = PolicyWarning(
            code = "${warning.category}/${warning.reason}",
            message = "algorithm ${warning.algorithm}: ${warning.reason}",
        )
        policyWarnings += mapped
        _connectionInfo.value?.let { info ->
            _connectionInfo.value = info.copy(policyWarnings = policyWarnings.toList())
        }
        scope.launch { callbacks.onAlgorithmPolicyWarning(mapped) }
    }

    private fun pumpSession(session: SshSession, sink: MutableSharedFlow<ByteArray>) {
        scope.launch {
            try {
                for (data in session.stdout) sink.emit(data)
            } catch (_: CancellationException) {
                // close 時正常取消。
            }
        }
        scope.launch {
            try {
                for (data in session.stderr) sink.emit(data)
            } catch (_: CancellationException) {
                // close 時正常取消。
            }
        }
    }

    // 主 shell 寫入走單一 consumer 保序（write 本身是 suspend）。
    private val writeQueue = Channel<ByteArray>(Channel.UNLIMITED)
    private var writeJobStarted = false

    override fun write(data: ByteArray) {
        if (_state.value != TransportState.Connected) return
        if (!writeJobStarted) {
            writeJobStarted = true
            scope.launch {
                for (chunk in writeQueue) {
                    try {
                        mainSession?.write(chunk)
                    } catch (_: Exception) {
                        // 連線已斷，disconnectedFlow 會更新 state。
                    }
                }
            }
        }
        writeQueue.trySend(data.copyOf())
    }

    override fun resize(columns: Int, rows: Int, widthPx: Int, heightPx: Int) {
        val session = mainSession ?: return
        scope.launch {
            runCatching { session.resizeTerminal(columns, rows, widthPx, heightPx) }
        }
    }

    override fun close() {
        if (_state.value == TransportState.Closed) return
        _state.value = TransportState.Closed
        if (!_exitInfo.isCompleted) _exitInfo.complete(null)
        val toDisconnect = clients.toList()
        clients.clear()
        mainSession = null
        scope.launch {
            toDisconnect.asReversed().forEach { runCatching { it.disconnect() } }
        }
    }

    private suspend fun disconnectAll() {
        val toDisconnect = clients.toList()
        clients.clear()
        mainSession = null
        toDisconnect.asReversed().forEach { runCatching { it.disconnect() } }
    }

    private fun finalClient(): SshClient =
        clients.lastOrNull() ?: throw IllegalStateException("cbssh not connected")

    // ---- SSH 專屬能力 ----

    override suspend fun openChannel(): SshChannel {
        requireCapability(SshCapability.MULTI_CHANNEL)
        val session = finalClient().openSession()
            ?: throw CbsshException("cbssh could not open session channel")
        return CbsshChannel(session, scope, platform)
    }

    override suspend fun forwardLocal(
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): SshForwarding {
        requireCapability(SshCapability.FORWARD_LOCAL)
        val forwarder = finalClient().localPortForward(
            InetSocketAddress(bindAddress, bindPort), destHost, destPort,
        ) ?: throw CbsshException(
            "cbssh local port forward $bindAddress:$bindPort -> $destHost:$destPort failed to start"
        )
        return CbsshForwarding(forwarder, scope)
    }

    override suspend fun forwardRemote(
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): SshForwarding {
        requireCapability(SshCapability.FORWARD_REMOTE)
        val forwarder = finalClient().remotePortForward(bindAddress, bindPort, destHost, destPort)
            ?: throw CbsshException(
                "cbssh remote port forward $bindAddress:$bindPort -> $destHost:$destPort failed to start"
            )
        return CbsshForwarding(forwarder, scope)
    }

    override suspend fun forwardDynamic(bindAddress: String, bindPort: Int): SshForwarding {
        requireCapability(SshCapability.FORWARD_DYNAMIC_SOCKS5)
        val forwarder = finalClient().dynamicPortForward(InetSocketAddress(bindAddress, bindPort))
            ?: throw CbsshException(
                "cbssh SOCKS5 dynamic forward $bindAddress:$bindPort failed to start"
            )
        return CbsshForwarding(forwarder, scope)
    }

    override suspend fun requestX11(
        singleConnection: Boolean,
        display: String?,
        authCookie: String?,
    ) {
        // sshlib 無 X11 API，明確拋不支援，不假裝成功。
        throw UnsupportedSshFeature(
            SshCapability.X11_FORWARDING, engine, platform, "sshlib has no X11 API",
        )
    }

    override suspend fun forwardUnixLocal(
        localSocketPath: String,
        remoteSocketPath: String,
    ): SshUnixForwarding {
        throw UnsupportedSshFeature(
            SshCapability.FORWARD_UNIX_SOCKET, engine, platform,
            "sshlib has no streamlocal API",
        )
    }

    override suspend fun forwardUnixRemote(
        remoteSocketPath: String,
        localSocketPath: String,
    ): SshUnixForwarding {
        throw UnsupportedSshFeature(
            SshCapability.FORWARD_UNIX_SOCKET, engine, platform,
            "sshlib has no streamlocal API",
        )
    }

    override suspend fun requestAgentForwarding(provider: SshAgentProvider) {
        requireCapability(SshCapability.AGENT_FORWARDING)
        // 之後開啟的 channel 會送 auth-agent-req；incoming agent
        // channel 由 provider 處理（見類別 KDoc 限制說明）。
        finalClient().enableAgentForwarding(AgentBridge(provider))
    }

    override suspend fun openSftp(): SftpResult<SftpClient> {
        requireCapability(SshCapability.SFTP)
        // 未連線時 finalClient() 拋 IllegalStateException，不假裝。
        return finalClient().openSftp().mapSftp { CbsshSftpClient(it) }
    }

    private data class Hop(val hostname: String, val port: Int, val username: String)

    /** sshlib HostKeyVerifier → [SshCallbacks]（含 hostkeys 更新學習）。 */
    private inner class VerifierBridge(
        private val hop: Hop,
        private val callbacks: SshCallbacks,
    ) : HostKeyVerifier {
        override suspend fun verify(key: PublicKey): Boolean =
            callbacks.verifyHostKey(hop.hostname, hop.port, key.toHostKeyInfo())

        override suspend fun addKeys(keys: List<PublicKey>) {
            callbacks.onHostKeysUpdated(keys.map { it.toHostKeyInfo() }, emptyList())
        }

        override suspend fun removeKeys(keys: List<PublicKey>) {
            callbacks.onHostKeysUpdated(emptyList(), keys.map { it.toHostKeyInfo() })
        }
    }

    /** sshlib AuthHandler → [SshCallbacks]。簽名外包，引擎不持有私鑰。 */
    private inner class AuthBridge(
        private val hop: Hop,
        private val callbacks: SshCallbacks,
    ) : AuthHandler {
        @Volatile
        private var knownKeys: List<AuthKey> = emptyList()

        override suspend fun onAuthMethodsAvailable(methods: Set<String>) {
            callbacks.onAuthMethodsAvailable(methods)
        }

        override suspend fun onPublicKeysNeeded(): List<AuthPublicKey> {
            val keys = callbacks.onPublicKeysNeeded(hop.hostname, hop.username)
            knownKeys = keys
            return keys.map { AuthPublicKey(it.algorithm, it.publicKeyBlob) }
        }

        override suspend fun onSignatureRequest(key: AuthPublicKey, dataToSign: ByteArray): ByteArray? {
            // 以 blob 對回 AuthKey（sshlib 可能把 ssh-rsa 換成 rsa-sha2-* 有效演算法名）。
            val authKey = knownKeys.firstOrNull { it.publicKeyBlob.contentEquals(key.publicKeyBlob) }
                ?: return null
            return callbacks.onSignatureRequest(authKey, dataToSign)
        }

        override suspend fun onKeyboardInteractivePrompt(
            name: String,
            instruction: String,
            prompts: List<KeyboardInteractiveCallback.Prompt>,
        ): List<String>? {
            callbacks.onKeyboardInteractive(
                hop.hostname,
                name.ifEmpty { null },
                instruction.ifEmpty { null },
                prompts.map { KeyboardInteractivePrompt(it.text, it.echo) },
            )?.let { return it }
            // sshlib 在 password 與 keyboard-interactive 都可用時只試
            // keyboard-interactive（preferPasswordAuth 則只試 password）；
            // app 未實作 kbd 時以 password 回答單一 prompt，
            // 比照 OpenSSH / ConnectBot 的 kbd 密碼提示行為。
            if (prompts.size == 1) {
                callbacks.onPasswordNeeded(hop.hostname, hop.username)?.let {
                    return listOf(it)
                }
            }
            return null
        }

        override suspend fun onPasswordNeeded(): String? =
            callbacks.onPasswordNeeded(hop.hostname, hop.username)

        override suspend fun onBanner(message: String) {
            callbacks.onBanner(message)
        }
    }

    /** [SshAgentProvider] → sshlib AgentProvider。 */
    private inner class AgentBridge(
        private val provider: SshAgentProvider,
    ) : AgentProvider {
        @Volatile
        private var knownKeys: List<AuthKey> = emptyList()

        override suspend fun getIdentities(): AgentResult<List<AgentIdentity>> = try {
            val keys = provider.identities()
            knownKeys = keys
            AgentResult.Success(keys.map { AgentIdentity(it.publicKeyBlob, it.comment ?: it.id) })
        } catch (e: Exception) {
            AgentResult.Failure("agent identities failed: ${e.message}", e)
        }

        override suspend fun signData(context: AgentSigningContext): AgentResult<ByteArray?> = try {
            val key = knownKeys.firstOrNull { it.publicKeyBlob.contentEquals(context.publicKeyBlob) }
                ?: AuthKey(
                    id = KeyFingerprint.sha256(context.publicKeyBlob),
                    algorithm = parseBlobAlgorithm(context.publicKeyBlob) ?: "unknown",
                    publicKeyBlob = context.publicKeyBlob,
                )
            AgentResult.Success(provider.sign(key, context.dataToSign))
        } catch (e: Exception) {
            AgentResult.Failure("agent sign failed: ${e.message}", e)
        }
        // addIdentity/removeIdentity/removeAllIdentities/lock/unlock/isLocked
        // 用 sshlib 預設（回報 false = 不支援），介面層未定義這些操作。
    }

    companion object {
        /** 此引擎的 capability（與 [SshEngineCapabilities.CBSSH] 一致）。 */
        val CAPABILITIES: Set<SshCapability> = SshEngineCapabilities.CBSSH

        /** 開啟 cert host key 廣告的 options 鍵（值 "true"）。 */
        const val OPTION_HOST_KEY_CERTIFICATES: String = "cbssh.hostKeyCertificates"

        private const val MAX_JUMP_HOSTS: Int = 32

        init {
            check(CommunicationProtocol.SSH.defaultPort == 22)
        }
    }
}

/** sshlib session channel → [SshChannel]。 */
private class CbsshChannel(
    private val session: SshSession,
    private val scope: CoroutineScope,
    private val platform: idv.neo.communication.SshPlatform,
) : SshChannel {
    private val _stdout = MutableSharedFlow<ByteArray>(extraBufferCapacity = 256)
    override val stdout: SharedFlow<ByteArray> = _stdout.asSharedFlow()

    private val _stderr = MutableSharedFlow<ByteArray>(extraBufferCapacity = 256)
    override val stderr: SharedFlow<ByteArray> = _stderr.asSharedFlow()

    private val _exitInfo = CompletableDeferred<SshExit?>()
    override val exitInfo: Deferred<SshExit?> = _exitInfo

    private val writeQueue = Channel<ByteArray>(Channel.UNLIMITED)

    init {
        scope.launch {
            try {
                for (data in session.stdout) _stdout.emit(data)
            } catch (_: CancellationException) {
            }
        }
        scope.launch {
            try {
                for (data in session.stderr) _stderr.emit(data)
            } catch (_: CancellationException) {
            }
        }
        scope.launch {
            if (!_exitInfo.isCompleted) {
                _exitInfo.complete(session.exitInfo.await()?.toSshExit())
            }
        }
        scope.launch {
            for (chunk in writeQueue) {
                try {
                    session.write(chunk)
                } catch (_: Exception) {
                    // channel 已關閉，exitInfo 會反映結束。
                }
            }
        }
    }

    override suspend fun requestPty(
        term: String,
        columns: Int,
        rows: Int,
        widthPx: Int,
        heightPx: Int,
    ) {
        if (!session.requestPty(term, columns, rows, widthPx, heightPx)) {
            throw CbsshException("cbssh PTY request rejected by server")
        }
    }

    override fun resize(columns: Int, rows: Int, widthPx: Int, heightPx: Int) {
        scope.launch { runCatching { session.resizeTerminal(columns, rows, widthPx, heightPx) } }
    }

    override suspend fun requestShell() {
        if (!session.requestShell()) throw CbsshException("cbssh shell request rejected by server")
    }

    override suspend fun exec(command: String) {
        if (!session.requestExec(command)) {
            throw CbsshException("cbssh exec request rejected by server: $command")
        }
    }

    override suspend fun requestSubsystem(name: String) {
        if (!session.requestSubsystem(name)) {
            throw CbsshException("cbssh subsystem request rejected by server: $name")
        }
    }

    override suspend fun setEnv(name: String, value: String) {
        if (!session.requestEnv(name, value)) {
            throw CbsshException("cbssh env request rejected by server: $name")
        }
    }

    override suspend fun sendSignal(signalName: String) {
        // sshlib 無 send-signal API，明確拋不支援，不假裝成功。
        throw UnsupportedSshFeature(
            SshCapability.CHANNEL_SIGNAL, SshEngine.CBSSH, platform,
            "sshlib has no send-signal API",
        )
    }

    override fun write(data: ByteArray) {
        writeQueue.trySend(data.copyOf())
    }

    override fun eof() {
        scope.launch { runCatching { session.sendEof() } }
    }

    override fun close() {
        session.close()
        if (!_exitInfo.isCompleted) _exitInfo.complete(null)
    }
}

/** sshlib PortForwarder → [SshForwarding]。 */
private class CbsshForwarding(
    private val forwarder: PortForwarder,
    private val scope: CoroutineScope,
) : SshForwarding {
    override val boundPort: Int get() = forwarder.boundPort

    override fun close() {
        scope.launch { runCatching { forwarder.stop() } }
    }
}

private fun PublicKey.toHostKeyInfo(): HostKeyInfo = HostKeyInfo(
    algorithm = type,
    encoded = encoded,
    fingerprintSha256 = KeyFingerprint.sha256(encoded),
    fingerprintMd5 = runCatching { KeyFingerprint.md5(encoded) }.getOrNull(),
    isCertificate = type.endsWith("-cert-v01@openssh.com"),
)

private fun SessionExit.toSshExit(): SshExit = when (this) {
    is SessionExit.Status -> SshExit.Status(code.toInt())
    is SessionExit.Signal -> SshExit.Signal(signalName, coreDumped, errorMessage)
}

/** OpenSSH public key blob 第一個 string 是演算法名。 */
private fun parseBlobAlgorithm(blob: ByteArray): String? {
    if (blob.size < 4) return null
    val length = ((blob[0].toInt() and 0xff) shl 24) or
        ((blob[1].toInt() and 0xff) shl 16) or
        ((blob[2].toInt() and 0xff) shl 8) or
        (blob[3].toInt() and 0xff)
    if (length <= 0 || length > blob.size - 4) return null
    return blob.decodeToString(4, 4 + length)
}

/** sshlib SftpResult → 介面 [SftpResult]（status code 值同表，直接對映）。 */
private fun <T, R> CbSftpResult<T>.mapSftp(transform: (T) -> R): SftpResult<R> =
    when (this) {
        is CbSftpResult.Success -> SftpResult.Success(transform(value))
        is CbSftpResult.ServerError -> SftpResult.ServerError(
            SftpStatusCode.fromCode(statusCode.code), message,
        )
        is CbSftpResult.ProtocolError -> SftpResult.ProtocolError(message)
        is CbSftpResult.IoError -> SftpResult.IoError(cause)
    }

private fun SftpAttributes.toCb(): CbSftpAttributes =
    CbSftpAttributes(size, uid, gid, permissions, atime, mtime)

private fun CbSftpAttributes.toSftp(): SftpAttributes =
    SftpAttributes(size, uid, gid, permissions, atime, mtime)

/**
 * sshlib SftpClient → 介面 [SftpClient]（批五）。handle bytes 原樣
 * 保管在介面 handle 內，呼叫時重建 sshlib handle（其 constructor
 * internal，經反射不可行——改以 identity map 對回 sshlib handle 物件；
 * map 以介面 handle 為 key，close 時移除）。
 */
private class CbsshSftpClient(
    private val client: CbSftpClient,
) : SftpClient {
    override val protocolVersion: Int get() = client.protocolVersion
    override val isOpen: Boolean get() = client.isOpen

    private val handles =
        java.util.Collections.synchronizedMap(HashMap<SftpFileHandle, CbSftpFileHandle>())

    private fun wrap(handle: CbSftpFileHandle): SftpFileHandle {
        // sshlib handle 內容不可讀，以隨機 token 當介面 handle 內容，
        // 真 handle 只存在 map 裡（不外洩 server handle bytes）。
        val token = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val wrapped = SftpFileHandle(token)
        handles[wrapped] = handle
        return wrapped
    }

    private fun unwrap(handle: SftpFileHandle): CbSftpFileHandle? = handles[handle]

    private fun <T> unknownHandle(): SftpResult<T> = SftpResult.IoError(
        IllegalStateException("cbssh SFTP handle not issued by this client (closed?)"),
    )

    override suspend fun open(
        path: String,
        flags: Set<SftpOpenFlag>,
        attrs: SftpAttributes,
    ): SftpResult<SftpFileHandle> =
        client.open(
            path,
            flags.map { CbSftpOpenFlag.valueOf(it.name) }.toSet(),
            attrs.toCb(),
        ).mapSftp { wrap(it) }

    override suspend fun close(handle: SftpFileHandle): SftpResult<Unit> {
        val cbHandle = handles.remove(handle) ?: return unknownHandle()
        return client.close(cbHandle).mapSftp { }
    }

    override suspend fun read(
        handle: SftpFileHandle,
        offset: Long,
        length: Int,
    ): SftpResult<ByteArray?> {
        val cbHandle = unwrap(handle) ?: return unknownHandle()
        return client.read(cbHandle, offset, length).mapSftp { it }
    }

    override suspend fun write(
        handle: SftpFileHandle,
        offset: Long,
        data: ByteArray,
    ): SftpResult<Unit> {
        val cbHandle = unwrap(handle) ?: return unknownHandle()
        return client.write(cbHandle, offset, data).mapSftp { }
    }

    override suspend fun stat(path: String): SftpResult<SftpAttributes> =
        client.stat(path).mapSftp { it.toSftp() }

    override suspend fun lstat(path: String): SftpResult<SftpAttributes> =
        client.lstat(path).mapSftp { it.toSftp() }

    override suspend fun fstat(handle: SftpFileHandle): SftpResult<SftpAttributes> {
        val cbHandle = unwrap(handle) ?: return unknownHandle()
        return client.fstat(cbHandle).mapSftp { it.toSftp() }
    }

    override suspend fun setstat(
        path: String,
        attrs: SftpAttributes,
    ): SftpResult<Unit> = client.setstat(path, attrs.toCb()).mapSftp { }

    override suspend fun fsetstat(
        handle: SftpFileHandle,
        attrs: SftpAttributes,
    ): SftpResult<Unit> {
        val cbHandle = unwrap(handle) ?: return unknownHandle()
        return client.fsetstat(cbHandle, attrs.toCb()).mapSftp { }
    }

    override suspend fun opendir(path: String): SftpResult<SftpFileHandle> =
        client.opendir(path).mapSftp { wrap(it) }

    override suspend fun readdir(
        handle: SftpFileHandle,
    ): SftpResult<List<SftpDirectoryEntry>?> {
        val cbHandle = unwrap(handle) ?: return unknownHandle()
        return client.readdir(cbHandle).mapSftp { entries ->
            entries?.map { SftpDirectoryEntry(it.filename, it.longname, it.attrs.toSftp()) }
        }
    }

    override suspend fun mkdir(
        path: String,
        attrs: SftpAttributes,
    ): SftpResult<Unit> = client.mkdir(path, attrs.toCb()).mapSftp { }

    override suspend fun rmdir(path: String): SftpResult<Unit> =
        client.rmdir(path).mapSftp { }

    override suspend fun remove(path: String): SftpResult<Unit> =
        client.remove(path).mapSftp { }

    override suspend fun rename(
        oldPath: String,
        newPath: String,
    ): SftpResult<Unit> = client.rename(oldPath, newPath).mapSftp { }

    override suspend fun realpath(path: String): SftpResult<String> =
        client.realpath(path).mapSftp { it }

    override suspend fun readlink(path: String): SftpResult<String> =
        client.readlink(path).mapSftp { it }

    override suspend fun symlink(
        targetPath: String,
        linkPath: String,
    ): SftpResult<Unit> =
        // sshlib sends wire (linkpath, targetpath) spec order, but
        // OpenSSH sftp-server retained the reversed wire order
        // (targetpath, linkpath) and most servers follow it; swap
        // here so the wire matches OpenSSH (real sshd CI verified;
        // russh side does the same, see docs/SFTP.md).
        client.symlink(linkPath, targetPath).mapSftp { }

    override fun close() {
        handles.clear()
        client.close()
    }
}
