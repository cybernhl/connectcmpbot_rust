package idv.neo.communication.cbssh

import idv.neo.communication.IpVersion
import idv.neo.communication.SshProxy
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.transport.Transport
import org.connectbot.sshlib.transport.TransportException
import org.connectbot.sshlib.transport.TransportFactory
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * cbssh proxy 連出（批六 PROXY_SOCKS/PROXY_HTTP）：sshlib 無內建
 * proxy 握手，以自備 [TransportFactory] 接通，形狀與 russh ffi
 * 一致——只套第一跳連線、目標 hostname 交 proxy 解析（SOCKS5
 * domain / HTTP CONNECT authority，不在本機解析）、[IpVersion]
 * 只篩 proxy 本身的位址族。SOCKS5 只做 TCP CONNECT + no-auth /
 * username-password；HTTP 只做 CONNECT + 可選 Basic
 * Proxy-Authorization。握手失敗拋 [TransportException]，不假裝
 * 直連；密碼不進 log/例外訊息。
 */
@OptIn(ExperimentalEncodingApi::class)
internal class CbsshProxyTransportFactory(
    private val proxy: SshProxy,
    private val targetHost: String,
    private val targetPort: Int,
    private val ipVersion: IpVersion,
) : TransportFactory {

    override suspend fun create(): Transport = withContext(Dispatchers.IO) {
        val (proxyHost, proxyPort, username, password) = when (proxy) {
            is SshProxy.Socks5 -> ProxyEndpoint(proxy.host, proxy.port, proxy.username, proxy.password)
            is SshProxy.HttpConnect ->
                ProxyEndpoint(proxy.host, proxy.port, proxy.username, proxy.password)
            SshProxy.None -> throw TransportException("proxy transport created without a proxy")
        }
        val socket = connectToProxy(proxyHost, proxyPort)
        try {
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            when (proxy) {
                is SshProxy.Socks5 ->
                    socks5Handshake(input, output, username, password, targetHost, targetPort)
                is SshProxy.HttpConnect ->
                    httpConnectHandshake(input, output, username, password, targetHost, targetPort)
                SshProxy.None -> error("unreachable")
            }
            socket.soTimeout = 0
            SocketTransport(socket, input, output)
        } catch (e: Exception) {
            runCatching { socket.close() }
            if (e is TransportException) throw e
            throw TransportException("proxy handshake failed: ${e.message}", e)
        }
    }

    private data class ProxyEndpoint(
        val host: String,
        val port: Int,
        val username: String?,
        val password: String?,
    )

    private fun connectToProxy(host: String, port: Int): Socket {
        val resolved = try {
            InetAddress.getAllByName(host).toList()
        } catch (e: Exception) {
            throw TransportException("proxy resolve $host:$port failed: ${e.message}", e)
        }
        val addresses = resolved.filter { address ->
            when (ipVersion) {
                IpVersion.AUTO -> true
                IpVersion.V4 -> address is Inet4Address
                IpVersion.V6 -> address is Inet6Address
            }
        }.distinct()
        if (addresses.isEmpty()) {
            val family = when (ipVersion) {
                IpVersion.AUTO -> "IP"
                IpVersion.V4 -> "IPv4"
                IpVersion.V6 -> "IPv6"
            }
            throw TransportException(
                "proxy connect $host:$port: no $family address for host (ipVersion filter)"
            )
        }
        var lastError: Exception? = null
        for (address in addresses) {
            try {
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(address, port), HANDSHAKE_TIMEOUT_MS)
                return socket
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw TransportException(
            "proxy connect $host:$port failed for all ${addresses.size} address(es): " +
                "${lastError?.message}",
            lastError,
        )
    }

    private fun socks5Handshake(
        input: InputStream,
        output: OutputStream,
        username: String?,
        password: String?,
        host: String,
        port: Int,
    ) {
        val useAuth = !username.isNullOrEmpty()
        output.write(
            if (useAuth) byteArrayOf(0x05, 0x02, 0x00, 0x02)
            else byteArrayOf(0x05, 0x01, 0x00)
        )
        output.flush()
        val method = readExactly(input, 2)
        if (method[0].toInt() != 0x05) {
            throw TransportException("socks5 proxy bad version ${method[0]}")
        }
        when (method[1].toInt() and 0xFF) {
            0x00 -> Unit
            0x02 -> {
                if (!useAuth) {
                    throw TransportException("socks5 proxy demands username/password, none configured")
                }
                val user = username!!.encodeToByteArray()
                val pass = (password ?: "").encodeToByteArray()
                if (user.size > 255 || pass.size > 255) {
                    throw TransportException("socks5 proxy username/password too long")
                }
                output.write(byteArrayOf(0x01, user.size.toByte()) + user +
                    byteArrayOf(pass.size.toByte()) + pass)
                output.flush()
                val reply = readExactly(input, 2)
                if (reply[1].toInt() != 0x00) {
                    throw TransportException("socks5 proxy username/password rejected")
                }
            }
            0xFF -> throw TransportException("socks5 proxy: no acceptable authentication method")
            else -> throw TransportException(
                "socks5 proxy selected unsupported method ${method[1].toInt() and 0xFF}"
            )
        }
        val request = mutableListOf<Byte>(0x05, 0x01, 0x00)
        val literal = parseIpLiteral(host)
        when (literal) {
            is Inet4Address -> {
                request.add(0x01)
                request.addAll(literal.address.toList())
            }
            is Inet6Address -> {
                request.add(0x04)
                request.addAll(literal.address.toList())
            }
            else -> {
                val domain = host.encodeToByteArray()
                if (domain.size > 255) {
                    throw TransportException("socks5 proxy target hostname too long")
                }
                request.add(0x03)
                request.add(domain.size.toByte())
                request.addAll(domain.toList())
            }
        }
        request.add((port shr 8).toByte())
        request.add(port.toByte())
        output.write(request.toByteArray())
        output.flush()
        val header = readExactly(input, 4)
        if (header[0].toInt() != 0x05) {
            throw TransportException("socks5 proxy bad reply version ${header[0]}")
        }
        // 先消費完整 bound address 再判斷 REP（同 russh 側 RST 教訓）。
        when (header[3].toInt() and 0xFF) {
            0x01 -> readExactly(input, 6)
            0x03 -> {
                val len = readExactly(input, 1)[0].toInt() and 0xFF
                readExactly(input, len + 2)
            }
            0x04 -> readExactly(input, 18)
            else -> throw TransportException(
                "socks5 proxy reply address type ${header[3].toInt() and 0xFF} not supported"
            )
        }
        val rep = header[1].toInt() and 0xFF
        if (rep != 0x00) {
            throw TransportException("socks5 proxy CONNECT $host:$port refused (REP=$rep)")
        }
    }

    private fun httpConnectHandshake(
        input: BufferedInputStream,
        output: OutputStream,
        username: String?,
        password: String?,
        host: String,
        port: Int,
    ) {
        val authority = if (host.contains(':') && !host.startsWith("[")) {
            "[$host]:$port"
        } else {
            "$host:$port"
        }
        val request = buildString {
            append("CONNECT $authority HTTP/1.1\r\n")
            append("Host: $authority\r\n")
            append("Proxy-Connection: keep-alive\r\n")
            if (!username.isNullOrEmpty()) {
                // kotlin.io.encoding（minSdk 24 無 java.util.Base64）。
                val credentials = Base64.encode(
                    "$username:${password ?: ""}".encodeToByteArray()
                )
                append("Proxy-Authorization: Basic $credentials\r\n")
            }
            append("\r\n")
        }
        output.write(request.encodeToByteArray())
        output.flush()
        // 逐 byte 讀到 header 結尾：BufferedInputStream 保證 header
        // 之後的 SSH banner bytes 不遺失（留在 buffer 供 Transport 讀）。
        val headers = StringBuilder()
        var matched = 0
        val terminator = "\r\n\r\n"
        while (matched < terminator.length) {
            val next = input.read()
            if (next < 0) {
                throw TransportException("http proxy CONNECT closed before response headers")
            }
            headers.append(next.toChar())
            if (headers.length > 64 * 1024) {
                throw TransportException("http proxy CONNECT response headers too large")
            }
            matched = if (next.toChar() == terminator[matched]) matched + 1 else 0
            // "\r\n\r" 後接 "\r" 的重疊情形：重新比對尾巴。
            if (matched == 0 && next.toChar() == '\r') matched = 1
        }
        val statusLine = headers.lineSequence().firstOrNull().orEmpty()
        val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
            ?: throw TransportException("http proxy CONNECT bad status line: $statusLine")
        if (status != 200) {
            throw TransportException("http proxy CONNECT $authority refused (status $status)")
        }
    }

    private fun parseIpLiteral(host: String): InetAddress? {
        // 只認字面 IP，不觸發 DNS（目標解析是 proxy 的工作）。
        val isV4 = host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
        val isV6 = host.contains(':')
        if (!isV4 && !isV6) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(buffer, read, count - read)
            if (n < 0) throw EOFException("proxy closed during handshake ($read/$count bytes)")
            read += n
        }
        return buffer
    }

    /** 已握手的 socket → sshlib [Transport]（read 精確讀 count）。 */
    private class SocketTransport(
        private val socket: Socket,
        private val input: InputStream,
        private val output: OutputStream,
    ) : Transport {
        override val isConnected: Boolean
            get() = socket.isConnected && !socket.isClosed

        override suspend fun read(count: Int): ByteArray = withContext(Dispatchers.IO) {
            val buffer = ByteArray(count)
            var read = 0
            while (read < count) {
                val n = input.read(buffer, read, count - read)
                if (n < 0) {
                    throw TransportException(
                        "proxy transport closed ($read/$count bytes read)"
                    )
                }
                read += n
            }
            buffer
        }

        override suspend fun write(data: ByteArray) {
            withContext(Dispatchers.IO) {
                synchronized(output) {
                    output.write(data)
                    output.flush()
                }
            }
        }

        override suspend fun close() {
            withContext(Dispatchers.IO) {
                runCatching { socket.close() }
            }
        }
    }

    private companion object {
        const val HANDSHAKE_TIMEOUT_MS = 30_000
    }
}
