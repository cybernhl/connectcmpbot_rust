package idv.neo.russh.ffi

internal expect class RusshNativeBridge() {
    fun nativeConnect(host: String, port: Int, user: String, password: String, callback: SshCallback, cols: Int, rows: Int): Long
    fun nativeWrite(ptr: Long, data: ByteArray)
    fun nativeResize(ptr: Long, cols: Int, rows: Int)
    fun nativeClose(ptr: Long)
}
