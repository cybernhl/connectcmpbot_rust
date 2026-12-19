package org.connectbot.transport

/**
 * Simplified Transport class for Compose Multiplatform.
 * Focuses on metadata needed by the UI and repositories.
 */
sealed class Transport {
    abstract val protocolName: String
    abstract val defaultPort: Int
    abstract val usesNetwork: Boolean
    abstract fun createInstance(): AbsTransport

    object Ssh : Transport() {
        override val protocolName = "ssh"
        override val defaultPort = 22
        override val usesNetwork = true
        override fun createInstance(): AbsTransport = RusshSSH()
    }

    object Telnet : Transport() {
        override val protocolName = "telnet"
        override val defaultPort = 23
        override val usesNetwork = true
        override fun createInstance(): AbsTransport = object : AbsTransport() {
            override suspend fun connect() {}
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = 0
            override fun write(buffer: ByteArray) {}
            override fun write(c: Int) {}
            override fun flush() {}
            override fun close() {}
            override fun setDimensions(columns: Int, rows: Int, width: Int, height: Int) {}
            override fun isConnected(): Boolean = false
            override fun isSessionOpen(): Boolean = false
            override fun getDefaultPort(): Int = 23
            override fun getDefaultNickname(username: String?, hostname: String?, port: Int): String = ""
            override fun getSelectionArgs(uri: String, selection: MutableMap<String, String>) {}
            override fun usesNetwork(): Boolean = true
            override fun getLocalIpAddress(): String? = null
        }
    }

    object Local : Transport() {
        override val protocolName = "local"
        override val defaultPort = 0
        override val usesNetwork = false
        override fun createInstance(): AbsTransport = object : AbsTransport() {
            override suspend fun connect() {}
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = 0
            override fun write(buffer: ByteArray) {}
            override fun write(c: Int) {}
            override fun flush() {}
            override fun close() {}
            override fun setDimensions(columns: Int, rows: Int, width: Int, height: Int) {}
            override fun isConnected(): Boolean = false
            override fun isSessionOpen(): Boolean = false
            override fun getDefaultPort(): Int = 0
            override fun getDefaultNickname(username: String?, hostname: String?, port: Int): String = ""
            override fun getSelectionArgs(uri: String, selection: MutableMap<String, String>) {}
            override fun usesNetwork(): Boolean = false
            override fun getLocalIpAddress(): String? = null
        }
    }

    companion object {
        fun fromProtocol(protocol: String?): Transport? = when (protocol) {
            "ssh" -> Ssh
            "telnet" -> Telnet
            "local" -> Local
            else -> null
        }

        fun allTransports(): List<Transport> = listOf(Ssh, Telnet, Local)
    }
}
