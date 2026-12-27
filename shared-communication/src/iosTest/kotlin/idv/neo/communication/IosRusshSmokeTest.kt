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
        assertEquals(26, transport.capabilities.size, "russh iOS capability count")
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
    /**
     * 批四（cinterop C ABI）：capability 26 項（含批五 SFTP 與批六 unix/proxy，外部 agent/X11 不在
     * iOS 集內、開啟明確拋 UnsupportedSshFeature）；host key
     * certificate 呈現（連 cert server，verifyHostKey 收到 cert
     * algorithm/isCertificate；認證用 dummy 簽名故意失敗——iOS 無
     * Ed25519 signer，cert 認證簽名路徑由 JVM/Android 證明，同一份
     * Rust authenticate_certificate_with）；agent forwarding relay
     * （dummy identity 簽名，server 回 UNVERIFIED marker 證明
     * identities/sign 往返）。
     */
    @Test
    fun russhBatch4AuthCompletion() = runBlocking {
        val certPort = getenv("RUSSH_SMOKE_CERT_PORT")?.toKString()?.toIntOrNull()
        if (port == null || certPort == null) {
            println("IOS-RUSSH-BATCH4-SKIP: smoke env not set")
            return@runBlocking
        }
        val probe = RusshTransport()
        for (capability in listOf(
            SshCapability.AUTH_CERTIFICATE,
            SshCapability.HOSTKEY_CERTIFICATE,
            SshCapability.HOSTKEY_UPDATE_LEARNING,
            SshCapability.AGENT_FORWARDING,
        )) {
            assertTrue(capability in probe.capabilities, "missing capability $capability")
        }
        assertTrue(
            SshCapability.AUTH_EXTERNAL_AGENT !in probe.capabilities,
            "external agent must not be claimed on iOS",
        )
        assertEquals(26, probe.capabilities.size, "russh iOS capability count")
        // 批六：unix socket/proxy 在 iOS 集內（C ABI 同步）；X11
        // Desktop 限定、GSSAPI/FIDO2/PIV russh 不假裝。
        for (capability in listOf(
            SshCapability.FORWARD_UNIX_SOCKET,
            SshCapability.PROXY_SOCKS,
            SshCapability.PROXY_HTTP,
        )) {
            assertTrue(capability in probe.capabilities, "missing capability $capability")
        }
        for (capability in listOf(
            SshCapability.X11_FORWARDING,
            SshCapability.AUTH_GSSAPI,
            SshCapability.AUTH_FIDO2_SK,
            SshCapability.AUTH_PIV,
        )) {
            assertTrue(capability !in probe.capabilities, "must not claim $capability")
        }
        val x11Error = assertFailsWith<UnsupportedSshFeature> {
            RusshTransport().requestX11()
        }
        assertEquals(SshCapability.X11_FORWARDING, x11Error.feature)
        assertEquals(SshPlatform.IOS, x11Error.platform)
        println("IOS-RUSSH-BATCH6-OK")

        // External agent explicitly unsupported on iOS.
        val extAgentError = assertFailsWith<UnsupportedSshFeature> {
            RusshTransport().connect(
                SshConnectionConfig(
                    hostname = "127.0.0.1", port = port!!, username = "demo",
                    externalAgent = true,
                ),
                RejectAllSshCallbacks,
            )
        }
        assertEquals(SshEngine.RUSSH, extAgentError.engine)
        assertEquals(SshPlatform.IOS, extAgentError.platform)
        assertEquals(SshCapability.AUTH_EXTERNAL_AGENT, extAgentError.feature)
        println("IOS-RUSSH-EXTAGENT-UNSUPPORTED-OK")

        // Host key certificate presentation against the cert server.
        // Auth intentionally fails (dummy signature): the host key
        // callback fires during kex, before authentication.
        val captured = mutableListOf<HostKeyInfo>()
        val certTransport = RusshTransport()
        assertFailsWith<Exception> {
            withTimeout(30_000) {
                certTransport.connect(
                    SshConnectionConfig(
                        hostname = "127.0.0.1", port = certPort, username = "demo",
                        hostKeyCertificates = true,
                    ),
                    object : SshCallbacks {
                        override suspend fun verifyHostKey(
                            hostname: String,
                            port: Int,
                            key: HostKeyInfo,
                        ): Boolean {
                            captured.add(key)
                            return true
                        }

                        override suspend fun onPublicKeysNeeded(
                            hostname: String,
                            username: String,
                        ): List<AuthKey> = listOf(
                            AuthKey(
                                id = "ios-dummy-cert",
                                algorithm = "ssh-ed25519-cert-v01@openssh.com",
                                publicKeyBlob = IOS_SMOKE_USER_CERT_BLOB,
                                kind = AuthKeyKind.CERTIFICATE,
                            )
                        )

                        override suspend fun onSignatureRequest(
                            key: AuthKey,
                            dataToSign: ByteArray,
                        ): ByteArray = sshStringIos("ssh-ed25519") + sshStringIos(ByteArray(64))
                    },
                )
            }
        }
        assertEquals(1, captured.size)
        assertTrue(captured.single().isCertificate, "host key must be certificate")
        assertEquals("ssh-ed25519-cert-v01@openssh.com", captured.single().algorithm)
        assertTrue(captured.single().fingerprintSha256.startsWith("SHA256:"))
        println("IOS-RUSSH-HOSTKEY-CERT-OK")

        // Agent forwarding relay with a dummy identity: the server
        // lists identities and requests a signature; a non-Ed25519
        // identity yields the UNVERIFIED marker (relay round-trip).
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
        val dummyKey = AuthKey(
            id = "ios-dummy-agent-key",
            algorithm = "ssh-rsa",
            publicKeyBlob = sshStringIos("ssh-rsa") + sshStringIos(ByteArray(4)),
            comment = "ios dummy",
        )
        transport.requestAgentForwarding(object : SshAgentProvider {
            override suspend fun identities(): List<AuthKey> = listOf(dummyKey)

            override suspend fun sign(key: AuthKey, dataToSign: ByteArray): ByteArray {
                assertEquals("ios-dummy-agent-key", key.id)
                assertEquals("smoke-agent-data", dataToSign.decodeToString())
                return sshStringIos("ssh-rsa") + sshStringIos(ByteArray(8))
            }
        })
        val channel = transport.openChannel()
        var collected = ""
        val collector = async {
            channel.stdout.collect { data ->
                collected += data.decodeToString()
            }
        }
        kotlinx.coroutines.delay(50)
        channel.exec("agent-sign")
        val out = withTimeout(15_000) {
            while (true) {
                val text = collected
                if (text.contains("SMOKE-AGENT-SIGN-UNVERIFIED") ||
                    text.contains("SMOKE-AGENT-ERROR") ||
                    text.contains("SMOKE-AGENT-UNAVAILABLE")
                ) return@withTimeout text
                kotlinx.coroutines.delay(20)
            }
            @Suppress("UNREACHABLE_CODE") ""
        }
        assertTrue(out.contains("SMOKE-AGENT-IDENTITIES:1"), "agent out: $out")
        assertTrue(
            out.contains("SMOKE-AGENT-SIGN-UNVERIFIED:ssh-rsa"),
            "agent out: $out",
        )
        collector.cancel()
        channel.close()
        transport.close()
        println("IOS-RUSSH-BATCH4-OK")
    }

    /** 批五 SFTP（iOS cinterop）：往返斷言與 JVM 共用 runSftpRoundTrip。 */
    @Test
    fun russhSftpRoundTrip() = runBlocking {
        if (port == null) {
            println("IOS-RUSSH-SFTP-SKIP: RUSSH_SMOKE_PORT not set")
            return@runBlocking
        }
        assertTrue(SshCapability.SFTP in SshEngineCapabilities.RUSSH)
        val transport = RusshTransport()
        withTimeout(30_000) {
            transport.connect(
                SshConnectionConfig(hostname = "127.0.0.1", port = port!!, username = "demo"),
                object : SshCallbacks {
                    override suspend fun verifyHostKey(
                        hostname: String, port: Int, key: HostKeyInfo,
                    ): Boolean = true

                    override suspend fun onPasswordNeeded(
                        hostname: String, username: String,
                    ): String = "smoke-pass"
                },
            )
        }
        withTimeout(60_000) {
            runSftpRoundTrip(transport, "/sftp-ios-${kotlin.random.Random.nextInt(1_000_000_000)}")
        }
        println("IOS-RUSSH-SFTP-OK")
        transport.close()
    }
}

