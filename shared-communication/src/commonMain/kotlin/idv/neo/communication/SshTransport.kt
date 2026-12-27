package idv.neo.communication

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * SSH 可插拔介面層。
 *
 * [CommunicationTransport] 是不分協定的 byte-stream 核心；本檔在其上加 SSH
 * 專屬能力。介面取 cbssh（ConnectBot sshlib）與 russh 兩邊功能的聯集：
 * 某個引擎沒有的功能以 [SshCapability] 標示缺席，呼叫時拋
 * [UnsupportedSshFeature] 明確回報平台＋引擎＋功能，絕不假裝成功。
 * UI 應先讀 [SshTransport.capabilities] 灰掉不支援的選項，例外是最後防線。
 *
 * 設計依據：cbssh vs russh 功能對照研究（2026-12-19）。
 */

/** SSH 引擎實作。 */
enum class SshEngine {
    /** ConnectBot 原本的 Kotlin sshlib（Android 先行，Desktop 待實測）。 */
    CBSSH,

    /** Rust russh（JVM/Android 經 JNI，iOS 經 cinterop）。 */
    RUSSH,

    /** 假實作：只有 byte-stream echo，SSH 專屬呼叫一律不支援。 */
    FAKE,
}

/** 執行平台。 */
enum class SshPlatform {
    ANDROID,
    DESKTOP,
    IOS,
}

/** 目前平台，由各 target 的 actual 提供。 */
expect val currentSshPlatform: SshPlatform

/**
 * SSH 功能聯集（cbssh ∪ russh）。
 *
 * 注意部分功能可在介面層組合補上（例如 russh 的 JUMP_HOST 可用
 * direct-tcpip 組合、FORWARD_DYNAMIC_SOCKS5 可自寫 SOCKS server），
 * 補上後實作才可把該項列入 capabilities。
 */
enum class SshCapability {
    JUMP_HOST,
    PROXY_SOCKS,
    PROXY_HTTP,
    IP_VERSION_SELECT,
    AUTH_PASSWORD,
    AUTH_PUBLICKEY,
    AUTH_KEYBOARD_INTERACTIVE,
    AUTH_EXTERNAL_AGENT,
    AUTH_CERTIFICATE,
    AUTH_FIDO2_SK,
    AUTH_PIV,
    AUTH_GSSAPI,
    AGENT_FORWARDING,
    HOSTKEY_CERTIFICATE,
    HOSTKEY_UPDATE_LEARNING,
    CRYPTO_POLICY_PRESET,
    ALGORITHM_ORDER,
    CHANNEL_EXEC,
    CHANNEL_SUBSYSTEM,
    CHANNEL_ENV,
    CHANNEL_SIGNAL,
    FORWARD_LOCAL,
    FORWARD_REMOTE,
    FORWARD_DYNAMIC_SOCKS5,
    FORWARD_UNIX_SOCKET,
    X11_FORWARDING,
    SFTP,
    COMPRESSION,
    KEEPALIVE_CONFIG,
    REKEY_CONFIG,
    MULTI_CHANNEL,
}

/**
 * 功能不支援的明確回報：帶齊平台、引擎、功能三件事，
 * UI 可直接組訊息（例：「iOS 上 russh 引擎不支援 FIDO2 安全金鑰」）。
 */
class UnsupportedSshFeature(
    val feature: SshCapability,
    val engine: SshEngine,
    val platform: SshPlatform,
    val reason: String? = null,
) : Exception(
    buildString {
        append("Unsupported SSH feature: feature=$feature engine=$engine platform=$platform")
        if (reason != null) append(" ($reason)")
    }
)

/** IP 版本選擇：連線位址族篩選（V4/V6 篩完無位址明確失敗，不默默改族）。 */
enum class IpVersion { AUTO, V4, V6 }

/**
 * 演算法政策 preset。cbssh 用 sshlib 原生 preset；russh 以對照表
 * 映射到 Preferred 演算法清單（見 russh-ffi preset 表）。
 * FIPS 只是演算法清單符合 FIPS 核准名單，不是 FIPS 認證模組，
 * 不宣稱認證。LEGACY 放寬 SHA-1 類演算法，兩引擎都會發
 * [PolicyWarning]（russh 清單限本 crate 編入範圍，無 3des/aes-cbc）。
 */
enum class CryptoPolicyPreset { DEFAULT, FUTURE, FIPS, LEGACY }

