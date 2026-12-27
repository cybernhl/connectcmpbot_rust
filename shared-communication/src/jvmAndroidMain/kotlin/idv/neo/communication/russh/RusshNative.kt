package idv.neo.communication.russh

import java.io.File

/**
 * russh-ffi（Rust cdylib）的 JNI 入口（JVM/Android）。對應
 * russh-ffi/src/lib.rs 的 JNI entry points；iOS 走 C ABI cinterop，
 * 見 iosMain RusshNativeBridge.ios.kt。callback 形狀在 common
 * [RusshNativeCallbacks]。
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

    external fun write(handle: Long, data: ByteArray)

    external fun resize(handle: Long, columns: Int, rows: Int, widthPx: Int, heightPx: Int)

    external fun close(handle: Long)

    // Channel 模型（批一）：request 類阻塞等 server reply，被拒拋
    // RuntimeException（Rust throw），見 russh-ffi channel_request。
    external fun openChannel(handle: Long, callbacks: RusshChannelCallbacks): Long

    external fun channelRequestPty(
        channelId: Long,
        term: String,
        columns: Int,
        rows: Int,
        widthPx: Int,
        heightPx: Int,
    )

    external fun channelRequestShell(channelId: Long)

    external fun channelExec(channelId: Long, command: String)

    external fun channelRequestSubsystem(channelId: Long, name: String)

    external fun channelSetEnv(channelId: Long, name: String, value: String)

    external fun channelSignal(channelId: Long, signalName: String)

    external fun channelWrite(channelId: Long, data: ByteArray)

    external fun channelResize(channelId: Long, columns: Int, rows: Int, widthPx: Int, heightPx: Int)

    external fun channelEof(channelId: Long)

    external fun channelClose(channelId: Long)

    // Forwarding（批三）：回傳 longArrayOf(forwardId, boundPort)，
    // 失敗 Rust throw RuntimeException。
    external fun forwardLocal(
        handle: Long,
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): LongArray

    external fun forwardRemote(
        handle: Long,
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): LongArray

    external fun forwardDynamic(handle: Long, bindAddress: String, bindPort: Int): LongArray

    external fun forwardClose(forwardId: Long)

    // Agent forwarding（批四）：阻塞等 server reply，被拒 Rust throw。
    external fun requestAgentForwarding(handle: Long, provider: RusshAgentCallbacks)

    // X11 / Unix socket forwarding（批六）：阻塞等 reply/bind，
    // 被拒/失敗 Rust throw；forwardUnix* 回 longArrayOf(id, 0)。
    external fun requestX11(
        handle: Long,
        singleConnection: Boolean,
        display: String,
        authCookie: String,
    )

    external fun forwardUnixLocal(handle: Long, localPath: String, remotePath: String): LongArray

    external fun forwardUnixRemote(handle: Long, remotePath: String, localPath: String): LongArray

    // SFTP（批五）：openSftp 回 longArrayOf(sftpId, protocolVersion)；
    // sftpRequest codec 見 RusshSftpCodec，錯誤 Rust throw 且訊息
    // 帶 SFTP_STATUS/PROTOCOL/IO 前綴。
    external fun openSftp(handle: Long): LongArray

    external fun sftpRequest(sftpId: Long, request: ByteArray): ByteArray

    external fun sftpClose(sftpId: Long)
}

/** JNI 版 [RusshNativeBridge]。 */
internal class JniRusshNativeBridge : RusshNativeBridge {
    override fun connect(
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
    ): Long {
        RusshNative.ensureLoaded()
        return RusshNative.connect(
            host, port, username, term, columns, rows,
            widthPx, heightPx, keepaliveMs, compression,
            cryptoPreset, kexOrder, hostKeyOrder, cipherOrder,
            macOrder, compressionOrder, rekeyAfterMs, rekeyAfterBytes,
            ipVersion, jumpHosts, hostKeyCertificates, externalAgent,
            externalAgentSocket, proxyKind, proxyHost, proxyPort,
            proxyUsername, proxyPassword, callbacks,
        )
    }

    override fun write(handle: Long, data: ByteArray) = RusshNative.write(handle, data)

