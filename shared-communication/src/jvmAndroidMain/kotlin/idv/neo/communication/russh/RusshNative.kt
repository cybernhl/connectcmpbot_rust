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
        callbacks: RusshNativeCallbacks,
    ): Long

    external fun write(handle: Long, data: ByteArray)

    external fun resize(handle: Long, columns: Int, rows: Int, widthPx: Int, heightPx: Int)

    external fun close(handle: Long)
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
        callbacks: RusshNativeCallbacks,
    ): Long {
        RusshNative.ensureLoaded()
        return RusshNative.connect(
            host, port, username, term, columns, rows,
            widthPx, heightPx, keepaliveMs, compression, callbacks,
        )
    }

    override fun write(handle: Long, data: ByteArray) = RusshNative.write(handle, data)

    override fun resize(handle: Long, columns: Int, rows: Int, widthPx: Int, heightPx: Int) =
        RusshNative.resize(handle, columns, rows, widthPx, heightPx)

    override fun close(handle: Long) = RusshNative.close(handle)
}

internal actual fun createRusshNativeBridge(): RusshNativeBridge = JniRusshNativeBridge()

internal actual fun <T> runBlockingBridge(block: suspend () -> T): T =
    kotlinx.coroutines.runBlocking { block() }

internal actual val russhIoDispatcher: kotlinx.coroutines.CoroutineDispatcher =
    kotlinx.coroutines.Dispatchers.IO