/**
 * 演算法順序（SSH 名稱清單）。空清單表示該類用 preset 或引擎預設；
 * 非空整類取代 preset 該類（cbssh 側與 policy 衝突時 sshlib 拋錯，
 * russh 側取代）。未知/未編入的演算法名連線時明確拋錯，不默默忽略。
 * compression 非空時壓過 [SshConnectionConfig.compression] 布林。
 */
data class AlgorithmOrder(
    val kex: List<String> = emptyList(),
    val hostKey: List<String> = emptyList(),
    val cipher: List<String> = emptyList(),
    val mac: List<String> = emptyList(),
    val compression: List<String> = emptyList(),
)

/**
 * Proxy 連出設定（批六 PROXY_SOCKS/PROXY_HTTP，兩引擎形狀一致）：
 * 先連 proxy、握手後才進 SSH。proxy 只套第一跳連線（有 jump 時
 * 連到第一台 jump host，後續跳走 direct-tcpip）；目標 hostname
 * 交 proxy 解析（SOCKS5 domain / HTTP CONNECT authority，不在本機
 * 先解析），ipVersion 只篩 proxy 本身的位址族。
 * SOCKS5 只做 TCP CONNECT + no-auth / username-password；
 * HTTP 只做 CONNECT + 可選 Basic Proxy-Authorization。
 * [password] 只在握手時用，不進 log。
 */
sealed interface SshProxy {
    data object None : SshProxy
    data class Socks5(
        val host: String,
        val port: Int,
        val username: String? = null,
        val password: String? = null,
    ) : SshProxy
    data class HttpConnect(
        val host: String,
        val port: Int,
        val username: String? = null,
        val password: String? = null,
    ) : SshProxy
}

/** Jump host 一跳。每跳認證走同一組 [SshCallbacks]，以 hostname/port 區分。 */
data class JumpHost(
    val hostname: String,
    val port: Int = 22,
    val username: String = "",
)

/**
 * SSH 連線參數，擴充既有 [ConnectionConfig]。
 * 密碼與私鑰不進 config，一律走 [SshCallbacks]。
 */
data class SshConnectionConfig(
    val base: ConnectionConfig,
    val jumpHosts: List<JumpHost> = emptyList(),
    val proxy: SshProxy = SshProxy.None,
    val ipVersion: IpVersion = IpVersion.AUTO,
    val compression: Boolean = false,
    /** null 表示用引擎預設；0 表示停用 keepalive。 */
    val keepaliveIntervalMs: Long? = null,
    /** rekey 時間門檻（毫秒）；null 用引擎預設，0 停用（russh 近似）。 */
    val rekeyAfterMs: Long? = null,
    /**
     * rekey 資料量門檻（bytes，讀寫各計）；null 用引擎預設，0 停用。
     * russh 上限 1GiB，超過時 RusshTransport 明確拋錯（不默默 clamp）。
     */
    val rekeyAfterBytes: Long? = null,
    val cryptoPolicy: CryptoPolicyPreset? = null,
    val algorithmOrder: AlgorithmOrder = AlgorithmOrder(),
    /** 連線/handshake timeout（毫秒）；null 表示用引擎預設。 */
    val connectTimeoutMs: Long? = null,
    /**
     * 廣告 host key certificate 演算法（*-cert-v01@openssh.com，
     * 批四 HOSTKEY_CERTIFICATE）。預設 false：只 pin plain key 的
     * app 不會被 cert 協商卡住（兩引擎皆 opt-in，cbssh 另支援舊
     * options["cbssh.hostKeyCertificates"]="true"）。
     * [AlgorithmOrder.hostKey] 內含 cert 名稱時該名稱自動廣告，
     * 不受此開關影響。協商到 cert 時 [SshCallbacks.verifyHostKey]
     * 收到 cert algorithm/完整 certificate blob/isCertificate=true，
     * CA 信任、validity、principal 由 app 判斷（引擎不代驗）。
     */
    val hostKeyCertificates: Boolean = false,
    /**
     * 以外部 ssh-agent 認證（批四 AUTH_EXTERNAL_AGENT）：app 金鑰
     * 之後、password 之前試 agent identities（含 cert identity）。
     * russh Desktop 限定（unix UDS、Windows named pipe/Pageant）；
     * Android/iOS 無外部 agent，開啟即拋 [UnsupportedSshFeature]。
     * cbssh 未接外部 agent，開啟同樣明確拋錯。
     */
    val externalAgent: Boolean = false,
    /**
     * 外部 agent 位址：unix 為 UDS 路徑（null = SSH_AUTH_SOCK），
     * Windows 為 named pipe 路徑（null = Pageant）。
     * [externalAgent] 為 false 時忽略。
     */
    val externalAgentSocket: String? = null,
    /**
     * GSSAPI（Kerberos，批六查證後誠實標不支援）：russh 本體只有
     * gssapi-with-mic 協定層 + GssapiAuthenticator trait，平台 GSS
     * 機制（libgssapi_krb5 / SSPI / JGSS）須呼叫端自備，ffi 未內建；
     * cbssh sshlib 無 GSSAPI API。兩引擎開啟即拋
     * [UnsupportedSshFeature]（AUTH_GSSAPI）附原因，不假裝支援。
     * 欄位保留形狀，之後接平台 GSS 時不改介面。
     */
    val gssapi: Boolean = false,
) {
    constructor(
        hostname: String,
        port: Int = 22,
        username: String = "",
        emulation: String = "xterm-256color",
        columns: Int = 80,
        rows: Int = 24,
        algorithmOrder: AlgorithmOrder = AlgorithmOrder(),
        hostKeyCertificates: Boolean = false,
        externalAgent: Boolean = false,
        externalAgentSocket: String? = null,
    ) : this(
        base = ConnectionConfig(
            protocol = CommunicationProtocol.SSH,
            hostname = hostname,
            port = port,
            username = username,
            emulation = emulation,
            columns = columns,
            rows = rows,
        ),
        algorithmOrder = algorithmOrder,
        hostKeyCertificates = hostKeyCertificates,
        externalAgent = externalAgent,
        externalAgentSocket = externalAgentSocket,
    )
}

