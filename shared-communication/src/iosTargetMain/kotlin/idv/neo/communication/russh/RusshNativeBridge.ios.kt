@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package idv.neo.communication.russh

import idv.neo.communication.russh.cinterop.CbRusshAgentCallbacks
import idv.neo.communication.russh.cinterop.CbRusshCallbacks
import idv.neo.communication.russh.cinterop.CbRusshChannelCallbacks
import idv.neo.communication.russh.cinterop.cb_russh_channel_close
import idv.neo.communication.russh.cinterop.cb_russh_channel_eof
import idv.neo.communication.russh.cinterop.cb_russh_channel_exec
import idv.neo.communication.russh.cinterop.cb_russh_channel_request_pty
import idv.neo.communication.russh.cinterop.cb_russh_channel_request_shell
import idv.neo.communication.russh.cinterop.cb_russh_channel_request_subsystem
import idv.neo.communication.russh.cinterop.cb_russh_channel_resize
import idv.neo.communication.russh.cinterop.cb_russh_channel_set_env
import idv.neo.communication.russh.cinterop.cb_russh_channel_signal
import idv.neo.communication.russh.cinterop.cb_russh_channel_write
import idv.neo.communication.russh.cinterop.cb_russh_close
import idv.neo.communication.russh.cinterop.cb_russh_connect
import idv.neo.communication.russh.cinterop.cb_russh_forward_close
import idv.neo.communication.russh.cinterop.cb_russh_forward_dynamic
import idv.neo.communication.russh.cinterop.cb_russh_forward_local
import idv.neo.communication.russh.cinterop.cb_russh_forward_remote
import idv.neo.communication.russh.cinterop.cb_russh_forward_unix_local
import idv.neo.communication.russh.cinterop.cb_russh_forward_unix_remote
import idv.neo.communication.russh.cinterop.cb_russh_request_x11
import idv.neo.communication.russh.cinterop.cb_russh_open_channel
import idv.neo.communication.russh.cinterop.cb_russh_open_sftp
import idv.neo.communication.russh.cinterop.cb_russh_sftp_close
import idv.neo.communication.russh.cinterop.cb_russh_sftp_free_buffer
import idv.neo.communication.russh.cinterop.cb_russh_sftp_request
import idv.neo.communication.russh.cinterop.cb_russh_request_agent_forwarding
import idv.neo.communication.russh.cinterop.cb_russh_resize
import idv.neo.communication.russh.cinterop.cb_russh_write
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.value
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.memcpy

/**
 * iOS 版 [RusshNativeBridge]：Kotlin/Native cinterop 接 russh-ffi
 * Rust staticlib 的 C ABI（cb_russh_*，見 russh-ffi/include/cb_russh.h）。
 * callback 形狀與 JNI 版一致，Rust 同步回呼在 tokio thread 上，
 * [RusshTransport] 以 runBlocking 橋接 suspend SshCallbacks
 * （hostkey/password/keyboard-interactive prompt 流程相同）。
 */
internal class CinteropRusshNativeBridge : RusshNativeBridge {

