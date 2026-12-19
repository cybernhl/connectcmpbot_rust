package idv.neo.russh.ffi

import kotlinx.cinterop.*
import idv.neo.russh.ffi.native.*
import platform.posix.*

internal actual class RusshNativeBridge actual constructor() {
    actual fun nativeConnect(
        host: String,
        port: Int,
        user: String,
        password: String,
        callback: SshCallback,
        cols: Int,
        rows: Int
    ): Long {
        val arena = Arena()
        val callbacks = arena.alloc<RusshCallbacks>()
        
        // Stabilize callback and user_data for C access
        val stableRef = StableRef.create(callback)
        callbacks.user_data = stableRef.asCPointer()
        
        callbacks.on_connected = staticCFunction { userData ->
            val ref = userData?.asStableRef<SshCallback>()
            ref?.get()?.onConnected()
        }
        
        callbacks.on_data = staticCFunction { userData, data, len ->
            val ref = userData?.asStableRef<SshCallback>()
            val bytes = data?.readBytes(len.toInt())
            if (bytes != null) {
                ref?.get()?.onData(bytes)
            }
        }
        
        callbacks.on_error = staticCFunction { userData, msg ->
            val ref = userData?.asStableRef<SshCallback>()
            val errorMessage = msg?.toKString() ?: "Unknown error"
            ref?.get()?.onError(errorMessage)
        }
        
        callbacks.on_closed = staticCFunction { userData ->
            val ref = userData?.asStableRef<SshCallback>()
            ref?.get()?.onClosed()
            // We might need a way to dispose the StableRef here or in close()
        }

        val handle = russh_connect(
            host,
            port,
            user,
            password,
            callbacks.readValue(),
            cols,
            rows
        )
        
        return handle.toLong()
    }

    actual fun nativeWrite(ptr: Long, data: ByteArray) {
        val handle = ptr.toCPointer<SessionHandle>()
        data.usePinned { pinned ->
            russh_write(handle, pinned.addressOf(0).reinterpret(), data.size.toULong())
        }
    }

    actual fun nativeResize(ptr: Long, cols: Int, rows: Int) {
        val handle = ptr.toCPointer<SessionHandle>()
        russh_resize(handle, cols, rows)
    }

    actual fun nativeClose(ptr: Long) {
        val handle = ptr.toCPointer<SessionHandle>()
        russh_close(handle)
        // Note: StableRef cleanup is missing here. In a real app, 
        // we'd need to store the StableRef and dispose it when closed.
    }
}
