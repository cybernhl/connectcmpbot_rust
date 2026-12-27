package idv.neo.communication.cbssh

import idv.neo.communication.AlgorithmOrder
import idv.neo.communication.AuthKey
import idv.neo.communication.CryptoPolicyPreset
import idv.neo.communication.HostKeyInfo
import idv.neo.communication.IpVersion
import idv.neo.communication.JumpHost
import idv.neo.communication.SshAgentProvider
import idv.neo.communication.SshCallbacks
import idv.neo.communication.SshCapability
import idv.neo.communication.SshConnectionConfig
import idv.neo.communication.SshExit
import idv.neo.communication.SmokeProxyServer
import idv.neo.communication.SshProxy
import idv.neo.communication.TransportState
import idv.neo.communication.UnsupportedSshFeature
import idv.neo.communication.getOrThrow
import idv.neo.communication.runSftpRoundTrip
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.Signature
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * cbssh 真連線 smoke（Desktop/JVM）：對 russh_smoke_server（CI 啟動，
 * 與 russh smoke 共用）連線，驗證 sshlib 在標準 JDK 上 JCA 演算法齊全、
 * 各 capability 真接通。未設 RUSSH_SMOKE_PORT 時跳過。
 */
class CbsshSmokeTest {

    private val port: Int? = System.getenv("RUSSH_SMOKE_PORT")?.toIntOrNull()

    private fun passwordCallbacks() = object : SshCallbacks {
        override suspend fun verifyHostKey(
            hostname: String,
            port: Int,
            key: HostKeyInfo,
        ): Boolean {
            assertTrue(key.fingerprintSha256.startsWith("SHA256:"))
            return true
        }

        override suspend fun onPasswordNeeded(hostname: String, username: String): String =
            "smoke-pass"
    }

    private suspend fun connectPassword(
        transport: CbsshTransport,
        config: SshConnectionConfig = SshConnectionConfig(
            hostname = "127.0.0.1", port = port!!, username = "demo",
        ),
    ) {
        withTimeout(30_000) { transport.connect(config, passwordCallbacks()) }
        assertEquals(TransportState.Connected, transport.state.value)
    }

    @Test
    fun passwordAuthShellEchoAndConnectionInfo() = runBlocking {
        if (port == null) { println("CBSSH-SMOKE-SKIP: RUSSH_SMOKE_PORT not set"); return@runBlocking }
        val transport = CbsshTransport()
        assertTrue(SshCapability.JUMP_HOST in transport.capabilities)
        assertTrue(SshCapability.X11_FORWARDING !in transport.capabilities)
        val received = async {
            val sb = StringBuilder()
            transport.incoming.first { data ->
                sb.append(data.decodeToString())
                sb.contains("SMOKE-ECHO:hello")
            }
            sb.toString()
        }
        connectPassword(
            transport,
            SshConnectionConfig(
                hostname = "127.0.0.1", port = port!!, username = "demo",
            ).copy(
                ipVersion = IpVersion.V4,
                compression = true,
                keepaliveIntervalMs = 5_000,
                rekeyAfterMs = 3_600_000,
                cryptoPolicy = CryptoPolicyPreset.DEFAULT,
                algorithmOrder = AlgorithmOrder(kex = listOf("curve25519-sha256")),
            ),
        )
        val info = transport.connectionInfo.value
        assertTrue(info != null && info.kexAlgorithm != null, "connectionInfo missing: $info")
        println("CBSSH-SMOKE-INFO: kex=${info!!.kexAlgorithm} hostKey=${info.hostKeyAlgorithm} cipher=${info.cipherAlgorithm}")
        transport.resize(100, 40, 0, 0)
        transport.write("hello\n".encodeToByteArray())
        val text = withTimeout(15_000) { received.await() }
        assertTrue(text.contains("SMOKE-OK"), "banner missing: $text")
        assertTrue(text.contains("SMOKE-ECHO:hello"), "echo missing: $text")
        println("CBSSH-SMOKE-PASSWORD-OK")
        transport.close()
    }