    override fun connect(
        host: String,
        port: Int,
        username: String,
        term: String,
        columns: Int,
        rows: Int,
        widthPx: Int,
        heightPx: Int,
        keepaliveMs: Long,
        compression: Boolean,
        cryptoPreset: String,
        kexOrder: String,
        hostKeyOrder: String,
        cipherOrder: String,
        macOrder: String,
        compressionOrder: String,
        rekeyAfterMs: Long,
        rekeyAfterBytes: Long,
        ipVersion: Int,
        jumpHosts: String,
        hostKeyCertificates: Boolean,
        externalAgent: Boolean,
        externalAgentSocket: String,
        proxyKind: Int,
        proxyHost: String,
        proxyPort: Int,
        proxyUsername: String,
        proxyPassword: String,
        callbacks: RusshNativeCallbacks,
    ): Long = memScoped {
        val holder = CallbackHolder(callbacks)
        val stableRef = StableRef.create(holder)
        holder.stableRef = stableRef

        val table = alloc<CbRusshCallbacks>()
        table.on_data = staticCFunction { user, data, len, isStderr ->
            val cb = holderOf(user).callbacks
            val bytes = if (data != null && len > 0) data.reinterpret<ByteVar>().readBytes(len) else ByteArray(0)
            if (isStderr != 0) cb.onStderr(bytes) else cb.onData(bytes)
        }
        table.on_exit = staticCFunction { user, status, signal, coreDumped, message ->
            holderOf(user).callbacks.onExit(
                status,
                signal?.toKString(),
                coreDumped != 0,
                message?.toKString(),
            )
        }
        table.on_closed = staticCFunction { user, error ->
            val h = holderOf(user)
            try {
                h.callbacks.onClosed(error?.toKString())
            } finally {
                // reader 結束後不會再有 callback，釋放 StableRef。
                h.dispose()
            }
        }
        table.verify_host_key = staticCFunction { user, hostname, cbPort, algorithm, opensshKey, fingerprint, isCert ->
            val ok = holderOf(user).callbacks.verifyHostKey(
                hostname?.toKString() ?: "",
                cbPort,
                algorithm?.toKString() ?: "",
                opensshKey?.toKString() ?: "",
                fingerprint?.toKString() ?: "",
                isCert != 0,
            )
            if (ok) 1 else 0
        }
        table.on_banner = staticCFunction { user, message ->
            holderOf(user).callbacks.onBanner(message?.toKString() ?: "")
        }
        table.on_auth_methods = staticCFunction { user, methodsJoined ->
            val joined = methodsJoined?.toKString() ?: ""
            val methods = if (joined.isEmpty()) emptyArray() else joined.split('\n').toTypedArray()
            holderOf(user).callbacks.onAuthMethods(methods)
        }
        table.on_connection_info = staticCFunction { user, kex, hostKey, cipher, mac, compressionAlg ->
            holderOf(user).callbacks.onConnectionInfo(
                kex?.toKString() ?: "",
                hostKey?.toKString() ?: "",
                cipher?.toKString() ?: "",
                mac?.toKString() ?: "",
                compressionAlg?.toKString() ?: "",
            )
        }
        table.password_needed = staticCFunction { user, hostname, cbUsername, outBuf, outCap ->
            val password = holderOf(user).callbacks.passwordNeeded(
                hostname?.toKString() ?: "",
                cbUsername?.toKString() ?: "",
            ) ?: return@staticCFunction -1
            writeToBuffer(password.encodeToByteArray(), outBuf, outCap)
        }
        table.public_keys_needed = staticCFunction { user, hostname, cbUsername, outBuf, outCap ->
            val keys = holderOf(user).callbacks.publicKeysNeeded(
                hostname?.toKString() ?: "",
                cbUsername?.toKString() ?: "",
            )
            if (keys.isEmpty()) return@staticCFunction -1
            writeToBuffer(keys.joinToString("\n").encodeToByteArray(), outBuf, outCap)
        }
        table.sign_request = staticCFunction { user, keyId, data, dataLen, outBuf, outCap ->
            val toSign = if (data != null && dataLen > 0) data.reinterpret<ByteVar>().readBytes(dataLen) else ByteArray(0)
            val signature = holderOf(user).callbacks.signRequest(
                keyId?.toKString() ?: "",
                toSign,
            ) ?: return@staticCFunction -1
            writeToBuffer(signature, outBuf?.reinterpret(), outCap)
        }
        table.keyboard_interactive = staticCFunction { user, hostname, name, instruction, promptsJoined, echoFlags, outBuf, outCap ->
            val promptsText = promptsJoined?.toKString() ?: ""
            val prompts = if (promptsText.isEmpty()) {
                emptyArray()
            } else {
                promptsText.split('\u001E').toTypedArray()
            }
            val echoText = echoFlags?.toKString() ?: ""
            val echo = BooleanArray(prompts.size) { i -> echoText.getOrNull(i) != '0' }
            val answers = holderOf(user).callbacks.keyboardInteractive(
                hostname?.toKString() ?: "",
                name?.toKString(),
                instruction?.toKString(),
                prompts,
                echo,
            ) ?: return@staticCFunction -1
            writeToBuffer(answers.joinToString("\u001E").encodeToByteArray(), outBuf, outCap)
        }
        table.on_host_keys_updated = staticCFunction { user, addedJoined, removedJoined ->
            fun split(joined: String?): Array<String> =
                if (joined.isNullOrEmpty()) emptyArray() else joined.split('\n').toTypedArray()
            holderOf(user).callbacks.onHostKeysUpdated(
                split(addedJoined?.toKString()),
                split(removedJoined?.toKString()),
            )
        }

        val errBuf = allocArray<ByteVar>(ERR_BUF_SIZE)
        errBuf[0] = 0.toByte()
        val handle = cb_russh_connect(
            host.cstr,
            port,
            username.cstr,
            term.cstr,
            columns,
            rows,
            widthPx,
            heightPx,
            keepaliveMs,
            if (compression) 1 else 0,
            cryptoPreset.cstr,
            kexOrder.cstr,
            hostKeyOrder.cstr,
            cipherOrder.cstr,
            macOrder.cstr,
            compressionOrder.cstr,
            rekeyAfterMs,
            rekeyAfterBytes,
            ipVersion,
            jumpHosts.cstr,
            if (hostKeyCertificates) 1 else 0,
            if (externalAgent) 1 else 0,
            externalAgentSocket.cstr,
            proxyKind,
            proxyHost.cstr,
            proxyPort,
            proxyUsername.cstr,
            proxyPassword.cstr,
            table.ptr,
            stableRef.asCPointer(),
            errBuf,
            ERR_BUF_SIZE,
        )
        if (handle < 0) {
            holder.dispose()
            val message = errBuf.toKString().ifEmpty { "russh connect failed" }
            throw IllegalStateException(message)
        }
        handle
    }

