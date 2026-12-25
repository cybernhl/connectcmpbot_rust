package org.connectbot.transport

import idv.neo.communication.CommunicationTransport
import idv.neo.communication.FakeTransport
import idv.neo.communication.SshEngine
import idv.neo.communication.cbssh.CbsshTransport
import idv.neo.communication.russh.RusshTransport

actual fun createSshTransport(engine: SshEngine): CommunicationTransport = when (engine) {
    SshEngine.RUSSH -> RusshTransport()
    // cbssh（sshlib 純 JVM jar）：Android 與 Desktop 同一份實作。
    SshEngine.CBSSH -> CbsshTransport()
    SshEngine.FAKE -> FakeTransport()
}
