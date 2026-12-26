package idv.neo.communication.russh

import idv.neo.communication.AuthKey
import idv.neo.communication.HostKeyInfo
import idv.neo.communication.SshCallbacks
import idv.neo.communication.SshCapability
import idv.neo.communication.SshConnectionConfig
import idv.neo.communication.SshExit
import idv.neo.communication.TransportState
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
