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
 * 預設 RUSSH（開箱真連線；0.0.T 前預設 FAKE 且無 UI 可改，
 * 使用者實測 Desktop 無法連線的根因之一）。Host 列表可切換
 * 引擎，FAKE 只供 demo/預覽。UI 以 [sshCapabilities]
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
        /** 目前選用的 SSH 引擎。預設 RUSSH，開箱可真連線。 */
        var sshEngine: SshEngine = SshEngine.RUSSH

        /**
         * 已儲存密碼查詢（hostId -> password），由 App 注入
         * SecurePasswordStorage。null 或查無時連線流程跳
         * password prompt 問使用者（見 CommunicationTransportAdapter）。
         */
        var savedPasswordProvider: ((Long) -> String?)? = null

        /**
         * known-hosts 記錄（App 注入 Room 版）。首次連線 prompt
         * 確認 fingerprint 後記錄，之後相同 key 不再跳 prompt、
         * key 變更跳警告 prompt。null 時每次都 prompt。
         */
        var knownHostsStore: KnownHostsStore? = null

        /**
         * 除錯用 host key 自動通過開關，預設關。開啟時印
         * fingerprint 並直接通過、不寫 known-hosts。正式使用
         * 不要開啟——那等於關閉 MITM 防護。
         */
        var debugAutoAcceptHostKey: Boolean = false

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
