package idv.neo.communication

import idv.neo.communication.cbssh.CbsshTransport
import idv.neo.communication.russh.RusshTransport
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android emulator instrumented 驗證（CI KVM job）：引擎在 Android 上
 * 載入並真連線。SSH server 是 CI runner host 上的 russh_smoke_server，
 * emulator 以 10.0.2.2 連 host loopback:2222。
 * 這是 emulator 證據，不等於實機驗證。
 */
class AndroidEngineInstrumentedTest {

    private fun passwordCallbacks() = object : SshCallbacks {
        override suspend fun verifyHostKey(
            hostname: String,
            port: Int,
            key: HostKeyInfo,
        ): Boolean = true

        override suspend fun onPasswordNeeded(hostname: String, username: String): String =
            "smoke-pass"
    }

    @Test
    fun cbsshConnectsOnAndroid() = runBlocking {
        val transport = CbsshTransport()
        assertEquals(SshPlatform.ANDROID, transport.platform)
        val received = async {
            val sb = StringBuilder()
            transport.incoming.first { data ->
                sb.append(data.decodeToString())
                sb.contains("SMOKE-ECHO:android-cbssh")
            }
            sb.toString()
        }
        withTimeout(60_000) {
            transport.connect(
                SshConnectionConfig(hostname = "10.0.2.2", port = 2222, username = "demo"),
                passwordCallbacks(),
            )
        }
        assertEquals(TransportState.Connected, transport.state.value)
        transport.write("android-cbssh\n".encodeToByteArray())
        val text = withTimeout(30_000) { received.await() }
        assertTrue(text.contains("SMOKE-OK"))
        println("ANDROID-CBSSH-OK kex=${transport.connectionInfo.value?.kexAlgorithm}")
        transport.close()
    }

    @Test
    fun russhNativeLoadsAndConnectsOnAndroid() = runBlocking {
        val transport = RusshTransport()
        val received = async {
            val sb = StringBuilder()
            transport.incoming.first { data ->
                sb.append(data.decodeToString())
                sb.contains("SMOKE-ECHO:android-russh")
            }
            sb.toString()
        }
        withTimeout(60_000) {
            transport.connect(
                SshConnectionConfig(hostname = "10.0.2.2", port = 2222, username = "demo"),
                passwordCallbacks(),
            )
        }
        assertEquals(TransportState.Connected, transport.state.value)
        transport.write("android-russh\n".encodeToByteArray())
        val text = withTimeout(30_000) { received.await() }
        assertTrue(text.contains("SMOKE-OK"))
        println("ANDROID-RUSSH-OK")
        transport.close()
    }

    /** 批一 channel 模型（Android JNI）：env + exec exit code。 */
    @Test
    fun russhChannelExecOnAndroid() = runBlocking {
        val transport = RusshTransport()
        withTimeout(60_000) {
            transport.connect(
                SshConnectionConfig(hostname = "10.0.2.2", port = 2222, username = "demo"),
                passwordCallbacks(),
            )
        }
        val channel = transport.openChannel()
        val received = async {
            val sb = StringBuilder()
            channel.stdout.first { data ->
                sb.append(data.decodeToString())
                sb.contains("SMOKE-ENV:SMOKE_FOO=android")
            }
            sb.toString()
        }
        kotlinx.coroutines.delay(50)
        channel.setEnv("SMOKE_FOO", "android")
        channel.exec("echo-env")
        assertTrue(withTimeout(30_000) { received.await() }.contains("SMOKE-EXEC:echo-env"))
        assertEquals(SshExit.Status(0), withTimeout(30_000) { channel.exitInfo.await() })
        channel.close()
        println("ANDROID-RUSSH-CHANNEL-OK")
        transport.close()
    }
}