/** Host key 資訊。fingerprintSha256 必備，其餘格式引擎能算才填。 */
data class HostKeyInfo(
    val algorithm: String,
    /** OpenSSH wire format 的 public key blob。 */
    val encoded: ByteArray,
    val fingerprintSha256: String,
    val fingerprintMd5: String? = null,
    val isCertificate: Boolean = false,
) {
    // ByteArray 需要手寫 equals/hashCode，data class 預設是 reference equality。
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HostKeyInfo) return false
        return algorithm == other.algorithm &&
            encoded.contentEquals(other.encoded) &&
            fingerprintSha256 == other.fingerprintSha256 &&
            fingerprintMd5 == other.fingerprintMd5 &&
            isCertificate == other.isCertificate
    }

    override fun hashCode(): Int {
        var result = algorithm.hashCode()
        result = 31 * result + encoded.contentHashCode()
        result = 31 * result + fingerprintSha256.hashCode()
        result = 31 * result + (fingerprintMd5?.hashCode() ?: 0)
        result = 31 * result + isCertificate.hashCode()
        return result
    }
}

/** 認證金鑰種類。 */
enum class AuthKeyKind {
    PLAIN,
    CERTIFICATE,
    FIDO2_SK,
    PIV,
    AGENT,
}

/**
 * 可用於認證的金鑰描述（不含私鑰材料）。
 * 簽名一律經 [SshCallbacks.onSignatureRequest] 外包給 app，
 * FIDO2/PIV/Keystore 生物辨識都走這條，引擎不持有私鑰。
 */
data class AuthKey(
    /** 穩定識別碼（app 自訂，例如 keystore alias 或 DB id），回呼時原樣帶回。 */
    val id: String,
    val algorithm: String,
    val publicKeyBlob: ByteArray,
    val kind: AuthKeyKind = AuthKeyKind.PLAIN,
    val comment: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AuthKey) return false
        return id == other.id &&
            algorithm == other.algorithm &&
            publicKeyBlob.contentEquals(other.publicKeyBlob) &&
            kind == other.kind &&
            comment == other.comment
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + algorithm.hashCode()
        result = 31 * result + publicKeyBlob.contentHashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + (comment?.hashCode() ?: 0)
        return result
    }
}

/** Keyboard-interactive 的單一 prompt。 */
data class KeyboardInteractivePrompt(
    val text: String,
    val echo: Boolean,
)

/** 演算法政策警告（cbssh 原生；russh LEGACY/FIPS preset 合成發出）。 */
data class PolicyWarning(
    val code: String,
    val message: String,
)

/**
 * 認證與 host key 回呼。形狀取 cbssh 回呼式為主：
 * russh 的 authenticate_* 方法呼叫由實作層驅動成回呼狀態機。
 * 所有方法皆 suspend，app 可在此跳 UI 問使用者。
 */
interface SshCallbacks {
    /** 驗證 host key。回傳 false 中止連線。帶 hostname/port（jump 時為該跳）。 */
    suspend fun verifyHostKey(hostname: String, port: Int, key: HostKeyInfo): Boolean

