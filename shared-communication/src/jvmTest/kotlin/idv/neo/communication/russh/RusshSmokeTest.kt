package idv.neo.communication.russh

import idv.neo.communication.AuthKey
import idv.neo.communication.HostKeyInfo
import idv.neo.communication.SshCallbacks
import idv.neo.communication.SshConnectionConfig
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
