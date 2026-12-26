package idv.neo.communication

/**
 * SFTP 介面（批五，0.A.C）：形狀對齊 cbssh sshlib 的
 * `SshClient.openSftp()` / `SftpClient`（handle 制、offset read/write、
 * attrs 全 optional、錯誤以 [SftpResult] 結構化回報不拋例外），
 * russh 側以 russh-sftp crate 的 RawSftpSession 對映同一形狀
 * （選型理由見 docs/SFTP.md）。兩引擎行為差異只剩 server 本身，
 * app 不必分引擎寫兩套檔案操作。
 *
 * 入口：[SshTransport.openSftp]（capability [SshCapability.SFTP]）。
 * 未連線、引擎不支援（Fake / iOS cbssh）時 openSftp 直接拋
 * [UnsupportedSshFeature] 或 IllegalStateException，不回假 client；
 * 連線後開 subsystem 失敗則以 [SftpResult] 回報。
 */

/** SFTP 檔案屬性（SFTPv3 ATTRS）。null = 該欄位未提供/不變更。 */
data class SftpAttributes(
    val size: Long? = null,
    val uid: Int? = null,
    val gid: Int? = null,
    /** POSIX mode（含 file type bits，如 0o100644 / 0o040755）。 */
    val permissions: Int? = null,
    /** epoch 秒。 */
    val atime: Int? = null,
    /** epoch 秒。 */
    val mtime: Int? = null,
) {
    val isDirectory: Boolean get() = permissions?.and(0xF000) == 0x4000
    val isRegularFile: Boolean get() = permissions?.and(0xF000) == 0x8000
    val isSymlink: Boolean get() = permissions?.and(0xF000) == 0xA000

    companion object {
        val EMPTY = SftpAttributes()
    }
}

/** 目錄列表的一筆（opendir/readdir/listdir）。 */
data class SftpDirectoryEntry(
    val filename: String,
    /** server 給的 ls -l 形式長字串；server 未給時為空字串。 */
    val longname: String,
    val attrs: SftpAttributes,
)

/** SFTP open flags（draft-ietf-secsh-filexfer-02 §6.3，值同 sshlib）。 */
enum class SftpOpenFlag(val value: Int) {
    READ(0x00000001),
    WRITE(0x00000002),
    APPEND(0x00000004),
    CREATE(0x00000008),
    TRUNCATE(0x00000010),
    EXCLUDE(0x00000020),
}

/** SFTP status code（draft-ietf-secsh-filexfer-02 §7，值同 sshlib）。 */
enum class SftpStatusCode(val code: Int) {
    OK(0),
    EOF(1),
    NO_SUCH_FILE(2),
    PERMISSION_DENIED(3),
    FAILURE(4),
    BAD_MESSAGE(5),
    NO_CONNECTION(6),
    CONNECTION_LOST(7),
    OP_UNSUPPORTED(8),
    ;

    companion object {
        fun fromCode(code: Int): SftpStatusCode =
            entries.firstOrNull { it.code == code } ?: FAILURE
    }
}

/** [SftpResult.getOrThrow] 拋的例外，帶 server status code。 */
class SftpException(
    val statusCode: SftpStatusCode,
    message: String,
    cause: Throwable? = null,
) : Exception("SFTP ${statusCode.name}: $message", cause)

/**
 * SFTP 操作結果（對齊 sshlib SftpResult）：server 回錯誤 status 是
 * [ServerError]、協定層壞包是 [ProtocolError]、傳輸/逾時是 [IoError]，
 * 三者分開，app 可依 status code 決定 UI（例：NO_SUCH_FILE 灰掉）。
 * read/readdir 的 EOF 不是錯誤：Success(null)。
 */
sealed interface SftpResult<out T> {
    data class Success<T>(val value: T) : SftpResult<T>
    data class ServerError(
        val statusCode: SftpStatusCode,
        val message: String,
    ) : SftpResult<Nothing>

    data class ProtocolError(val message: String) : SftpResult<Nothing>
    data class IoError(val cause: Throwable) : SftpResult<Nothing>
}

fun <T> SftpResult<T>.getOrNull(): T? = when (this) {
    is SftpResult.Success -> value
    else -> null
}

fun <T> SftpResult<T>.getOrThrow(): T = when (this) {
    is SftpResult.Success -> value
    is SftpResult.ServerError -> throw SftpException(statusCode, message)
    is SftpResult.ProtocolError -> throw SftpException(SftpStatusCode.BAD_MESSAGE, message)
    is SftpResult.IoError -> throw SftpException(
        SftpStatusCode.FAILURE, cause.message ?: "I/O error", cause,
    )
}

/**
 * Server 發的不透明 handle（檔案或目錄）。內容是 server 自訂 bytes，
 * app 只保管與傳回，不解析；用完 [SftpClient.close] 釋放。
 * handle 只在發出它的 [SftpClient] 內有效，跨 client 使用是錯誤。
 */
class SftpFileHandle internal constructor(internal val handle: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is SftpFileHandle && handle.contentEquals(other.handle)

    override fun hashCode(): Int = handle.contentHashCode()
    override fun toString(): String = "SftpFileHandle(${handle.size} bytes)"
}

