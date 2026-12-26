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
                // 批二：preset + algorithm order + IP V4 + rekey 走 C ABI 新參數。
                SshConnectionConfig(
                    base = ConnectionConfig(
                        protocol = CommunicationProtocol.SSH,
                        hostname = "127.0.0.1",
                        port = port!!,
                        username = "demo",
                    ),
                    ipVersion = IpVersion.V4,
                    rekeyAfterMs = 3_600_000,
                    cryptoPolicy = CryptoPolicyPreset.FUTURE,
                    algorithmOrder = AlgorithmOrder(
                        kex = listOf("mlkem768x25519-sha256"),
                    ),
                ),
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
        assertEquals("mlkem768x25519-sha256", transport.connectionInfo.value?.kexAlgorithm)
        println("IOS-RUSSH-BATCH2-OK kex=${transport.connectionInfo.value?.kexAlgorithm}")
        println("IOS-RUSSH-SMOKE-OK: ${text.replace("\r", "\\r").replace("\n", "\\n")}")
        transport.close()
    }

    /** 批一 channel 模型（cinterop C ABI）：env + exec exit code + signal。 */
    @Test
    fun russhChannelExecEnvSignal() = runBlocking {
        if (port == null) {
            println("IOS-RUSSH-CHANNEL-SKIP: RUSSH_SMOKE_PORT not set")
            return@runBlocking
        }
        val transport = RusshTransport()
        withTimeout(30_000) {
            transport.connect(
                SshConnectionConfig(hostname = "127.0.0.1", port = port!!, username = "demo"),
                object : SshCallbacks {
                    override suspend fun verifyHostKey(
                        hostname: String,
                        port: Int,
                        key: HostKeyInfo,
                    ): Boolean = true

                    override suspend fun onPasswordNeeded(
                        hostname: String,
                        username: String,
                    ): String = "smoke-pass"
                },
            )
        }
        // env + exec exit code
        val envChannel = transport.openChannel()
        val envOut = async {
            val sb = StringBuilder()
            envChannel.stdout.first { data ->
                sb.append(data.decodeToString())
                sb.contains("SMOKE-ENV:SMOKE_FOO=ios")
            }
            sb.toString()
        }
        kotlinx.coroutines.delay(50)
        envChannel.setEnv("SMOKE_FOO", "ios")
        envChannel.exec("echo-env")
        assertTrue(withTimeout(15_000) { envOut.await() }.contains("SMOKE-EXEC:echo-env"))
        assertEquals(SshExit.Status(0), withTimeout(15_000) { envChannel.exitInfo.await() })
        envChannel.close()

        val exitChannel = transport.openChannel()
        exitChannel.exec("exit-7")
        assertEquals(SshExit.Status(7), withTimeout(15_000) { exitChannel.exitInfo.await() })
        exitChannel.close()

        // subsystem 被拒必須拋例外
        val badSub = transport.openChannel()
        assertFailsWith<Exception> { badSub.requestSubsystem("no-such-sub") }
        badSub.close()

        println("IOS-RUSSH-CHANNEL-OK")
        transport.close()
    }
    /**
     * 批三（cinterop C ABI）：jump 一跳連通（jump 用 localhost、target
     * 用 127.0.0.1，同一台 smoke server 也能分 endpoint）+ local/
     * dynamic/remote forwarding 開關與 boundPort。forwarding 資料路徑
     * 由 JVM smoke 證明（同一份 Rust），iOS 這裡證明 C ABI 接線與
     * jump 真連線；simulator 證據不等於真機。
     */
    @Test
    fun russhForwardingAndJump() = runBlocking {
        if (port == null) {
            println("IOS-RUSSH-BATCH3-SKIP: RUSSH_SMOKE_PORT not set")
            return@runBlocking
        }
        val callbacks = object : SshCallbacks {
            override suspend fun verifyHostKey(
                hostname: String,
                port: Int,
                key: HostKeyInfo,
            ): Boolean = true

            override suspend fun onPasswordNeeded(hostname: String, username: String): String =
                "smoke-pass"
        }
        val transport = RusshTransport()
        for (capability in listOf(
            SshCapability.FORWARD_LOCAL,
            SshCapability.FORWARD_REMOTE,
            SshCapability.FORWARD_DYNAMIC_SOCKS5,
            SshCapability.JUMP_HOST,
        )) {
            assertTrue(capability in transport.capabilities, "missing capability $capability")
        }
        assertEquals(18, transport.capabilities.size, "russh capability count")
        val received = async {
            val sb = StringBuilder()
            transport.incoming.first { data ->
                sb.append(data.decodeToString())
                sb.contains("SMOKE-ECHO:via-jump-ios")
            }
            sb.toString()
        }
        withTimeout(30_000) {
            transport.connect(
                SshConnectionConfig(
                    hostname = "127.0.0.1", port = port!!, username = "demo",
                ).copy(jumpHosts = listOf(JumpHost("localhost", port!!, "demo"))),
                callbacks,
            )
        }
        assertEquals(TransportState.Connected, transport.state.value)
        transport.write("via-jump-ios\n".encodeToByteArray())
        assertTrue(withTimeout(15_000) { received.await() }.contains("SMOKE-OK"))
        println("IOS-RUSSH-JUMP-OK")

        val local = transport.forwardLocal(bindPort = 0, destHost = "127.0.0.1", destPort = port!!)
        assertTrue(local.boundPort > 0, "local boundPort=${local.boundPort}")
        local.close()
        val dynamic = transport.forwardDynamic(bindPort = 0)
        assertTrue(dynamic.boundPort > 0, "dynamic boundPort=${dynamic.boundPort}")
        dynamic.close()
        val remote = transport.forwardRemote(
            bindAddress = "127.0.0.1", bindPort = 0,
            destHost = "127.0.0.1", destPort = port!!,
        )
        assertTrue(remote.boundPort > 0, "remote boundPort=${remote.boundPort}")
        remote.close()
        println(
            "IOS-RUSSH-FORWARD-OK local=${local.boundPort} " +
                "dynamic=${dynamic.boundPort} remote=${remote.boundPort}"
        )
        transport.close()
        println("IOS-RUSSH-BATCH3-OK")
    }

}