    override fun resize(handle: Long, columns: Int, rows: Int, widthPx: Int, heightPx: Int) =
        RusshNative.resize(handle, columns, rows, widthPx, heightPx)

    override fun close(handle: Long) = RusshNative.close(handle)

    override fun openChannel(handle: Long, callbacks: RusshChannelCallbacks): Long {
        RusshNative.ensureLoaded()
        return RusshNative.openChannel(handle, callbacks)
    }

    override fun channelRequestPty(
        channelId: Long,
        term: String,
        columns: Int,
        rows: Int,
        widthPx: Int,
        heightPx: Int,
    ) = RusshNative.channelRequestPty(channelId, term, columns, rows, widthPx, heightPx)

    override fun channelRequestShell(channelId: Long) =
        RusshNative.channelRequestShell(channelId)

    override fun channelExec(channelId: Long, command: String) =
        RusshNative.channelExec(channelId, command)

    override fun channelRequestSubsystem(channelId: Long, name: String) =
        RusshNative.channelRequestSubsystem(channelId, name)

    override fun channelSetEnv(channelId: Long, name: String, value: String) =
        RusshNative.channelSetEnv(channelId, name, value)

    override fun channelSignal(channelId: Long, signalName: String) =
        RusshNative.channelSignal(channelId, signalName)

    override fun channelWrite(channelId: Long, data: ByteArray) =
        RusshNative.channelWrite(channelId, data)

    override fun channelResize(channelId: Long, columns: Int, rows: Int, widthPx: Int, heightPx: Int) =
        RusshNative.channelResize(channelId, columns, rows, widthPx, heightPx)

    override fun channelEof(channelId: Long) = RusshNative.channelEof(channelId)

    override fun channelClose(channelId: Long) = RusshNative.channelClose(channelId)

    override fun forwardLocal(
        handle: Long,
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): LongArray {
        RusshNative.ensureLoaded()
        return RusshNative.forwardLocal(handle, bindAddress, bindPort, destHost, destPort)
    }

    override fun forwardRemote(
        handle: Long,
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): LongArray {
        RusshNative.ensureLoaded()
        return RusshNative.forwardRemote(handle, bindAddress, bindPort, destHost, destPort)
    }

    override fun forwardDynamic(handle: Long, bindAddress: String, bindPort: Int): LongArray {
        RusshNative.ensureLoaded()
        return RusshNative.forwardDynamic(handle, bindAddress, bindPort)
    }

    override fun forwardClose(forwardId: Long) = RusshNative.forwardClose(forwardId)

    override fun requestAgentForwarding(handle: Long, provider: RusshAgentCallbacks) {
        RusshNative.ensureLoaded()
        RusshNative.requestAgentForwarding(handle, provider)
    }

    override fun requestX11(
        handle: Long,
        singleConnection: Boolean,
        display: String,
        authCookie: String,
    ) {
        RusshNative.ensureLoaded()
        RusshNative.requestX11(handle, singleConnection, display, authCookie)
    }

    override fun forwardUnixLocal(handle: Long, localPath: String, remotePath: String): LongArray {
        RusshNative.ensureLoaded()
        return RusshNative.forwardUnixLocal(handle, localPath, remotePath)
    }

    override fun forwardUnixRemote(handle: Long, remotePath: String, localPath: String): LongArray {
        RusshNative.ensureLoaded()
        return RusshNative.forwardUnixRemote(handle, remotePath, localPath)
    }

    override fun openSftp(handle: Long): LongArray {
        RusshNative.ensureLoaded()
        return RusshNative.openSftp(handle)
    }

    override fun sftpRequest(sftpId: Long, request: ByteArray): ByteArray {
        RusshNative.ensureLoaded()
        return RusshNative.sftpRequest(sftpId, request)
    }

    override fun sftpClose(sftpId: Long) = RusshNative.sftpClose(sftpId)
}

internal actual fun createRusshNativeBridge(): RusshNativeBridge = JniRusshNativeBridge()

internal actual fun <T> runBlockingBridge(block: suspend () -> T): T =
    kotlinx.coroutines.runBlocking { block() }

internal actual val russhIoDispatcher: kotlinx.coroutines.CoroutineDispatcher =
    kotlinx.coroutines.Dispatchers.IO
