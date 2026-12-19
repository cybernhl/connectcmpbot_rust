package org.connectbot.transport

import kotlinx.coroutines.*
import org.connectbot.data.entity.Host
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import org.connectbot.ssh.ffi.RusshSession
import org.connectbot.ssh.ffi.SshCallback
import org.slf4j.LoggerFactory

internal class RusshSSH : AbsTransport, SshCallback {
    private var sshSession: RusshSession? = null
    
    private var connected = false
    private var sessionOpen = false
    
    private var columns: Int = 80
    private var rows: Int = 24

    constructor() : super()
    constructor(host: Host?, bridge: TerminalBridge?, manager: TerminalManager?) : super(host, bridge, manager)

    override suspend fun connect() {
        val host = host ?: return
        
        val session = RusshSession()
        sshSession = session
        
        // We'll use an empty password for now, or fetch it if available.
        // In a real app, you'd get this from a password manager or prompt.
        val password = "" 
        
        session.connect(host.hostname, host.port, host.username, password, this, columns, rows)
    }

    override fun onConnected() {
        connected = true
        sessionOpen = true
        bridge?.onConnected()
    }

    override fun onData(data: ByteArray) {
        bridge?.onDataReceived(data, 0, data.size)
    }

    override fun onError(message: String) {
        logger.error("SSH Error: $message")
        // Optionally write error to bridge
        val errorBytes = "\r\n[SSH Error] $message\r\n".encodeToByteArray()
        bridge?.onDataReceived(errorBytes, 0, errorBytes.size)
        close()
    }

    override fun onClosed() {
        connected = false
        sessionOpen = false
        bridge?.dispatchDisconnect(org.connectbot.service.DisconnectReason.HOST_DISCONNECTED)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        return 0
    }

    override fun write(buffer: ByteArray) {
        sshSession?.write(buffer)
    }

    override fun write(c: Int) {
        sshSession?.write(byteArrayOf(c.toByte()))
    }

    override fun flush() {
    }

    override fun close() {
        sshSession?.close()
        sshSession = null
        connected = false
        sessionOpen = false
    }

    override fun setDimensions(columns: Int, rows: Int, width: Int, height: Int) {
        this.columns = columns
        this.rows = rows
        sshSession?.resize(columns, rows)
    }

    override fun isConnected(): Boolean = connected
    override fun isSessionOpen(): Boolean = sessionOpen
    override fun getDefaultPort(): Int = 22
    override fun getDefaultNickname(username: String?, hostname: String?, port: Int): String {
        return "$username@$hostname:$port"
    }

    override fun getSelectionArgs(uri: String, selection: MutableMap<String, String>) {
    }

    override fun usesNetwork(): Boolean = true
    override fun getLocalIpAddress(): String? = null

    companion object {
        private val logger = LoggerFactory.getLogger(RusshSSH::class.java)
    }
}
