package idv.neo.communication.russh

import idv.neo.communication.CommunicationProtocol
import idv.neo.communication.ConnectionConfig
import idv.neo.communication.HostKeyInfo
import idv.neo.communication.KeyboardInteractivePrompt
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
import idv.neo.communication.SshProxy
import idv.neo.communication.SshTransport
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
 * keepalive 與壓縮可設定。Forwarding/X11/agent/SFTP/channel 額外開啟
 * 尚未暴露，呼叫時拋 [UnsupportedSshFeature]（engine=RUSSH），不假裝成功。
 *
 * 私鑰不進 Rust：publickey 認證經 [SshCallbacks.onSignatureRequest] 外包簽名。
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
    override val capabilities: Set<SshCapability> = SshEngineCapabilities.RUSSH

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

    private val nativeBridge: RusshNativeBridge by lazy { createRusshNativeBridge() }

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
        if (config.jumpHosts.isNotEmpty()) requireCapability(SshCapability.JUMP_HOST)
        when (config.proxy) {
            is SshProxy.Socks5 -> requireCapability(SshCapability.PROXY_SOCKS)
            is SshProxy.HttpConnect -> requireCapability(SshCapability.PROXY_HTTP)
            SshProxy.None -> Unit
        }
        if (config.cryptoPolicy != null) requireCapability(SshCapability.CRYPTO_POLICY_PRESET)
        if (config.algorithmOrder != idv.neo.communication.AlgorithmOrder()) {
            requireCapability(SshCapability.ALGORITHM_ORDER)
        }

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
        val h = handle
        handle = -1L
        if (h >= 0) nativeBridge.close(h)
        if (_state.value != TransportState.Closed) {
            _state.value = TransportState.Closed
        }
        if (!_exitInfo.isCompleted) _exitInfo.complete(null)
    }

    // ---- 尚未暴露的 SSH 專屬能力：明確拋不支援 ----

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

    override suspend fun requestX11(singleConnection: Boolean) {
        requireCapability(SshCapability.X11_FORWARDING)
    }

    override suspend fun requestAgentForwarding(provider: SshAgentProvider) {
        requireCapability(SshCapability.AGENT_FORWARDING)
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
        /** 此引擎的 capability（與 [SshEngineCapabilities.RUSSH] 一致）。 */
        val CAPABILITIES: Set<SshCapability> = SshEngineCapabilities.RUSSH

        init {
            check(CommunicationProtocol.SSH.defaultPort == 22)
        }
    }
}
