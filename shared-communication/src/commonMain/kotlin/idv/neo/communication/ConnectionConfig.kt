package idv.neo.communication

/**
 * 連線參數。由上層（shared UI / app）從自己的資料模型轉換而來，
 * 通訊層不認識 ConnectBot 的 Host entity。
 *
 * 認證欄位階段 1 先保留形狀，FakeTransport 不使用；
 * 階段 2 接 russh 時再依實際認證流程（password / publickey / keyboard-interactive）擴充，
 * 私鑰材料不應以明文字串長期停留在 config 裡，屆時改以 callback / provider 形式提供。
 */
data class ConnectionConfig(
    val protocol: CommunicationProtocol = CommunicationProtocol.SSH,
    val hostname: String,
    val port: Int = protocol.defaultPort,
    val username: String = "",
    /** TODO(階段2): 改為認證 provider，避免密碼明文停留在 config。 */
    val password: String? = null,
    val emulation: String = "xterm-256color",
    val columns: Int = 80,
    val rows: Int = 24,
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    /** 額外選項（對應舊 AbsTransport.setOptions 的形狀），實作可忽略不認識的鍵。 */
    val options: Map<String, String> = emptyMap(),
) {
    /** 預設暱稱形狀，沿用舊 transport 的 `username@hostname:port`。 */
    fun defaultNickname(): String = "$username@$hostname:$port"
}