    override fun write(handle: Long, data: ByteArray) {
        if (data.isEmpty()) return
        data.usePinned { pinned ->
            cb_russh_write(handle, pinned.addressOf(0).reinterpret(), data.size)
        }
    }

    override fun resize(handle: Long, columns: Int, rows: Int, widthPx: Int, heightPx: Int) {
        cb_russh_resize(handle, columns, rows, widthPx, heightPx)
    }

    override fun close(handle: Long) {
        cb_russh_close(handle)
    }

    // ---- Channel 模型（批一）：request 阻塞等 server reply，被拒拋例外 ----

    override fun openChannel(handle: Long, callbacks: RusshChannelCallbacks): Long = memScoped {
        val holder = ChannelCallbackHolder(callbacks)
        val stableRef = StableRef.create(holder)
        holder.stableRef = stableRef

        val table = alloc<CbRusshChannelCallbacks>()
        table.on_data = staticCFunction { user, data, len, isStderr ->
            val cb = channelHolderOf(user).callbacks
            val bytes = if (data != null && len > 0) data.reinterpret<ByteVar>().readBytes(len) else ByteArray(0)
            if (isStderr != 0) cb.onStderr(bytes) else cb.onData(bytes)
        }
        table.on_exit = staticCFunction { user, status, signal, coreDumped, message ->
            channelHolderOf(user).callbacks.onExit(
                status,
                signal?.toKString(),
                coreDumped != 0,
                message?.toKString(),
            )
        }
        table.on_closed = staticCFunction { user, error ->
            val h = channelHolderOf(user)
            try {
                h.callbacks.onClosed(error?.toKString())
            } finally {
                h.dispose()
            }
        }

        val errBuf = allocArray<ByteVar>(ERR_BUF_SIZE)
        errBuf[0] = 0.toByte()
        val channelId = cb_russh_open_channel(
            handle,
            table.ptr,
            stableRef.asCPointer(),
            errBuf,
            ERR_BUF_SIZE,
        )
        if (channelId < 0) {
            holder.dispose()
            val message = errBuf.toKString().ifEmpty { "russh channel open failed" }
            throw IllegalStateException(message)
        }
        channelId
    }

    /** request 類共用：Rust 回 -1 時以 err_buf 訊息拋例外，不假裝成功。 */
    private fun channelRequest(call: (CPointer<ByteVar>, Int) -> Int) {
        memScoped {
            val errBuf = allocArray<ByteVar>(ERR_BUF_SIZE)
            errBuf[0] = 0.toByte()
            val rc = call(errBuf, ERR_BUF_SIZE)
            if (rc != 0) {
                val message = errBuf.toKString().ifEmpty { "russh channel request failed" }
                throw IllegalStateException(message)
            }
        }
    }

