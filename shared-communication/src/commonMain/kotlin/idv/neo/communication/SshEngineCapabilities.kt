package idv.neo.communication

/**
 * 各引擎目前實作的 capability 集合（common 層可查，UI 灰選項用）。
 * 實作類別的 [SshTransport.capabilities] 必須與此一致；
 * 功能補上時先改這裡再改實作，避免 UI 與實作說法不一致。
 */
object SshEngineCapabilities {

    /** russh（JNI）目前範圍：認證三件套 + shell/PTY + keepalive + 壓縮。 */
    val RUSSH: Set<SshCapability> = setOf(
        SshCapability.AUTH_PASSWORD,
        SshCapability.AUTH_PUBLICKEY,
        SshCapability.AUTH_KEYBOARD_INTERACTIVE,
        SshCapability.KEEPALIVE_CONFIG,
        SshCapability.COMPRESSION,
    )

    /** cbssh 尚未接入（下一批）；接入前集合為空，不假裝支援。 */
    val CBSSH: Set<SshCapability> = emptySet()

    val FAKE: Set<SshCapability> = emptySet()

    fun of(engine: SshEngine): Set<SshCapability> = when (engine) {
        SshEngine.RUSSH -> RUSSH
        SshEngine.CBSSH -> CBSSH
        SshEngine.FAKE -> FAKE
    }
}
