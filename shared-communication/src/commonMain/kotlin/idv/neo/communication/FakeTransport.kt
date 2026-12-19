package idv.neo.communication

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
 * 用途：階段 1 讓 shared UI 在沒有 russh / cbssh 的情況下先跑通
 * HostList → Console → 打字 echo 的流程。階段 2 由 russh 實作取代，
 * 本類別保留給測試與 UI 預覽使用。
 */
class FakeTransport(
    private val banner: String = DEFAULT_BANNER,
) : CommunicationTransport {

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

    companion object {
        const val DEFAULT_BANNER: String =
            "FakeTransport: connected to {user}@{host} (no network, echo only)\r\n"
    }
}
