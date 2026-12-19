package org.connectbot.transport

import idv.neo.communication.CommunicationTransport
import idv.neo.communication.FakeTransport
import idv.neo.communication.SshEngine
import idv.neo.communication.currentSshPlatform
import idv.neo.communication.russh.RusshTransport

actual fun createSshTransport(engine: SshEngine): CommunicationTransport = when (engine) {
    SshEngine.RUSSH -> RusshTransport()
    SshEngine.FAKE -> FakeTransport()
    SshEngine.CBSSH -> throw UnsupportedOperationException(
        "SSH engine CBSSH not yet implemented on platform=$currentSshPlatform (next milestone)"
    )
}
