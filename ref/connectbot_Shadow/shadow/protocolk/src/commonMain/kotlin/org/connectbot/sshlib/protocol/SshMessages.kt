package org.connectbot.sshlib.protocol

/**
 * 您的構想：這是在 commonMain 中的 Kotlin 介面
 * 無論底層是 Java 產出的代碼還是 Native 產出的，上層都只看這個。
 */
interface ISshMessage {
    fun toByteArray(): ByteArray
}

interface ISshMsgPing : ISshMessage {
    val data: ByteArray
}

interface ISshMsgPong : ISshMessage {
    val data: ByteArray
}

/**
 * 抽象工廠：用來從位元組流建立訊息，不暴露平台實作
 */
expect object SshMessageFactory {
    fun parsePing(bytes: ByteArray): ISshMsgPing
    fun createPing(data: ByteArray): ISshMsgPing
}
