package org.connectbot.terminal

import org.connectbot.ssh.ffi.RusshSession
import org.connectbot.ssh.ffi.SshCallback

internal class SshTerminalBridge(
    private val terminal: TerminalNative
) : SshCallback {
    private val sshSession = RusshSession()

    fun connect(host: String, port: Int, user: String, pass: String, cols: Int, rows: Int) {
        sshSession.connect(host, port, user, pass, this, cols, rows)
    }

    override fun onConnected() {
        // Maybe some notification?
    }

    override fun onData(data: ByteArray) {
        terminal.writeInput(data, 0, data.size)
    }

    override fun onError(message: String) {
        // Handle error, maybe write to terminal
        val errorMsg = "\r\n[SSH Error] $message\r\n"
        val bytes = errorMsg.encodeToByteArray()
        terminal.writeInput(bytes, 0, bytes.size)
    }

    override fun onClosed() {
        val msg = "\r\n[SSH Session Closed]\r\n"
        val bytes = msg.encodeToByteArray()
        terminal.writeInput(bytes, 0, bytes.size)
    }

    fun sendInput(data: ByteArray) {
        sshSession.write(data)
    }

    fun resize(cols: Int, rows: Int) {
        sshSession.resize(cols, rows)
    }

    fun close() {
        sshSession.close()
    }
}