    override fun channelRequestPty(
        channelId: Long,
        term: String,
        columns: Int,
        rows: Int,
        widthPx: Int,
        heightPx: Int,
    ) {
        channelRequest { errBuf, errCap ->
            memScoped {
                cb_russh_channel_request_pty(
                    channelId, term.cstr, columns, rows, widthPx, heightPx, errBuf, errCap,
                )
            }
        }
    }

    override fun channelRequestShell(channelId: Long) {
        channelRequest { errBuf, errCap ->
            cb_russh_channel_request_shell(channelId, errBuf, errCap)
        }
    }

    override fun channelExec(channelId: Long, command: String) {
        channelRequest { errBuf, errCap ->
            memScoped { cb_russh_channel_exec(channelId, command.cstr, errBuf, errCap) }
        }
    }

    override fun channelRequestSubsystem(channelId: Long, name: String) {
        channelRequest { errBuf, errCap ->
            memScoped {
                cb_russh_channel_request_subsystem(channelId, name.cstr, errBuf, errCap)
            }
        }
    }

    override fun channelSetEnv(channelId: Long, name: String, value: String) {
        channelRequest { errBuf, errCap ->
            memScoped {
                cb_russh_channel_set_env(channelId, name.cstr, value.cstr, errBuf, errCap)
            }
        }
    }

    override fun channelSignal(channelId: Long, signalName: String) {
        channelRequest { errBuf, errCap ->
            memScoped { cb_russh_channel_signal(channelId, signalName.cstr, errBuf, errCap) }
        }
    }

    override fun channelWrite(channelId: Long, data: ByteArray) {
        if (data.isEmpty()) return
        data.usePinned { pinned ->
            cb_russh_channel_write(channelId, pinned.addressOf(0).reinterpret(), data.size)
        }
    }

    override fun channelResize(channelId: Long, columns: Int, rows: Int, widthPx: Int, heightPx: Int) {
        cb_russh_channel_resize(channelId, columns, rows, widthPx, heightPx)
    }

    override fun channelEof(channelId: Long) {
        cb_russh_channel_eof(channelId)
    }

    override fun channelClose(channelId: Long) {
        cb_russh_channel_close(channelId)
    }

    // ---- Forwarding（批三）：回 -1 時以 err_buf 訊息拋例外 ----

    private fun forward(call: (CPointer<IntVar>, CPointer<ByteVar>, Int) -> Long): LongArray =
        memScoped {
            val outBoundPort = alloc<IntVar>()
            val errBuf = allocArray<ByteVar>(ERR_BUF_SIZE)
            errBuf[0] = 0.toByte()
            val forwardId = call(outBoundPort.ptr, errBuf, ERR_BUF_SIZE)
            if (forwardId < 0) {
                val message = errBuf.toKString().ifEmpty { "russh forward failed" }
                throw IllegalStateException(message)
            }
            longArrayOf(forwardId, outBoundPort.value.toLong())
        }

    override fun forwardLocal(
        handle: Long,
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): LongArray = forward { outBoundPort, errBuf, errCap ->
        memScoped {
            cb_russh_forward_local(
                handle, bindAddress.cstr, bindPort, destHost.cstr, destPort,
                outBoundPort, errBuf, errCap,
            )
        }
    }

    override fun forwardRemote(
        handle: Long,
        bindAddress: String,
        bindPort: Int,
        destHost: String,
        destPort: Int,
    ): LongArray = forward { outBoundPort, errBuf, errCap ->
        memScoped {
            cb_russh_forward_remote(
                handle, bindAddress.cstr, bindPort, destHost.cstr, destPort,
                outBoundPort, errBuf, errCap,
            )
        }
    }

    override fun forwardDynamic(handle: Long, bindAddress: String, bindPort: Int): LongArray =
        forward { outBoundPort, errBuf, errCap ->
            memScoped {
                cb_russh_forward_dynamic(
                    handle, bindAddress.cstr, bindPort, outBoundPort, errBuf, errCap,
                )
            }
        }

    override fun forwardClose(forwardId: Long) {
        cb_russh_forward_close(forwardId)
    }

