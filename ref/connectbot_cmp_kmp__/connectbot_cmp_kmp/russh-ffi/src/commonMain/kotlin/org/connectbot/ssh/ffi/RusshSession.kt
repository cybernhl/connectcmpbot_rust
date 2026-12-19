package org.connectbot.ssh.ffi

class RusshSession {
    private var nativePtr: Long = 0

    external fun nativeConnect(
        host: String,
        port: Int,
        user: String,
        password: String,
        callback: SshCallback,
        cols: Int,
        rows: Int
    ): Long

    external fun nativeWrite(ptr: Long, data: ByteArray)
    external fun nativeResize(ptr: Long, cols: Int, rows: Int)
    external fun nativeClose(ptr: Long)

    fun connect(host: String, port: Int, user: String, password: String, callback: SshCallback, cols: Int, rows: Int) {
        if (nativePtr != 0L) return
        nativePtr = nativeConnect(host, port, user, password, callback, cols, rows)
    }

    fun write(data: ByteArray) {
        if (nativePtr != 0L) {
            nativeWrite(nativePtr, data)
        }
    }

    fun resize(cols: Int, rows: Int) {
        if (nativePtr != 0L) {
            nativeResize(nativePtr, cols, rows)
        }
    }

    fun close() {
        if (nativePtr != 0L) {
            nativeClose(nativePtr)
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
