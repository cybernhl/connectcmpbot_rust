package idv.neo.communication

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FakeTransportTest {

    @Test
    fun connectSendsBannerAndEchoesInput() = runTest {
        val transport = FakeTransport()
        val received = mutableListOf<String>()
        val job = launch {
            transport.incoming.collect { received += it.decodeToString() }
        }
        // SharedFlow 無 replay：先讓 collector 訂閱，否則漏掉 banner。
        advanceUntilIdle()

        transport.connect(
            ConnectionConfig(hostname = "example.com", username = "demo")
        )
        advanceUntilIdle()
        assertEquals(TransportState.Connected, transport.state.value)
        assertTrue(received.first().contains("demo@example.com"))

        transport.write("hello".encodeToByteArray())
        advanceUntilIdle()
        // echo 應原樣送回
        assertTrue(received.any { it == "hello" })

        transport.close()
        assertEquals(TransportState.Closed, transport.state.value)
        job.cancel()
    }

    @Test
    fun protocolDefaults() {
        assertEquals(22, CommunicationProtocol.SSH.defaultPort)
        assertEquals(
            CommunicationProtocol.SSH,
            CommunicationProtocol.fromProtocolName("ssh"),
        )
        assertEquals(null, CommunicationProtocol.fromProtocolName("unknown"))
    }
}