private fun sshStringIos(bytes: ByteArray): ByteArray {
    val out = ByteArray(4 + bytes.size)
    out[0] = (bytes.size ushr 24).toByte()
    out[1] = (bytes.size ushr 16).toByte()
    out[2] = (bytes.size ushr 8).toByte()
    out[3] = bytes.size.toByte()
    bytes.copyInto(out, 4)
    return out
}

private fun sshStringIos(text: String): ByteArray = sshStringIos(text.encodeToByteArray())

/**
 * Smoke user certificate (test-only, deterministic CA/user seed in
 * russh_smoke_server cert mode; nonce differs per generation but the
 * CA/principal are what the server checks).
 */
@OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
private val IOS_SMOKE_USER_CERT_BLOB: ByteArray = kotlin.io.encoding.Base64.decode(
    "AAAAIHNzaC1lZDI1NTE5LWNlcnQtdjAxQG9wZW5zc2guY29tAAAAEHlikjm9+23t6MMQZAyNthIAAAAgxoImN8fTEOxXYnvgC6JZ0lN0n0qvZERwz/vlOjX3MkIAAAAAAAAAAgAAAAEAAAAQcnVzc2gtc21va2UtdXNlcgAAAAgAAAAEZGVtbwAAAAAAAAAAAAAAAPSGVwAAAAAAAAAAAAAAAAAAAAAzAAAAC3NzaC1lZDI1NTE5AAAAIKzcyElNRY9Ep6qsHWqE7GJNruiENtsq4m5numRaEGIoAAAAUwAAAAtzc2gtZWQyNTUxOQAAAEAYWF6HYpYtWeZHqnz+uynDP2fJUsblTkceD4S6NXsvoAvfuqTfsEztfFDRAUsXjPl24mcpuO3hYH978jqd7bEE"
)