    // ---- Agent forwarding（批四）：provider callback 表 + StableRef ----
    // Rust 沒有「provider 不再被呼叫」的訊號（agent channel 可隨時
    // 來），StableRef 不釋放：每次 requestAgentForwarding 洩漏一個
    // 小 holder，換取不 use-after-free。session close 後 Rust 清槽，
    // 不會再呼叫，但 holder 本體留著。
    override fun requestAgentForwarding(handle: Long, provider: RusshAgentCallbacks) {
        memScoped {
            val holder = AgentCallbackHolder(provider)
            val stableRef = StableRef.create(holder)
            holder.stableRef = stableRef
            val table = alloc<CbRusshAgentCallbacks>()
            table.agent_identities = staticCFunction { user, outBuf, outCap ->
                val identities = agentHolderOf(user).callbacks.agentIdentities()
                if (identities.isEmpty()) return@staticCFunction -1
                writeToBuffer(identities.joinToString("\n").encodeToByteArray(), outBuf, outCap)
            }
            table.agent_sign = staticCFunction { user, keyId, data, dataLen, outBuf, outCap ->
                val toSign = if (data != null && dataLen > 0) {
                    data.reinterpret<ByteVar>().readBytes(dataLen)
                } else {
                    ByteArray(0)
                }
                val signature = agentHolderOf(user).callbacks.agentSign(
                    keyId?.toKString() ?: "",
                    toSign,
                ) ?: return@staticCFunction -1
                writeToBuffer(signature, outBuf?.reinterpret(), outCap)
            }
            val errBuf = allocArray<ByteVar>(ERR_BUF_SIZE)
            errBuf[0] = 0.toByte()
            val rc = cb_russh_request_agent_forwarding(
                handle, table.ptr, stableRef.asCPointer(), errBuf, ERR_BUF_SIZE,
            )
            if (rc != 0) {
                val message = errBuf.toKString().ifEmpty { "russh agent forwarding failed" }
                throw IllegalStateException(message)
            }
        }
    }

    // ---- X11 / Unix socket forwarding（批六）----
    // X11 在 iOS 無 X server，Kotlin 層 capability 已擋下；bridge
    // 仍實作對齊 C ABI（呼叫會以 err_buf 明確失敗，不假裝）。

    override fun requestX11(
        handle: Long,
        singleConnection: Boolean,
        display: String,
        authCookie: String,
    ) {
        memScoped {
            val errBuf = allocArray<ByteVar>(ERR_BUF_SIZE)
            errBuf[0] = 0.toByte()
            val rc = cb_russh_request_x11(
                handle,
                if (singleConnection) 1 else 0,
                display.cstr,
                authCookie.cstr,
                errBuf,
                ERR_BUF_SIZE,
            )
            if (rc != 0) {
                val message = errBuf.toKString().ifEmpty { "russh X11 forwarding failed" }
                throw IllegalStateException(message)
            }
        }
    }

    override fun forwardUnixLocal(handle: Long, localPath: String, remotePath: String): LongArray =
        memScoped {
            val errBuf = allocArray<ByteVar>(ERR_BUF_SIZE)
            errBuf[0] = 0.toByte()
            val forwardId = cb_russh_forward_unix_local(
                handle, localPath.cstr, remotePath.cstr, errBuf, ERR_BUF_SIZE,
            )
            if (forwardId < 0) {
                val message = errBuf.toKString().ifEmpty { "russh unix local forward failed" }
                throw IllegalStateException(message)
            }
            longArrayOf(forwardId, 0)
        }

    override fun forwardUnixRemote(handle: Long, remotePath: String, localPath: String): LongArray =
        memScoped {
            val errBuf = allocArray<ByteVar>(ERR_BUF_SIZE)
            errBuf[0] = 0.toByte()
            val forwardId = cb_russh_forward_unix_remote(
                handle, remotePath.cstr, localPath.cstr, errBuf, ERR_BUF_SIZE,
            )
            if (forwardId < 0) {
                val message = errBuf.toKString().ifEmpty { "russh unix remote forward failed" }
                throw IllegalStateException(message)
            }
            longArrayOf(forwardId, 0)
        }

    // ---- SFTP（批五）：三入口 + codec，response buffer Rust 配置 ----