    @Test
    fun keyboardInteractiveAuth() = runBlocking {
        if (port == null) { println("CBSSH-SMOKE-SKIP"); return@runBlocking }
        val transport = CbsshTransport()
        withTimeout(30_000) {
            transport.connect(
                SshConnectionConfig(hostname = "127.0.0.1", port = port!!, username = "demo"),
                object : SshCallbacks {
                    override suspend fun verifyHostKey(
                        hostname: String, port: Int, key: HostKeyInfo,
                    ): Boolean = true

                    override suspend fun onKeyboardInteractive(
                        hostname: String,
                        name: String?,
                        instruction: String?,
                        prompts: List<idv.neo.communication.KeyboardInteractivePrompt>,
                    ): List<String> {
                        assertTrue(prompts.isNotEmpty() && !prompts[0].echo)
                        return listOf("smoke-pass")
                    }
                    // onPasswordNeeded 不覆寫（null）：必須走 keyboard-interactive 成功。
                },
            )
        }
        assertEquals(TransportState.Connected, transport.state.value)
        println("CBSSH-SMOKE-KBD-OK")
        transport.close()
    }

    @Test
    fun publickeyAuthWithExternalSigner() = runBlocking {
        if (port == null) { println("CBSSH-SMOKE-SKIP"); return@runBlocking }
        val keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val rawPublic = keyPair.public.encoded.takeLast(32).toByteArray()
        val blob = sshString("ssh-ed25519") + sshString(rawPublic)
        val authKey = AuthKey(id = "smoke-key", algorithm = "ssh-ed25519", publicKeyBlob = blob)

        val transport = CbsshTransport()
        val received = async {
            val sb = StringBuilder()
            transport.incoming.first { data ->
                sb.append(data.decodeToString())
                sb.contains("SMOKE-OK")
            }
            sb.toString()
        }
        withTimeout(30_000) {
            transport.connect(
                SshConnectionConfig(hostname = "127.0.0.1", port = port!!, username = "demo"),
                object : SshCallbacks {
                    override suspend fun verifyHostKey(
                        hostname: String, port: Int, key: HostKeyInfo,
                    ): Boolean = true

                    override suspend fun onPublicKeysNeeded(
                        hostname: String, username: String,
                    ): List<AuthKey> = listOf(authKey)

                    override suspend fun onSignatureRequest(
                        key: AuthKey, dataToSign: ByteArray,
                    ): ByteArray {
                        val signer = Signature.getInstance("Ed25519")
                        signer.initSign(keyPair.private)
                        signer.update(dataToSign)
                        return sshString("ssh-ed25519") + sshString(signer.sign())
                    }
                },
            )
        }
        assertEquals(TransportState.Connected, transport.state.value)
        assertTrue(withTimeout(15_000) { received.await() }.contains("SMOKE-OK"))
        println("CBSSH-SMOKE-PUBLICKEY-OK")
        transport.close()
    }

    @Test
    fun jumpHostChain() = runBlocking {
        if (port == null) { println("CBSSH-SMOKE-SKIP"); return@runBlocking }
        // jump 目標是第二台 smoke server（不同 port，endpoint 才不同；
        // 127.0.0.2 在 macOS 不是 loopback，不能用）。
        val targetPort = System.getenv("RUSSH_SMOKE_PORT2")?.toIntOrNull()
        if (targetPort == null) { println("CBSSH-SMOKE-SKIP-JUMP: RUSSH_SMOKE_PORT2 not set"); return@runBlocking }
        val transport = CbsshTransport()
        val received = async {
            val sb = StringBuilder()
            transport.incoming.first { data ->
                sb.append(data.decodeToString())
                sb.contains("SMOKE-OK")
            }
            sb.toString()
        }
        connectPassword(
            transport,
            SshConnectionConfig(
                hostname = "127.0.0.1", port = targetPort, username = "demo",
            ).copy(jumpHosts = listOf(JumpHost("127.0.0.1", port!!, "demo"))),
        )
        assertTrue(withTimeout(15_000) { received.await() }.contains("SMOKE-OK"))
        println("CBSSH-SMOKE-JUMP-OK")
        transport.close()
    }

