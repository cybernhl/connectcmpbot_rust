package idv.neo.russh.ffi

class RusshSession {
    private var nativePtr: Long = 0
    private val bridge = RusshNativeBridge()

    fun connect(host: String, port: Int, user: String, password: String, callback: SshCallback, cols: Int, rows: Int) {
        if (nativePtr != 0L) return
        nativePtr = bridge.nativeConnect(host, port, user, password, callback, cols, rows)
    }

    fun write(data: ByteArray) {
        if (nativePtr != 0L) {
            bridge.nativeWrite(nativePtr, data)
        }
    }

    fun resize(cols: Int, rows: Int) {
        if (nativePtr != 0L) {
            bridge.nativeResize(nativePtr, cols, rows)
        }
    }

    fun close() {
        if (nativePtr != 0L) {
            bridge.nativeClose(nativePtr)
            nativePtr = 0L
        }
    }

    companion object {
        init {
            loadNativeLibrary()
        }
    }
}


expect fun loadNativeLibrary()
