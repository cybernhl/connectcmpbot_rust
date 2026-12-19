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