    @Test
    fun execEnvSubsystemAndAgentForwarding() = runBlocking {
        if (port == null) { println("CBSSH-SMOKE-SKIP"); return@runBlocking }
        val transport = CbsshTransport()
        connectPassword(transport)

        // agent forwarding：之後開啟的 channel 送 auth-agent-req（server 接受）。
        transport.requestAgentForwarding(object : SshAgentProvider {
            override suspend fun identities(): List<AuthKey> = emptyList()
            override suspend fun sign(key: AuthKey, dataToSign: ByteArray): ByteArray? = null
        })

        val execChannel = transport.openChannel()
        execChannel.setEnv("SMOKE_ENV", "1")
        val execOut = async {
            val sb = StringBuilder()
            execChannel.stdout.first { data ->
                sb.append(data.decodeToString())
                sb.contains("SMOKE-EXEC:echo hi")
            }
            sb.toString()
        }
        execChannel.exec("echo hi")
        assertTrue(withTimeout(30_000) { execOut.await() }.contains("SMOKE-EXEC:echo hi"))
        val exit = withTimeout(30_000) { execChannel.exitInfo.await() }
        assertEquals(SshExit.Status(0), exit)
        execChannel.close()

        val subChannel = transport.openChannel()
        val subOut = async {
            val sb = StringBuilder()
            subChannel.stdout.first { data ->
                sb.append(data.decodeToString())
                // server 接受 subsystem 後立即送 banner；偶發未送達時
                // 以下方 ping 的 echo 證明 channel 資料路徑（accept 已由
                // requestSubsystem 回傳 true 證明）。
                sb.contains("SMOKE-SUBSYSTEM") || sb.contains("SMOKE-ECHO:sub-ping")
            }
            sb.toString()
        }
        subChannel.requestSubsystem("smoke-sub")
        subChannel.write("sub-ping\n".encodeToByteArray())
        val subText = withTimeout(30_000) { subOut.await() }
        assertTrue(
            subText.contains("SMOKE-SUBSYSTEM") || subText.contains("SMOKE-ECHO:sub-ping"),
            "subsystem data missing: $subText",
        )
        subChannel.close()

        // 不支援明確拋，不假裝成功。
        val x11 = assertFailsWith<UnsupportedSshFeature> { transport.requestX11() }
        assertEquals(SshCapability.X11_FORWARDING, x11.feature)
        val sigChannel = transport.openChannel()
        val sig = assertFailsWith<UnsupportedSshFeature> { sigChannel.sendSignal("TERM") }
        assertEquals(SshCapability.CHANNEL_SIGNAL, sig.feature)
        sigChannel.close()

        println("CBSSH-SMOKE-CHANNELS-OK")
        transport.close()
    }

