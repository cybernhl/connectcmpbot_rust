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
        CoroutineScope(Dispatchers.Default).launch {
            transport?.connect()
        }
    }

    fun onConnected() {
        connecting = false
        isSessionOpen = true
    }

    fun onDataReceived(buffer: ByteArray, offset: Int, length: Int) {
        terminalEmulator.writeInput(buffer, offset, length)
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
        isSessionOpen = false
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

class PromptManager {
    private val _promptState = MutableStateFlow<Any?>(null) // Placeholder for PromptRequest
    val promptState: StateFlow<Any?> = _promptState.asStateFlow()

    fun cancelPrompt() {
        _promptState.value = null
    }

    fun respond(response: Any) {
        _promptState.value = null
    }
}
