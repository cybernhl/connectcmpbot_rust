/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2025-2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package org.connectbot.transport

import kotlinx.coroutines.*
import org.connectbot.sshlib.*
import org.connectbot.sshlib.transport.TransportException
import org.connectbot.data.entity.Host
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import org.slf4j.LoggerFactory
import java.io.IOException

internal class SSH : AbsTransport {
    private var client: SshClient? = null
    private var session: SshSession? = null
    
    private var connected = false
    private var sessionOpen = false
    
    private var columns: Int = 80
    private var rows: Int = 24
    private var width: Int = 0
    private var height: Int = 0

    constructor() : super()
    constructor(host: Host?, bridge: TerminalBridge?, manager: TerminalManager?) : super(host, bridge, manager)

    override suspend fun connect() {
        val host = host ?: return
        
        val config = SshClientConfig {
            this.host = host.hostname
            this.port = host.port
            this.hostKeyVerifier = object : HostKeyVerifier {
                override suspend fun verify(key: org.connectbot.sshlib.PublicKey): Boolean {
                    // TODO: Implement host key verification
                    return true
                }
            }
        }
        
        val newClient = SshClient(config)
        client = newClient
        
        when (val result = newClient.connect()) {
            is ConnectResult.Success -> {
                connected = true
                // TODO: Authentication
                // For now, assume empty password if not available
                val password = "" // Fetch from SecurePasswordStorage
                val authResult = newClient.authenticatePassword(host.username, password)
                if (authResult is AuthResult.Success) {
                    openSession()
                } else {
                    logger.error("Authentication failed: $authResult")
                    close()
                }
            }
            else -> {
                logger.error("Connection failed: $result")
                close()
            }
        }
    }

    private suspend fun openSession() {
        val session = client?.openSession() ?: return
        this.session = session
        
        session.requestPty("xterm", columns, rows, width, height, ByteArray(0))
        if (session.requestShell()) {
            sessionOpen = true
            bridge?.onConnected()
            startReadLoop()
        } else {
            session.close()
        }
    }

    private fun startReadLoop() {
        val bridge = bridge ?: return
        val session = session ?: return
        
        CoroutineScope(Dispatchers.IO).launch {
            try {
                while (sessionOpen && session.isOpen) {
                    val data = session.read() ?: break
                    bridge.onDataReceived(data, 0, data.size)
                }
            } catch (e: Exception) {
                logger.error("Read error", e)
            } finally {
                close()
            }
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        return 0
    }

    override fun write(buffer: ByteArray) {
        val session = session ?: return
        CoroutineScope(Dispatchers.IO).launch {
            try {
                session.write(buffer)
            } catch (e: Exception) {
                logger.error("Write error", e)
            }
        }
    }

    override fun write(c: Int) {
        write(byteArrayOf(c.toByte()))
    }

    override fun flush() {
    }

    override fun close() {
        connected = false
        sessionOpen = false
        val s = session
        val c = client
        session = null
        client = null
        s?.close()
        CoroutineScope(Dispatchers.IO).launch {
            c?.disconnect()
        }
    }

    override fun setDimensions(columns: Int, rows: Int, width: Int, height: Int) {
        this.columns = columns
        this.rows = rows
        this.width = width
        this.height = height
        
        if (sessionOpen) {
            val s = session ?: return
            CoroutineScope(Dispatchers.IO).launch {
                s.resizeTerminal(columns, rows, width, height)
            }
        }
    }

    override fun isConnected(): Boolean = connected
    override fun isSessionOpen(): Boolean = sessionOpen
    override fun getDefaultPort(): Int = 22
    override fun getDefaultNickname(username: String?, hostname: String?, port: Int): String {
        return "$username@$hostname:$port"
    }

    override fun getSelectionArgs(uri: String, selection: MutableMap<String, String>) {
        // TODO: Implement URI parsing
    }

    override fun usesNetwork(): Boolean = true
    override fun getLocalIpAddress(): String? = null

    companion object {
        private val logger = LoggerFactory.getLogger(SSH::class.java)
    }
}
