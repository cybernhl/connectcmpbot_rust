package org.connectbot.sshlib.k

import org.connectbot.sshlib.protocol.IKaitaiStream
import org.connectbot.sshlib.protocol.KmpSshMsgKexinit

/**
 * 這是存在於 commonMain 的核心邏輯
 * 它只使用我們翻譯後的 Kotlin 類別
 */
class KmpKexHandler(private val io: IKaitaiStream) {
    fun handleKexinit() {
        val kex = KmpSshMsgKexinit(io)
        kex._read()
        
        // 直接存取 Kotlin Property，不用 getKexAlgorithms()
        val algorithms = kex.kexAlgorithms?.names ?: emptyList()
        println("Supported KEX: ${algorithms.joinToString()}")
    }
}
