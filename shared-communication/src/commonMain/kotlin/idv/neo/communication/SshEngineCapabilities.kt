package idv.neo.communication

/**
 * 各引擎目前實作的 capability 集合（common 層可查，UI 灰選項用）。
 * 實作類別的 [SshTransport.capabilities] 必須與此一致；
 * 功能補上時先改這裡再改實作，避免 UI 與實作說法不一致。
 */
object SshEngineCapabilities {

    /**
     * russh 目前範圍：認證三件套 + shell/PTY + keepalive + 壓縮，
     * 加 channel 模型（批一地基，0.0.Y）：多 channel 與
     * exec/subsystem/env/signal，request 等 server reply、被拒拋例外
     * （signal 協定上無 reply，只保證送出）；加批二便宜項（0.0.Z）：
     * crypto preset 對照表（FIPS 只清單符合、非認證）、演算法順序、
     * rekey 門檻、IP version 位址族選擇；加批三 forwarding + jump
     * （0.A.A）：local/remote port forwarding、SOCKS5 dynamic
     * （ffi 自寫 server，TCP CONNECT only，UDP ASSOCIATE/BIND 明確
     * 拒絕 REP=7、no-auth only）、jump host 多跳（上限 32，錯誤
     * 歸因第幾跳）；加批四認證補完（0.A.B）：OpenSSH certificate
     * 認證（簽名外包 app callback）、host key certificate（opt-in
     * 廣告，CA 信任由 app 在 verifyHostKey 判斷）、hostkeys
     * extension 學習（prove 驗證通過才回報 onHostKeysUpdated）、
     * agent forwarding relay（identities/sign only，add/remove/
     * lock/extension 回 agent failure）；加批五 SFTP（0.A.C）：
     * openSftp handle 制介面（russh-sftp RawSftpSession，見
     * docs/SFTP.md 選型），list/stat/read/write/mkdir/remove/
     * rename 等核心全接，錯誤以 SftpResult 結構化回報。
     *
     * 這是三平台共通集（23 項）。外部 ssh-agent 認證只有 Desktop
     * 有 agent 可連，另見 [RUSSH_DESKTOP]；Android/iOS 開啟
     * externalAgent 明確拋 UnsupportedSshFeature，不假裝支援。
     */
    val RUSSH: Set<SshCapability> = setOf(
        SshCapability.JUMP_HOST,
        SshCapability.IP_VERSION_SELECT,
        SshCapability.AUTH_PASSWORD,
        SshCapability.AUTH_PUBLICKEY,
        SshCapability.AUTH_KEYBOARD_INTERACTIVE,
        SshCapability.CRYPTO_POLICY_PRESET,
        SshCapability.ALGORITHM_ORDER,
        SshCapability.CHANNEL_EXEC,
        SshCapability.CHANNEL_SUBSYSTEM,
        SshCapability.CHANNEL_ENV,
        SshCapability.CHANNEL_SIGNAL,
        SshCapability.FORWARD_LOCAL,
        SshCapability.FORWARD_REMOTE,
        SshCapability.FORWARD_DYNAMIC_SOCKS5,
        SshCapability.COMPRESSION,
        SshCapability.KEEPALIVE_CONFIG,
        SshCapability.REKEY_CONFIG,
        SshCapability.MULTI_CHANNEL,
        SshCapability.AUTH_CERTIFICATE,
        SshCapability.HOSTKEY_CERTIFICATE,
        SshCapability.HOSTKEY_UPDATE_LEARNING,
        SshCapability.AGENT_FORWARDING,
        SshCapability.SFTP,
    )

    /**
     * russh Desktop 集（24 項）：共通集 + 外部 ssh-agent 認證
     * （unix UDS/SSH_AUTH_SOCK、Windows named pipe/Pageant）。
     */
    val RUSSH_DESKTOP: Set<SshCapability> = RUSSH + SshCapability.AUTH_EXTERNAL_AGENT

    /**
     * cbssh（ConnectBot sshlib 0.6.15，純 JVM jar，Android/Desktop 共用）。
     * 只標真接通的：X11 / channel signal（sshlib 無 API）、proxy 連線、
     * 外部 ssh-agent 認證、PIV、GSSAPI、unix socket forwarding 未接。
     * SFTP 批五（0.A.C）接 sshlib openSftp（23 項）。cert host key 需 opt-in
     * （options["cbssh.hostKeyCertificates"]="true"），agent forwarding
     * 對 requestAgentForwarding 後開啟的 channel 生效。
     */
    val CBSSH: Set<SshCapability> = setOf(
        SshCapability.JUMP_HOST,
        SshCapability.IP_VERSION_SELECT,
        SshCapability.AUTH_PASSWORD,
        SshCapability.AUTH_PUBLICKEY,
        SshCapability.AUTH_KEYBOARD_INTERACTIVE,
        SshCapability.AUTH_CERTIFICATE,
        SshCapability.AUTH_FIDO2_SK,
        SshCapability.AGENT_FORWARDING,
        SshCapability.HOSTKEY_CERTIFICATE,
        SshCapability.HOSTKEY_UPDATE_LEARNING,
        SshCapability.CRYPTO_POLICY_PRESET,
        SshCapability.ALGORITHM_ORDER,
        SshCapability.CHANNEL_EXEC,
        SshCapability.CHANNEL_SUBSYSTEM,
        SshCapability.CHANNEL_ENV,
        SshCapability.FORWARD_LOCAL,
        SshCapability.FORWARD_REMOTE,
        SshCapability.FORWARD_DYNAMIC_SOCKS5,
        SshCapability.COMPRESSION,
        SshCapability.KEEPALIVE_CONFIG,
        SshCapability.REKEY_CONFIG,
        SshCapability.MULTI_CHANNEL,
        SshCapability.SFTP,
    )

    val FAKE: Set<SshCapability> = emptySet()

    /**
     * 平台感知版本：cbssh 是純 JVM jar，iOS 上完全不可用（空集合，
     * 呼叫拋 UnsupportedSshFeature engine=CBSSH platform=IOS）；
     * russh 三平台皆可（JVM/Android JNI、iOS cinterop staticlib），
     * Desktop 多外部 ssh-agent 一項。
     */
    fun of(engine: SshEngine, platform: SshPlatform = currentSshPlatform): Set<SshCapability> =
        when (engine) {
            SshEngine.RUSSH ->
                if (platform == SshPlatform.DESKTOP) RUSSH_DESKTOP else RUSSH
            SshEngine.CBSSH -> if (platform == SshPlatform.IOS) emptySet() else CBSSH
            SshEngine.FAKE -> FAKE
        }
}