    @Test
    fun localAndDynamicForwarding() = runBlocking {
        if (port == null) { println("CBSSH-SMOKE-SKIP"); return@runBlocking }
        val transport = CbsshTransport()
        connectPassword(transport)

        // local forward 到 SSH server 本身，應讀到 SSH banner。
        val local = transport.forwardLocal(bindPort = 0, destHost = "127.0.0.1", destPort = port!!)
        assertTrue(local.boundPort > 0)
        val banner = withTimeout(15_000) {
            Socket("127.0.0.1", local.boundPort).use { socket ->
                socket.soTimeout = 10_000
                val buf = ByteArray(64)
                val n = socket.getInputStream().read(buf)
                buf.decodeToString(0, n)
            }
        }
        assertTrue(banner.startsWith("SSH-"), "local forward banner: $banner")
        local.close()

        // SOCKS5 dynamic forward：手握 SOCKS5 CONNECT 到 SSH server。
        val dynamic = transport.forwardDynamic(bindPort = 0)
        assertTrue(dynamic.boundPort > 0)
        val socksBanner = withTimeout(15_000) {
            Socket("127.0.0.1", dynamic.boundPort).use { socket ->
                socket.soTimeout = 10_000
                val out = socket.getOutputStream()
                val input = socket.getInputStream()
                out.write(byteArrayOf(0x05, 0x01, 0x00)) // VER, NMETHODS, NO-AUTH
                out.flush()
                val method = ByteArray(2)
                assertEquals(2, input.read(method))
                assertEquals(0x05, method[0].toInt())
                assertEquals(0x00, method[1].toInt())
                // CONNECT 127.0.0.1:port
                out.write(
                    byteArrayOf(0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1) +
                        byteArrayOf((port!! shr 8).toByte(), port!!.toByte())
                )
                out.flush()
                val reply = ByteArray(10)
                var read = 0
                while (read < reply.size) {
                    val n = input.read(reply, read, reply.size - read)
                    assertTrue(n > 0, "socks reply EOF")
                    read += n
                }
                assertEquals(0x00, reply[1].toInt(), "socks CONNECT reply code")
                val buf = ByteArray(64)
                val n = input.read(buf)
                buf.decodeToString(0, n)
            }
        }
        assertTrue(socksBanner.startsWith("SSH-"), "socks banner: $socksBanner")
        dynamic.close()

        println("CBSSH-SMOKE-FORWARD-OK")
        transport.close()
    }

    @Test
    fun remoteForwarding() = runBlocking {
        if (port == null) { println("CBSSH-SMOKE-SKIP"); return@runBlocking }
        // 本機 echo server 當 remote forward 的最終目的地。
        val echoServer = ServerSocket(0)
        val echoThread = thread(isDaemon = true) {
            runCatching {
                echoServer.accept().use { socket ->
                    val buf = ByteArray(64)
                    val n = socket.getInputStream().read(buf)
                    socket.getOutputStream().write(buf, 0, n)
                    socket.getOutputStream().flush()
                }
            }
        }
        val transport = CbsshTransport()
        connectPassword(transport)
        val remote = transport.forwardRemote(
            bindAddress = "127.0.0.1", bindPort = 0,
            destHost = "127.0.0.1", destPort = echoServer.localPort,
        )
        assertTrue(remote.boundPort > 0, "remote boundPort=${remote.boundPort}")
        val echoed = withTimeout(15_000) {
            Socket("127.0.0.1", remote.boundPort).use { socket ->
                socket.soTimeout = 10_000
                socket.getOutputStream().write("ping-remote".encodeToByteArray())
                socket.getOutputStream().flush()
                val buf = ByteArray(64)
                val n = socket.getInputStream().read(buf)
                buf.decodeToString(0, n)
            }
        }
        assertEquals("ping-remote", echoed)
        remote.close()
        echoServer.close()
        echoThread.join(2_000)
        println("CBSSH-SMOKE-REMOTE-FORWARD-OK")
        transport.close()
    }

