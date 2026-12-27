package idv.neo.communication.russh

import idv.neo.communication.AlgorithmOrder
import idv.neo.communication.AuthKey
import idv.neo.communication.CryptoPolicyPreset
import idv.neo.communication.IpVersion
import idv.neo.communication.JumpHost
import idv.neo.communication.HostKeyInfo
import idv.neo.communication.PolicyWarning
import idv.neo.communication.SmokeProxyServer
import idv.neo.communication.SshProxy
import idv.neo.communication.UnsupportedSshFeature
import idv.neo.communication.SshCallbacks
import idv.neo.communication.SshCapability
import idv.neo.communication.SshConnectionConfig
import idv.neo.communication.SshExit
import idv.neo.communication.TransportState
import idv.neo.communication.getOrThrow
import idv.neo.communication.runSftpRoundTrip
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.KeyPairGenerator
import java.security.Signature
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 真連線 smoke：對 russh-ffi 的 russh_smoke_server（CI 啟動）連線。
 * 未設 RUSSH_SMOKE_PORT 時跳過（一般 jvmTest 不需要 server）。
 */
class RusshSmokeTest {

    private val port: Int? = System.getenv("RUSSH_SMOKE_PORT")?.toIntOrNull()

    @Test
    fun passwordAuthShellEcho() = runBlocking {
        if (port == null) { println("RUSSH-SMOKE-SKIP: RUSSH_SMOKE_PORT not set"); return@runBlocking }
        val transport = RusshTransport()
        val received = async {
            val sb = StringBuilder()
            transport.incoming.first { data ->
                sb.append(data.decodeToString())
                sb.contains("SMOKE-ECHO:hello")
            }
            sb.toString()
        }
        withTimeout(30_000) { transport.connect(
            SshConnectionConfig(hostname = "127.0.0.1", port = port!!, username = "demo"),
            object : SshCallbacks {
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
            },
        ) }
        assertEquals(TransportState.Connected, transport.state.value)
        transport.resize(100, 40, 0, 0)
        transport.write("hello\n".encodeToByteArray())
        val text = withTimeout(15_000) { received.await() }
        assertTrue(text.contains("SMOKE-OK"), "banner missing: $text")
        assertTrue(text.contains("SMOKE-ECHO:hello"), "echo missing: $text")
        println("RUSSH-SMOKE-PASSWORD-OK: ${text.replace("\r", "\\r").replace("\n", "\\n")}")
        transport.close()
    }

    @Test
    fun publickeyAuthWithExternalSigner() = runBlocking {
        if (port == null) { println("RUSSH-SMOKE-SKIP: RUSSH_SMOKE_PORT not set"); return@runBlocking }
        val keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        // X.509 SubjectPublicKeyInfo 最後 32 bytes 是 Ed25519 raw public key。
        val rawPublic = keyPair.public.encoded.takeLast(32).toByteArray()
        val blob = sshString("ssh-ed25519") + sshString(rawPublic)
        val authKey = AuthKey(id = "smoke-key", algorithm = "ssh-ed25519", publicKeyBlob = blob)

        val transport = RusshTransport()
        val received = async {
            val sb = StringBuilder()
            transport.incoming.first { data ->
                sb.append(data.decodeToString())
                sb.contains("SMOKE-OK")
            }
            sb.toString()
        }
        withTimeout(30_000) { transport.connect(
            SshConnectionConfig(hostname = "127.0.0.1", port = port!!, username = "demo"),
            object : SshCallbacks {
                override suspend fun verifyHostKey(
                    hostname: String,
                    port: Int,
                    key: HostKeyInfo,
                ): Boolean = true

                override suspend fun onPublicKeysNeeded(
                    hostname: String,
                    username: String,
                ): List<AuthKey> {
                    println("SMOKE-DEBUG publicKeysNeeded blob=${authKey.publicKeyBlob.size}")
                    return listOf(authKey)
                }

                override suspend fun onSignatureRequest(key: AuthKey, dataToSign: ByteArray): ByteArray {
                    println("SMOKE-DEBUG signRequest key=${key.id} data=${dataToSign.size}")
                    val signer = Signature.getInstance("Ed25519")
                    signer.initSign(keyPair.private)
                    signer.update(dataToSign)
                    val signature = signer.sign()
                    // SSH signature blob: string algorithm + string signature。
                    return sshString("ssh-ed25519") + sshString(signature)
                }
            },
        ) }
        assertEquals(TransportState.Connected, transport.state.value)
        val text = withTimeout(15_000) { received.await() }
        assertTrue(text.contains("SMOKE-OK"), "banner missing: $text")
        println("RUSSH-SMOKE-PUBLICKEY-OK")
        transport.close()
    }

