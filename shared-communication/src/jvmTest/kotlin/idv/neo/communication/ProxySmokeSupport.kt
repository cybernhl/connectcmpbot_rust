package idv.neo.communication

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import kotlin.concurrent.thread

/**
 * 批六 proxy 連出 smoke 用的本機 proxy server（SOCKS5 / HTTP
 * CONNECT 各一，含認證驗證與目標記錄）：russh / cbssh 兩引擎
 * 共用，證明 proxy 握手、認證、domain 目標交 proxy 解析與
 * relay 全通。只服務 CONNECT，錯誤直接關閉連線讓 client 失敗。
 */
internal class SmokeProxyServer(
    private val kind: Kind,
    private val expectedUsername: String? = null,
    private val expectedPassword: String? = null,
) {
    enum class Kind { SOCKS5, HTTP_CONNECT }

    private val serverSocket = ServerSocket(0)
    val port: Int get() = serverSocket.localPort

    @Volatile
    var lastTarget: String? = null
        private set

    @Volatile
    var authOk: Boolean = false
        private set

    @Volatile
    var connections: Int = 0
        private set

    private val acceptThread = thread(isDaemon = true, name = "smoke-proxy-$kind") {
        while (!serverSocket.isClosed) {
            val socket = runCatching { serverSocket.accept() }.getOrNull() ?: break
            thread(isDaemon = true) {
                runCatching { handle(socket) }
                    .onFailure { runCatching { socket.close() } }
            }
        }
    }

    fun close() {
        runCatching { serverSocket.close() }
        acceptThread.join(2_000)
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 15_000
        val input = BufferedInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        val (host, port) = when (kind) {
            Kind.SOCKS5 -> socks5Handshake(input, output)
            Kind.HTTP_CONNECT -> httpConnectHandshake(input, output)
        }
        lastTarget = "$host:$port"
        connections++
        val target = Socket(host, port)
        socket.soTimeout = 0
        relay(socket, input, output, target)
    }

    private fun relay(
        client: Socket,
        clientInput: InputStream,
        clientOutput: OutputStream,
        target: Socket,
    ) {
        val upstream = thread(isDaemon = true) {
            runCatching {
                target.getInputStream().copyTo(clientOutput)
                clientOutput.flush()
            }
            runCatching { client.shutdownOutput() }
        }
        runCatching {
            clientInput.copyTo(target.getOutputStream())
            target.getOutputStream().flush()
        }
        runCatching { target.shutdownOutput() }
        upstream.join(5_000)
        runCatching { target.close() }
        runCatching { client.close() }
    }

    private fun socks5Handshake(input: InputStream, output: OutputStream): Pair<String, Int> {
        val greeting = readExactly(input, 2)
        check(greeting[0].toInt() == 0x05) { "socks greeting version" }
        val methods = readExactly(input, greeting[1].toInt() and 0xFF)
        if (expectedUsername != null) {
            check(methods.any { it.toInt() == 0x02 }) { "client did not offer user/pass auth" }
            output.write(byteArrayOf(0x05, 0x02))
            output.flush()
            val authHeader = readExactly(input, 2)
            check(authHeader[0].toInt() == 0x01) { "socks auth version" }
            val user = readExactly(input, authHeader[1].toInt() and 0xFF).decodeToString()
            val passLen = readExactly(input, 1)[0].toInt() and 0xFF
            val pass = readExactly(input, passLen).decodeToString()
            authOk = user == expectedUsername && pass == (expectedPassword ?: "")
            output.write(byteArrayOf(0x01, if (authOk) 0x00 else 0x01))
            output.flush()
            check(authOk) { "socks proxy auth mismatch" }
        } else {
            check(methods.any { it.toInt() == 0x00 }) { "client did not offer no-auth" }
            output.write(byteArrayOf(0x05, 0x00))
            output.flush()
            authOk = true
        }
        val header = readExactly(input, 4)
        check(header[0].toInt() == 0x05 && header[1].toInt() == 0x01) { "socks CONNECT request" }
        val host = when (header[3].toInt() and 0xFF) {
            0x01 -> readExactly(input, 4).joinToString(".") { (it.toInt() and 0xFF).toString() }
            0x03 -> {
                val len = readExactly(input, 1)[0].toInt() and 0xFF
                readExactly(input, len).decodeToString()
            }
            0x04 -> {
                val bytes = readExactly(input, 16)
                java.net.InetAddress.getByAddress(bytes).hostAddress
            }
            else -> error("socks atyp ${header[3]}")
        }
        val portBytes = readExactly(input, 2)
        val port = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
        output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
        output.flush()
        return host to port
    }

    private fun httpConnectHandshake(
        input: BufferedInputStream,
        output: OutputStream,
    ): Pair<String, Int> {
        val headers = StringBuilder()
        var matched = 0
        val terminator = "\r\n\r\n"
        while (matched < terminator.length) {
            val next = input.read()
            check(next >= 0) { "http proxy EOF in headers" }
            headers.append(next.toChar())
            matched = when {
                next.toChar() == terminator[matched] -> matched + 1
                next.toChar() == '\r' -> 1
                else -> 0
            }
        }
        val lines = headers.toString().lines()
        val requestLine = lines.first()
        val parts = requestLine.split(' ')
        check(parts.size >= 2 && parts[0] == "CONNECT") { "http CONNECT line: $requestLine" }
        val authority = parts[1]
        if (expectedUsername != null) {
            val expected = "Basic " + Base64.getEncoder().encodeToString(
                "$expectedUsername:${expectedPassword ?: ""}".encodeToByteArray()
            )
            authOk = lines.any {
                it.startsWith("Proxy-Authorization:", ignoreCase = true) &&
                    it.substringAfter(':').trim() == expected
            }
            if (!authOk) {
                output.write(
                    "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                        "Proxy-Authenticate: Basic\r\nContent-Length: 0\r\n\r\n"
                            .encodeToByteArray()
                )
                output.flush()
                error("http proxy auth mismatch")
            }
        } else {
            authOk = true
        }
        val host: String
        val port: Int
        if (authority.startsWith("[")) {
            host = authority.substringAfter('[').substringBefore(']')
            port = authority.substringAfter("]:").toInt()
        } else {
            host = authority.substringBeforeLast(':')
            port = authority.substringAfterLast(':').toInt()
        }
        output.write("HTTP/1.1 200 Connection Established\r\n\r\n".encodeToByteArray())
        output.flush()
        return host to port
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(buffer, read, count - read)
            check(n > 0) { "proxy EOF ($read/$count)" }
            read += n
        }
        return buffer
    }
}
