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
        callbacks: RusshNativeCallbacks,
    ): Long

    fun write(handle: Long, data: ByteArray)

    fun resize(handle: Long, columns: Int, rows: Int, widthPx: Int, heightPx: Int)

    fun close(handle: Long)
}

internal expect fun createRusshNativeBridge(): RusshNativeBridge

/**
 * Rust 同步回呼 → suspend SshCallbacks 的橋接。runBlocking 不是 common
 * API（JVM/Native 各有），故 expect/actual；呼叫端在 tokio thread 上，
 * 阻塞該 thread 等 UI prompt 回應，與 JNI 版行為相同。
 */
internal expect fun <T> runBlockingBridge(block: suspend () -> T): T

/** Rust 側同步回呼。實作不得長時間阻塞以外的工作；suspend 橋接由 RusshTransport 處理。 */
internal interface RusshNativeCallbacks {
    fun onData(data: ByteArray)
    fun onStderr(data: ByteArray)
    fun onExit(status: Int, signal: String?, coreDumped: Boolean, message: String?)
    fun onClosed(error: String?)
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

    /** 每筆 "id\talgorithm\tbase64blob\tkind"。 */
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
}

/**
 * 阻塞式 native connect 用的 dispatcher：JVM/Android 為 Dispatchers.IO，
 * iOS 無 IO（Native 上為 internal），用 Dispatchers.Default。
 */
internal expect val russhIoDispatcher: CoroutineDispatcher
