package idv.neo.communication.russh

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
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * russh 引擎實作（Rust russh，見 russh-ffi crate）：JVM/Android 經 JNI、
 * iOS 經 Kotlin/Native cinterop 接 Rust staticlib C ABI，平台差異只在
 * [RusshNativeBridge] actual，本類別三平台共用。
 *
 * 目前範圍：connect + host key 驗證回呼 + password / publickey（簽名外包）/
 * keyboard-interactive 認證 + PTY shell channel + resize + close，
 * keepalive 與壓縮可設定，批二便宜項：crypto preset 對照表
 * （FIPS 只清單符合、非認證；LEGACY/FIPS 發 policy warning）、
 * 演算法順序、rekey 門檻、IP version 位址族選擇，
 * channel 模型（批一）：[openChannel] 額外
 * channel 的 PTY/shell/exec/subsystem/env/signal，request 等 server
 * reply、被拒拋例外，及批三 forwarding + jump：local/remote port
 * forwarding、SOCKS5 dynamic（TCP CONNECT only，UDP ASSOCIATE/BIND
 * 明確拒絕）、jump host 多跳（每跳獨立認證/host key 驗證，錯誤
 * 歸因第幾跳），及批四認證補完：OpenSSH certificate 認證、host key
 * certificate（opt-in 廣告，CA 信任由 app 判斷）、hostkeys
 * extension 學習回報（prove 通過才報）、agent forwarding relay
 * （identities/sign only），外部 ssh-agent 認證 Desktop 限定
 * （Android/iOS 開啟明確拋 [UnsupportedSshFeature]），及批五
 * SFTP：openSftp 經 russh-sftp RawSftpSession（選型見
 * docs/SFTP.md），handle 制介面對齊 cbssh，及批六長尾：
 * X11 forwarding（Desktop 限定，x11-req + x11 channel relay 到
 * 本機 X server，fake cookie 產生、真 cookie app 提供才換）、
 * Unix socket forwarding 雙向（direct-streamlocal +
 * streamlocal-forward，Windows 無 UDS relay 呼叫拋錯）、proxy
 * 連出 SOCKS5/HTTP CONNECT（只套第一跳、目標交 proxy 解析）。
 * GSSAPI / FIDO2 / PIV 不支援且不假裝（見
 * [SshEngineCapabilities.RUSSH] 說明）；ed448 host key russh
 * 本體無此演算法。
 *
 * 私鑰不進 Rust：publickey/certificate 認證經
 * [SshCallbacks.onSignatureRequest] 外包簽名。
 *
 * @param defaultCallbacks 以 byte-stream [connect] 連線時用的回呼；
 *   預設全拒絕 host key（安全預設），app 應傳入自己的驗證邏輯，
 *   或改用 [connect] 的 SSH 參數版。
 */