/**
 * SFTP client：一條 SSH channel 上的 sftp subsystem session。
 * 方法皆 suspend、可並行呼叫（request id pipelining，兩引擎皆然）。
 * [close] 後 [isOpen] 為 false，後續操作回 IoError/ServerError，
 * 不假裝成功。transport close 時其上 SFTP session 一併失效。
 */
interface SftpClient {
    /** 協商到的 SFTP protocol version（通常 3）。 */
    val protocolVersion: Int

    val isOpen: Boolean

    // --- 檔案 I/O（handle + offset，對齊 sshlib） ---

    suspend fun open(
        path: String,
        flags: Set<SftpOpenFlag>,
        attrs: SftpAttributes = SftpAttributes.EMPTY,
    ): SftpResult<SftpFileHandle>

    /** 關閉檔案或目錄 handle。 */
    suspend fun close(handle: SftpFileHandle): SftpResult<Unit>

    /**
     * 在 [offset] 讀最多 [length] bytes；Success(null) = EOF。
     * server 可能回少於 [length] 的資料（短讀不是 EOF），
     * 要讀滿請自行迴圈。length 建議 ≤ 64KiB（server packet 上限）。
     */
    suspend fun read(
        handle: SftpFileHandle,
        offset: Long,
        length: Int,
    ): SftpResult<ByteArray?>

    /** 在 [offset] 寫入 [data]；大檔請自行切 ≤ 64KiB chunk 迴圈。 */
    suspend fun write(
        handle: SftpFileHandle,
        offset: Long,
        data: ByteArray,
    ): SftpResult<Unit>

    // --- 屬性 ---

    /** 跟隨 symlink 的 stat。 */
    suspend fun stat(path: String): SftpResult<SftpAttributes>

    /** 不跟隨 symlink 的 stat（看 link 本身）。 */
    suspend fun lstat(path: String): SftpResult<SftpAttributes>

    suspend fun fstat(handle: SftpFileHandle): SftpResult<SftpAttributes>

    /** 只變更 [attrs] 非 null 欄位。 */
    suspend fun setstat(path: String, attrs: SftpAttributes): SftpResult<Unit>

    suspend fun fsetstat(
        handle: SftpFileHandle,
        attrs: SftpAttributes,
    ): SftpResult<Unit>

    // --- 目錄 ---

    suspend fun opendir(path: String): SftpResult<SftpFileHandle>

    /** 下一批目錄項；Success(null) = 列完。 */
    suspend fun readdir(
        handle: SftpFileHandle,
    ): SftpResult<List<SftpDirectoryEntry>?>

    /** 一次列完（opendir/readdir/close 迴圈，對齊 sshlib listdir）。 */
    suspend fun listdir(path: String): SftpResult<List<SftpDirectoryEntry>> {
        val handle = when (val result = opendir(path)) {
            is SftpResult.Success -> result.value
            is SftpResult.ServerError -> return result
            is SftpResult.ProtocolError -> return result
            is SftpResult.IoError -> return result
        }
        try {
            val entries = mutableListOf<SftpDirectoryEntry>()
            while (true) {
                when (val batch = readdir(handle)) {
                    is SftpResult.Success -> {
                        if (batch.value == null) break
                        entries.addAll(batch.value)
                    }
                    is SftpResult.ServerError -> return batch
                    is SftpResult.ProtocolError -> return batch
                    is SftpResult.IoError -> return batch
                }
            }
            return SftpResult.Success(entries)
        } finally {
            close(handle)
        }
    }

    suspend fun mkdir(
        path: String,
        attrs: SftpAttributes = SftpAttributes.EMPTY,
    ): SftpResult<Unit>

    /** 移除空目錄（非空 server 回錯誤）。 */
    suspend fun rmdir(path: String): SftpResult<Unit>

    // --- 檔案管理 / 路徑 ---

    suspend fun remove(path: String): SftpResult<Unit>

    /**
     * Rename/move。SFTPv3 rename 不保證覆寫已存在的目標
     * （OpenSSH 預設拒絕），需要覆寫語意請先 remove 目標；
     * posix-rename extension 未暴露（批六候選，見 docs/SFTP.md）。
     */
    suspend fun rename(oldPath: String, newPath: String): SftpResult<Unit>

    /** 解析成 canonical 絕對路徑（"." 為 home/起始目錄）。 */
    suspend fun realpath(path: String): SftpResult<String>

    suspend fun readlink(path: String): SftpResult<String>

    /**
     * 在 [linkPath] 建指向 [targetPath] 的 symlink（參數序同 sshlib）。
     * Wire 序跟 OpenSSH sftp-server 保留的反轉慣例（targetpath 先），
     * 純 spec 序 server 上會反向，見 docs/SFTP.md。
     */
    suspend fun symlink(targetPath: String, linkPath: String): SftpResult<Unit>

    /** 關閉 SFTP session 與其 SSH channel；重複呼叫無害。 */
    fun close()
}
