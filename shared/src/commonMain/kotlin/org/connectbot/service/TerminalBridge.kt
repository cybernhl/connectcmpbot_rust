package org.connectbot.service

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.connectbot.data.entity.Host
import org.connectbot.terminal.ui.DelKeyMode
import org.connectbot.terminal.ui.ProgressState
import org.connectbot.terminal.ui.TerminalEmulator
import org.connectbot.terminal.ui.TerminalEmulatorFactory
import org.connectbot.terminal.ui.ModifierManager
import org.connectbot.terminal.ui.DefaultModifierManager
import org.connectbot.transport.AbsTransport

data class AuthBanner(
    val id: Long,
    val sourceName: String,
    val message: String,
    val urls: List<String>,
    val languageTag: String?,
)

enum class DisconnectReason {
    UNKNOWN,
    USER_REQUESTED,
    NETWORK_LOST,
    HOST_DISCONNECTED,
    IO_ERROR,
    AUTHENTICATION_FAILURE
}

class TerminalBridge(
    val host: Host,
    private val onKeyboardInput: (ByteArray) -> Unit = {}
) {
    val terminalEmulator: TerminalEmulator = TerminalEmulatorFactory.create(
        initialRows = 24,
        initialCols = 80,
        onKeyboardInput = onKeyboardInput,
        onBell = { _bellEvents.tryEmit(Unit) },
        onProgressChange = { state, progress ->
            _progressState.value =
                if (state == ProgressState.HIDDEN) null else ProgressInfo(state, progress)
        }
    )

    private var transport: AbsTransport? = null

    fun setTransport(transport: AbsTransport) {
        this.transport = transport
        transport.bridge = this
    }

    fun startConnection() {
        connecting = true
        disconnected = false
        _connectionError.value = null
        _connectionState.value = BridgeConnectionState.Connecting
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val t = transport
                    ?: throw IllegalStateException("No transport for protocol ${host.protocol}")
                t.connect()
            } catch (e: Exception) {
                // 連線失敗必須顯示給使用者，不吞例外（0.0.T 前
                // 例外在 coroutine 裡無人接，畫面只剩空白終端機）。
                onConnectionError(e)
            }
        }
    }

    fun onConnected() {
        connecting = false
        isSessionOpen = true
        _connectionState.value = BridgeConnectionState.Connected
    }

    fun onConnectionError(error: Throwable) {
        connecting = false
        isSessionOpen = false
        disconnected = true
        val message = error.message?.takeIf { it.isNotBlank() }
            ?: error::class.simpleName ?: "Connection failed"
        _connectionError.value = message
        _connectionState.value = BridgeConnectionState.Disconnected(message)
        // 錯誤也寫進終端機畫面，使用者不用找 UI 橫幅才看得到。
        val text = "\r\n[Connection failed: $message]\r\n"
        val bytes = text.encodeToByteArray()
        terminalEmulator.writeInput(bytes, 0, bytes.size)
    }

    fun onDataReceived(buffer: ByteArray, offset: Int, length: Int) {
        terminalEmulator.writeInput(buffer, offset, length)
        // 最近輸出（診斷/Xvfb smoke marker 用，上限 8KB 文字）。
        val chunk = buffer.decodeToString(offset, offset + length)
        _recentOutput.value = (_recentOutput.value + chunk).takeLast(8192)
    }

    private val _connectionError = MutableStateFlow<String?>(null)
    /** 連線錯誤訊息（UI 橫幅顯示）；null 表示無錯誤。 */
    val connectionError: StateFlow<String?> = _connectionError.asStateFlow()

    private val _connectionState =
        MutableStateFlow<BridgeConnectionState>(BridgeConnectionState.Disconnected(null))
    val connectionState: StateFlow<BridgeConnectionState> = _connectionState.asStateFlow()

    private val _recentOutput = MutableStateFlow("")
    val recentOutput: StateFlow<String> = _recentOutput.asStateFlow()

    fun clearConnectionError() {
        _connectionError.value = null
    }

    private val _bellEvents = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 10)
    val bellEvents: SharedFlow<Unit> = _bellEvents.asSharedFlow()

    private val _networkStatusMessages = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 10)
    val networkStatusMessages: SharedFlow<String> = _networkStatusMessages.asSharedFlow()

    private val _authBanners = MutableStateFlow<List<AuthBanner>>(emptyList())
    val authBanners: StateFlow<List<AuthBanner>> = _authBanners.asStateFlow()

    data class ProgressInfo(val state: ProgressState, val progress: Int)
    private val _progressState = MutableStateFlow<ProgressInfo?>(null)
    val progressState: StateFlow<ProgressInfo?> = _progressState.asStateFlow()

    private val _fontSizeFlow = MutableStateFlow(12f)
    val fontSizeFlow: StateFlow<Float> = _fontSizeFlow.asStateFlow()

    private val _delKeyModeFlow = MutableStateFlow(DelKeyMode.Delete)
    val delKeyModeFlow: StateFlow<DelKeyMode> = _delKeyModeFlow.asStateFlow()

    var disconnected = false
    var connecting = false
    var isSessionOpen = false

    val promptManager = PromptManager()
    
    val keyHandler: ModifierManager = DefaultModifierManager()

    var fontFamily: String? = null
    var profileForceSizeRows: Int? = null
    var profileForceSizeColumns: Int? = null

    var onTextInputRequested: (() -> Unit)? = null

    fun injectString(string: String) {
        // TODO: Implement
    }

    fun dispatchDisconnect(reason: DisconnectReason) {
        disconnected = true
        connecting = false
        isSessionOpen = false
        if (_connectionState.value !is BridgeConnectionState.Disconnected) {
            _connectionState.value = BridgeConnectionState.Disconnected(
                _connectionError.value ?: reason.name
            )
        }
        promptManager.cancelPrompt()
    }

    fun closeTransport() {
        transport?.close()
    }

    fun increaseFontSize() {
        _fontSizeFlow.value += 1f
    }

    fun decreaseFontSize() {
        _fontSizeFlow.value = (_fontSizeFlow.value - 1f).coerceAtLeast(6f)
    }

    fun scanForURLs(): List<String> = emptyList()

    fun dismissAuthBanner(id: Long) {
        _authBanners.value = _authBanners.value.filter { it.id != id }
    }
    
    fun canFowardPorts(): Boolean = false
}