    /**
     * 批一 channel 模型真連線驗證：multi-channel 並行 exec、env 記錄與
     * 拒絕、exec exit code（非零）、subsystem 成功/拒絕、signal。
     * request 被拒必須拋例外，不假裝成功。
     */
    @Test
    fun multiChannelExecEnvSubsystemSignal() = runBlocking {
        if (port == null) { println("RUSSH-SMOKE-SKIP: RUSSH_SMOKE_PORT not set"); return@runBlocking }
        val scope = this
        val transport = RusshTransport()
        for (capability in listOf(
            SshCapability.MULTI_CHANNEL,
            SshCapability.CHANNEL_EXEC,
            SshCapability.CHANNEL_SUBSYSTEM,
            SshCapability.CHANNEL_ENV,
            SshCapability.CHANNEL_SIGNAL,
        )) {
            assertTrue(capability in transport.capabilities, "missing capability $capability")
        }
        withTimeout(30_000) { transport.connect(
            SshConnectionConfig(hostname = "127.0.0.1", port = port!!, username = "demo"),
            object : SshCallbacks {
                override suspend fun verifyHostKey(
                    hostname: String,
                    port: Int,
                    key: HostKeyInfo,
                ): Boolean = true

                override suspend fun onPasswordNeeded(hostname: String, username: String): String =
                    "smoke-pass"
            },
        ) }

        // 累積式 collector：SharedFlow 無 replay，先訂閱再送 request，
        // waitFor 等 marker 出現在累積輸出裡（避免訂閱競態漏資料）。
        class Collector(channel: idv.neo.communication.SshChannel) {
            private val sb = StringBuilder()
            init {
                scope.async {
                    channel.stdout.collect { data ->
                        synchronized(sb) { sb.append(data.decodeToString()) }
                    }
                }
            }
            suspend fun waitFor(marker: String): String = withTimeout(15_000) {
                while (true) {
                    val text = synchronized(sb) { sb.toString() }
                    if (text.contains(marker)) return@withTimeout text
                    kotlinx.coroutines.delay(20)
                }
                @Suppress("UNREACHABLE_CODE") ""
            }
        }

        // env + exec：server 記錄 env，exec 輸出帶回，exit 0。
        val envChannel = transport.openChannel()
        val envOut = Collector(envChannel)
        kotlinx.coroutines.delay(50) // 等 collector 訂閱生效
        envChannel.setEnv("SMOKE_FOO", "bar")
        envChannel.exec("echo-env")
        assertTrue(envOut.waitFor("SMOKE-ENV:SMOKE_FOO=bar").contains("SMOKE-EXEC:echo-env"))
        assertEquals(SshExit.Status(0), withTimeout(15_000) { envChannel.exitInfo.await() })
        envChannel.close()

        // env 被拒：必須拋例外。
        val rejectChannel = transport.openChannel()
        assertFailsWith<Exception> { rejectChannel.setEnv("SMOKE_REJECT", "x") }
        rejectChannel.close()

        // exec exit code 非零要原樣回報。
        val exitChannel = transport.openChannel()
        exitChannel.exec("exit-7")
        assertEquals(SshExit.Status(7), withTimeout(15_000) { exitChannel.exitInfo.await() })
        exitChannel.close()

        // multi-channel：兩條 channel 同時開、同時 exec，輸出不串。
        val chA = transport.openChannel()
        val chB = transport.openChannel()
        val outA = Collector(chA)
        kotlinx.coroutines.delay(50) // 等 collector 訂閱生效
        val outB = Collector(chB)
        kotlinx.coroutines.delay(50) // 等 collector 訂閱生效
        chA.exec("cmd-a")
        chB.exec("cmd-b")
        assertTrue(outA.waitFor("SMOKE-EXEC:cmd-a").contains("SMOKE-EXEC:cmd-a"))
        assertTrue(outB.waitFor("SMOKE-EXEC:cmd-b").contains("SMOKE-EXEC:cmd-b"))
        assertEquals(SshExit.Status(0), withTimeout(15_000) { chA.exitInfo.await() })
        assertEquals(SshExit.Status(0), withTimeout(15_000) { chB.exitInfo.await() })
        chA.close()
        chB.close()

        // subsystem：已知名稱成功、未知名稱被拒拋例外。
        val subChannel = transport.openChannel()
        val subOut = Collector(subChannel)
        kotlinx.coroutines.delay(50) // 等 collector 訂閱生效
        subChannel.requestSubsystem("smoke-sub")
        assertTrue(subOut.waitFor("SMOKE-SUBSYSTEM").contains("SMOKE-SUBSYSTEM"))
        subChannel.close()
        val badSubChannel = transport.openChannel()
        assertFailsWith<Exception> { badSubChannel.requestSubsystem("no-such-sub") }
        badSubChannel.close()

        // signal：exec 掛著等 signal，送 TERM 後 server 回報並結束。
        val signalChannel = transport.openChannel()
        val signalOut = Collector(signalChannel)
        kotlinx.coroutines.delay(50) // 等 collector 訂閱生效
        signalChannel.exec("signal-wait")
        signalOut.waitFor("SMOKE-WAITING")
        signalChannel.sendSignal("TERM")
        assertTrue(signalOut.waitFor("SMOKE-SIGNAL:TERM").contains("SMOKE-SIGNAL:TERM"))
        assertEquals(SshExit.Status(0), withTimeout(15_000) { signalChannel.exitInfo.await() })
        signalChannel.close()

        println("RUSSH-SMOKE-CHANNEL-OK")
        transport.close()
        // Collector 的 collect 永不結束，不取消 runBlocking 會等子協程
        // 永遠掛著（run 130-133 test step timeout 根因）。
        scope.coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
    }