@OptIn(ExperimentalEncodingApi::class)
class RusshTransport(
    private val defaultCallbacks: SshCallbacks? = null,
) : SshTransport {

    override val engine: SshEngine = SshEngine.RUSSH
    override val capabilities: Set<SshCapability> =
        SshEngineCapabilities.of(SshEngine.RUSSH)

    private val _state = MutableStateFlow(TransportState.Disconnected)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 256)
    override val incoming: SharedFlow<ByteArray> = _incoming.asSharedFlow()

    private val _connectionInfo = MutableStateFlow<SshConnectionInfo?>(null)
    override val connectionInfo: StateFlow<SshConnectionInfo?> = _connectionInfo.asStateFlow()

    private val _exitInfo = CompletableDeferred<SshExit?>()
    override val exitInfo: Deferred<SshExit?> = _exitInfo

    @Volatile
    private var handle: Long = -1L

    /** 本次連線的 policy warning（LEGACY/FIPS preset 合成），併入 connectionInfo。 */
    @Volatile
    private var policyWarnings: List<PolicyWarning> = emptyList()

    private val nativeBridge: RusshNativeBridge by lazy { createRusshNativeBridge() }

    private val channelsMutex = kotlinx.coroutines.sync.Mutex()
    private val openChannels = mutableSetOf<RusshChannel>()
    private val openForwardings = mutableSetOf<RusshForwarding>()
    private val openUnixForwardings = mutableSetOf<RusshUnixForwarding>()
    private val openSftpClients = mutableSetOf<RusshSftpClient>()

    /** 短臨界區（只動集合）；Rust callback thread 也會呼叫，故不用 suspend lock。 */
    private fun <T> synchronizedChannels(block: () -> T): T {
        while (!channelsMutex.tryLock()) {
            // 臨界區極短，短暫自旋即可。
        }
        try {
            return block()
        } finally {
            channelsMutex.unlock()
        }
    }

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
        // 不支援的設定明確回報，不默默忽略。
        // Jump 驗證對齊 cbssh：上限 32、endpoint 不可重複（cycle）。
        require(config.jumpHosts.size <= MAX_JUMP_HOSTS) {
            "jump chain too long: ${config.jumpHosts.size} > $MAX_JUMP_HOSTS"
        }
        val endpoints = config.jumpHosts.map { "${it.hostname}:${it.port}" } +
            "${config.base.hostname}:${config.base.port}"
        require(endpoints.distinct().size == endpoints.size) {
            "jump chain contains a cycle: $endpoints"
        }
        for (jump in config.jumpHosts) {
            require(jump.hostname.isNotBlank() && '\t' !in jump.hostname && '\n' !in jump.hostname) {
                "jump host hostname invalid: ${jump.hostname}"
            }
            require(jump.port in 1..65535) { "jump host port out of range: ${jump.port}" }
            require('\t' !in jump.username && '\n' !in jump.username) {
                "jump host username invalid"
            }
        }
        // 批六 proxy 連出：兩種都已接通，設定驗證明確拋錯。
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
        // 批六 GSSAPI 誠實標不支援：russh 只有協定層、無平台 GSS。
        if (config.gssapi) {
            throw UnsupportedSshFeature(
                SshCapability.AUTH_GSSAPI, engine, platform,
                "russh has only the gssapi-with-mic protocol layer " +
                    "(GssapiAuthenticator trait); no platform GSS mechanism " +
                    "(libgssapi_krb5/SSPI/JGSS) is bundled in russh-ffi",
            )
        }
        // 批四外部 agent：Desktop 才有 agent 可連，Android/iOS 明確不支援。
        if (config.externalAgent) {
            requireCapability(SshCapability.AUTH_EXTERNAL_AGENT)
            require(config.externalAgentSocket?.let { '\n' !in it && '\t' !in it } ?: true) {
                "externalAgentSocket invalid"
            }
        }
        // 批二設定驗證（對齊 cbssh validateConfig 形狀，明確拋錯）。
        require((config.keepaliveIntervalMs ?: 0) >= 0) { "keepaliveIntervalMs must be >= 0" }
        require((config.rekeyAfterMs ?: 0) >= 0) { "rekeyAfterMs must be >= 0" }
        require((config.rekeyAfterBytes ?: 0) >= 0) { "rekeyAfterBytes must be >= 0" }
        require((config.rekeyAfterBytes ?: 0) <= MAX_REKEY_BYTES) {
            "rekeyAfterBytes ${config.rekeyAfterBytes} exceeds russh limit $MAX_REKEY_BYTES (1GiB)"
        }
        val order = config.algorithmOrder
        for ((category, names) in listOf(
            "kex" to order.kex,
            "hostKey" to order.hostKey,
            "cipher" to order.cipher,
            "mac" to order.mac,
            "compression" to order.compression,
        )) {
            require(names.all { it.isNotBlank() && ',' !in it }) {
                "algorithmOrder.$category contains blank or comma-bearing name: $names"
            }
        }

        // preset warning 合成（cbssh LEGACY+warning 形狀；FIPS 註明非認證）。
        policyWarnings = when (config.cryptoPolicy) {
            CryptoPolicyPreset.LEGACY -> listOf(
                PolicyWarning(
                    code = "cryptoPolicy/legacy",
                    message = "LEGACY preset allows SHA-1 era algorithms " +
                        "(russh list limited to compiled-in algorithms; no 3des/aes-cbc)",
                )
            )
            CryptoPolicyPreset.FIPS -> listOf(
                PolicyWarning(
                    code = "cryptoPolicy/fips-list-only",
                    message = "FIPS preset restricts to FIPS-approved algorithm names only; " +
                        "this is not a FIPS-validated module",
                )
            )
            else -> emptyList()
        }
        policyWarnings.forEach { callbacks.onAlgorithmPolicyWarning(it) }

        _state.value = TransportState.Connecting
        try {
            val base = config.base
            val nativeCallbacks = BridgeCallbacks(callbacks)
            val h = withContext(russhIoDispatcher) {
                nativeBridge.connect(
                    host = base.hostname,
                    port = base.port,
                    username = base.username,
                    term = base.emulation,
                    columns = base.columns,
                    rows = base.rows,
                    widthPx = base.widthPx,
                    heightPx = base.heightPx,
                    keepaliveMs = config.keepaliveIntervalMs ?: 0L,
                    compression = config.compression,
                    cryptoPreset = config.cryptoPolicy?.name ?: "",
                    kexOrder = order.kex.joinToString(","),
                    hostKeyOrder = order.hostKey.joinToString(","),
                    cipherOrder = order.cipher.joinToString(","),
                    macOrder = order.mac.joinToString(","),
                    compressionOrder = order.compression.joinToString(","),
                    rekeyAfterMs = config.rekeyAfterMs ?: -1L,
                    rekeyAfterBytes = config.rekeyAfterBytes ?: -1L,
                    ipVersion = when (config.ipVersion) {
                        IpVersion.AUTO -> 0
                        IpVersion.V4 -> 1
                        IpVersion.V6 -> 2
                    },
                    jumpHosts = config.jumpHosts.joinToString("\n") { jump ->
                        "${jump.hostname}\t${jump.port}\t${jump.username}"
                    },
                    hostKeyCertificates = config.hostKeyCertificates,
                    externalAgent = config.externalAgent,
                    externalAgentSocket = config.externalAgentSocket ?: "",
                    proxyKind = when (config.proxy) {
                        SshProxy.None -> 0
                        is SshProxy.Socks5 -> 1
                        is SshProxy.HttpConnect -> 2
                    },
                    proxyHost = when (val proxy = config.proxy) {
                        SshProxy.None -> ""
                        is SshProxy.Socks5 -> proxy.host
                        is SshProxy.HttpConnect -> proxy.host
                    },
                    proxyPort = when (val proxy = config.proxy) {
                        SshProxy.None -> 0
                        is SshProxy.Socks5 -> proxy.port
                        is SshProxy.HttpConnect -> proxy.port
                    },
                    proxyUsername = when (val proxy = config.proxy) {
                        SshProxy.None -> ""
                        is SshProxy.Socks5 -> proxy.username ?: ""
                        is SshProxy.HttpConnect -> proxy.username ?: ""
                    },
                    proxyPassword = when (val proxy = config.proxy) {
                        SshProxy.None -> ""
                        is SshProxy.Socks5 -> proxy.password ?: ""
                        is SshProxy.HttpConnect -> proxy.password ?: ""
                    },
                    callbacks = nativeCallbacks,
                )
            }
            handle = h
            _state.value = TransportState.Connected
        } catch (e: Exception) {
            _state.value = TransportState.Error
            throw e
        }
    }

    override fun write(data: ByteArray) {
        val h = handle
        if (h < 0 || _state.value != TransportState.Connected) return
        nativeBridge.write(h, data)
    }

    override fun resize(columns: Int, rows: Int, widthPx: Int, heightPx: Int) {
        val h = handle
        if (h < 0) return
        nativeBridge.resize(h, columns, rows, widthPx, heightPx)
    }

    override fun close() {
        // 先關 forwarding 與額外 channel，再關 session。
        val forwardingsToClose =
            synchronizedChannels { openForwardings.toList().also { openForwardings.clear() } }
        forwardingsToClose.forEach { it.close() }
        val unixForwardingsToClose =
            synchronizedChannels { openUnixForwardings.toList().also { openUnixForwardings.clear() } }
        unixForwardingsToClose.forEach { it.close() }
        val channelsToClose = synchronizedChannels { openChannels.toList().also { openChannels.clear() } }
        channelsToClose.forEach { it.close() }
        val sftpToClose = synchronizedChannels { openSftpClients.toList().also { openSftpClients.clear() } }
        sftpToClose.forEach { it.close() }
        val h = handle
        handle = -1L
        if (h >= 0) nativeBridge.close(h)
        if (_state.value != TransportState.Closed) {
            _state.value = TransportState.Closed
        }
        if (!_exitInfo.isCompleted) _exitInfo.complete(null)
    }

    // ---- Channel 模型（批一地基）----

    override suspend fun openChannel(): SshChannel {
        requireCapability(SshCapability.MULTI_CHANNEL)
        val h = handle
        check(h >= 0 && _state.value == TransportState.Connected) {
            "russh openChannel before connect"
        }
        // channel 物件先建（id 後填）：server 若立刻關 channel，
        // callback 不會碰到未初始化的 lateinit。
        val channel = RusshChannel()
        val callbacks = object : RusshChannelCallbacks {
            override fun onData(data: ByteArray) = channel.onData(data)
            override fun onStderr(data: ByteArray) = channel.onStderr(data)
            override fun onExit(
                status: Int,
                signal: String?,
                coreDumped: Boolean,
                message: String?,
            ) = channel.onExit(status, signal, coreDumped, message)

            override fun onClosed(error: String?) = channel.onClosed(error)
        }
        channel.channelId = withContext(russhIoDispatcher) {
            nativeBridge.openChannel(h, callbacks)
        }
        synchronizedChannels { openChannels.add(channel) }
        return channel
    }

    /**
     * 額外 session channel。request 類方法等 server reply、被拒拋例外；
     * stdout/stderr 分流，exitInfo 在 exit-status/exit-signal 或 channel
     * 關閉時完成。
     */
    private inner class RusshChannel : SshChannel {
        @Volatile
        var channelId: Long = -1L
        private val _stdout = MutableSharedFlow<ByteArray>(extraBufferCapacity = 256)
        override val stdout: SharedFlow<ByteArray> = _stdout.asSharedFlow()

        private val _stderr = MutableSharedFlow<ByteArray>(extraBufferCapacity = 256)
        override val stderr: SharedFlow<ByteArray> = _stderr.asSharedFlow()

        private val _exitInfo = CompletableDeferred<SshExit?>()
        override val exitInfo: Deferred<SshExit?> = _exitInfo

        @Volatile
        private var closed = false

        fun onData(data: ByteArray) {
            _stdout.tryEmit(data)
        }

        fun onStderr(data: ByteArray) {
            _stderr.tryEmit(data)
        }

        fun onExit(status: Int, signal: String?, coreDumped: Boolean, message: String?) {
            if (!_exitInfo.isCompleted) {
                _exitInfo.complete(
                    if (signal != null) {
                        SshExit.Signal(signal, coreDumped, message ?: "")
                    } else {
                        SshExit.Status(status)
                    }
                )
            }
        }

        fun onClosed(error: String?) {
            closed = true
            synchronizedChannels { openChannels.remove(this) }
            if (!_exitInfo.isCompleted) _exitInfo.complete(null)
        }

        private fun checkOpen() {
            check(!closed) { "russh channel already closed" }
        }

        override suspend fun requestPty(
            term: String,
            columns: Int,
            rows: Int,
            widthPx: Int,
            heightPx: Int,
        ) {
            checkOpen()
            withContext(russhIoDispatcher) {
                nativeBridge.channelRequestPty(channelId, term, columns, rows, widthPx, heightPx)
            }
        }

        override fun resize(columns: Int, rows: Int, widthPx: Int, heightPx: Int) {
            if (closed) return
            nativeBridge.channelResize(channelId, columns, rows, widthPx, heightPx)
        }

        override suspend fun requestShell() {
            checkOpen()
            withContext(russhIoDispatcher) { nativeBridge.channelRequestShell(channelId) }
        }

        override suspend fun exec(command: String) {
            checkOpen()
            withContext(russhIoDispatcher) { nativeBridge.channelExec(channelId, command) }
        }

        override suspend fun requestSubsystem(name: String) {
            checkOpen()
            withContext(russhIoDispatcher) {
                nativeBridge.channelRequestSubsystem(channelId, name)
            }
        }

        override suspend fun setEnv(name: String, value: String) {
            checkOpen()
            withContext(russhIoDispatcher) { nativeBridge.channelSetEnv(channelId, name, value) }
        }

        override suspend fun sendSignal(signalName: String) {
            checkOpen()
            withContext(russhIoDispatcher) { nativeBridge.channelSignal(channelId, signalName) }
        }

        override fun write(data: ByteArray) {
            if (closed) return
            nativeBridge.channelWrite(channelId, data)
        }

        override fun eof() {
            if (closed) return
            nativeBridge.channelEof(channelId)
        }

        override fun close() {
            if (closed) {
                if (!_exitInfo.isCompleted) _exitInfo.complete(null)
                return
            }
            closed = true
            synchronizedChannels { openChannels.remove(this) }
            nativeBridge.channelClose(channelId)
            if (!_exitInfo.isCompleted) _exitInfo.complete(null)
        }
    }

    // ---- Forwarding（批三）：local / remote / SOCKS5 dynamic ----

    private fun validateProxy(host: String, port: Int, username: String?, password: String?) {
        require(host.isNotBlank()) { "proxy host is blank" }
        require(port in 1..65535) { "proxy port out of range: $port" }
        require((username?.length ?: 0) <= 255) { "proxy username too long" }
        require((password?.length ?: 0) <= 255) { "proxy password too long" }
        require(password == null || username != null) {
            "proxy password without username"
        }
    }

    private fun checkConnectedForForward() {
        check(handle >= 0 && _state.value == TransportState.Connected) {
            "russh forwarding before connect"
        }
    }

    private fun validateForward(bindPort: Int, destHost: String?, destPort: Int?) {
        require(bindPort in 0..65535) { "forward bindPort out of range: $bindPort" }
        if (destHost != null) {
            require(destHost.isNotBlank()) { "forward destHost is blank" }
        }
        if (destPort != null) {
            require(destPort in 1..65535) { "forward destPort out of range: $destPort" }
        }
    }

    private fun registerForwarding(result: LongArray): SshForwarding {
        check(result.size == 2) { "russh forward result malformed" }
        val forwarding = RusshForwarding(result[0], result[1].toInt())
        synchronizedChannels { openForwardings.add(forwarding) }
        return forwarding
    }

    override suspend fun forwardLocal(
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): SshForwarding {
        requireCapability(SshCapability.FORWARD_LOCAL)
        checkConnectedForForward()
        validateForward(bindPort, destHost, destPort)
        val h = handle
        return registerForwarding(
            withContext(russhIoDispatcher) {
                nativeBridge.forwardLocal(h, bindAddress, bindPort, destHost, destPort)
            }
        )
    }

    override suspend fun forwardRemote(
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): SshForwarding {
        requireCapability(SshCapability.FORWARD_REMOTE)
        checkConnectedForForward()
        validateForward(bindPort, destHost, destPort)
        val h = handle
        return registerForwarding(
            withContext(russhIoDispatcher) {
                nativeBridge.forwardRemote(h, bindAddress, bindPort, destHost, destPort)
            }
        )
    }

    /**
     * SOCKS5 dynamic forwarding（ffi 自寫 server）：TCP CONNECT only
     * （IPv4/domain/IPv6，domain 交 SSH server 解析）、no-auth only；
     * UDP ASSOCIATE 與 BIND 明確拒絕（REP=7），不假裝支援。
     */
    override suspend fun forwardDynamic(bindAddress: String, bindPort: Int): SshForwarding {
        requireCapability(SshCapability.FORWARD_DYNAMIC_SOCKS5)
        checkConnectedForForward()
        validateForward(bindPort, null, null)
        val h = handle
        return registerForwarding(
            withContext(russhIoDispatcher) {
                nativeBridge.forwardDynamic(h, bindAddress, bindPort)
            }
        )
    }

    /** Port forwarding handle；close 後停止新連線，進行中 relay 自行結束。 */
    private inner class RusshForwarding(
        private val forwardId: Long,
        override val boundPort: Int,
    ) : SshForwarding {
        @Volatile
        private var closed = false

        override fun close() {
            if (closed) return
            closed = true
            synchronizedChannels { openForwardings.remove(this) }
            nativeBridge.forwardClose(forwardId)
        }
    }

    // ---- X11 / Unix socket forwarding（批六）----

    /**
     * X11 forwarding（Desktop 限定）：主 channel 送 x11-req，
     * server 開 x11 channel 時 ffi relay 到本機 X server。
     * Android/iOS capability 無此項，明確拋 [UnsupportedSshFeature]。
     */
    override suspend fun requestX11(
        singleConnection: Boolean,
        display: String?,
        authCookie: String?,
    ) {
        requireCapability(SshCapability.X11_FORWARDING)
        val h = handle
        check(h >= 0 && _state.value == TransportState.Connected) {
            "russh requestX11 before connect"
        }
        require(authCookie == null || authCookie.matches(Regex("[0-9a-fA-F]{32}"))) {
            "X11 authCookie must be 32 hex characters (16 bytes)"
        }
        withContext(russhIoDispatcher) {
            nativeBridge.requestX11(h, singleConnection, display ?: "", authCookie ?: "")
        }
    }

    override suspend fun forwardUnixLocal(
        localSocketPath: String,
        remoteSocketPath: String,
    ): SshUnixForwarding {
        requireCapability(SshCapability.FORWARD_UNIX_SOCKET)
        checkConnectedForForward()
        validateUnixPath(localSocketPath, "local")
        validateUnixPath(remoteSocketPath, "remote")
        val h = handle
        val result = withContext(russhIoDispatcher) {
            nativeBridge.forwardUnixLocal(h, localSocketPath, remoteSocketPath)
        }
        return registerUnixForwarding(result, localSocketPath, remoteSocketPath)
    }

    override suspend fun forwardUnixRemote(
        remoteSocketPath: String,
        localSocketPath: String,
    ): SshUnixForwarding {
        requireCapability(SshCapability.FORWARD_UNIX_SOCKET)
        checkConnectedForForward()
        validateUnixPath(remoteSocketPath, "remote")
        validateUnixPath(localSocketPath, "local")
        val h = handle
        val result = withContext(russhIoDispatcher) {
            nativeBridge.forwardUnixRemote(h, remoteSocketPath, localSocketPath)
        }
        return registerUnixForwarding(result, localSocketPath, remoteSocketPath)
    }

    private fun validateUnixPath(path: String, role: String) {
        require(path.isNotBlank()) { "unix forward $role socket path is blank" }
        require(!path.startsWith("@")) {
            "unix forward $role abstract socket path not supported: $path"
        }
        require(path.encodeToByteArray().size < 104) {
            "unix forward $role socket path too long (>= 104 bytes): $path"
        }
    }

    private fun registerUnixForwarding(
        result: LongArray,
        localSocketPath: String,
        remoteSocketPath: String,
    ): SshUnixForwarding {
        check(result.size == 2) { "russh unix forward result malformed" }
        val forwarding = RusshUnixForwarding(result[0], localSocketPath, remoteSocketPath)
        synchronizedChannels { openUnixForwardings.add(forwarding) }
        return forwarding
    }

    /** Unix forwarding handle；close 共用 ffi forwardClose。 */
    private inner class RusshUnixForwarding(
        private val forwardId: Long,
        override val localSocketPath: String,
        override val remoteSocketPath: String,
    ) : SshUnixForwarding {
        @Volatile
        private var closed = false

        override fun close() {
            if (closed) return
            closed = true
            synchronizedChannels { openUnixForwardings.remove(this) }
            nativeBridge.forwardClose(forwardId)
        }
    }

    /**
     * Agent forwarding（批四）：provider 裝上後送 auth-agent-req，
     * server 被拒/逾時拋例外。server 之後開 agent channel 時由 ffi
     * relay identities/sign 給 provider（add/remove/lock/extension
     * 一律 agent failure，對齊 cbssh provider 形狀）。重複呼叫取代
     * provider。jump hop 不會拿到 provider（只有最終目標）。
     */
    override suspend fun requestAgentForwarding(provider: SshAgentProvider) {
        requireCapability(SshCapability.AGENT_FORWARDING)
        val h = handle
        check(h >= 0 && _state.value == TransportState.Connected) {
            "russh requestAgentForwarding before connect"
        }
        val agentCallbacks = object : RusshAgentCallbacks {
            @Volatile
            private var knownKeys: List<idv.neo.communication.AuthKey> = emptyList()

            override fun agentIdentities(): Array<String> = runBlockingBridge {
                val keys = provider.identities()
                knownKeys = keys
                keys.map { key ->
                    val blob = Base64.encode(key.publicKeyBlob)
                    val comment = (key.comment ?: "").replace('\t', ' ').replace('\n', ' ')
                    "${key.id}\t${key.algorithm}\t$blob\t${key.kind.name}\t$comment"
                }.toTypedArray()
            }

            override fun agentSign(keyId: String, data: ByteArray): ByteArray? =
                runBlockingBridge {
                    // relay 以 blob 對回 id；快取沒有就重列 identities。
                    var key = knownKeys.firstOrNull { it.id == keyId }
                    if (key == null) {
                        knownKeys = provider.identities()
                        key = knownKeys.firstOrNull { it.id == keyId }
                    }
                    key?.let { provider.sign(it, data) }
                }
        }
        withContext(russhIoDispatcher) {
            nativeBridge.requestAgentForwarding(h, agentCallbacks)
        }
    }

    // ---- SFTP（批五）：russh-sftp RawSftpSession，codec 見 RusshSftpCodec ----

    override suspend fun openSftp(): SftpResult<SftpClient> {
        requireCapability(SshCapability.SFTP)
        val h = handle
        check(h >= 0 && _state.value == TransportState.Connected) {
            "russh openSftp before connect"
        }
        return try {
            val result = withContext(russhIoDispatcher) { nativeBridge.openSftp(h) }
            check(result.size == 2) { "russh openSftp result malformed" }
            val client = RusshSftpClient(result[0], result[1].toInt())
            synchronizedChannels { openSftpClients.add(client) }
            SftpResult.Success(client)
        } catch (e: Exception) {
            sftpError(e)
        }
    }

    /** ffi 例外訊息前綴 → [SftpResult] 三分類（見 RusshSftpCodec）。 */
    private fun <T> sftpError(e: Exception): SftpResult<T> {
        val message = e.message ?: e.toString()
        return when {
            message.startsWith("SFTP_STATUS\t") -> {
                val parts = message.split('\t', limit = 3)
                val code = parts.getOrNull(1)?.toIntOrNull() ?: SftpStatusCode.FAILURE.code
                SftpResult.ServerError(
                    SftpStatusCode.fromCode(code),
                    parts.getOrNull(2) ?: message,
                )
            }
            message.startsWith("SFTP_PROTOCOL\t") ->
                SftpResult.ProtocolError(message.removePrefix("SFTP_PROTOCOL\t"))
            message.startsWith("SFTP_IO\t") ->
                SftpResult.IoError(Exception(message.removePrefix("SFTP_IO\t"), e))
            else -> SftpResult.IoError(e)
        }
    }

    private inner class RusshSftpClient(
        private val sftpId: Long,
        override val protocolVersion: Int,
    ) : SftpClient {
        @Volatile
        private var closed = false

        override val isOpen: Boolean get() = !closed

        private suspend fun <T> request(
            build: RusshSftpCodec.Writer.() -> Unit,
            decode: (RusshSftpCodec.Reader) -> T,
        ): SftpResult<T> {
            if (closed) {
                return SftpResult.IoError(
                    IllegalStateException("russh SFTP client already closed"),
                )
            }
            return try {
                val payload = RusshSftpCodec.Writer().apply(build).build()
                val response = withContext(russhIoDispatcher) {
                    nativeBridge.sftpRequest(sftpId, payload)
                }
                SftpResult.Success(decode(RusshSftpCodec.Reader(response)))
            } catch (e: Exception) {
                sftpError(e)
            }
        }

        override suspend fun open(
            path: String,
            flags: Set<SftpOpenFlag>,
            attrs: SftpAttributes,
        ): SftpResult<SftpFileHandle> = request(
            {
                u8(RusshSftpCodec.OP_OPEN).string(path)
                    .u32(flags.fold(0) { acc, flag -> acc or flag.value })
                    .attrs(attrs)
            },
            { SftpFileHandle(it.bytes()) },
        )

        override suspend fun close(handle: SftpFileHandle): SftpResult<Unit> =
            request(
                { u8(RusshSftpCodec.OP_CLOSE_HANDLE).bytes(handle.handle) },
                { },
            )

        override suspend fun read(
            handle: SftpFileHandle,
            offset: Long,
            length: Int,
        ): SftpResult<ByteArray?> {
            require(offset >= 0) { "SFTP read offset must be >= 0: $offset" }
            require(length in 1..MAX_SFTP_IO_BYTES) {
                "SFTP read length out of range: $length (max $MAX_SFTP_IO_BYTES)"
            }
            return request(
                {
                    u8(RusshSftpCodec.OP_READ).bytes(handle.handle)
                        .i64(offset).u32(length)
                },
                { reader -> if (reader.u8() == 1) null else reader.bytes() },
            )
        }

        override suspend fun write(
            handle: SftpFileHandle,
            offset: Long,
            data: ByteArray,
        ): SftpResult<Unit> {
            require(offset >= 0) { "SFTP write offset must be >= 0: $offset" }
            require(data.size <= MAX_SFTP_IO_BYTES) {
                "SFTP write chunk too large: ${data.size} (max $MAX_SFTP_IO_BYTES, chunk it)"
            }
            return request(
                {
                    u8(RusshSftpCodec.OP_WRITE).bytes(handle.handle)
                        .i64(offset).bytes(data)
                },
                { },
            )
        }

        override suspend fun stat(path: String): SftpResult<SftpAttributes> =
            request(
                { u8(RusshSftpCodec.OP_STAT).string(path) },
                { it.attrs() },
            )

        override suspend fun lstat(path: String): SftpResult<SftpAttributes> =
            request(
                { u8(RusshSftpCodec.OP_LSTAT).string(path) },
                { it.attrs() },
            )

        override suspend fun fstat(
            handle: SftpFileHandle,
        ): SftpResult<SftpAttributes> = request(
            { u8(RusshSftpCodec.OP_FSTAT).bytes(handle.handle) },
            { it.attrs() },
        )

        override suspend fun setstat(
            path: String,
            attrs: SftpAttributes,
        ): SftpResult<Unit> = request(
            { u8(RusshSftpCodec.OP_SETSTAT).string(path).attrs(attrs) },
            { },
        )

        override suspend fun fsetstat(
            handle: SftpFileHandle,
            attrs: SftpAttributes,
        ): SftpResult<Unit> = request(
            { u8(RusshSftpCodec.OP_FSETSTAT).bytes(handle.handle).attrs(attrs) },
            { },
        )

        override suspend fun opendir(path: String): SftpResult<SftpFileHandle> =
            request(
                { u8(RusshSftpCodec.OP_OPENDIR).string(path) },
                { SftpFileHandle(it.bytes()) },
            )

        override suspend fun readdir(
            handle: SftpFileHandle,
        ): SftpResult<List<SftpDirectoryEntry>?> = request(
            { u8(RusshSftpCodec.OP_READDIR).bytes(handle.handle) },
            { reader -> if (reader.u8() == 1) null else reader.entries() },
        )

        override suspend fun mkdir(
            path: String,
            attrs: SftpAttributes,
        ): SftpResult<Unit> = request(
            { u8(RusshSftpCodec.OP_MKDIR).string(path).attrs(attrs) },
            { },
        )

        override suspend fun rmdir(path: String): SftpResult<Unit> =
            request({ u8(RusshSftpCodec.OP_RMDIR).string(path) }, { })

        override suspend fun remove(path: String): SftpResult<Unit> =
            request({ u8(RusshSftpCodec.OP_REMOVE).string(path) }, { })

        override suspend fun rename(
            oldPath: String,
            newPath: String,
        ): SftpResult<Unit> = request(
            { u8(RusshSftpCodec.OP_RENAME).string(oldPath).string(newPath) },
            { },
        )

        override suspend fun realpath(path: String): SftpResult<String> =
            request(
                { u8(RusshSftpCodec.OP_REALPATH).string(path) },
                { it.string() },
            )

        override suspend fun readlink(path: String): SftpResult<String> =
            request(
                { u8(RusshSftpCodec.OP_READLINK).string(path) },
                { it.string() },
            )

        override suspend fun symlink(
            targetPath: String,
            linkPath: String,
        ): SftpResult<Unit> = request(
            // codec 欄位序 target,link（介面序）；ffi 以此序送出
            // OpenSSH wire 慣例（targetpath 先），勿在這裡交換。
            { u8(RusshSftpCodec.OP_SYMLINK).string(targetPath).string(linkPath) },
            { },
        )

        override fun close() {
            if (closed) return
            closed = true
            synchronizedChannels { openSftpClients.remove(this) }
            nativeBridge.sftpClose(sftpId)
        }
    }

    /** Rust 同步回呼 → suspend [SshCallbacks] 橋接（runBlocking 在 tokio thread 上）。 */
    private inner class BridgeCallbacks(
        private val callbacks: SshCallbacks,
    ) : RusshNativeCallbacks {

        @Volatile
        private var knownKeys: List<idv.neo.communication.AuthKey> = emptyList()

        override fun onData(data: ByteArray) {
            _incoming.tryEmit(data)
        }

        override fun onStderr(data: ByteArray) {
            // 主 shell 的 stderr 與 stdout 同進終端機（PTY 下本來就合流）。
            _incoming.tryEmit(data)
        }

        override fun onExit(status: Int, signal: String?, coreDumped: Boolean, message: String?) {
            if (!_exitInfo.isCompleted) {
                _exitInfo.complete(
                    if (signal != null) {
                        SshExit.Signal(signal, coreDumped, message ?: "")
                    } else {
                        SshExit.Status(status)
                    }
                )
            }
        }

        override fun onClosed(error: String?) {
            if (_state.value == TransportState.Connected) {
                _state.value = if (error != null) TransportState.Error else TransportState.Closed
            }
            if (!_exitInfo.isCompleted) _exitInfo.complete(null)
        }

        override fun verifyHostKey(
            hostname: String,
            port: Int,
            algorithm: String,
            opensshKey: String,
            fingerprintSha256: String,
            isCertificate: Boolean,
        ): Boolean = runBlockingBridge {
            val blob = opensshKey.split(' ').getOrNull(1)
                ?.let { runCatching { Base64.decode(it) }.getOrNull() }
                ?: ByteArray(0)
            callbacks.verifyHostKey(
                hostname,
                port,
                HostKeyInfo(
                    algorithm = algorithm,
                    encoded = blob,
                    fingerprintSha256 = fingerprintSha256,
                    isCertificate = isCertificate,
                ),
            )
        }

        override fun onBanner(message: String) {
            runBlockingBridge { callbacks.onBanner(message) }
        }

        override fun onAuthMethods(methods: Array<String>) {
            runBlockingBridge { callbacks.onAuthMethodsAvailable(methods.toSet()) }
        }

        override fun onConnectionInfo(
            kex: String,
            hostKey: String,
            cipher: String,
            mac: String,
            compression: String,
        ) {
            _connectionInfo.value = SshConnectionInfo(
                engine = SshEngine.RUSSH,
                platform = platform,
                kexAlgorithm = kex,
                hostKeyAlgorithm = hostKey,
                cipherAlgorithm = cipher,
                macAlgorithm = mac,
                compressionAlgorithm = compression,
                postQuantumKex = kex.contains("mlkem") || kex.contains("sntrup"),
                policyWarnings = policyWarnings,
            )
        }

        override fun passwordNeeded(hostname: String, username: String): String? =
            runBlockingBridge { callbacks.onPasswordNeeded(hostname, username) }

        override fun publicKeysNeeded(hostname: String, username: String): Array<String> =
            runBlockingBridge {
                val keys = callbacks.onPublicKeysNeeded(hostname, username)
                knownKeys = keys
                keys.map { key ->
                    val blob = Base64.encode(key.publicKeyBlob)
                    "${key.id}\t${key.algorithm}\t$blob\t${key.kind.name}"
                }.toTypedArray()
            }

        override fun signRequest(keyId: String, data: ByteArray): ByteArray? =
            runBlockingBridge {
                // 以 id 對回先前列出的 AuthKey；找不到就無法簽名。
                val key = knownKeys.firstOrNull { it.id == keyId } ?: return@runBlockingBridge null
                callbacks.onSignatureRequest(key, data)
            }

        override fun onHostKeysUpdated(added: Array<String>, removed: Array<String>) {
            fun parse(entries: Array<String>): List<HostKeyInfo> = entries.mapNotNull { entry ->
                val parts = entry.split('\t')
                if (parts.size < 4) return@mapNotNull null
                HostKeyInfo(
                    algorithm = parts[0],
                    encoded = runCatching { Base64.decode(parts[1]) }.getOrNull()
                        ?: return@mapNotNull null,
                    fingerprintSha256 = parts[2],
                    isCertificate = parts[3] == "1",
                )
            }
            runBlockingBridge {
                callbacks.onHostKeysUpdated(parse(added), parse(removed))
            }
        }

        override fun keyboardInteractive(
            hostname: String,
            name: String?,
            instruction: String?,
            prompts: Array<String>,
            echo: BooleanArray,
        ): Array<String>? = runBlockingBridge {
            callbacks.onKeyboardInteractive(
                hostname,
                name,
                instruction,
                prompts.mapIndexed { i, text ->
                    KeyboardInteractivePrompt(text, echo.getOrElse(i) { true })
                },
            )?.toTypedArray()
        }
    }

    companion object {
        /**
         * 此引擎的 capability（三平台共通集；Desktop 另加外部
         * agent，見 [SshEngineCapabilities.of]）。
         */
        val CAPABILITIES: Set<SshCapability> = SshEngineCapabilities.RUSSH

        /** russh Limits 資料量上限（1GiB，nonce reuse 防護）。 */
        const val MAX_REKEY_BYTES: Long = 1L shl 30

        /** Jump chain 上限（對齊 cbssh）。 */
        const val MAX_JUMP_HOSTS: Int = 32

        /** 單次 SFTP read/write 上限（server packet 上限內的安全值）。 */
        const val MAX_SFTP_IO_BYTES: Int = 256 * 1024

        init {
            check(CommunicationProtocol.SSH.defaultPort == 22)
        }
    }
}
