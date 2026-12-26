package idv.neo.communication.russh

import idv.neo.communication.SftpAttributes
import idv.neo.communication.SftpDirectoryEntry

/**
 * russh SFTP ffi request/response codec（批五）。
 *
 * JNI 與 C ABI 只露三個入口（openSftp / sftpRequest / sftpClose，
 * 見 [RusshNativeBridge]），18 個 SFTP op 以本檔的 binary codec
 * 編碼，避免 JNI/C 各長 18 個 wrapper 且形狀漂移。Rust 側對應
 * russh-ffi/src/lib.rs 的 sftp_request 解碼，兩邊格式必須同步改。
 *
 * 格式（big-endian）：
 * - request：u8 op + 欄位序列。string/bytes = u32 長度 + raw；
 *   attrs = u8 mask（1=size i64、2=uid i32、4=gid i32、
 *   8=permissions i32、16=atime i32、32=mtime i32）+ 有值欄位依序。
 * - response payload 依 op：handle/bytes = u32 長度 + raw；
 *   attrs 同上；string 同上；read/readdir 首 byte 0=有資料、
 *   1=EOF（EOF 不是錯誤，對齊 sshlib Success(null)）；
 *   readdir 資料 = u32 筆數 + 每筆 filename/longname/attrs；
 *   無回傳值的 op payload 為空。
 * - 錯誤不走 payload：ffi 拋例外，訊息前綴
 *   "SFTP_STATUS\t<code>\t<message>"（server status）、
 *   "SFTP_PROTOCOL\t<message>"、"SFTP_IO\t<message>"，
 *   RusshTransport 解析回 SftpResult 三分類。
 */
internal object RusshSftpCodec {
    const val OP_OPEN: Int = 1
    const val OP_CLOSE_HANDLE: Int = 2
    const val OP_READ: Int = 3
    const val OP_WRITE: Int = 4
    const val OP_STAT: Int = 5
    const val OP_LSTAT: Int = 6
    const val OP_FSTAT: Int = 7
    const val OP_SETSTAT: Int = 8
    const val OP_FSETSTAT: Int = 9
    const val OP_OPENDIR: Int = 10
    const val OP_READDIR: Int = 11
    const val OP_MKDIR: Int = 12
    const val OP_RMDIR: Int = 13
    const val OP_REMOVE: Int = 14
    const val OP_RENAME: Int = 15
    const val OP_REALPATH: Int = 16
    const val OP_READLINK: Int = 17
    const val OP_SYMLINK: Int = 18

    class Writer {
        private val out = mutableListOf<Byte>()
        fun u8(value: Int): Writer = apply { out.add(value.toByte()) }
        fun u32(value: Int): Writer = apply {
            out.add((value ushr 24).toByte())
            out.add((value ushr 16).toByte())
            out.add((value ushr 8).toByte())
            out.add(value.toByte())
        }

        fun i64(value: Long): Writer = apply {
            for (shift in 56 downTo 0 step 8) out.add((value ushr shift).toByte())
        }

        fun bytes(value: ByteArray): Writer = apply {
            u32(value.size)
            value.forEach { out.add(it) }
        }

        fun string(value: String): Writer = bytes(value.encodeToByteArray())

        fun attrs(value: SftpAttributes): Writer = apply {
            var mask = 0
            if (value.size != null) mask = mask or 1
            if (value.uid != null) mask = mask or 2
            if (value.gid != null) mask = mask or 4
            if (value.permissions != null) mask = mask or 8
            if (value.atime != null) mask = mask or 16
            if (value.mtime != null) mask = mask or 32
            u8(mask)
            value.size?.let { i64(it) }
            value.uid?.let { u32(it) }
            value.gid?.let { u32(it) }
            value.permissions?.let { u32(it) }
            value.atime?.let { u32(it) }
            value.mtime?.let { u32(it) }
        }

        fun build(): ByteArray = ByteArray(out.size) { out[it] }
    }

    class Reader(private val data: ByteArray) {
        private var pos = 0

        private fun need(count: Int) {
            require(pos + count <= data.size) {
                "russh SFTP response truncated: need $count at $pos of ${data.size}"
            }
        }

        fun u8(): Int {
            need(1)
            return data[pos++].toInt() and 0xFF
        }

        fun u32(): Int {
            need(4)
            var value = 0
            repeat(4) { value = (value shl 8) or (data[pos++].toInt() and 0xFF) }
            return value
        }

        fun i64(): Long {
            need(8)
            var value = 0L
            repeat(8) { value = (value shl 8) or (data[pos++].toLong() and 0xFF) }
            return value
        }

        fun bytes(): ByteArray {
            val length = u32()
            require(length >= 0) { "russh SFTP response negative length $length" }
            need(length)
            return data.copyOfRange(pos, pos + length).also { pos += length }
        }

        fun string(): String = bytes().decodeToString()

        fun attrs(): SftpAttributes {
            val mask = u8()
            return SftpAttributes(
                size = if (mask and 1 != 0) i64() else null,
                uid = if (mask and 2 != 0) u32() else null,
                gid = if (mask and 4 != 0) u32() else null,
                permissions = if (mask and 8 != 0) u32() else null,
                atime = if (mask and 16 != 0) u32() else null,
                mtime = if (mask and 32 != 0) u32() else null,
            )
        }

        fun entries(): List<SftpDirectoryEntry> {
            val count = u32()
            require(count in 0..1_000_000) { "russh SFTP readdir count $count" }
            return List(count) {
                SftpDirectoryEntry(string(), string(), attrs())
            }
        }
    }
}
