package org.connectbot.sshlib.protocol

import java.nio.ByteBuffer

/**
 * 在 JVM/Android 上的實作，利用高效的 ByteBuffer
 */
class JvmKaitaiStream(val buffer: ByteBuffer) : IKaitaiStream {
    override fun readU4be(): Long = (buffer.int.toLong() and 0xFFFFFFFFL)
    override fun readBytes(n: Long): ByteArray {
        val bytes = ByteArray(n.toInt())
        buffer.get(bytes)
        return bytes
    }
    override fun writeU4be(v: Long) { buffer.putInt(v.toInt()) }
    override fun writeBytes(v: ByteArray) { buffer.put(v) }
    override fun pos(): Long = buffer.position().toLong()
    override fun seek(n: Long) { buffer.position(n.toInt()) }
}
