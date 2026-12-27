package idv.neo.communication.russh

import kotlinx.coroutines.CoroutineDispatcher

/**
 * russh-ffi 平台橋接：JVM/Android 經 JNI（RusshNative）、iOS 經
 * Kotlin/Native cinterop 接 Rust staticlib C ABI（cb_russh_*，
 * 見 russh-ffi/include/cb_russh.h）。兩邊共用同一份 Rust
 * connect/auth 邏輯與 callback 形狀，[RusshTransport] 三平台共用。
 */
internal interface RusshNativeBridge {

    /**
     * 連線並開 PTY shell channel，阻塞到 SSH 認證與 channel 建立完成。
     * 失敗拋例外（訊息含 russh 錯誤）。資料與回呼在 Rust tokio
     * thread 上同步呼叫 [callbacks]。
     *
     * 批二 options：[cryptoPreset] "" = 不用 preset，否則
     * DEFAULT/FUTURE/FIPS/LEGACY；*_order 逗號分隔演算法名，
     * "" = 該類不指定；[rekeyAfterMs]/[rekeyAfterBytes] -1 = 預設、
     * 0 = 停用門檻；[ipVersion] 0=AUTO、1=IPv4、2=IPv6（jump 時只套
     * 第一跳）。
     *
     * 批三 [jumpHosts]：每跳 "host\tport\tusername"、跳間 '\n' 分隔，
     * "" = 無 jump；逐跳 connect_stream + 獨立認證，錯誤歸因第幾跳。
     *
     * 批四：[hostKeyCertificates] 廣告 host key certificate 演算法
     * （algorithm order 內 cert 名稱亦廣告）；[externalAgent] 以外部
     * ssh-agent 認證（Desktop 限定，[externalAgentSocket] "" =
     * 平台預設 SSH_AUTH_SOCK/Pageant）。
     *
     * 批六 proxy 連出：[proxyKind] 0=無、1=SOCKS5、2=HTTP CONNECT；
     * 只套第一跳、目標交 proxy 解析，[proxyUsername] "" = 不送認證。
     */
    fun connect(
        host: String,
        port: Int,
        username: String,
        term: String,
        columns: Int,
        rows: Int,
        widthPx: Int,
        heightPx: Int,
        keepaliveMs: Long,
        compression: Boolean,
        cryptoPreset: String,
        kexOrder: String,
        hostKeyOrder: String,
        cipherOrder: String,
        macOrder: String,
        compressionOrder: String,
        rekeyAfterMs: Long,
        rekeyAfterBytes: Long,
        ipVersion: Int,
        jumpHosts: String,
        hostKeyCertificates: Boolean,
        externalAgent: Boolean,
        externalAgentSocket: String,
        proxyKind: Int,
        proxyHost: String,
        proxyPort: Int,
        proxyUsername: String,
        proxyPassword: String,
        callbacks: RusshNativeCallbacks,
    ): Long

    fun write(handle: Long, data: ByteArray)

    fun resize(handle: Long, columns: Int, rows: Int, widthPx: Int, heightPx: Int)

    fun close(handle: Long)

    // ---- Channel 模型（批一地基）----
    // request 類方法阻塞到 server 回 success/failure，被拒/逾時拋例外
    // （不假裝成功）；呼叫端須在 IO dispatcher 上呼叫，不得在 Rust
    // callback thread 上呼叫。write/resize/eof/close 非阻塞依序排隊。

    /** 開額外 session channel，阻塞到 server 接受/拒絕；回傳 channel id。 */
    fun openChannel(handle: Long, callbacks: RusshChannelCallbacks): Long

    fun channelRequestPty(
        channelId: Long,
        term: String,
        columns: Int,
        rows: Int,
        widthPx: Int,
        heightPx: Int,
    )

    fun channelRequestShell(channelId: Long)

    fun channelExec(channelId: Long, command: String)

    fun channelRequestSubsystem(channelId: Long, name: String)

    fun channelSetEnv(channelId: Long, name: String, value: String)

    /** signal 協定上無 reply，只保證請求已送出（見 Rust channel_signal）。 */
    fun channelSignal(channelId: Long, signalName: String)

    fun channelWrite(channelId: Long, data: ByteArray)

    fun channelResize(channelId: Long, columns: Int, rows: Int, widthPx: Int, heightPx: Int)

    fun channelEof(channelId: Long)

    fun channelClose(channelId: Long)

    // ---- Forwarding（批三）----
    // 阻塞到 listener bind / server 回 tcpip-forward reply；失敗拋例外。
    // 回傳 longArrayOf(forwardId, boundPort)；boundPort 為實際綁定 port
    // （請求 0 時由系統/伺服器分配）。close 停止新連線（listener 關閉 /
    // route 移除 + cancel-tcpip-forward），進行中的 relay 自行結束。
    // SOCKS5 dynamic 為 ffi 自寫 server：TCP CONNECT only（IPv4/domain/
    // IPv6，domain 交 SSH server 解析）、no-auth only，UDP ASSOCIATE 與
    // BIND 明確拒絕（REP=7）。

    fun forwardLocal(
        handle: Long,
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): LongArray

