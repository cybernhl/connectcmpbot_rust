# SFTP 介面與選型（批五，0.A.C）

## 介面形狀（先定形狀，再接引擎）

形狀對齊 cbssh sshlib 的 `SshClient.openSftp()` / `SftpClient`
（`shared-communication/src/commonMain/kotlin/idv/neo/communication/Sftp.kt`）：

- 入口 `SshTransport.openSftp(): SftpResult<SftpClient>`
  （capability `SshCapability.SFTP`；不支援拋 `UnsupportedSshFeature`、
  未連線拋 `IllegalStateException`，不回假 client）。
- Handle 制：`open(path, flags, attrs)` / `opendir` 回不透明
  `SftpFileHandle`，`read/write(handle, offset, …)`、
  `fstat/fsetstat/close(handle)`；`read`/`readdir` 的 EOF 是
  `Success(null)`，不是錯誤。
- 核心全套：`stat/lstat/fstat/setstat/fsetstat`、
  `opendir/readdir/listdir`（listdir 為介面預設迴圈，同 sshlib）、
  `mkdir/rmdir/remove/rename/realpath/readlink/symlink`。
  `SftpAttributes` 全欄位 optional（null = 未提供/不變更），
  `SftpOpenFlag` / `SftpStatusCode` 值同 sshlib / SFTPv3 草案。
- 錯誤以 `SftpResult` 三分類回報（同 sshlib）：
  `ServerError(statusCode, message)` / `ProtocolError` / `IoError`，
  附 `getOrThrow()`（拋 `SftpException` 帶 status code）與 `getOrNull()`。
- 語意註記寫在介面 KDoc：短讀不是 EOF、大檔自行切 ≤64KiB chunk、
  SFTPv3 rename 不保證覆寫（需要覆寫先 remove）、
  symlink 參數序 `(targetPath, linkPath)` 同 sshlib。
- 未暴露：posix-rename / hardlink / statvfs / fsync 等 OpenSSH
  extension（russh-sftp 有、sshlib 無，介面取聯集但先不擴；
  需要時批六再加，不要為了單引擎先長介面）。

## russh 選型：russh-sftp 4.0.0 RawSftpSession（不用自寫）

| 面向 | russh-sftp RawSftpSession | 自寫 SFTPv3 |
|---|---|---|
| 介面對映 | 與 sshlib SftpClient 幾乎 1:1（open/close/read/write/stat/lstat/fstat/setstat/fsetstat/opendir/readdir/remove/mkdir/rmdir/realpath/rename/readlink/symlink 全有，handle+offset、attrs optional、status code 同表） | 要自己對映，形狀容易漂移 |
| russh 版本耦合 | russh 只在其 dev-dependencies，normal deps 為 tokio/bytes/bitflags/serde/dashmap/thiserror/jiff/tokio-util；與 cybernhl fork rev（v0.67.1）無版本統一衝突，channel stream 直接餵入 | 無新依賴 |
| 協定正確性 | packet framing、request id pipelining、limits/timeout 已處理；SFTPv3 + OpenSSH extension 協商 | framing/pipelining/短讀/EOF/錯誤分類全自寫自測，約 1.5–2k 行 |
| Server 側 | 同 crate `server::Handler` 直接當 smoke server 的 sftp subsystem（in-memory FS），全平台 smoke 共用 | smoke server 也要自寫 server 側 |
| 風險 | 新依賴鏈（serde/jiff/dashmap 進 native 體積）；4.0 的 `SftpString` 預設為 String（raw-string feature 關閉），非 UTF-8 路徑名會 lossy——介面本來就是 Kotlin String，與 cbssh 相同限制 | 維護成本與協定 bug 風險全自擔 |

結論：用 russh-sftp 4.0.0 的 **Raw** 層（不是高階 `SftpSession`
的 std::fs 形狀——那層把 handle/offset 藏起來，與 cbssh 形狀對不齊，
還要再拆）。版本以 Cargo.lock 釘住，升級時重跑 SFTP smoke。

## ffi 形狀：三入口 + binary codec

