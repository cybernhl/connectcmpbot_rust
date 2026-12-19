package org.connectbot.ssh.ffi

interface SshCallback {
    fun onConnected()
    fun onData(data: ByteArray)
    fun onError(message: String)
    fun onClosed()
}