    /** hostkeys 擴充學習/移除通知（HOSTKEY_UPDATE_LEARNING）。 */
    suspend fun onHostKeysUpdated(added: List<HostKeyInfo>, removed: List<HostKeyInfo>) {}

    /** 伺服器宣告的認證方式。 */
    suspend fun onAuthMethodsAvailable(methods: Set<String>) {}

    /** 需要密碼時呼叫。回傳 null 表示放棄此方式。 */
    suspend fun onPasswordNeeded(hostname: String, username: String): String? = null

    /** Keyboard-interactive 多 prompt。回傳 null 表示放棄。 */
    suspend fun onKeyboardInteractive(
        hostname: String,
        name: String?,
        instruction: String?,
        prompts: List<KeyboardInteractivePrompt>,
    ): List<String>? = null

    /** 列出可嘗試的 publickey 認證金鑰。 */
    suspend fun onPublicKeysNeeded(hostname: String, username: String): List<AuthKey> = emptyList()

    /**
     * 簽名外包：引擎給待簽資料，app 用對應金鑰簽名後回傳 signature blob。
     * 回傳 null 表示無法簽名（例如使用者取消生物辨識）。
     */
    suspend fun onSignatureRequest(key: AuthKey, dataToSign: ByteArray): ByteArray? = null

    /** 認證 banner。 */
    suspend fun onBanner(message: String) {}

    /** 演算法政策警告（cbssh 原生；russh LEGACY/FIPS preset 時呼叫）。 */
    suspend fun onAlgorithmPolicyWarning(warning: PolicyWarning) {}
}

/** 預設全拒絕的 callbacks，測試與 smoke 用。 */
object RejectAllSshCallbacks : SshCallbacks {
    override suspend fun verifyHostKey(hostname: String, port: Int, key: HostKeyInfo): Boolean = false
}

/**
 * Agent forwarding 的本機 agent（cbssh AgentProvider 形狀）。
 * russh 側把 agent channel relay 到同一 provider，兩引擎共用 app 的 key 管理。
 */
interface SshAgentProvider {
    suspend fun identities(): List<AuthKey>
    suspend fun sign(key: AuthKey, dataToSign: ByteArray): ByteArray?
}

/** Channel 結束資訊。 */
sealed interface SshExit {
    data class Status(val exitStatus: Int) : SshExit
    data class Signal(val signalName: String, val coreDumped: Boolean, val message: String) : SshExit
}

/** 連線資訊回報（協商結果）。引擎能給多少填多少。 */
data class SshConnectionInfo(
    val engine: SshEngine,
    val platform: SshPlatform,
    val kexAlgorithm: String? = null,
    val hostKeyAlgorithm: String? = null,
    val cipherAlgorithm: String? = null,
    val macAlgorithm: String? = null,
    val compressionAlgorithm: String? = null,
    val postQuantumKex: Boolean = false,
    val remoteSshVersion: String? = null,
    val policyWarnings: List<PolicyWarning> = emptyList(),
)

/**
 * SSH channel。主終端機 channel 的 stdout 對映回
 * [CommunicationTransport.incoming]，維持 UI 層零改動。
 */
interface SshChannel {
    val stdout: SharedFlow<ByteArray>
    val stderr: SharedFlow<ByteArray>
    val exitInfo: Deferred<SshExit?>

    suspend fun requestPty(
        term: String,
        columns: Int,
        rows: Int,
        widthPx: Int = 0,
        heightPx: Int = 0,
    )

    fun resize(columns: Int, rows: Int, widthPx: Int = 0, heightPx: Int = 0)

    suspend fun requestShell()
    suspend fun exec(command: String)
    suspend fun requestSubsystem(name: String)
    suspend fun setEnv(name: String, value: String)
    suspend fun sendSignal(signalName: String)

    fun write(data: ByteArray)
    fun eof()
    fun close()
}

/** Port forwarding 的 handle，close 後停止轉發。 */
interface SshForwarding {
    /** 實際綁定的本機/遠端 port（請求 0 時由系統/伺服器分配）。 */
    val boundPort: Int
    fun close()
}

/**
 * Unix socket forwarding 的 handle（批六 FORWARD_UNIX_SOCKET），
 * close 後停止轉發；本機方向另移除自己建立的 socket 檔。
 */
interface SshUnixForwarding {
    val localSocketPath: String
    val remoteSocketPath: String
    fun close()
}

