package idv.neo.communication.russh

import java.io.File

/**
 * russh-ffi（Rust cdylib）的 JNI 入口。對應 russh-ffi/src/lib.rs。
 *
 * [connect] 阻塞到 SSH 認證與 shell channel 建立完成，失敗拋
 * RuntimeException（訊息含 russh 錯誤）。資料與回呼在 Rust tokio
 * thread 上同步呼叫 [RusshNativeCallbacks]。
 */
internal object RusshNative {

    @Volatile
    private var loaded = false

    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        try {
            // Android：AAR jniLibs；Desktop 已安裝到 java.library.path 時。
            System.loadLibrary("russh_ffi")
        } catch (e: UnsatisfiedLinkError) {
            // JVM jar 內嵌資源：/native/<os>-<arch>/librussh_ffi.so
            val resource = nativeResourcePath()
                ?: throw IllegalStateException(
                    "russh native library not available for " +
                        "${System.getProperty("os.name")}/${System.getProperty("os.arch")}",
                    e,
                )
            val stream = RusshNative::class.java.getResourceAsStream(resource)
                ?: throw IllegalStateException(
                    "russh native library resource missing: $resource " +
                        "(built without -PrusshNative?)",
                    e,
                )
            val tmp = File.createTempFile("librussh_ffi", resource.substringAfterLast('.').let { ".$it" })
            tmp.deleteOnExit()
            stream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            System.load(tmp.absolutePath)
        }
        loaded = true
    }

    private fun nativeResourcePath(): String? {
        val os = System.getProperty("os.name")?.lowercase() ?: return null
        val arch = when (System.getProperty("os.arch")?.lowercase()) {
            "amd64", "x86_64" -> "x86_64"
            "aarch64", "arm64" -> "aarch64"
            else -> return null
        }
        return when {
            os.contains("linux") -> "/native/linux-$arch/librussh_ffi.so"
            os.contains("mac") -> "/native/macos-$arch/librussh_ffi.dylib"
            os.contains("windows") -> "/native/windows-$arch/russh_ffi.dll"
            else -> null
        }
    }

    external fun connect(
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

    external fun write(handle: Long, data: ByteArray)

    external fun resize(handle: Long, columns: Int, rows: Int, widthPx: Int, heightPx: Int)

    external fun close(handle: Long)
}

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
