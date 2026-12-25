package org.connectbot.transport

import idv.neo.communication.CommunicationTransport
import idv.neo.communication.FakeTransport
import idv.neo.communication.SshEngine
import idv.neo.communication.cbssh.CbsshUnsupportedTransport
import idv.neo.communication.russh.RusshTransport

/**
 * iOS transport factory：russh 經 cinterop staticlib（預設引擎）；
 * cbssh 是純 JVM jar，iOS 明確不支援（capabilities 空、呼叫拋
 * UnsupportedSshFeature engine=CBSSH platform=IOS）。
 */
actual fun createSshTransport(engine: SshEngine): CommunicationTransport = when (engine) {
    SshEngine.RUSSH -> RusshTransport()
    SshEngine.CBSSH -> CbsshUnsupportedTransport()
    SshEngine.FAKE -> FakeTransport()
}