/**
 * SSH transport：在 byte-stream 核心上加 SSH 專屬能力。
 *
 * 主 session 的 shell 資料走 [CommunicationTransport.incoming]/[write]；
 * [openChannel] 開額外 channel（MULTI_CHANNEL）。
 */
interface SshTransport : CommunicationTransport {
    val engine: SshEngine
    val platform: SshPlatform
        get() = currentSshPlatform

    /** 此實作在目前平台支援的功能集合。UI 先讀此集合灰掉不支援選項。 */
    val capabilities: Set<SshCapability>

    val connectionInfo: StateFlow<SshConnectionInfo?>

    /** 主 session 結束資訊；未結束前未完成。 */
    val exitInfo: Deferred<SshExit?>

    fun supports(capability: SshCapability): Boolean = capability in capabilities

    /** 不支援時拋 [UnsupportedSshFeature]（帶平台+引擎+功能）。 */
    fun requireCapability(capability: SshCapability) {
        if (capability !in capabilities) {
            throw UnsupportedSshFeature(capability, engine, platform)
        }
    }

    /** 以 SSH 參數與回呼連線並開主 shell channel。 */
    suspend fun connect(config: SshConnectionConfig, callbacks: SshCallbacks)

    suspend fun openChannel(): SshChannel

    suspend fun forwardLocal(
        bindAddress: String = "127.0.0.1",
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): SshForwarding

    suspend fun forwardRemote(
        bindAddress: String = "",
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): SshForwarding

    suspend fun forwardDynamic(
        bindAddress: String = "127.0.0.1",
        bindPort: Int,
    ): SshForwarding

    /**
     * X11 forwarding（批六，russh Desktop 限定；Android/iOS 無 X
     * server、cbssh sshlib 無 API，皆拋 [UnsupportedSshFeature]）：
     * 在主 channel 送 x11-req（MIT-MAGIC-COOKIE-1 + 引擎產生的
     * fake cookie），server 之後開 x11 channel 時 relay 到本機 X
     * server。[display] 形如 ":0" / "host:0.0" / "unix/:0"，null =
     * 環境 DISPLAY；本機 display 先試 Unix socket
     * /tmp/.X11-unix/X<n>、再 TCP 6000+<n>，遠端 host 走 TCP。
     * [authCookie] 為本機 X server 的真 cookie（hex）：給了才在
     * X11 setup 封包把 fake cookie 換成真 cookie；null = 原樣
     * relay（本機 X 須接受無 auth / fake cookie，否則會拒絕）。
     * 須在 shell 啟動遠端 X 程式前呼叫；被拒拋例外不假裝成功。
     */
    suspend fun requestX11(
        singleConnection: Boolean = false,
        display: String? = null,
        authCookie: String? = null,
    )

    /**
     * 本機 Unix socket forwarding（批六）：listen 本機
     * [localSocketPath]，每條連線開 direct-streamlocal channel 到
     * server 側 [remoteSocketPath]。路徑須為檔案系統路徑（abstract
     * socket 不支援）；本機路徑已存在即失敗（不刪既有檔），close
     * 時移除自己建立的 socket 檔。Windows 無 UDS relay，呼叫拋錯。
     */
    suspend fun forwardUnixLocal(
        localSocketPath: String,
        remoteSocketPath: String,
    ): SshUnixForwarding

    /**
     * 遠端 Unix socket forwarding（批六）：請 server 在
     * [remoteSocketPath] listen（streamlocal-forward），連線經
     * forwarded-streamlocal channel relay 到本機 [localSocketPath]。
     * close 時送 cancel-streamlocal-forward。Windows 同上拋錯。
     */
    suspend fun forwardUnixRemote(
        remoteSocketPath: String,
        localSocketPath: String,
    ): SshUnixForwarding

    suspend fun requestAgentForwarding(provider: SshAgentProvider)

    /**
     * 開 SFTP session（批五，capability [SshCapability.SFTP]，
     * 形狀對齊 cbssh sshlib openSftp，見 Sftp.kt）。
     * 引擎不支援時拋 [UnsupportedSshFeature]、未連線拋
     * IllegalStateException；subsystem 被拒等連線後失敗以
     * [SftpResult] 回報。每次呼叫開一條新 channel/session，
     * 用完 [SftpClient.close]。
     */
    suspend fun openSftp(): SftpResult<SftpClient>
}

/** 已完成（null）的 exitInfo，給 fake/stub 用。 */
internal fun completedExitInfo(): Deferred<SshExit?> = CompletableDeferred(null)
