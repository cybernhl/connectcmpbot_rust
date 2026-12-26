package idv.neo.communication

import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 批五 SFTP 往返驗證（兩引擎共用同一份斷言，證明介面形狀一致）：
 * mkdir / open+write（多 chunk）/ fstat / stat / lstat / listdir /
 * opendir+readdir / open+read（offset、EOF）/ setstat / fsetstat /
 * symlink+readlink / rename / remove / rmdir，以及錯誤分類
 * （NO_SUCH_FILE 是 ServerError、close 後操作不假裝成功）。
 *
 * [baseDir] 須為不存在的目錄路徑（smoke server 用絕對路徑、
 * 真 sshd 用 home 下相對路徑）；測試結束時目錄已被移除。
 */
suspend fun runSftpRoundTrip(transport: SshTransport, baseDir: String) {
    assertTrue(
        SshCapability.SFTP in transport.capabilities,
        "SFTP capability missing: ${transport.capabilities}",
    )
    val sftp = transport.openSftp().getOrThrow()
    try {
        assertTrue(sftp.isOpen)
        assertEquals(3, sftp.protocolVersion, "SFTP protocol version")

        val home = sftp.realpath(".").getOrThrow()
        assertTrue(home.startsWith("/"), "realpath . not absolute: $home")

        sftp.mkdir(baseDir).getOrThrow()
        val mkdirAgain = sftp.mkdir(baseDir)
        assertTrue(
            mkdirAgain is SftpResult.ServerError,
            "mkdir existing dir must be ServerError: $mkdirAgain",
        )
        val dirAttrs = sftp.stat(baseDir).getOrThrow()
        assertTrue(dirAttrs.isDirectory, "stat dir not directory: $dirAttrs")

        // 上傳：100KiB pattern 切 32KiB chunk 以 offset 寫入。
        val payload = ByteArray(100 * 1024) { (it * 31 % 251).toByte() }
        val filePath = "$baseDir/payload.bin"
        val writeHandle = sftp.open(
            filePath,
            setOf(
                SftpOpenFlag.WRITE, SftpOpenFlag.CREATE, SftpOpenFlag.TRUNCATE,
            ),
        ).getOrThrow()
        var offset = 0
        while (offset < payload.size) {
            val chunk = payload.copyOfRange(
                offset, minOf(offset + 32 * 1024, payload.size),
            )
            sftp.write(writeHandle, offset.toLong(), chunk).getOrThrow()
            offset += chunk.size
        }
        val fstat = sftp.fstat(writeHandle).getOrThrow()
        assertEquals(payload.size.toLong(), fstat.size, "fstat size")
        sftp.fsetstat(
            writeHandle, SftpAttributes(mtime = 1_700_000_123),
        ).getOrThrow()
        sftp.close(writeHandle).getOrThrow()

        val stat = sftp.stat(filePath).getOrThrow()
        assertEquals(payload.size.toLong(), stat.size, "stat size")
        assertTrue(stat.isRegularFile, "stat not regular file: $stat")
        assertEquals(1_700_000_123, stat.mtime, "fsetstat mtime")
        val lstat = sftp.lstat(filePath).getOrThrow()
        assertEquals(payload.size.toLong(), lstat.size, "lstat size")

        sftp.setstat(filePath, SftpAttributes(permissions = 0b110000000))
            .getOrThrow()
        val chmodded = sftp.stat(filePath).getOrThrow()
        assertEquals(
            0b110000000, (chmodded.permissions ?: 0) and 0b111111111,
            "setstat permissions: $chmodded",
        )

        // listdir + opendir/readdir 兩條路都要看到 payload.bin。
        val listed = sftp.listdir(baseDir).getOrThrow()
        val entry = listed.firstOrNull { it.filename == "payload.bin" }
        assertTrue(entry != null, "listdir missing payload.bin: $listed")
        assertEquals(payload.size.toLong(), entry!!.attrs.size, "listdir entry size")

        val dirHandle = sftp.opendir(baseDir).getOrThrow()
        val names = mutableListOf<String>()
        while (true) {
            val batch = sftp.readdir(dirHandle).getOrThrow() ?: break
            names.addAll(batch.map { it.filename })
        }
        sftp.close(dirHandle).getOrThrow()
        assertTrue("payload.bin" in names, "readdir missing payload.bin: $names")

        // 下載：offset 讀取迴圈 + EOF 為 Success(null)。
        val readHandle = sftp.open(filePath, setOf(SftpOpenFlag.READ)).getOrThrow()
        val downloaded = mutableListOf<Byte>()
        var readOffset = 0L
        while (true) {
            val chunk = sftp.read(readHandle, readOffset, 32 * 1024).getOrThrow()
                ?: break
            if (chunk.isEmpty()) break
            downloaded.addAll(chunk.toList())
            readOffset += chunk.size
        }
        assertTrue(
            downloaded.toByteArray().contentEquals(payload),
            "downloaded payload mismatch: ${downloaded.size} vs ${payload.size}",
        )
        val eof = sftp.read(readHandle, payload.size.toLong() + 4096, 1024)
            .getOrThrow()
        assertEquals(null, eof, "read beyond EOF must be Success(null)")
        sftp.close(readHandle).getOrThrow()

        // symlink / readlink / lstat 不跟隨、stat 跟隨。
        val linkPath = "$baseDir/payload-link"
        sftp.symlink(filePath, linkPath).getOrThrow()
        assertEquals(filePath, sftp.readlink(linkPath).getOrThrow(), "readlink")
        assertTrue(sftp.lstat(linkPath).getOrThrow().isSymlink, "lstat link")
        assertEquals(
            payload.size.toLong(),
            sftp.stat(linkPath).getOrThrow().size,
            "stat follows symlink",
        )
        sftp.remove(linkPath).getOrThrow()

        // rename 後舊路徑 NO_SUCH_FILE（ServerError 分類正確）。
        val renamedPath = "$baseDir/payload-renamed.bin"
        sftp.rename(filePath, renamedPath).getOrThrow()
        val missing = sftp.stat(filePath)
        assertTrue(
            missing is SftpResult.ServerError &&
                missing.statusCode == SftpStatusCode.NO_SUCH_FILE,
            "stat renamed-away path must be NO_SUCH_FILE: $missing",
        )
        assertEquals(
            payload.size.toLong(),
            sftp.stat(renamedPath).getOrThrow().size,
            "renamed file size",
        )

        sftp.remove(renamedPath).getOrThrow()
        sftp.rmdir(baseDir).getOrThrow()
        val removed = sftp.stat(baseDir)
        assertTrue(
            removed is SftpResult.ServerError,
            "stat removed dir must be ServerError: $removed",
        )
    } finally {
        sftp.close()
    }
    assertTrue(!sftp.isOpen, "SFTP client still open after close")
    val afterClose = sftp.stat(baseDir)
    assertTrue(
        afterClose !is SftpResult.Success,
        "SFTP op after close must not fake success: $afterClose",
    )
}
