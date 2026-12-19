package org.connectbot.sshlib.protocol

import io.kaitai.struct.ByteBufferKaitaiStream
import org.connectbot.sshlib.protocol.java.SshMsgPing
import org.connectbot.sshlib.protocol.java.ByteString

/**
 * 實作層：將 Java 類別轉為 Kotlin 介面
 */
private class AndroidSshMsgPing(val javaMsg: SshMsgPing) : ISshMsgPing {
    override val data: ByteArray get() = javaMsg.data().data()
    override fun toByteArray(): ByteArray = javaMsg.toByteArray()
}

actual object SshMessageFactory {
    actual fun parsePing(bytes: ByteArray): ISshMsgPing {
        val javaMsg = SshMsgPing(ByteBufferKaitaiStream(bytes))
        javaMsg._read()
        return AndroidSshMsgPing(javaMsg)
    }

    actual fun createPing(data: ByteArray): ISshMsgPing {
        val javaMsg = SshMsgPing()
        val bs = ByteString()
        bs.setData(data)
        bs.setLenData(data.size.toLong())
        javaMsg.setData(bs)
        return AndroidSshMsgPing(javaMsg)
    }
}
