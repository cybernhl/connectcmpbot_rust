package org.connectbot.transport

import idv.neo.communication.CommunicationProtocol
import idv.neo.communication.FakeTransport

/**
 * Simplified Transport class for Compose Multiplatform.
 * Focuses on metadata needed by the UI and repositories.
 *
 * 階段 1：所有協定先以 shared-communication 的 FakeTransport 實作，
 * 讓 UI 流程跑通。TODO(階段2): SSH 改由 russh 實作
 * （idv.neo.communication 內的 RusshTransport），Telnet/Local 視需求再補真實作。
 */
sealed class Transport {
    abstract val protocol: CommunicationProtocol
    val protocolName: String get() = protocol.protocolName
    val defaultPort: Int get() = protocol.defaultPort
    val usesNetwork: Boolean get() = protocol.usesNetwork
    abstract fun createInstance(): AbsTransport

    object Ssh : Transport() {
        override val protocol = CommunicationProtocol.SSH
        override fun createInstance(): AbsTransport =
            CommunicationTransportAdapter(FakeTransport(), protocol)
    }

    object Telnet : Transport() {
        override val protocol = CommunicationProtocol.TELNET
        override fun createInstance(): AbsTransport =
            CommunicationTransportAdapter(FakeTransport(), protocol)
    }

    object Local : Transport() {
        override val protocol = CommunicationProtocol.LOCAL
        override fun createInstance(): AbsTransport =
            CommunicationTransportAdapter(FakeTransport(), protocol)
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
