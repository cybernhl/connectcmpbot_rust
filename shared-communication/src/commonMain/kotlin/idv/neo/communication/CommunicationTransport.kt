package idv.neo.communication

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 通訊層傳輸介面（byte-stream 形狀）。
 *
 * 設計原則：
 * - 只傳 raw bytes，不做 ANSI 解析、不做字串轉換；終端機解析是 UI 層（termlib）的事。
 * - 不依賴 ConnectBot 的 Host entity / TerminalBridge，避免通訊層反向依賴 UI 層；
 *   上層負責把自己的資料模型轉成 [ConnectionConfig]。
 * - 階段 1 只有 [FakeTransport] 實作；階段 2 以 russh 實作同一介面
 *   （JVM/Android 經 JNI，iOS 經 Kotlin/Native cinterop 接 Rust staticlib C ABI）。
 */
interface CommunicationTransport {

    /** 連線狀態流。 */
    val state: StateFlow<TransportState>

    /**
     * 遠端送來的 raw bytes。
     * 訂閱者應在 [connect] 前就開始收集，避免漏掉連線初期的 banner。
     */
    val incoming: SharedFlow<ByteArray>

    val isConnected: Boolean
        get() = state.value == TransportState.Connected

    val isSessionOpen: Boolean
        get() = state.value == TransportState.Connected

    /** 連線到目標主機。失敗時 state 轉為 [TransportState.Error] 並拋出例外。 */
    suspend fun connect(config: ConnectionConfig)

    /** 寫入 raw bytes（使用者輸入）。未連線時應直接忽略或拋錯，由實作決定並註明。 */
    fun write(data: ByteArray)

    /** 寫入單一字元（以 byte 計）。 */
    fun write(c: Int) {
        write(byteArrayOf(c.toByte()))
    }

    /** 沖出緩衝的寫入。無緩衝的實作可為 no-op。 */
    fun flush() {}

    /** 通知遠端終端機尺寸變更（SSH window-change）。 */
    fun resize(columns: Int, rows: Int, widthPx: Int = 0, heightPx: Int = 0)

    /** 關閉連線。可重複呼叫。 */
    fun close()
}

/** 連線狀態。 */
enum class TransportState {
    Disconnected,
    Connecting,
    Connected,
    Closed,
    Error,
}

/** 通訊協定與其預設 port。UI 層的協定清單以此為準，不另維護一份。 */
enum class CommunicationProtocol(
    val protocolName: String,
    val defaultPort: Int,
    val usesNetwork: Boolean,
) {
    SSH("ssh", 22, true),
    TELNET("telnet", 23, true),
    LOCAL("local", 0, false),
    ;

    companion object {
        fun fromProtocolName(name: String?): CommunicationProtocol? =
            entries.firstOrNull { it.protocolName == name }
    }
}