    /**
     * 批二真連線驗證：四個 preset 都能連（FIPS 清單符合、非認證，
     * LEGACY/FIPS 發 warning）、algorithm order 協商結果生效
     * （kex/cipher/mac 斷言 connectionInfo）、未知演算法明確失敗、
     * IP version V4 連通 + V6 對 v4 位址明確失敗（篩選證據）、
     * rekey 小門檻下連線存活且 echo 正常。
     */
    @Test
    fun presetAlgorithmOrderIpVersionRekey() = runBlocking {
        if (port == null) { println("RUSSH-SMOKE-SKIP: RUSSH_SMOKE_PORT not set"); return@runBlocking }
        val probe = RusshTransport()
        for (capability in listOf(
            SshCapability.CRYPTO_POLICY_PRESET,
            SshCapability.ALGORITHM_ORDER,
            SshCapability.REKEY_CONFIG,
            SshCapability.IP_VERSION_SELECT,
        )) {
            assertTrue(capability in probe.capabilities, "missing capability $capability")
        }

        suspend fun connectOnce(
            config: SshConnectionConfig,
            warnings: MutableList<PolicyWarning>? = null,
        ): RusshTransport {
            val transport = RusshTransport()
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
                    config,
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

                        override suspend fun onAlgorithmPolicyWarning(warning: PolicyWarning) {
                            warnings?.add(warning)
                        }
                    },
                )
            }
            assertEquals(TransportState.Connected, transport.state.value)
            withTimeout(15_000) { received.await() }
            return transport
        }

        fun baseConfig() = SshConnectionConfig(
            hostname = "127.0.0.1",
            port = port!!,
            username = "demo",
        )

        // 四 preset 各連一次（同時走 IP V4），斷言協商 kex 在預期集合。
        val expectedKex = mapOf(
            CryptoPolicyPreset.DEFAULT to setOf("mlkem768x25519-sha256"),
            CryptoPolicyPreset.FUTURE to setOf("mlkem768x25519-sha256"),
            CryptoPolicyPreset.FIPS to setOf(
                "diffie-hellman-group14-sha256",
                "diffie-hellman-group-exchange-sha256",
                "ecdh-sha2-nistp256",
            ),
            CryptoPolicyPreset.LEGACY to setOf("mlkem768x25519-sha256"),
        )
        for ((preset, kexSet) in expectedKex) {
            val warnings = mutableListOf<PolicyWarning>()
            val transport = connectOnce(
                baseConfig().copy(cryptoPolicy = preset, ipVersion = IpVersion.V4),
                warnings,
            )
            val info = transport.connectionInfo.value
            assertTrue(info != null, "preset $preset connectionInfo missing")
            assertTrue(
                info!!.kexAlgorithm in kexSet,
                "preset $preset kex=${info.kexAlgorithm} not in $kexSet",
            )
            assertEquals("ssh-ed25519", info.hostKeyAlgorithm)
            if (preset == CryptoPolicyPreset.LEGACY || preset == CryptoPolicyPreset.FIPS) {
                assertTrue(warnings.isNotEmpty(), "preset $preset should warn")
                assertTrue(info.policyWarnings.isNotEmpty(), "preset $preset info warnings")
            }
            println(
                "RUSSH-SMOKE-PRESET-$preset-OK kex=${info.kexAlgorithm} " +
                    "cipher=${info.cipherAlgorithm} mac=${info.macAlgorithm} warnings=${warnings.size}"
            )
            transport.close()
        }

        // Algorithm order 生效證據：kex 把 curve25519 排 mlkem 前、
        // cipher 只給 aes128-ctr、mac 只給 hmac-sha2-256，
        // 協商結果必須照順序（預設會選 mlkem + chacha20）。
        val orderTransport = connectOnce(
            baseConfig().copy(
                algorithmOrder = AlgorithmOrder(
                    kex = listOf("curve25519-sha256", "mlkem768x25519-sha256"),
                    hostKey = listOf("ssh-ed25519"),
                    cipher = listOf("aes128-ctr", "chacha20-poly1305@openssh.com"),
                    mac = listOf("hmac-sha2-256"),
                    compression = listOf("none"),
                )
            )
        )
        val orderInfo = orderTransport.connectionInfo.value!!
        assertEquals("curve25519-sha256", orderInfo.kexAlgorithm)
        assertEquals("aes128-ctr", orderInfo.cipherAlgorithm)
        assertEquals("hmac-sha2-256", orderInfo.macAlgorithm)
        assertEquals("none", orderInfo.compressionAlgorithm)
        println(
            "RUSSH-SMOKE-ALGO-ORDER-OK kex=${orderInfo.kexAlgorithm} " +
                "cipher=${orderInfo.cipherAlgorithm} mac=${orderInfo.macAlgorithm}"
        )
        orderTransport.close()

        // 未知演算法明確失敗，不默默忽略。
        val badTransport = RusshTransport()
        val badError = assertFailsWith<Exception> {
            withTimeout(30_000) {
                badTransport.connect(
                    baseConfig().copy(
                        algorithmOrder = AlgorithmOrder(kex = listOf("no-such-kex"))
                    ),
                    object : SshCallbacks {
                        override suspend fun verifyHostKey(
                            hostname: String,
                            port: Int,
                            key: HostKeyInfo,
                        ): Boolean = true
                    },
                )
            }
        }
        assertTrue(
            badError.message?.contains("unknown kex algorithm") == true,
            "unexpected error: ${badError.message}",
        )
        badTransport.close()
        println("RUSSH-SMOKE-ALGO-UNKNOWN-OK")

        // IP version 篩選證據：V6 對 127.0.0.1 明確失敗（不改族偷連 v4）。
        val v6Transport = RusshTransport()
        val v6Error = assertFailsWith<Exception> {
            withTimeout(30_000) {
                v6Transport.connect(
                    baseConfig().copy(ipVersion = IpVersion.V6),
                    object : SshCallbacks {
                        override suspend fun verifyHostKey(
                            hostname: String,
                            port: Int,
                            key: HostKeyInfo,
                        ): Boolean = true
                    },
                )
            }
        }
        assertTrue(
            v6Error.message?.contains("no IPv6 address") == true,
            "unexpected error: ${v6Error.message}",
        )
        v6Transport.close()
        println("RUSSH-SMOKE-IPV4-OK (V4 connects, V6 filtered)")

        // Rekey 小門檻：700ms 時間門檻 + 64KiB 資料門檻，
        // 等過門檻後 echo 仍正常（rekey 不破壞連線）。
        val rekeyTransport = connectOnce(
            baseConfig().copy(rekeyAfterMs = 700, rekeyAfterBytes = 65_536)
        )
        val echo = async {
            val sb = StringBuilder()
            rekeyTransport.incoming.first { data ->
                sb.append(data.decodeToString())
                sb.contains("SMOKE-ECHO:after-rekey")
            }
            sb.toString()
        }
        kotlinx.coroutines.delay(1_800)
        rekeyTransport.write("after-rekey\n".encodeToByteArray())
        withTimeout(15_000) { echo.await() }
        assertEquals(TransportState.Connected, rekeyTransport.state.value)
        println("RUSSH-SMOKE-REKEY-OK kex=${rekeyTransport.connectionInfo.value?.kexAlgorithm}")
        rekeyTransport.close()

        println("RUSSH-SMOKE-BATCH2-OK")
    }

    /**
     * 批三真連線驗證：local forward 經 SSH 連到本機 echo、remote
     * forward 回連、SOCKS5 CONNECT（domain 目標）+ UDP ASSOCIATE
     * 明確拒絕、jump 一跳連通（第二台 smoke server）+ 錯誤歸因第幾跳。
     */
    @Test
    fun forwardingSocks5AndJumpHost() = runBlocking {
        if (port == null) { println("RUSSH-SMOKE-SKIP: RUSSH_SMOKE_PORT not set"); return@runBlocking }
        val targetPort = System.getenv("RUSSH_SMOKE_PORT2")?.toIntOrNull()
        val probe = RusshTransport()
        for (capability in listOf(
            SshCapability.FORWARD_LOCAL,
            SshCapability.FORWARD_REMOTE,
            SshCapability.FORWARD_DYNAMIC_SOCKS5,
            SshCapability.JUMP_HOST,
        )) {
            assertTrue(capability in probe.capabilities, "missing capability $capability")
        }
        assertEquals(28, probe.capabilities.size, "russh Desktop capability count")

        fun passwordCallbacks() = object : SshCallbacks {
            override suspend fun verifyHostKey(
                hostname: String,
                port: Int,
                key: HostKeyInfo,
            ): Boolean = true

            override suspend fun onPasswordNeeded(hostname: String, username: String): String =
                "smoke-pass"
        }

        // 本機 echo server：accept loop，每連線 echo 回去。
        val echoServer = java.net.ServerSocket(0)
        val echoThread = kotlin.concurrent.thread(isDaemon = true) {
            while (!echoServer.isClosed) {
                val socket = runCatching { echoServer.accept() }.getOrNull() ?: break
                kotlin.concurrent.thread(isDaemon = true) {
                    runCatching {
                        socket.use {
                            val input = it.getInputStream()
                            val output = it.getOutputStream()
                            val buf = ByteArray(4096)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                output.flush()
                            }
                        }
                    }
                }
            }
        }

        fun socketEcho(portToConnect: Int, payload: String): String {
            java.net.Socket("127.0.0.1", portToConnect).use { socket ->
                socket.soTimeout = 10_000
                socket.getOutputStream().write(payload.encodeToByteArray())
                socket.getOutputStream().flush()
                val buf = ByteArray(64)
                var read = 0
                while (read < payload.length) {
                    val n = socket.getInputStream().read(buf, read, buf.size - read)
                    assertTrue(n > 0, "echo EOF after $read bytes")
                    read += n
                }
                return buf.decodeToString(0, read)
            }
        }

        val transport = RusshTransport()
        withTimeout(30_000) {
            transport.connect(
                SshConnectionConfig(hostname = "127.0.0.1", port = port!!, username = "demo"),
                passwordCallbacks(),
            )
        }
        assertEquals(TransportState.Connected, transport.state.value)

        // Local forward：本機 listen -> direct-tcpip -> echo server。
        val local = transport.forwardLocal(
            bindPort = 0, destHost = "127.0.0.1", destPort = echoServer.localPort,
        )
        assertTrue(local.boundPort > 0)
        assertEquals("ping-local", withTimeout(15_000) { socketEcho(local.boundPort, "ping-local") })
        println("RUSSH-SMOKE-FORWARD-LOCAL-OK bound=${local.boundPort}")
        local.close()
        // close 後 listener 應停止接受（輪詢等 abort 生效）。
        var refused = false
        repeat(50) {
            if (!refused) {
                refused = runCatching {
                    java.net.Socket("127.0.0.1", local.boundPort).close()
                    false
                }.getOrDefault(true)
                if (!refused) kotlinx.coroutines.delay(100)
            }
        }
        assertTrue(refused, "local forward listener still accepting after close")

        // SOCKS5 dynamic：CONNECT domain 目標（server 解析 localhost）。
        val dynamic = transport.forwardDynamic(bindPort = 0)
        assertTrue(dynamic.boundPort > 0)
        val socksEcho = withTimeout(15_000) {
            java.net.Socket("127.0.0.1", dynamic.boundPort).use { socket ->
                socket.soTimeout = 10_000
                val out = socket.getOutputStream()
                val input = socket.getInputStream()
                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                val method = ByteArray(2)
                var methodRead = 0
                while (methodRead < method.size) {
                    val n = input.read(method, methodRead, method.size - methodRead)
                    assertTrue(n > 0, "socks method EOF")
                    methodRead += n
                }
                assertEquals(0x00, method[1].toInt(), "socks method")
                val domain = "localhost".encodeToByteArray()
                out.write(
                    byteArrayOf(0x05, 0x01, 0x00, 0x03, domain.size.toByte()) + domain +
                        byteArrayOf(
                            (echoServer.localPort shr 8).toByte(),
                            echoServer.localPort.toByte(),
                        )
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
                out.write("ping-socks".encodeToByteArray())
                out.flush()
                val buf = ByteArray(64)
                val n = input.read(buf)
                buf.decodeToString(0, n)
            }
        }
        assertEquals("ping-socks", socksEcho)
        println("RUSSH-SMOKE-SOCKS5-OK bound=${dynamic.boundPort}")

        // UDP ASSOCIATE 明確拒絕 REP=7，不假裝支援。
        val udpRep = withTimeout(15_000) {
            java.net.Socket("127.0.0.1", dynamic.boundPort).use { socket ->
                socket.soTimeout = 10_000
                val out = socket.getOutputStream()
                val input = socket.getInputStream()
                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                val method = ByteArray(2)
                var methodRead = 0
                while (methodRead < method.size) {
                    val n = input.read(method, methodRead, method.size - methodRead)
                    assertTrue(n > 0, "socks method EOF")
                    methodRead += n
                }
                out.write(byteArrayOf(0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                out.flush()
                val reply = ByteArray(10)
                var read = 0
                while (read < reply.size) {
                    val n = input.read(reply, read, reply.size - read)
                    assertTrue(n > 0, "socks udp reply EOF")
                    read += n
                }
                reply[1].toInt()
            }
        }
        assertEquals(0x07, udpRep, "UDP ASSOCIATE must be refused with REP=7")
        dynamic.close()
        println("RUSSH-SMOKE-SOCKS5-UDP-REFUSED-OK")

        // Remote forward：server 側開埠 -> forwarded-tcpip -> echo。
        val remote = transport.forwardRemote(
            bindAddress = "127.0.0.1", bindPort = 0,
            destHost = "127.0.0.1", destPort = echoServer.localPort,
        )
        assertTrue(remote.boundPort > 0, "remote boundPort=${remote.boundPort}")
        assertEquals(
            "ping-remote",
            withTimeout(15_000) { socketEcho(remote.boundPort, "ping-remote") },
        )
        println("RUSSH-SMOKE-FORWARD-REMOTE-OK bound=${remote.boundPort}")
        remote.close()
        transport.close()

        // Jump 一跳：經第一台 smoke server 跳到第二台，shell echo 通。
        if (targetPort != null) {
            val jumpTransport = RusshTransport()
            val received = async {
                val sb = StringBuilder()
                jumpTransport.incoming.first { data ->
                    sb.append(data.decodeToString())
                    sb.contains("SMOKE-ECHO:via-jump")
                }
                sb.toString()
            }
            withTimeout(30_000) {
                jumpTransport.connect(
                    SshConnectionConfig(
                        hostname = "127.0.0.1", port = targetPort, username = "demo",
                    ).copy(jumpHosts = listOf(JumpHost("127.0.0.1", port!!, "demo"))),
                    passwordCallbacks(),
                )
            }
            assertEquals(TransportState.Connected, jumpTransport.state.value)
            jumpTransport.write("via-jump\n".encodeToByteArray())
            assertTrue(withTimeout(15_000) { received.await() }.contains("SMOKE-OK"))
            println("RUSSH-SMOKE-JUMP-OK")
            jumpTransport.close()

            // 錯誤歸因：jump 通、target 不通 -> hop 2/2 target。
            val badTarget = RusshTransport()
            val badTargetError = assertFailsWith<Exception> {
                withTimeout(30_000) {
                    badTarget.connect(
                        SshConnectionConfig(
                            hostname = "127.0.0.1", port = 1, username = "demo",
                        ).copy(jumpHosts = listOf(JumpHost("127.0.0.1", port!!, "demo"))),
                        passwordCallbacks(),
                    )
                }
            }
            assertTrue(
                badTargetError.message?.contains("jump hop 2/2") == true &&
                    badTargetError.message?.contains("target") == true,
                "jump target error attribution: ${badTargetError.message}",
            )
            badTarget.close()

            // 錯誤歸因：jump 本身不通 -> hop 1/2 jump。
            val badJump = RusshTransport()
            val badJumpError = assertFailsWith<Exception> {
                withTimeout(30_000) {
                    badJump.connect(
                        SshConnectionConfig(
                            hostname = "127.0.0.1", port = targetPort, username = "demo",
                        ).copy(jumpHosts = listOf(JumpHost("127.0.0.1", 1, "demo"))),
                        passwordCallbacks(),
                    )
                }
            }
            assertTrue(
                badJumpError.message?.contains("jump hop 1/2") == true &&
                    badJumpError.message?.contains("(jump ") == true,
                "jump hop error attribution: ${badJumpError.message}",
            )
            badJump.close()
            println("RUSSH-SMOKE-JUMP-ERROR-ATTRIBUTION-OK")
        } else {
            println("RUSSH-SMOKE-JUMP-SKIP: RUSSH_SMOKE_PORT2 not set")
        }

        echoServer.close()
        echoThread.join(2_000)
        println("RUSSH-SMOKE-BATCH3-OK")
    }

    /**
     * 批四認證補完真連線驗證（cert server 由 CI 以 cert-dir 模式啟動，
     * RUSSH_SMOKE_CERT_PORT / RUSSH_SMOKE_CERT_DIR）：
     * - capability Desktop 28 項，含批四五項、批五 SFTP 與批六長尾。
     * - certificate 認證：cert server 只收 cert（password/plain key
     *   全拒），連上即證明 cert 路徑；簽名外包 callback（seed 組
     *   PKCS8 私鑰）。
     * - host key certificate：opt-in 廣告後 verifyHostKey 收到 cert
     *   algorithm/完整 blob/fingerprint（blob SHA256）/isCertificate，
     *   connectionInfo 亦報 cert 名稱；未 opt-in 只協商 plain key；
     *   algorithmOrder 給 cert 名稱同樣廣告。
     * - agent forwarding：provider 裝上後 exec agent-sign，server 開
     *   agent channel 列 identities 並請求簽名、驗證 Ed25519 簽名。
     */
    @Test
    fun batch4CertificateHostKeyCertAgentForwarding() = runBlocking {
        val certPort = System.getenv("RUSSH_SMOKE_CERT_PORT")?.toIntOrNull()
        val certDir = System.getenv("RUSSH_SMOKE_CERT_DIR")
        if (certPort == null || certDir == null) {
            println("RUSSH-SMOKE-BATCH4-SKIP: cert server env not set")
            return@runBlocking
        }
        val scope = this

        val probe = RusshTransport()
        for (capability in listOf(
            SshCapability.AUTH_CERTIFICATE,
            SshCapability.HOSTKEY_CERTIFICATE,
            SshCapability.HOSTKEY_UPDATE_LEARNING,
            SshCapability.AUTH_EXTERNAL_AGENT,
            SshCapability.AGENT_FORWARDING,
        )) {
            assertTrue(capability in probe.capabilities, "missing capability $capability")
        }
        assertEquals(28, probe.capabilities.size, "russh Desktop capability count")

        fun readCertBlob(name: String): ByteArray {
            val line = java.io.File(certDir, name).readText().trim()
            return java.util.Base64.getDecoder().decode(line.split(' ')[1])
        }
        val userCertBlob = readCertBlob("user_key-cert.pub")
        val hostCertBlob = readCertBlob("host_key-cert.pub")
        val seedHex = java.io.File(certDir, "user_seed.hex").readText().trim()
        val seed = seedHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        // Ed25519 PKCS8 prefix + 32-byte seed.
        val pkcs8 = byteArrayOf(
            0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b,
            0x65, 0x70, 0x04, 0x22, 0x04, 0x20,
        ) + seed
        val userPrivate = java.security.KeyFactory.getInstance("Ed25519")
            .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(pkcs8))
        val certAuthKey = AuthKey(
            id = "smoke-user-cert",
            algorithm = "ssh-ed25519-cert-v01@openssh.com",
            publicKeyBlob = userCertBlob,
            kind = idv.neo.communication.AuthKeyKind.CERTIFICATE,
        )

        fun certCallbacks(captured: MutableList<HostKeyInfo>) = object : SshCallbacks {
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
            ): List<AuthKey> = listOf(certAuthKey)

            override suspend fun onSignatureRequest(
                key: AuthKey,
                dataToSign: ByteArray,
            ): ByteArray {
                val signer = Signature.getInstance("Ed25519")
                signer.initSign(userPrivate)
                signer.update(dataToSign)
                return sshString("ssh-ed25519") + sshString(signer.sign())
            }
            // No password callback: cert server rejects it anyway,
            // and a password fallback must not mask the cert path.
        }

        // 1) Certificate auth + host key certificate (opt-in flag).
        val captured = mutableListOf<HostKeyInfo>()
        val transport = RusshTransport()
        withTimeout(30_000) {
            transport.connect(
                SshConnectionConfig(
                    hostname = "127.0.0.1",
                    port = certPort,
                    username = "demo",
                    hostKeyCertificates = true,
                ),
                certCallbacks(captured),
            )
        }
        assertEquals(TransportState.Connected, transport.state.value)
        assertEquals(1, captured.size)
        val hostKey = captured.single()
        assertTrue(hostKey.isCertificate, "host key must be certificate: $hostKey")
        assertEquals("ssh-ed25519-cert-v01@openssh.com", hostKey.algorithm)
        assertTrue(
            hostKey.encoded.contentEquals(hostCertBlob),
            "host cert blob must match server material",
        )
        val expectedFingerprint = "SHA256:" + java.util.Base64.getEncoder()
            .withoutPadding()
            .encodeToString(
                java.security.MessageDigest.getInstance("SHA-256").digest(hostCertBlob)
            )
        assertEquals(expectedFingerprint, hostKey.fingerprintSha256)
        assertEquals(
            "ssh-ed25519-cert-v01@openssh.com",
            transport.connectionInfo.value?.hostKeyAlgorithm,
        )
        println("RUSSH-SMOKE-CERT-AUTH-OK hostkey=${hostKey.algorithm}")

        // 2) Agent forwarding: server requests a signature through
        // the forwarded agent channel and verifies it.
        val agentKeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val agentRawPublic = agentKeyPair.public.encoded.takeLast(32).toByteArray()
        val agentAuthKey = AuthKey(
            id = "smoke-agent-key",
            algorithm = "ssh-ed25519",
            publicKeyBlob = sshString("ssh-ed25519") + sshString(agentRawPublic),
            comment = "smoke agent",
        )
        transport.requestAgentForwarding(object : idv.neo.communication.SshAgentProvider {
            override suspend fun identities(): List<AuthKey> = listOf(agentAuthKey)

            override suspend fun sign(key: AuthKey, dataToSign: ByteArray): ByteArray {
                assertEquals("smoke-agent-key", key.id)
                assertEquals("smoke-agent-data", dataToSign.decodeToString())
                val signer = Signature.getInstance("Ed25519")
                signer.initSign(agentKeyPair.private)
                signer.update(dataToSign)
                return sshString("ssh-ed25519") + sshString(signer.sign())
            }
        })
        val agentChannel = transport.openChannel()
        val agentSb = StringBuilder()
        val collector = scope.async {
            agentChannel.stdout.collect { data ->
                synchronized(agentSb) { agentSb.append(data.decodeToString()) }
            }
        }
        kotlinx.coroutines.delay(50)
        agentChannel.exec("agent-sign")
        val agentOut = withTimeout(15_000) {
            while (true) {
                val text = synchronized(agentSb) { agentSb.toString() }
                if (text.contains("SMOKE-AGENT-SIGN-OK") ||
                    text.contains("SMOKE-AGENT-ERROR") ||
                    text.contains("SMOKE-AGENT-UNAVAILABLE")
                ) return@withTimeout text
                kotlinx.coroutines.delay(20)
            }
            @Suppress("UNREACHABLE_CODE") ""
        }
        assertTrue(agentOut.contains("SMOKE-AGENT-IDENTITIES:1"), "agent out: $agentOut")
        assertTrue(agentOut.contains("SMOKE-AGENT-SIGN-OK"), "agent out: $agentOut")
        collector.cancel()
        agentChannel.close()
        transport.close()
        println("RUSSH-SMOKE-AGENT-FORWARDING-OK")

        // 3) Without opt-in the plain host key is negotiated (cert
        // auth still works; only host key presentation differs).
        val plainCaptured = mutableListOf<HostKeyInfo>()
        val plainTransport = RusshTransport()
        withTimeout(30_000) {
            plainTransport.connect(
                SshConnectionConfig(
                    hostname = "127.0.0.1",
                    port = certPort,
                    username = "demo",
                ),
                certCallbacks(plainCaptured),
            )
        }
        assertEquals(1, plainCaptured.size)
        assertTrue(!plainCaptured.single().isCertificate, "plain host key expected")
        assertEquals("ssh-ed25519", plainCaptured.single().algorithm)
        plainTransport.close()

        // 4) Certificate name in algorithm order also advertises.
        val orderCaptured = mutableListOf<HostKeyInfo>()
        val orderTransport = RusshTransport()
        withTimeout(30_000) {
            orderTransport.connect(
                SshConnectionConfig(
                    hostname = "127.0.0.1",
                    port = certPort,
                    username = "demo",
                    algorithmOrder = AlgorithmOrder(
                        hostKey = listOf("ssh-ed25519-cert-v01@openssh.com"),
                    ),
                ),
                certCallbacks(orderCaptured),
            )
        }
        assertTrue(orderCaptured.single().isCertificate, "order cert host key expected")
        orderTransport.close()
        println("RUSSH-SMOKE-BATCH4-OK")
    }

    /**
     * 批四外部 ssh-agent 認證：CI 起 ssh-agent 並 ssh-add 金鑰
     * （RUSSH_SMOKE_EXTAGENT=1，SSH_AUTH_SOCK 由 CI 傳入）。
     * 無 password/app key，連上即證明 agent 路徑；再以明確 socket
     * 路徑連一次；RUSSH_SMOKE_EXTAGENT_CERT=1 時 agent 內含 user
     * key+cert，連 cert server 證明 agent cert identity。
     */
    @Test
    fun batch4ExternalAgentAuth() = runBlocking {
        if (System.getenv("RUSSH_SMOKE_EXTAGENT") != "1" || port == null) {
            println("RUSSH-SMOKE-EXTAGENT-SKIP: agent env not set")
            return@runBlocking
        }
        val callbacks = object : SshCallbacks {
            override suspend fun verifyHostKey(
                hostname: String,
                port: Int,
                key: HostKeyInfo,
            ): Boolean = true
            // No password/public keys: only the external agent can auth.
        }
        // Default socket (SSH_AUTH_SOCK).
        val transport = RusshTransport()
        withTimeout(30_000) {
            transport.connect(
                SshConnectionConfig(
                    hostname = "127.0.0.1",
                    port = port!!,
                    username = "demo",
                    externalAgent = true,
                ),
                callbacks,
            )
        }
        assertEquals(TransportState.Connected, transport.state.value)
        transport.close()

        // Explicit socket path.
        val socket = System.getenv("SSH_AUTH_SOCK")
        assertTrue(!socket.isNullOrEmpty(), "SSH_AUTH_SOCK must be set by CI")
        val explicit = RusshTransport()
        withTimeout(30_000) {
            explicit.connect(
                SshConnectionConfig(
                    hostname = "127.0.0.1",
                    port = port!!,
                    username = "demo",
                    externalAgent = true,
                    externalAgentSocket = socket,
                ),
                callbacks,
            )
        }
        assertEquals(TransportState.Connected, explicit.state.value)
        explicit.close()
        println("RUSSH-SMOKE-EXTAGENT-OK")

        // Agent certificate identity against the cert-only server.
        val certPort = System.getenv("RUSSH_SMOKE_CERT_PORT")?.toIntOrNull()
        if (System.getenv("RUSSH_SMOKE_EXTAGENT_CERT") == "1" && certPort != null) {
            val certTransport = RusshTransport()
            withTimeout(30_000) {
                certTransport.connect(
                    SshConnectionConfig(
                        hostname = "127.0.0.1",
                        port = certPort,
                        username = "demo",
                        externalAgent = true,
                    ),
                    callbacks,
                )
            }
            assertEquals(TransportState.Connected, certTransport.state.value)
            certTransport.close()
            println("RUSSH-SMOKE-EXTAGENT-CERT-OK")
        }
    }

    /**
     * 批四 hostkeys extension 學習：CI 起 OpenSSH sshd
     * （RUSSH_SMOKE_HOSTKEYS_PORT/USER/PASSWORD），sshd 認證後以
     * hostkeys-00@openssh.com 宣告 host keys，ffi prove 通過後
     * 經 onHostKeysUpdated 回報 added。
     */
    @Test
    fun batch4HostKeysLearning() = runBlocking {
        val hostKeysPort = System.getenv("RUSSH_SMOKE_HOSTKEYS_PORT")?.toIntOrNull()
        if (hostKeysPort == null) {
            println("RUSSH-SMOKE-HOSTKEYS-SKIP: sshd env not set")
            return@runBlocking
        }
        val user = System.getenv("RUSSH_SMOKE_HOSTKEYS_USER") ?: "demo"
        val password = System.getenv("RUSSH_SMOKE_HOSTKEYS_PASSWORD") ?: "smoke-pass"
        val updates = mutableListOf<Pair<List<HostKeyInfo>, List<HostKeyInfo>>>()
        val transport = RusshTransport()
        withTimeout(30_000) {
            transport.connect(
                SshConnectionConfig(
                    hostname = "127.0.0.1",
                    port = hostKeysPort,
                    username = user,
                ),
                object : SshCallbacks {
                    override suspend fun verifyHostKey(
                        hostname: String,
                        port: Int,
                        key: HostKeyInfo,
                    ): Boolean = true

                    override suspend fun onPasswordNeeded(
                        hostname: String,
                        username: String,
                    ): String = password

                    override suspend fun onHostKeysUpdated(
                        added: List<HostKeyInfo>,
                        removed: List<HostKeyInfo>,
                    ) {
                        synchronized(updates) { updates.add(added to removed) }
                    }
                },
            )
        }
        assertEquals(TransportState.Connected, transport.state.value)
        val learned = withTimeout(15_000) {
            while (true) {
                val snapshot = synchronized(updates) { updates.toList() }
                if (snapshot.any { it.first.isNotEmpty() }) return@withTimeout snapshot
                kotlinx.coroutines.delay(50)
            }
            @Suppress("UNREACHABLE_CODE") emptyList()
        }
        val added = learned.flatMap { it.first }
        assertTrue(added.isNotEmpty(), "hostkeys added must be reported: $learned")
        assertTrue(
            added.all { it.fingerprintSha256.startsWith("SHA256:") && it.encoded.isNotEmpty() },
            "learned keys carry blob+fingerprint: $added",
        )
        println(
            "RUSSH-SMOKE-HOSTKEYS-OK added=${added.map { it.algorithm }} " +
                "removed=${learned.flatMap { it.second }.size}"
        )
        transport.close()
    }

    /**
     * 批五 SFTP 往返（smoke server in-memory FS）：上傳/下載/list/
     * stat/rename/remove 等核心，斷言與 cbssh 共用 runSftpRoundTrip。
     */
    @Test
    fun sftpRoundTrip() = runBlocking {
        if (port == null) { println("RUSSH-SMOKE-SKIP: RUSSH_SMOKE_PORT not set"); return@runBlocking }
        val transport = RusshTransport()
        withTimeout(30_000) { transport.connect(
            SshConnectionConfig(hostname = "127.0.0.1", port = port!!, username = "demo"),
            object : SshCallbacks {
                override suspend fun verifyHostKey(
                    hostname: String, port: Int, key: HostKeyInfo,
                ): Boolean = true

                override suspend fun onPasswordNeeded(hostname: String, username: String): String =
                    "smoke-pass"
            },
        ) }
        withTimeout(60_000) {
            runSftpRoundTrip(transport, "/sftp-russh-${System.nanoTime()}")
        }
        println("RUSSH-SMOKE-SFTP-OK")
        transport.close()
    }

    /**
     * 批五 SFTP 對真 OpenSSH sshd internal-sftp（CI Linux job 起
     * sshd 並設 Subsystem sftp；env 同 hostkeys 那台）。russh-sftp
     * client 對真 server 的協定相容證據，不只對自家 smoke FS。
     */
    @Test
    fun sftpAgainstOpenSshd() = runBlocking {
        val sshdPort = System.getenv("RUSSH_SMOKE_HOSTKEYS_PORT")?.toIntOrNull()
        if (sshdPort == null) {
            println("RUSSH-SMOKE-SFTP-SSHD-SKIP: sshd env not set")
            return@runBlocking
        }
        val user = System.getenv("RUSSH_SMOKE_HOSTKEYS_USER") ?: "demo"
        val password = System.getenv("RUSSH_SMOKE_HOSTKEYS_PASSWORD") ?: "smoke-pass"
        val transport = RusshTransport()
        withTimeout(30_000) { transport.connect(
            SshConnectionConfig(hostname = "127.0.0.1", port = sshdPort, username = user),
            object : SshCallbacks {
                override suspend fun verifyHostKey(
                    hostname: String, port: Int, key: HostKeyInfo,
                ): Boolean = true

                override suspend fun onPasswordNeeded(hostname: String, username: String): String =
                    password
            },
        ) }
        val probe = transport.openSftp().getOrThrow()
        val home = probe.realpath(".").getOrThrow()
        probe.close()
        withTimeout(60_000) {
            runSftpRoundTrip(transport, "$home/sftp-russh-sshd-${System.nanoTime()}")
        }
        println("RUSSH-SMOKE-SFTP-SSHD-OK")
        transport.close()
    }

    /**
     * 批六長尾真連線驗證：
     * - capability Desktop 28 項（X11/unix/proxy 在，GSSAPI/FIDO2/PIV 不假裝）。
     * - GSSAPI 開啟明確拋 UnsupportedSshFeature（查證結論）。
     * - X11：requestX11 後 exec x11-echo，server 開 x11 channel，
     *   relay 到本機 echo（假 X server），fake cookie 換真 cookie；
     *   無 cookie 版 plain echo。
     * - Unix socket forwarding 雙向往返（Windows 跳過並明說）。
     * - Proxy 連出：SOCKS5（含認證、domain 目標）與 HTTP CONNECT
     *   （含 Basic 認證）經本機 proxy 連 smoke server shell echo；
     *   SOCKS5 密碼錯誤明確失敗。
     */
    @Test
    fun batch6X11UnixProxy() = runBlocking {
        if (port == null) { println("RUSSH-SMOKE-SKIP: RUSSH_SMOKE_PORT not set"); return@runBlocking }
        val probe = RusshTransport()
        assertEquals(28, probe.capabilities.size, "russh Desktop capability count")
        for (capability in listOf(
            SshCapability.X11_FORWARDING,
            SshCapability.FORWARD_UNIX_SOCKET,
            SshCapability.PROXY_SOCKS,
            SshCapability.PROXY_HTTP,
        )) {
            assertTrue(capability in probe.capabilities, "missing capability $capability")
        }
        for (capability in listOf(
            SshCapability.AUTH_GSSAPI,
            SshCapability.AUTH_FIDO2_SK,
            SshCapability.AUTH_PIV,
        )) {
            assertTrue(capability !in probe.capabilities, "must not claim $capability")
        }

        fun passwordCallbacks() = object : SshCallbacks {
            override suspend fun verifyHostKey(
                hostname: String,
                port: Int,
                key: HostKeyInfo,
            ): Boolean = true

            override suspend fun onPasswordNeeded(hostname: String, username: String): String =
                "smoke-pass"
        }

        // GSSAPI 誠實標不支援，開啟即拋（不連網路）。
        val gssapiError = assertFailsWith<UnsupportedSshFeature> {
            RusshTransport().connect(
                SshConnectionConfig(hostname = "127.0.0.1", port = port!!, username = "demo")
                    .copy(gssapi = true),
                passwordCallbacks(),
            )
        }
        assertEquals(SshCapability.AUTH_GSSAPI, gssapiError.feature)
        println("RUSSH-SMOKE-GSSAPI-UNSUPPORTED-OK")

        // 本機 echo server 當假 X server（TCP）。
        val xEchoServer = java.net.ServerSocket(0)
        val xEchoThread = kotlin.concurrent.thread(isDaemon = true) {
            while (!xEchoServer.isClosed) {
                val socket = runCatching { xEchoServer.accept() }.getOrNull() ?: break
                kotlin.concurrent.thread(isDaemon = true) {
                    runCatching {
                        socket.use {
                            val input = it.getInputStream()
                            val output = it.getOutputStream()
                            val buf = ByteArray(4096)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                output.flush()
                            }
                        }
                    }
                }
            }
        }
        // display number = echo port - 6000（ffi 連 6000+display）。
        val display = "127.0.0.1:${xEchoServer.localPort - 6000}"

        val transport = RusshTransport()
        withTimeout(30_000) {
            transport.connect(
                SshConnectionConfig(hostname = "127.0.0.1", port = port!!, username = "demo"),
                passwordCallbacks(),
            )
        }

        suspend fun execMarker(command: String, marker: String): String {
            val channel = transport.openChannel()
            val out = async {
                val sb = StringBuilder()
                channel.stdout.first { data ->
                    sb.append(data.decodeToString())
                    sb.contains(marker) || sb.contains("SMOKE-X11-")
                }
                sb.toString()
            }
            channel.exec(command)
            val text = withTimeout(20_000) { out.await() }
            channel.close()
            return text
        }

        // X11 with cookie swap: real cookie = 0xbb * 16.
        val realCookie = "bb".repeat(16)
        withTimeout(15_000) {
            transport.requestX11(display = display, authCookie = realCookie)
        }
        val swapOut = execMarker("x11-echo:$realCookie", "SMOKE-X11-COOKIE-SWAP-OK")
        assertTrue(
            swapOut.contains("SMOKE-X11-COOKIE-SWAP-OK"),
            "x11 cookie swap marker missing: $swapOut",
        )
        println("RUSSH-SMOKE-X11-COOKIE-SWAP-OK")

        // X11 plain relay (no cookie swap).
        withTimeout(15_000) { transport.requestX11(display = display) }
        val plainOut = execMarker("x11-echo-plain", "SMOKE-X11-ECHO-OK")
        assertTrue(plainOut.contains("SMOKE-X11-ECHO-OK"), "x11 echo marker missing: $plainOut")
        println("RUSSH-SMOKE-X11-OK")
        xEchoServer.close()
        xEchoThread.join(2_000)

        // Unix socket forwarding 雙向（Windows 無 UDS relay，明說跳過）。
        val osName = System.getProperty("os.name").lowercase()
        if (osName.contains("windows")) {
            val unixError = assertFailsWith<Exception> {
                transport.forwardUnixLocal("/tmp/cb6-local.sock", "/tmp/cb6-remote.sock")
            }
            assertTrue(
                unixError.message?.contains("Windows") == true,
                "windows unix forward error: ${unixError.message}",
            )
            println("RUSSH-SMOKE-UNIX-SKIP-WINDOWS")
        } else {
            val stamp = System.nanoTime().toString().takeLast(8)
            val echoPath = "/tmp/cb6-echo-$stamp.sock"
            val localPath = "/tmp/cb6-local-$stamp.sock"
            val remotePath = "/tmp/cb6-remote-$stamp.sock"
            val echoServer = UnixEchoServer(echoPath)
            try {
                // Local: 本機 listen -> direct-streamlocal -> echo socket。
                val local = transport.forwardUnixLocal(localPath, echoPath)
                assertEquals(localPath, local.localSocketPath)
                assertEquals("ping-unix-local", unixEcho(localPath, "ping-unix-local"))
                println("RUSSH-SMOKE-UNIX-LOCAL-OK")
                local.close()
                // close 移除自己建立的 socket 檔（輪詢等清理）。
                var removed = false
                repeat(50) {
                    if (!removed) {
                        removed = !java.io.File(localPath).exists()
                        if (!removed) kotlinx.coroutines.delay(100)
                    }
                }
                assertTrue(removed, "unix local socket file not removed on close")

                // Remote: server listen -> forwarded-streamlocal -> echo。
                val remote = transport.forwardUnixRemote(remotePath, echoPath)
                assertEquals(remotePath, remote.remoteSocketPath)
                assertEquals("ping-unix-remote", unixEcho(remotePath, "ping-unix-remote"))
                println("RUSSH-SMOKE-UNIX-REMOTE-OK")
                remote.close()
                var remoteRemoved = false
                repeat(50) {
                    if (!remoteRemoved) {
                        remoteRemoved = !java.io.File(remotePath).exists()
                        if (!remoteRemoved) kotlinx.coroutines.delay(100)
                    }
                }
                assertTrue(remoteRemoved, "unix remote socket file not removed on cancel")
                println("RUSSH-SMOKE-UNIX-OK")
            } finally {
                echoServer.close()
            }
        }
        transport.close()

        // Proxy 連出：SOCKS5（含認證，domain 目標交 proxy 解析）。
        val socksProxy = SmokeProxyServer(
            SmokeProxyServer.Kind.SOCKS5,
            expectedUsername = "proxy-user",
            expectedPassword = "proxy-pass",
        )
        try {
            val viaSocks = RusshTransport()
            val received = async {
                val sb = StringBuilder()
                viaSocks.incoming.first { data ->
                    sb.append(data.decodeToString())
                    sb.contains("SMOKE-ECHO:via-socks-proxy")
                }
                sb.toString()
            }
            withTimeout(30_000) {
                viaSocks.connect(
                    SshConnectionConfig(hostname = "localhost", port = port!!, username = "demo")
                        .copy(
                            proxy = SshProxy.Socks5(
                                host = "127.0.0.1",
                                port = socksProxy.port,
                                username = "proxy-user",
                                password = "proxy-pass",
                            )
                        ),
                    passwordCallbacks(),
                )
            }
            viaSocks.write("via-socks-proxy\n".encodeToByteArray())
            assertTrue(withTimeout(15_000) { received.await() }.contains("SMOKE-OK"))
            assertTrue(socksProxy.authOk, "socks proxy auth not verified")
            assertEquals("localhost:${port!!}", socksProxy.lastTarget)
            println("RUSSH-SMOKE-PROXY-SOCKS-OK")
            viaSocks.close()

            // 密碼錯誤明確失敗，不假裝直連。
            val badProxy = RusshTransport()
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
            println("RUSSH-SMOKE-PROXY-SOCKS-AUTH-REFUSED-OK")
        } finally {
            socksProxy.close()
        }

        // Proxy 連出：HTTP CONNECT（含 Basic 認證）。
        val httpProxy = SmokeProxyServer(
            SmokeProxyServer.Kind.HTTP_CONNECT,
            expectedUsername = "proxy-user",
            expectedPassword = "proxy-pass",
        )
        try {
            val viaHttp = RusshTransport()
            val received = async {
                val sb = StringBuilder()
                viaHttp.incoming.first { data ->
                    sb.append(data.decodeToString())
                    sb.contains("SMOKE-ECHO:via-http-proxy")
                }
                sb.toString()
            }
            withTimeout(30_000) {
                viaHttp.connect(
                    SshConnectionConfig(hostname = "localhost", port = port!!, username = "demo")
                        .copy(
                            proxy = SshProxy.HttpConnect(
                                host = "127.0.0.1",
                                port = httpProxy.port,
                                username = "proxy-user",
                                password = "proxy-pass",
                            )
                        ),
                    passwordCallbacks(),
                )
            }
            viaHttp.write("via-http-proxy\n".encodeToByteArray())
            assertTrue(withTimeout(15_000) { received.await() }.contains("SMOKE-OK"))
            assertTrue(httpProxy.authOk, "http proxy auth not verified")
            assertEquals("localhost:${port!!}", httpProxy.lastTarget)
            println("RUSSH-SMOKE-PROXY-HTTP-OK")
            viaHttp.close()
        } finally {
            httpProxy.close()
        }
        println("RUSSH-SMOKE-PROXY-OK")
        println("RUSSH-SMOKE-BATCH6-OK")
    }

    /** 本機 Unix socket echo server（批六 smoke，JVM UDS）。 */
    private class UnixEchoServer(path: String) {
        private val channel = java.nio.channels.ServerSocketChannel.open(
            java.net.StandardProtocolFamily.UNIX,
        )
        private val socketFile = java.io.File(path)

        init {
            socketFile.delete()
            channel.bind(java.net.UnixDomainSocketAddress.of(path))
            kotlin.concurrent.thread(isDaemon = true) {
                while (channel.isOpen) {
                    val client = runCatching { channel.accept() }.getOrNull() ?: break
                    kotlin.concurrent.thread(isDaemon = true) {
                        runCatching {
                            client.use {
                                val buffer = java.nio.ByteBuffer.allocate(4096)
                                while (true) {
                                    buffer.clear()
                                    val n = it.read(buffer)
                                    if (n < 0) break
                                    buffer.flip()
                                    while (buffer.hasRemaining()) it.write(buffer)
                                }
                            }
                        }
                    }
                }
            }
        }

        fun close() {
            runCatching { channel.close() }
            socketFile.delete()
        }
    }

    private fun unixEcho(path: String, payload: String): String {
        java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX).use { socket ->
            socket.connect(java.net.UnixDomainSocketAddress.of(path))
            val out = java.nio.ByteBuffer.wrap(payload.encodeToByteArray())
            while (out.hasRemaining()) socket.write(out)
            val buffer = java.nio.ByteBuffer.allocate(64)
            var read = 0
            while (read < payload.length) {
                val n = socket.read(buffer)
                assertTrue(n > 0, "unix echo EOF after $read bytes")
                read += n
            }
            buffer.flip()
            val bytes = ByteArray(read)
            buffer.get(bytes)
            return bytes.decodeToString()
        }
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