/** 連線狀態（UI 顯示與 smoke marker 用）。 */
sealed interface BridgeConnectionState {
    data object Connecting : BridgeConnectionState
    data object Connected : BridgeConnectionState
    data class Disconnected(val error: String?) : BridgeConnectionState
}

/**
 * 認證 prompt 請求。SSH callbacks（host key / password /
 * keyboard-interactive）以 suspend 方式等 UI 回應：
 * ConsoleScreen 觀察 [PromptManager.promptState] 跳對話框，
 * 使用者回應後呼叫 respondHostKey/respondPassword/
 * respondKeyboardInteractive 完成 Deferred，引擎繼續 handshake。
 * 0.0.T 前這裡是 placeholder，callbacks 根本沒接 UI，
 * host key 一律被拒、密碼一律 null，永遠連不上。
 */
sealed interface PromptRequest {
    data class HostKey(
        val hostname: String,
        val port: Int,
        val algorithm: String,
        val fingerprintSha256: String,
        /** true = 與 known-hosts 已記錄 key 不同（疑似 MITM/換機）。 */
        val keyChanged: Boolean = false,
    ) : PromptRequest

    data class Password(
        val hostname: String,
        val username: String,
    ) : PromptRequest

    data class KeyboardInteractive(
        val hostname: String,
        val name: String?,
        val instruction: String?,
        val prompts: List<PromptField>,
    ) : PromptRequest

    data class PromptField(val text: String, val echo: Boolean)
}

class PromptManager {
    private val _promptState = MutableStateFlow<PromptRequest?>(null)
    val promptState: StateFlow<PromptRequest?> = _promptState.asStateFlow()

    private var pending: CompletableDeferred<Any?>? = null

    /**
     * 送出 prompt 並掛起等 UI 回應（CompletableDeferred）；
     * 回傳 null 表示使用者取消/拒絕。SSH callbacks 經此
     * 把 PromptRequest 轉發 UI，UI 回應後 Deferred 完成、
     * 引擎繼續 handshake。
     */
    suspend fun requestPrompt(prompt: PromptRequest): Any? {
        val deferred = CompletableDeferred<Any?>()
        pending = deferred
        _promptState.value = prompt
        return try {
            deferred.await()
        } finally {
            if (pending === deferred) {
                pending = null
                _promptState.value = null
            }
        }
    }

    suspend fun requestHostKey(
        hostname: String,
        port: Int,
        algorithm: String,
        fingerprintSha256: String,
        keyChanged: Boolean = false,
    ): Boolean = requestPrompt(
        PromptRequest.HostKey(hostname, port, algorithm, fingerprintSha256, keyChanged)
    ) as? Boolean ?: false

    suspend fun requestPassword(hostname: String, username: String): String? =
        requestPrompt(PromptRequest.Password(hostname, username)) as? String

    suspend fun requestKeyboardInteractive(
        hostname: String,
        name: String?,
        instruction: String?,
        prompts: List<PromptRequest.PromptField>,
    ): List<String>? {
        @Suppress("UNCHECKED_CAST")
        return requestPrompt(
            PromptRequest.KeyboardInteractive(hostname, name, instruction, prompts)
        ) as? List<String>
    }

    fun cancelPrompt() {
        pending?.complete(null)
        pending = null
        _promptState.value = null
    }

    /** UI 回應 host key 確認（Yes=true / No=false）。 */
    fun respondHostKey(accepted: Boolean) {
        pending?.complete(accepted)
    }

    /** UI 回應密碼（Cancel=null）。 */
    fun respondPassword(password: String?) {
        pending?.complete(password)
    }

    /** UI 回應 keyboard-interactive 各欄位（Cancel=null）。 */
    fun respondKeyboardInteractive(answers: List<String>?) {
        pending?.complete(answers)
    }
}
