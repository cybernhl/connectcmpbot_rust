package org.connectbot.transport

import idv.neo.communication.CommunicationProtocol
import idv.neo.communication.FakeTransport
import idv.neo.communication.SshCapability
import idv.neo.communication.SshEngine
import idv.neo.communication.SshEngineCapabilities

/**
 * Simplified Transport class for Compose Multiplatform.
 * Focuses on metadata needed by the UI and repositories.
 *
 * SSH 引擎可插拔：[sshEngine] 決定用 russh / cbssh / fake，
 * 預設 FAKE（demo/預覽）；app 啟動時可改為 RUSSH。
 * CBSSH 尚未接入，選了會明確拋錯。UI 以 [sshCapabilities]
 * 灰掉目前引擎不支援的選項。Telnet/Local 仍是 FakeTransport。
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
            CommunicationTransportAdapter(createSshTransport(sshEngine), protocol)

        /** 以指定引擎建立（不改全域 [sshEngine]）。 */
        fun createInstance(engine: SshEngine): AbsTransport =
            CommunicationTransportAdapter(createSshTransport(engine), protocol)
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
        /** 目前選用的 SSH 引擎。預設 FAKE，避免未設定認證回呼就真連線。 */
        var sshEngine: SshEngine = SshEngine.FAKE

        /** 目前引擎支援的 SSH 功能集合（UI 灰選項用）。 */
        val sshCapabilities: Set<SshCapability>
            get() = SshEngineCapabilities.of(sshEngine)

        fun fromProtocol(protocol: String?): Transport? = when (protocol) {
            "ssh" -> Ssh
            "telnet" -> Telnet
            "local" -> Local
            else -> null
        }

        fun allTransports(): List<Transport> = listOf(Ssh, Telnet, Local)
    }
}