    override fun openSftp(handle: Long): LongArray = memScoped {
        val outVersion = alloc<IntVar>()
        val errBuf = allocArray<ByteVar>(ERR_BUF_SIZE)
        errBuf[0] = 0.toByte()
        val sftpId = cb_russh_open_sftp(handle, outVersion.ptr, errBuf, ERR_BUF_SIZE)
        if (sftpId < 0) {
            val message = errBuf.toKString().ifEmpty { "russh openSftp failed" }
            throw IllegalStateException(message)
        }
        longArrayOf(sftpId, outVersion.value.toLong())
    }

    override fun sftpRequest(sftpId: Long, request: ByteArray): ByteArray = memScoped {
        val outPtr = alloc<CPointerVar<UByteVar>>()
        val outLen = alloc<IntVar>()
        val errBuf = allocArray<ByteVar>(ERR_BUF_SIZE)
        errBuf[0] = 0.toByte()
        val rc = if (request.isEmpty()) {
            cb_russh_sftp_request(
                sftpId, null, 0, outPtr.ptr, outLen.ptr, errBuf, ERR_BUF_SIZE,
            )
        } else {
            request.usePinned { pinned ->
                cb_russh_sftp_request(
                    sftpId,
                    pinned.addressOf(0).reinterpret(),
                    request.size,
                    outPtr.ptr,
                    outLen.ptr,
                    errBuf,
                    ERR_BUF_SIZE,
                )
            }
        }
        if (rc != 0) {
            val message = errBuf.toKString().ifEmpty { "russh SFTP request failed" }
            throw IllegalStateException(message)
        }
        val ptr = outPtr.value
        val length = outLen.value
        try {
            if (ptr == null || length <= 0) ByteArray(0)
            else ptr.reinterpret<ByteVar>().readBytes(length)
        } finally {
            if (ptr != null) cb_russh_sftp_free_buffer(ptr, length)
        }
    }

    override fun sftpClose(sftpId: Long) {
        cb_russh_sftp_close(sftpId)
    }

    private companion object {
        const val ERR_BUF_SIZE = 1024
    }
}

/** Channel 版 StableRef 持有者：on_closed 後釋放；open 失敗時由 openChannel 釋放。 */
private class ChannelCallbackHolder(val callbacks: RusshChannelCallbacks) {
    var stableRef: StableRef<ChannelCallbackHolder>? = null
    fun dispose() {
        stableRef?.dispose()
        stableRef = null
    }
}

private fun channelHolderOf(user: COpaquePointer?): ChannelCallbackHolder =
    user!!.asStableRef<ChannelCallbackHolder>().get()

/** Agent provider StableRef 持有者（不釋放，理由見 requestAgentForwarding）。 */
private class AgentCallbackHolder(val callbacks: RusshAgentCallbacks) {
    var stableRef: StableRef<AgentCallbackHolder>? = null
}

private fun agentHolderOf(user: COpaquePointer?): AgentCallbackHolder =
    user!!.asStableRef<AgentCallbackHolder>().get()

/** StableRef 持有者：on_closed 後釋放；connect 失敗時由 connect 釋放。 */
private class CallbackHolder(val callbacks: RusshNativeCallbacks) {
    var stableRef: StableRef<CallbackHolder>? = null
    fun dispose() {
        stableRef?.dispose()
        stableRef = null
    }
}

// staticCFunction lambda 不得 capture，故 helper 皆 top-level。
private fun holderOf(user: COpaquePointer?): CallbackHolder =
    user!!.asStableRef<CallbackHolder>().get()

/** 寫入 Rust 提供的 out buffer；放不下回 -1（不截斷密碼/簽名）。 */
private fun writeToBuffer(bytes: ByteArray, outBuf: CPointer<ByteVar>?, outCap: Int): Int {
    if (outBuf == null || bytes.size > outCap) return -1
    if (bytes.isNotEmpty()) {
        bytes.usePinned { pinned ->
            memcpy(outBuf, pinned.addressOf(0), bytes.size.toULong())
        }
    }
    return bytes.size
}

internal actual fun createRusshNativeBridge(): RusshNativeBridge = CinteropRusshNativeBridge()

internal actual fun <T> runBlockingBridge(block: suspend () -> T): T =
    kotlinx.coroutines.runBlocking { block() }

internal actual val russhIoDispatcher: kotlinx.coroutines.CoroutineDispatcher =
    kotlinx.coroutines.Dispatchers.Default