JNI 與 C ABI（iOS cinterop）只露三個入口，避免 18 op × 兩表面
各長 wrapper 且形狀漂移：

- `openSftp(handle) -> [sftpId, protocolVersion]`：開 session channel、
  送 subsystem "sftp" 並等 server reply（被拒明確失敗）、SFTP INIT 協商。
- `sftpRequest(sftpId, requestBytes) -> responseBytes`：18 op 以
  binary codec 編碼（Kotlin `RusshSftpCodec` / Rust `sftp_request`
  兩邊同步，格式見 codec KDoc；big-endian、string/bytes 長度前綴、
  attrs mask、read/readdir EOF 首 byte 標記）。
- `sftpClose(sftpId)`：關 session 與 channel，重複呼叫無害；
  transport/session close 時 ffi 一併清掉其 SFTP session。

錯誤前綴協定：ffi 例外訊息以 `SFTP_STATUS\t<code>\t<message>` /
`SFTP_PROTOCOL\t<message>` / `SFTP_IO\t<message>` 開頭，
Kotlin 解析回 `SftpResult` 三分類，server status code 不遺失
（例：`NO_SUCH_FILE`）。C ABI 的 response buffer 由 Rust 配置、
`cb_russh_sftp_free_buffer(ptr, len)` 釋放。

symlink wire 參數序跟 OpenSSH 慣例 `(targetpath, linkpath)`：
OpenSSH sftp-server 當年把 spec 序 `(linkpath, targetpath)` 寫反
並保留至今（其 PROTOCOL 文件明載），多數 server 跟隨 OpenSSH。
russh-sftp 欄位名是 spec 序、sshlib 也送 spec 序，兩邊都在
adapter/ffi 層交換成 OpenSSH wire 序（CI 真 sshd 往返驗證；
run 153 未交換時兩引擎對真 sshd 皆 FAILURE、對自家 smoke FS
卻通過——這正是真 sshd smoke 存在的理由）。純 spec 序 server
上 symlink 會反向，介面不做 banner 偵測，文件明載此取捨。

## cbssh 接法

`CbsshTransport.openSftp()` 直接接 sshlib `SshClient.openSftp()`，
adapter 映射 result/attrs/flags（值同表）。sshlib handle 內容
不可讀（internal constructor），adapter 以隨機 token 當介面
handle、identity map 對回 sshlib handle 物件，close 時移除；
跨 client 的 handle 明確回 IoError。

## Capability

實際接通才標：russh 共通集 22→23（Desktop 23→24，
`AUTH_EXTERNAL_AGENT` 仍 Desktop 限定）、cbssh 22→23。
Fake 與 iOS cbssh 不標，`openSftp` 拋 `UnsupportedSshFeature`。

## Smoke 證據形狀

- 共用往返斷言 `runSftpRoundTrip`（commonTest）：mkdir/重複 mkdir
  錯誤分類、100KiB 多 chunk 上傳、fstat/fsetstat、stat/lstat、
  setstat permissions、listdir + opendir/readdir、offset 下載全量
  比對、EOF、symlink/readlink、rename 後 `NO_SUCH_FILE`、
  remove/rmdir、close 後操作不假裝成功。JVM 兩引擎與 iOS 共用
  同一份斷言；Android instrumented 為 compact 版（兩引擎）。
- Server 兩種：smoke server in-memory FS（russh-sftp server
  Handler，全平台 CI 都跑）+ Linux CI 真 OpenSSH sshd
  `internal-sftp`（兩引擎各跑，防 russh-sftp client/server
  同 crate 互相掩護協定 bug）。CI marker gate 缺一即紅。

## 未驗證 / 批六注意

- 真機（Android/iOS）SFTP 未驗；emulator/simulator 證據不等於實機。
- 非 UTF-8 路徑名、超大檔（>RAM 的串流上傳下載 UI 層切 chunk）、
  server 特殊 extension（posix-rename 等）未做。
- 批六（X11/unix socket/GSSAPI/proxy）與 SFTP 無相依；
  若加 posix-rename，先確認 sshlib 側補法（改 sshlib 本體或
  extended request），不要只給 russh 長介面。