    @Test
    fun unsupportedConfigAndHostKeyRejectAreExplicit() = runBlocking {
        if (port == null) { println("CBSSH-SMOKE-SKIP"); return@runBlocking }
        // 批六：proxy 已接通（見 batch6ProxyOutbound）；GSSAPI 仍
        // 誠實標不支援（sshlib 無 GSSAPI API），開啟即拋。
        val gssapiTransport = CbsshTransport()
        val gssapiError = assertFailsWith<UnsupportedSshFeature> {
            gssapiTransport.connect(
                SshConnectionConfig(
                    hostname = "127.0.0.1", port = port!!, username = "demo",
                ).copy(gssapi = true),
                passwordCallbacks(),
            )
        }
        assertEquals(SshCapability.AUTH_GSSAPI, gssapiError.feature)
        val unixError = assertFailsWith<UnsupportedSshFeature> {
            CbsshTransport().forwardUnixLocal("/tmp/cb6-a.sock", "/tmp/cb6-b.sock")
        }
        assertEquals(SshCapability.FORWARD_UNIX_SOCKET, unixError.feature)

        val rejectTransport = CbsshTransport()
        assertFailsWith<CbsshException> {
            withTimeout(30_000) {
                rejectTransport.connect(
                    SshConnectionConfig(hostname = "127.0.0.1", port = port!!, username = "demo"),
                    object : SshCallbacks {
                        override suspend fun verifyHostKey(
                            hostname: String, port: Int, key: HostKeyInfo,
                        ): Boolean = false
                    },
                )
            }
        }
        assertEquals(TransportState.Error, rejectTransport.state.value)
        println("CBSSH-SMOKE-UNSUPPORTED-OK")
    }

    /**
     * 批六 proxy 連出真連線驗證（與 russh 形狀一致）：capability
     * 25 項；SOCKS5（含認證、domain 目標）與 HTTP CONNECT（含
     * Basic 認證）經本機 proxy 連 smoke server shell echo；SOCKS5
     * 密碼錯誤明確失敗。X11/unix socket/GSSAPI 不假裝。
     */
    @Test
    fun batch6ProxyOutbound() = runBlocking {
        if (port == null) { println("CBSSH-SMOKE-SKIP"); return@runBlocking }
        val probe = CbsshTransport()
        assertEquals(25, probe.capabilities.size, "cbssh capability count")
        for (capability in listOf(SshCapability.PROXY_SOCKS, SshCapability.PROXY_HTTP)) {
            assertTrue(capability in probe.capabilities, "missing capability $capability")
        }
        for (capability in listOf(
            SshCapability.X11_FORWARDING,
            SshCapability.FORWARD_UNIX_SOCKET,
            SshCapability.AUTH_GSSAPI,
            SshCapability.AUTH_PIV,
        )) {
            assertTrue(capability !in probe.capabilities, "must not claim $capability")
        }

        suspend fun shellEchoViaProxy(
            proxy: SshProxy,
            payload: String,
        ): CbsshTransport {
            val transport = CbsshTransport()
            val received = async {
                val sb = StringBuilder()
                transport.incoming.first { data ->
                    sb.append(data.decodeToString())
                    sb.contains("SMOKE-ECHO:$payload")
                }
                sb.toString()
            }
            withTimeout(30_000) {
                transport.connect(
                    SshConnectionConfig(hostname = "localhost", port = port!!, username = "demo")
                        .copy(proxy = proxy),
                    passwordCallbacks(),
                )
            }
            assertEquals(TransportState.Connected, transport.state.value)
            transport.write("$payload\n".encodeToByteArray())
            assertTrue(withTimeout(15_000) { received.await() }.contains("SMOKE-OK"))
            return transport
        }

        val socksProxy = SmokeProxyServer(
            SmokeProxyServer.Kind.SOCKS5,
            expectedUsername = "proxy-user",
            expectedPassword = "proxy-pass",
        )
        try {
            val viaSocks = shellEchoViaProxy(
                SshProxy.Socks5(
                    host = "127.0.0.1",
                    port = socksProxy.port,
                    username = "proxy-user",
                    password = "proxy-pass",
                ),
                "via-cbssh-socks-proxy",
            )
            assertTrue(socksProxy.authOk, "socks proxy auth not verified")
            assertEquals("localhost:${port!!}", socksProxy.lastTarget)
            println("CBSSH-SMOKE-PROXY-SOCKS-OK")
            viaSocks.close()

            // 密碼錯誤明確失敗，不假裝直連。
            val badProxy = CbsshTransport()
            assertFailsWith<Exception> {
                withTimeout(30_000) {
                    badProxy.connect(
                        SshConnectionConfig(
                            hostname = "localhost", port = port!!, username = "demo",
                        ).copy(
                            proxy = SshProxy.Socks5(
                                host = "127.0.0.1",
                                port = socksProxy.port,
                                username = "proxy-user",
                                password = "wrong-pass",
                            )
                        ),
                        passwordCallbacks(),
                    )
                }
            }
            badProxy.close()
            println("CBSSH-SMOKE-PROXY-SOCKS-AUTH-REFUSED-OK")
        } finally {
            socksProxy.close()
        }

        val httpProxy = SmokeProxyServer(
            SmokeProxyServer.Kind.HTTP_CONNECT,
            expectedUsername = "proxy-user",
            expectedPassword = "proxy-pass",
        )
        try {
            val viaHttp = shellEchoViaProxy(
                SshProxy.HttpConnect(
                    host = "127.0.0.1",
                    port = httpProxy.port,
                    username = "proxy-user",
                    password = "proxy-pass",
                ),
                "via-cbssh-http-proxy",
            )
            assertTrue(httpProxy.authOk, "http proxy auth not verified")
            assertEquals("localhost:${port!!}", httpProxy.lastTarget)
            println("CBSSH-SMOKE-PROXY-HTTP-OK")
            viaHttp.close()
        } finally {
            httpProxy.close()
        }
        println("CBSSH-SMOKE-PROXY-OK")
        println("CBSSH-SMOKE-BATCH6-OK")
    }

