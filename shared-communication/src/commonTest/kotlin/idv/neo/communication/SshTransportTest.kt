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
        // 批五：兩引擎實際接通才標 SFTP。批六長尾後最終計數：
        // russh 共通 26（+unix socket/proxy 兩項）、Desktop 28
        // （+外部 agent/X11）、cbssh 25（+proxy 兩項）。
        assertTrue(SshCapability.SFTP in SshEngineCapabilities.RUSSH)
        assertTrue(SshCapability.SFTP in SshEngineCapabilities.RUSSH_DESKTOP)
        assertTrue(SshCapability.SFTP in SshEngineCapabilities.CBSSH)
        assertEquals(26, SshEngineCapabilities.RUSSH.size)
        assertEquals(28, SshEngineCapabilities.RUSSH_DESKTOP.size)
        assertEquals(25, SshEngineCapabilities.CBSSH.size)
        assertTrue(
            SshCapability.SFTP !in
                SshEngineCapabilities.of(SshEngine.CBSSH, SshPlatform.IOS),
        )
    }

    @Test
    fun batch6CapabilityMatrix() {
        // 批六：X11 russh Desktop 限定；unix socket russh 三平台；
        // proxy 兩引擎；GSSAPI/FIDO2/PIV russh 不假裝。
        val russh = SshEngineCapabilities.RUSSH
        val desktop = SshEngineCapabilities.RUSSH_DESKTOP
        val cbssh = SshEngineCapabilities.CBSSH
        assertTrue(SshCapability.X11_FORWARDING in desktop)
        assertTrue(SshCapability.X11_FORWARDING !in russh)
        assertTrue(SshCapability.X11_FORWARDING !in cbssh)
        assertTrue(SshCapability.FORWARD_UNIX_SOCKET in russh)
        assertTrue(SshCapability.FORWARD_UNIX_SOCKET !in cbssh)
        for (capability in listOf(SshCapability.PROXY_SOCKS, SshCapability.PROXY_HTTP)) {
            assertTrue(capability in russh, "russh missing $capability")
            assertTrue(capability in cbssh, "cbssh missing $capability")
        }
        for (capability in listOf(
            SshCapability.AUTH_GSSAPI,
            SshCapability.AUTH_FIDO2_SK,
            SshCapability.AUTH_PIV,
        )) {
            assertTrue(capability !in desktop, "russh must not claim $capability")
        }
        assertTrue(SshCapability.AUTH_GSSAPI !in cbssh)
        assertTrue(SshCapability.AUTH_PIV !in cbssh)
        // 平台感知：Android/iOS russh 無 X11/外部 agent，iOS cbssh 空。
        for (platform in listOf(SshPlatform.ANDROID, SshPlatform.IOS)) {
            val caps = SshEngineCapabilities.of(SshEngine.RUSSH, platform)
            assertEquals(26, caps.size, "russh $platform capability count")
            assertTrue(SshCapability.X11_FORWARDING !in caps)
            assertTrue(SshCapability.AUTH_EXTERNAL_AGENT !in caps)
        }
        assertEquals(
            28,
            SshEngineCapabilities.of(SshEngine.RUSSH, SshPlatform.DESKTOP).size,
        )
        assertTrue(
            SshEngineCapabilities.of(SshEngine.CBSSH, SshPlatform.IOS).isEmpty(),
        )
    }

    @Test
    fun fakeBatch6Unsupported() = runTest {
        val transport = FakeTransport()
        val x11 = assertFailsWith<UnsupportedSshFeature> { transport.requestX11() }
        assertEquals(SshCapability.X11_FORWARDING, x11.feature)
        val unix = assertFailsWith<UnsupportedSshFeature> {
            transport.forwardUnixLocal("/tmp/a.sock", "/tmp/b.sock")
        }
        assertEquals(SshCapability.FORWARD_UNIX_SOCKET, unix.feature)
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
