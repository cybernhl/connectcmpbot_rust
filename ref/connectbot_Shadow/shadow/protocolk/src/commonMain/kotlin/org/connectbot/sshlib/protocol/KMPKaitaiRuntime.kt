package org.connectbot.sshlib.protocol

/**
 * 這是我們自己 Shadow 的 Kaitai Runtime
 * 讓翻譯後的代碼可以在 commonMain 運行
 */
interface IKaitaiStream {
    fun readU4be(): Long
    fun readBytes(n: Long): ByteArray
    fun writeU4be(v: Long)
    fun writeBytes(v: ByteArray)
    fun pos(): Long
    fun seek(n: Long)
}

abstract class KmpKaitaiStruct(val _io: IKaitaiStream) {
    var _dirty: Boolean = false
    abstract fun _read()
    abstract fun _write()
}
