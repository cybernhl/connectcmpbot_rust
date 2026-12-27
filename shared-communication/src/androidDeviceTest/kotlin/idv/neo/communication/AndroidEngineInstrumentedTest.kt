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

    /** 批五 SFTP（Android JNI russh + cbssh sshlib 兩引擎往返）。 */
    @Test
    fun sftpRoundTripOnAndroid() = runBlocking {
        for ((name, transport) in listOf(
            "russh" to RusshTransport(),
            "cbssh" to CbsshTransport(),
        )) {
            assertTrue(SshCapability.SFTP in transport.capabilities)
            withTimeout(60_000) {
                transport.connect(
                    SshConnectionConfig(hostname = "10.0.2.2", port = 2222, username = "demo"),
                    passwordCallbacks(),
                )
            }
            val dir = "/sftp-android-$name-${System.nanoTime()}"
            val sftp = transport.openSftp().getOrThrow()
            assertEquals(3, sftp.protocolVersion)
            sftp.mkdir(dir).getOrThrow()
            val payload = "android-sftp-$name".encodeToByteArray()
            val writeHandle = sftp.open(
                "$dir/a.txt",
                setOf(SftpOpenFlag.WRITE, SftpOpenFlag.CREATE, SftpOpenFlag.TRUNCATE),
            ).getOrThrow()
            sftp.write(writeHandle, 0, payload).getOrThrow()
            sftp.close(writeHandle).getOrThrow()
            assertEquals(payload.size.toLong(), sftp.stat("$dir/a.txt").getOrThrow().size)
            assertTrue(
                sftp.listdir(dir).getOrThrow().any { it.filename == "a.txt" },
            )
            val readHandle = sftp.open("$dir/a.txt", setOf(SftpOpenFlag.READ)).getOrThrow()
            val downloaded = sftp.read(readHandle, 0, 4096).getOrThrow()
            assertTrue(downloaded!!.contentEquals(payload))
            sftp.close(readHandle).getOrThrow()
            sftp.rename("$dir/a.txt", "$dir/b.txt").getOrThrow()
            sftp.remove("$dir/b.txt").getOrThrow()
            sftp.rmdir(dir).getOrThrow()
            sftp.close()
            println("ANDROID-SFTP-${name.uppercase()}-OK")
            transport.close()
        }
    }

    /**
     * 批四（Android JNI）：cert server 在 host 2224（cert-only 認證），
     * emulator 以 10.0.2.2 連。certificate 認證（嵌入 test-only
     * user cert + seed 組 PKCS8 私鑰，Java Ed25519 簽名）+ host key
     * certificate 呈現 + agent forwarding 真簽名驗證 + 外部 agent
     * 明確不支援。capability 26 項（無 AUTH_EXTERNAL_AGENT/X11，含批五 SFTP 與批六 unix/proxy）。
     * emulator 證據，不等於實機。
     */
    @Test
    fun russhBatch4AuthCompletionOnAndroid() = runBlocking {
        val probe = RusshTransport()
        assertEquals(26, probe.capabilities.size)
        assertTrue(SshCapability.AUTH_CERTIFICATE in probe.capabilities)
        assertTrue(SshCapability.HOSTKEY_CERTIFICATE in probe.capabilities)
        assertTrue(SshCapability.HOSTKEY_UPDATE_LEARNING in probe.capabilities)
        assertTrue(SshCapability.AGENT_FORWARDING in probe.capabilities)
        assertTrue(SshCapability.AUTH_EXTERNAL_AGENT !in probe.capabilities)
        // 批六：unix socket/proxy 在 Android 集內；X11 Desktop 限定、
        // GSSAPI/FIDO2/PIV russh 不假裝。
        for (capability in listOf(
            SshCapability.FORWARD_UNIX_SOCKET,
            SshCapability.PROXY_SOCKS,
            SshCapability.PROXY_HTTP,
        )) {
            assertTrue(capability in probe.capabilities)
        }
        for (capability in listOf(
            SshCapability.X11_FORWARDING,
            SshCapability.AUTH_GSSAPI,
            SshCapability.AUTH_FIDO2_SK,
            SshCapability.AUTH_PIV,
        )) {
            assertTrue(capability !in probe.capabilities)
        }
        val x11Error = try {
            RusshTransport().requestX11()
            null
        } catch (e: UnsupportedSshFeature) {
            e
        }
        assertTrue("x11 must throw UnsupportedSshFeature", x11Error != null)
        assertEquals(SshCapability.X11_FORWARDING, x11Error!!.feature)
        assertEquals(SshPlatform.ANDROID, x11Error.platform)
        println("ANDROID-RUSSH-BATCH6-OK")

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

        // Android KeyFactory Ed25519 routes to AndroidKeyStore and
        // rejects PKCS8 seed import; sign with the pure-Kotlin
        // test signer below instead.
        val seed = ByteArray(32) { 0x55 }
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
                    ): ByteArray =
                        sshStringAndroid("ssh-ed25519") +
                            sshStringAndroid(Ed25519TestSigner.sign(seed, dataToSign))
                },
            )
        }
        assertEquals(TransportState.Connected, transport.state.value)
        assertEquals(1, captured.size)
        assertTrue(captured.single().isCertificate)
        assertEquals("ssh-ed25519-cert-v01@openssh.com", captured.single().algorithm)
        println("ANDROID-RUSSH-CERT-AUTH-OK")

        // Agent forwarding with a real Ed25519 provider signature.
        val agentSeed = ByteArray(32) { 0x66 }
        val agentRawPublic = Ed25519TestSigner.publicKey(agentSeed)
        val agentAuthKey = AuthKey(
            id = "android-smoke-agent-key",
            algorithm = "ssh-ed25519",
            publicKeyBlob = sshStringAndroid("ssh-ed25519") + sshStringAndroid(agentRawPublic),
            comment = "android smoke agent",
        )
        transport.requestAgentForwarding(object : SshAgentProvider {
            override suspend fun identities(): List<AuthKey> = listOf(agentAuthKey)

            override suspend fun sign(key: AuthKey, dataToSign: ByteArray): ByteArray =
                sshStringAndroid("ssh-ed25519") +
                    sshStringAndroid(Ed25519TestSigner.sign(agentSeed, dataToSign))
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

/**
 * Pure-Kotlin Ed25519 signing for the instrumented test: Android's
 * KeyFactory.getInstance("Ed25519") routes to the AndroidKeyStore
 * provider, which rejects PKCS8 seed import. RFC 8032 with
 * BigInteger extended-coordinate point math; test-only, not
 * constant-time.
 */
private object Ed25519TestSigner {
    private val p: java.math.BigInteger =
        java.math.BigInteger.ONE.shiftLeft(255).subtract(java.math.BigInteger.valueOf(19))
    private val l: java.math.BigInteger = java.math.BigInteger.ONE.shiftLeft(252)
        .add(java.math.BigInteger("27742317777372353535851937790883648493"))
    private val d: java.math.BigInteger = java.math.BigInteger.valueOf(-121665)
        .multiply(java.math.BigInteger.valueOf(121666).modInverse(p)).mod(p)
    private val i: java.math.BigInteger =
        java.math.BigInteger.TWO.modPow(p.subtract(java.math.BigInteger.ONE).divide(java.math.BigInteger.valueOf(4)), p)

    private fun sha512(data: ByteArray): ByteArray =
        java.security.MessageDigest.getInstance("SHA-512").digest(data)

    private fun leToBig(bytes: ByteArray): java.math.BigInteger =
        java.math.BigInteger(1, bytes.reversedArray())

    private fun bigToLe(value: java.math.BigInteger, size: Int): ByteArray {
        val be = value.toByteArray()
        val out = ByteArray(size)
        for (index in be.indices) {
            val pos = be.size - 1 - index
            if (pos in 0 until size) out[pos] = be[index]
        }
        return out
    }

    private class Point(
        val x: java.math.BigInteger,
        val y: java.math.BigInteger,
        val z: java.math.BigInteger,
        val t: java.math.BigInteger,
    )

    private fun basePoint(): Point {
        val by = java.math.BigInteger.valueOf(4)
            .multiply(java.math.BigInteger.valueOf(5).modInverse(p)).mod(p)
        val bx = recoverX(by)
        return Point(bx, by, java.math.BigInteger.ONE, bx.multiply(by).mod(p))
    }

    private fun recoverX(y: java.math.BigInteger): java.math.BigInteger {
        val xx = y.multiply(y).subtract(java.math.BigInteger.ONE)
            .multiply(
                d.multiply(y).multiply(y).add(java.math.BigInteger.ONE).modInverse(p)
            ).mod(p)
        var x = xx.modPow(
            p.add(java.math.BigInteger.valueOf(3)).divide(java.math.BigInteger.valueOf(8)), p
        )
        if (x.multiply(x).subtract(xx).mod(p) != java.math.BigInteger.ZERO) {
            x = x.multiply(i).mod(p)
        }
        if (x.testBit(0)) x = p.subtract(x)
        return x
    }

    private fun add(a: Point, b: Point): Point {
        val a1 = a.y.subtract(a.x).multiply(b.y.subtract(b.x)).mod(p)
        val b1 = a.y.add(a.x).multiply(b.y.add(b.x)).mod(p)
        val c1 = a.t.multiply(java.math.BigInteger.TWO).multiply(d).multiply(b.t).mod(p)
        val d1 = a.z.multiply(java.math.BigInteger.TWO).multiply(b.z).mod(p)
        val e = b1.subtract(a1).mod(p)
        val f = d1.subtract(c1).mod(p)
        val g = d1.add(c1).mod(p)
        val h = b1.add(a1).mod(p)
        return Point(
            e.multiply(f).mod(p),
            g.multiply(h).mod(p),
            f.multiply(g).mod(p),
            e.multiply(h).mod(p),
        )
    }

    private fun scalarmult(point: Point, scalar: java.math.BigInteger): Point {
        var result = Point(
            java.math.BigInteger.ZERO, java.math.BigInteger.ONE,
            java.math.BigInteger.ONE, java.math.BigInteger.ZERO,
        )
        var addend = point
        var k = scalar
        while (k > java.math.BigInteger.ZERO) {
            if (k.testBit(0)) result = add(result, addend)
            addend = add(addend, addend)
            k = k.shiftRight(1)
        }
        return result
    }

    private fun encodePoint(point: Point): ByteArray {
        val zInv = point.z.modInverse(p)
        val x = point.x.multiply(zInv).mod(p)
        val y = point.y.multiply(zInv).mod(p)
        val out = bigToLe(y, 32)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    private fun clampedScalar(seed: ByteArray): Pair<java.math.BigInteger, ByteArray> {
        val h = sha512(seed)
        val aBytes = h.copyOfRange(0, 32)
        aBytes[0] = (aBytes[0].toInt() and 248).toByte()
        aBytes[31] = (aBytes[31].toInt() and 63).toByte()
        aBytes[31] = (aBytes[31].toInt() or 64).toByte()
        return leToBig(aBytes) to h.copyOfRange(32, 64)
    }

    fun publicKey(seed: ByteArray): ByteArray {
        val (a, _) = clampedScalar(seed)
        return encodePoint(scalarmult(basePoint(), a))
    }

    fun sign(seed: ByteArray, message: ByteArray): ByteArray {
        val (a, prefix) = clampedScalar(seed)
        val publicKey = encodePoint(scalarmult(basePoint(), a))
        val r = leToBig(sha512(prefix + message)).mod(l)
        val rEncoded = encodePoint(scalarmult(basePoint(), r))
        val k = leToBig(sha512(rEncoded + publicKey + message)).mod(l)
        val s = r.add(k.multiply(a)).mod(l)
        return rEncoded + bigToLe(s, 32)
    }
}