    fun forwardRemote(
        handle: Long,
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): LongArray

    fun forwardDynamic(handle: Long, bindAddress: String, bindPort: Int): LongArray

    fun forwardClose(forwardId: Long)

    /**
     * Agent forwarding（批四）：裝 provider 後在主 channel 送
     * auth-agent-req，阻塞到 server 回覆；被拒/逾時拋例外
     * （provider 槽同時清除）。重複呼叫取代 provider。
     */
    fun requestAgentForwarding(handle: Long, provider: RusshAgentCallbacks)

    // ---- X11 / Unix socket forwarding（批六）----
    // requestX11 在主 channel 送 x11-req，阻塞到 server 回覆，
    // 被拒拋例外；display "" = 環境 DISPLAY，authCookie "" = 不換
    // cookie（真 cookie 32 hex 才換）。forwardUnix* 回傳
    // longArrayOf(forwardId, 0)，close 共用 forwardClose。

    fun requestX11(handle: Long, singleConnection: Boolean, display: String, authCookie: String)

    fun forwardUnixLocal(handle: Long, localPath: String, remotePath: String): LongArray

    fun forwardUnixRemote(handle: Long, remotePath: String, localPath: String): LongArray

    // ---- SFTP（批五）----
    // 三入口 + binary codec（RusshSftpCodec）：openSftp 開 sftp
    // subsystem channel 並完成 SFTP INIT 協商，阻塞到完成；
    // 回傳 longArrayOf(sftpId, protocolVersion)。sftpRequest 阻塞
    // 到 server 回覆，錯誤拋例外且訊息帶 SFTP_STATUS/PROTOCOL/IO
    // 前綴（見 codec KDoc）。sftpClose 關 session 與 channel，
    // 重複呼叫無害。呼叫端須在 IO dispatcher，不得在 Rust
    // callback thread 上呼叫。

    fun openSftp(handle: Long): LongArray

    fun sftpRequest(sftpId: Long, request: ByteArray): ByteArray

    fun sftpClose(sftpId: Long)
}

/** 額外 channel 的 Rust 同步回呼；onClosed 每 channel 只觸發一次。 */
internal interface RusshChannelCallbacks {
    fun onData(data: ByteArray)
    fun onStderr(data: ByteArray)
    fun onExit(status: Int, signal: String?, coreDumped: Boolean, message: String?)
    fun onClosed(error: String?)
}

internal expect fun createRusshNativeBridge(): RusshNativeBridge

/**
 * Rust 同步回呼 → suspend SshCallbacks 的橋接。runBlocking 不是 common
 * API（JVM/Native 各有），故 expect/actual；呼叫端在 tokio thread 上，
 * 阻塞該 thread 等 UI prompt 回應，與 JNI 版行為相同。
 */
internal expect fun <T> runBlockingBridge(block: suspend () -> T): T

/** Rust 側同步回呼。實作不得長時間阻塞以外的工作；suspend 橋接由 RusshTransport 處理。 */
internal interface RusshNativeCallbacks : RusshChannelCallbacks {
    fun verifyHostKey(
        hostname: String,
        port: Int,
        algorithm: String,
        opensshKey: String,
        fingerprintSha256: String,
        isCertificate: Boolean,
    ): Boolean

    fun onBanner(message: String)
    fun onAuthMethods(methods: Array<String>)
    fun onConnectionInfo(kex: String, hostKey: String, cipher: String, mac: String, compression: String)
    fun passwordNeeded(hostname: String, username: String): String?

    /** 每筆 "id\talgorithm\tbase64blob\tkind"（CERTIFICATE 時 blob 為 certificate）。 */
    fun publicKeysNeeded(hostname: String, username: String): Array<String>

    /** 回傳 SSH signature blob；null 表示無法簽名。 */
    fun signRequest(keyId: String, data: ByteArray): ByteArray?

    fun keyboardInteractive(
        hostname: String,
        name: String?,
        instruction: String?,
        prompts: Array<String>,
        echo: BooleanArray,
    ): Array<String>?

    /**
     * hostkeys extension 學習回報（批四，prove 通過才呼叫）。
     * 每筆 "algorithm\tbase64blob\tfingerprint\tisCert"。
     */
    fun onHostKeysUpdated(added: Array<String>, removed: Array<String>)
}

/**
 * Agent forwarding provider 的 native callback 形狀（批四）。
 * identities 每筆 "id\talgorithm\tbase64blob\tkind\tcomment"
 * （comment 可省略；kind=CERTIFICATE 時 blob 為 OpenSSH
 * certificate）；agentSign 以 identity 的 id 請 app 簽，回 SSH
 * signature blob，null = 拒絕（relay 回 agent failure）。
 */
internal interface RusshAgentCallbacks {
    fun agentIdentities(): Array<String>
    fun agentSign(keyId: String, data: ByteArray): ByteArray?
}

/**
 * 阻塞式 native connect 用的 dispatcher：JVM/Android 為 Dispatchers.IO，
 * iOS 無 IO（Native 上為 internal），用 Dispatchers.Default。
 */
internal expect val russhIoDispatcher: CoroutineDispatcher
