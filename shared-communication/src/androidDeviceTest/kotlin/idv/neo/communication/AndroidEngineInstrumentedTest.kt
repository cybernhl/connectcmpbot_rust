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
    /**
     * 批四（Android JNI）：cert server 在 host 2224（cert-only 認證），
     * emulator 以 10.0.2.2 連。certificate 認證（嵌入 test-only
     * user cert + seed 組 PKCS8 私鑰，Java Ed25519 簽名）+ host key
     * certificate 呈現 + agent forwarding 真簽名驗證 + 外部 agent
     * 明確不支援。capability 22 項（無 AUTH_EXTERNAL_AGENT）。
     * emulator 證據，不等於實機。
     */
    @Test
    fun russhBatch4AuthCompletionOnAndroid() = runBlocking {
        val probe = RusshTransport()
        assertEquals(22, probe.capabilities.size)
        assertTrue(SshCapability.AUTH_CERTIFICATE in probe.capabilities)
        assertTrue(SshCapability.HOSTKEY_CERTIFICATE in probe.capabilities)
        assertTrue(SshCapability.HOSTKEY_UPDATE_LEARNING in probe.capabilities)
        assertTrue(SshCapability.AGENT_FORWARDING in probe.capabilities)
        assertTrue(SshCapability.AUTH_EXTERNAL_AGENT !in probe.capabilities)

        // External agent explicitly unsupported on Android.
        val extAgentError = try {
            RusshTransport().connect(
                SshConnectionConfig(
                    hostname = "10.0.2.2", port = 2222, username = "demo",
                    externalAgent = true,
                ),
                RejectAllSshCallbacks,
            )
            null
        } catch (e: UnsupportedSshFeature) {
            e
        }
        assertTrue("external agent must throw UnsupportedSshFeature", extAgentError != null)
        assertEquals(SshCapability.AUTH_EXTERNAL_AGENT, extAgentError!!.feature)
        assertEquals(SshPlatform.ANDROID, extAgentError.platform)
        println("ANDROID-RUSSH-EXTAGENT-UNSUPPORTED-OK")

        val seed = ByteArray(32) { 0x55 }
        val pkcs8 = byteArrayOf(
            0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b,
            0x65, 0x70, 0x04, 0x22, 0x04, 0x20,
        ) + seed
        val userPrivate = java.security.KeyFactory.getInstance("Ed25519")
            .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(pkcs8))
        val certBlob = android.util.Base64.decode(
            ANDROID_SMOKE_USER_CERT_BASE64,
            android.util.Base64.DEFAULT,
        )
        val captured = mutableListOf<HostKeyInfo>()
        val transport = RusshTransport()
        withTimeout(60_000) {
            transport.connect(
                SshConnectionConfig(
                    hostname = "10.0.2.2", port = 2224, username = "demo",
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
                            id = "android-smoke-user-cert",
                            algorithm = "ssh-ed25519-cert-v01@openssh.com",
                            publicKeyBlob = certBlob,
                            kind = AuthKeyKind.CERTIFICATE,
                        )
                    )

                    override suspend fun onSignatureRequest(
                        key: AuthKey,
                        dataToSign: ByteArray,
                    ): ByteArray {
                        val signer = java.security.Signature.getInstance("Ed25519")
                        signer.initSign(userPrivate)
                        signer.update(dataToSign)
                        return sshStringAndroid("ssh-ed25519") + sshStringAndroid(signer.sign())
                    }
                },
            )
        }
        assertEquals(TransportState.Connected, transport.state.value)
        assertEquals(1, captured.size)
        assertTrue(captured.single().isCertificate)
        assertEquals("ssh-ed25519-cert-v01@openssh.com", captured.single().algorithm)
        println("ANDROID-RUSSH-CERT-AUTH-OK")

        // Agent forwarding with a real Ed25519 provider signature.
        val agentKeyPair = java.security.KeyPairGenerator.getInstance("Ed25519")
            .generateKeyPair()
        val agentRawPublic = agentKeyPair.public.encoded.takeLast(32).toByteArray()
        val agentAuthKey = AuthKey(
            id = "android-smoke-agent-key",
            algorithm = "ssh-ed25519",
            publicKeyBlob = sshStringAndroid("ssh-ed25519") + sshStringAndroid(agentRawPublic),
            comment = "android smoke agent",
        )
        transport.requestAgentForwarding(object : SshAgentProvider {
            override suspend fun identities(): List<AuthKey> = listOf(agentAuthKey)

            override suspend fun sign(key: AuthKey, dataToSign: ByteArray): ByteArray {
                val signer = java.security.Signature.getInstance("Ed25519")
                signer.initSign(agentKeyPair.private)
                signer.update(dataToSign)
                return sshStringAndroid("ssh-ed25519") + sshStringAndroid(signer.sign())
            }
        })
        val channel = transport.openChannel()
        val sb = StringBuilder()
        val collector = async {
            channel.stdout.collect { data ->
                synchronized(sb) { sb.append(data.decodeToString()) }
            }
        }
        kotlinx.coroutines.delay(50)
        channel.exec("agent-sign")
        val out = withTimeout(30_000) {
            while (true) {
                val text = synchronized(sb) { sb.toString() }
                if (text.contains("SMOKE-AGENT-SIGN-OK") ||
                    text.contains("SMOKE-AGENT-ERROR") ||
                    text.contains("SMOKE-AGENT-UNAVAILABLE")
                ) return@withTimeout text
                kotlinx.coroutines.delay(20)
            }
            @Suppress("UNREACHABLE_CODE") ""
        }
        assertTrue(out.contains("SMOKE-AGENT-IDENTITIES:1"))
        assertTrue(out.contains("SMOKE-AGENT-SIGN-OK"))
        collector.cancel()
        channel.close()
        transport.close()
        println("ANDROID-RUSSH-BATCH4-OK")
    }
}

private fun sshStringAndroid(bytes: ByteArray): ByteArray {
    val out = ByteArray(4 + bytes.size)
    out[0] = (bytes.size ushr 24).toByte()
    out[1] = (bytes.size ushr 16).toByte()
    out[2] = (bytes.size ushr 8).toByte()
    out[3] = bytes.size.toByte()
    bytes.copyInto(out, 4)
    return out
}

private fun sshStringAndroid(text: String): ByteArray =
    sshStringAndroid(text.encodeToByteArray())

/**
 * Smoke user certificate (test-only, deterministic CA/user seed in
 * russh_smoke_server cert mode).
 */
private const val ANDROID_SMOKE_USER_CERT_BASE64: String =
    "AAAAIHNzaC1lZDI1NTE5LWNlcnQtdjAxQG9wZW5zc2guY29tAAAAEHlikjm9+23t6MMQZAyNthIAAAAgxoImN8fTEOxXYnvgC6JZ0lN0n0qvZERwz/vlOjX3MkIAAAAAAAAAAgAAAAEAAAAQcnVzc2gtc21va2UtdXNlcgAAAAgAAAAEZGVtbwAAAAAAAAAAAAAAAPSGVwAAAAAAAAAAAAAAAAAAAAAzAAAAC3NzaC1lZDI1NTE5AAAAIKzcyElNRY9Ep6qsHWqE7GJNruiENtsq4m5numRaEGIoAAAAUwAAAAtzc2gtZWQyNTUxOQAAAEAYWF6HYpYtWeZHqnz+uynDP2fJUsblTkceD4S6NXsvoAvfuqTfsEztfFDRAUsXjPl24mcpuO3hYH978jqd7bEE"
