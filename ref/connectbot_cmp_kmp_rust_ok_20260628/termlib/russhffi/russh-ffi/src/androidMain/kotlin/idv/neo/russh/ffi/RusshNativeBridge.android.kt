package idv.neo.russh.ffi

internal actual class RusshNativeBridge actual constructor() {
    actual external fun nativeConnect(host: String, port: Int, user: String, password: String, callback: SshCallback, cols: Int, rows: Int): Long
    actual external fun nativeWrite(ptr: Long, data: ByteArray)
    actual external fun nativeResize(ptr: Long, cols: Int, rows: Int)
    actual external fun nativeClose(ptr: Long)
}
