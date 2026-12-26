package idv.neo.communication

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SshTransportTest {

    @Test
    fun fakeReportsUnsupportedWithPlatformEngineFeature() = runTest {
        val transport = FakeTransport()
        assertEquals(SshEngine.FAKE, transport.engine)
        assertTrue(transport.capabilities.isEmpty())

        val e = assertFailsWith<UnsupportedSshFeature> {
            transport.forwardLocal(bindPort = 0, destHost = "example.com", destPort = 80)
        }
        assertEquals(SshCapability.FORWARD_LOCAL, e.feature)
        assertEquals(SshEngine.FAKE, e.engine)
        assertEquals(currentSshPlatform, e.platform)
        assertTrue(e.message!!.contains("FORWARD_LOCAL"))
    }

    @Test
    fun fakeOpenSftpUnsupported() = runTest {
        val e = assertFailsWith<UnsupportedSshFeature> {
            FakeTransport().openSftp()
        }
        assertEquals(SshCapability.SFTP, e.feature)
        assertEquals(SshEngine.FAKE, e.engine)
    }

    @Test
    fun sftpCapabilityBothEngines() {
        // 批五：兩引擎實際接通才標 SFTP（russh 共通 23/Desktop 24、cbssh 23）。
        assertTrue(SshCapability.SFTP in SshEngineCapabilities.RUSSH)
        assertTrue(SshCapability.SFTP in SshEngineCapabilities.RUSSH_DESKTOP)
        assertTrue(SshCapability.SFTP in SshEngineCapabilities.CBSSH)
        assertEquals(23, SshEngineCapabilities.RUSSH.size)
        assertEquals(24, SshEngineCapabilities.RUSSH_DESKTOP.size)
        assertEquals(23, SshEngineCapabilities.CBSSH.size)
        assertTrue(
            SshCapability.SFTP !in
                SshEngineCapabilities.of(SshEngine.CBSSH, SshPlatform.IOS),
        )
    }

    @Test
    fun sftpResultGetOrThrowMapsStatus() {
        val e = assertFailsWith<SftpException> {
            SftpResult.ServerError(SftpStatusCode.NO_SUCH_FILE, "gone").getOrThrow()
        }
        assertEquals(SftpStatusCode.NO_SUCH_FILE, e.statusCode)
        assertEquals(2, e.statusCode.code)
        assertEquals(null, SftpResult.Success<String?>(null).getOrThrow())
    }

    @Test
    fun fakeSshConnectStillEchoes() = runTest {
        val transport = FakeTransport()
        transport.connect(
            SshConnectionConfig(hostname = "example.com", username = "demo"),
            RejectAllSshCallbacks,
        )
        assertEquals(TransportState.Connected, transport.state.value)
        transport.close()
    }
}
