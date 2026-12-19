/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2025-2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package org.connectbot.transport

import org.connectbot.data.entity.Host
import org.connectbot.data.entity.PortForward
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager

/**
 * Base class for all transport implementations (SSH, Telnet, Local).
 *
 * 階段 1 起實作改走 shared-communication 的 CommunicationTransport 介面
 * （見 CommunicationTransportAdapter），本類別保留為 UI/service 層的既有形狀，
 * 避免一次改動 TerminalBridge / TerminalManager 全部呼叫點。
 * TODO(階段2): russh 實作落地後評估是否讓 service 層直接使用
 * idv.neo.communication.CommunicationTransport，屆時再移除本抽象。
 */
abstract class AbsTransport {
    var host: Host? = null
    var bridge: TerminalBridge? = null
    var manager: TerminalManager? = null

    private var _emulation: String? = null

    constructor()

    constructor(host: Host?, bridge: TerminalBridge?, manager: TerminalManager?) {
        this.host = host
        this.bridge = bridge
        this.manager = manager
    }

    /**
     * Causes transport to connect to the target host.
     */
    abstract suspend fun connect()

    /**
     * Reads from the transport.
     */
    abstract fun read(buffer: ByteArray, offset: Int, length: Int): Int

    /**
     * Writes to the transport.
     */
    abstract fun write(buffer: ByteArray)

    /**
     * Writes a single character to the transport.
     */
    abstract fun write(c: Int)

    /**
     * Flushes the write commands to the transport.
     */
    abstract fun flush()

    /**
     * Closes the connection.
     */
    abstract fun close()

    /**
     * Tells the transport what dimensions the display is currently.
     */
    abstract fun setDimensions(columns: Int, rows: Int, width: Int, height: Int)

    open fun setOptions(options: Map<String, String>) {
        // do nothing
    }

    open fun getOptions(): Map<String, String>? = null

    open fun setCompression(compression: Boolean) {
        // do nothing
    }

    open fun setUseAuthAgent(useAuthAgent: String) {
        // do nothing
    }

    open fun setEmulation(emulation: String?) {
        this._emulation = emulation
    }

    open fun getEmulation(): String? = _emulation

    /**
     * Whether or not this transport type can forward ports.
     */
    open fun canForwardPorts(): Boolean = false

    open fun addPortForward(portForward: PortForward): Boolean = false
    open fun enablePortForward(portForward: PortForward): Boolean = false
    open fun disablePortForward(portForward: PortForward): Boolean = false
    open fun removePortForward(portForward: PortForward): Boolean = false
    open fun getPortForwards(): List<PortForward>? = null

    abstract fun isConnected(): Boolean
    abstract fun isSessionOpen(): Boolean

    abstract fun getDefaultPort(): Int
    abstract fun getDefaultNickname(username: String?, hostname: String?, port: Int): String
    
    // Abstracted selection args to avoid dependency on android.net.Uri in common code
    abstract fun getSelectionArgs(uri: String, selection: MutableMap<String, String>)

    abstract fun usesNetwork(): Boolean
    abstract fun getLocalIpAddress(): String?
}
