package idv.neo.communication

import idv.neo.communication.cbssh.CbsshUnsupportedTransport
import idv.neo.communication.russh.RusshTransport
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * iOS 真連線 smoke（0.0.V）：simulator 內的 russh cinterop staticlib
 * 連 macOS CI host 上的 russh_smoke_server（127.0.0.1，simulator 與
 * host 共用網路）。未設 RUSSH_SMOKE_PORT 時跳過真連線部分；
 * cbssh 不支援與 capabilities 檢查永遠執行。
 * 真機連線未驗證（simulator 證據不等於真機）。
 */
@OptIn(ExperimentalForeignApi::class)
class IosRusshSmokeTest {

    private val port: Int? = getenv("RUSSH_SMOKE_PORT")?.toKString()?.toIntOrNull()

    @Test
    fun platformAndCapabilities() {
        assertEquals(SshPlatform.IOS, currentSshPlatform)
        assertEquals(SshEngineCapabilities.RUSSH, SshEngineCapabilities.of(SshEngine.RUSSH))
        assertTrue(SshEngineCapabilities.of(SshEngine.CBSSH).isEmpty())
        println("IOS-CAPABILITIES-OK")
    }

    @Test
    fun cbsshUnsupportedOnIos() = runBlocking {
        val transport = CbsshUnsupportedTransport()
        assertEquals(SshEngine.CBSSH, transport.engine)
        assertEquals(SshPlatform.IOS, transport.platform)
        assertTrue(transport.capabilities.isEmpty())
        val e = assertFailsWith<UnsupportedSshFeature> {
            transport.connect(
                SshConnectionConfig(hostname = "127.0.0.1", port = 22, username = "demo"),
                RejectAllSshCallbacks,
            )
        }
        assertEquals(SshEngine.CBSSH, e.engine)
        assertEquals(SshPlatform.IOS, e.platform)
        println("IOS-CBSSH-UNSUPPORTED-OK: ${e.message}")
    }

    @Test
    fun russhPasswordAuthShellEcho() = runBlocking {
        if (port == null) {
            println("IOS-RUSSH-SMOKE-SKIP: RUSSH_SMOKE_PORT not set")
            return@runBlocking
        }
        val transport = RusshTransport()
        assertEquals(SshPlatform.IOS, transport.platform)
        val received = async {
            val sb = StringBuilder()
            transport.incoming.first { data ->
                sb.append(data.decodeToString())
                sb.contains("SMOKE-ECHO:hello-ios")
            }
            sb.toString()
        }
        var hostKeyVerified = false
        withTimeout(30_000) {
            transport.connect(
                SshConnectionConfig(hostname = "127.0.0.1", port = port!!, username = "demo"),
                object : SshCallbacks {
                    override suspend fun verifyHostKey(
                        hostname: String,
                        port: Int,
                        key: HostKeyInfo,
                    ): Boolean {
                        assertTrue(key.fingerprintSha256.startsWith("SHA256:"))
                        hostKeyVerified = true
                        return true
                    }

                    override suspend fun onPasswordNeeded(
                        hostname: String,
                        username: String,
                    ): String = "smoke-pass"
                },
            )
        }
        assertTrue(hostKeyVerified, "hostkey callback not invoked")
        assertEquals(TransportState.Connected, transport.state.value)
        transport.resize(100, 40, 0, 0)
        transport.write("hello-ios\n".encodeToByteArray())
        val text = withTimeout(15_000) { received.await() }
        assertTrue(text.contains("SMOKE-OK"), "banner missing: $text")
        assertTrue(text.contains("SMOKE-ECHO:hello-ios"), "echo missing: $text")
        println("IOS-RUSSH-SMOKE-OK: ${text.replace("\r", "\\r").replace("\n", "\\n")}")
        transport.close()
    }
}