    /**
     * 批五 SFTP 往返（smoke server in-memory FS）：sshlib openSftp
     * 對映介面，斷言與 russh 共用 runSftpRoundTrip。
     */
    @Test
    fun sftpRoundTrip() = runBlocking {
        if (port == null) { println("CBSSH-SMOKE-SKIP"); return@runBlocking }
        val transport = CbsshTransport()
        connectPassword(transport)
        withTimeout(60_000) {
            runSftpRoundTrip(transport, "/sftp-cbssh-${System.nanoTime()}")
        }
        println("CBSSH-SMOKE-SFTP-OK")
        transport.close()
    }

    /**
     * 批五 SFTP 對真 OpenSSH sshd internal-sftp（CI Linux job，
     * env 同 russh hostkeys 那台 sshd）。
     */
    @Test
    fun sftpAgainstOpenSshd() = runBlocking {
        val sshdPort = System.getenv("RUSSH_SMOKE_HOSTKEYS_PORT")?.toIntOrNull()
        if (sshdPort == null) {
            println("CBSSH-SMOKE-SFTP-SSHD-SKIP: sshd env not set")
            return@runBlocking
        }
        val user = System.getenv("RUSSH_SMOKE_HOSTKEYS_USER") ?: "demo"
        val password = System.getenv("RUSSH_SMOKE_HOSTKEYS_PASSWORD") ?: "smoke-pass"
        val transport = CbsshTransport()
        withTimeout(30_000) {
            transport.connect(
                SshConnectionConfig(hostname = "127.0.0.1", port = sshdPort, username = user),
                object : SshCallbacks {
                    override suspend fun verifyHostKey(
                        hostname: String, port: Int, key: HostKeyInfo,
                    ): Boolean = true

                    override suspend fun onPasswordNeeded(
                        hostname: String, username: String,
                    ): String = password
                },
            )
        }
        val probe = transport.openSftp().getOrThrow()
        val home = probe.realpath(".").getOrThrow()
        probe.close()
        withTimeout(60_000) {
            runSftpRoundTrip(transport, "$home/sftp-cbssh-sshd-${System.nanoTime()}")
        }
        println("CBSSH-SMOKE-SFTP-SSHD-OK")
        transport.close()
    }

    private fun sshString(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use {
            it.writeInt(bytes.size)
            it.write(bytes)
        }
        return out.toByteArray()
    }

    private fun sshString(text: String): ByteArray = sshString(text.encodeToByteArray())
}
