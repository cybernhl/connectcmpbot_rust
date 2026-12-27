/*
 * cb_russh C ABI：russh-ffi 給 Kotlin/Native cinterop（iOS）的入口。
 *
 * JVM/Android 走 JNI（RusshNative），iOS 不能 JNI，改走本 C ABI +
 * Rust staticlib（crate-type staticlib，--no-default-features 關掉 jni）。
 * 兩條路共用同一份 connect_async 邏輯與 callback 形狀（見 src/lib.rs
 * 的 Callbacks trait），行為一致。
 *
 * 約定：
 * - 所有字串輸入為 NUL 結尾 UTF-8；callback 字串參數同樣 NUL 結尾，
 *   只在 callback 期間有效，Kotlin 側須即時複製。
 * - 需要回傳字串/bytes 的 callback（password/public keys/sign/
 *   keyboard-interactive answers）由 Rust 提供 out buffer，callback
 *   寫入 UTF-8 bytes 並回傳長度；回傳 -1 表示放棄/無資料。
 *   buffer 不足時 callback 應回傳 -1（不截斷密碼/簽名）。
 * - public_keys_needed 每筆格式 "id\talgorithm\tbase64blob\tkind"，
 *   多筆以 '\n' 分隔（與 JNI 版相同）。kind=CERTIFICATE 時 blob 為
 *   OpenSSH certificate（algorithm 為 *-cert-v01@openssh.com），
 *   簽名同樣經 sign_request 外包（批四 AUTH_CERTIFICATE）。
 * - on_host_keys_updated（批四 HOSTKEY_UPDATE_LEARNING）：server 以
 *   hostkeys-00@openssh.com 宣告新 host key、且 ffi 已向 server
 *   prove 驗證通過後才回報；added/removed 每筆
 *   "algorithm\tbase64blob\tfingerprint_sha256\tis_cert"，多筆以
 *   '\n' 分隔，"" = 無。
 * - keyboard_interactive 的 prompts 以 0x1E（record separator）分隔，
 *   echo 為等長的 '1'/'0' 字串；answers 同樣以 0x1E 分隔寫回。
 * - auth_methods 以 '\n' 分隔。
 * - callback 在 Rust tokio thread 上同步呼叫；Kotlin 側以
 *   runBlocking 橋接 suspend SshCallbacks（與 JNI 版相同），
 *   私鑰不進 Rust，publickey 簽名經 sign_request 外包。
 */
#ifndef CB_RUSSH_H
#define CB_RUSSH_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct CbRusshCallbacks {
    void (*on_data)(void *user, const uint8_t *data, int32_t len, int32_t is_stderr);
    void (*on_exit)(void *user, int32_t status, const char *signal,
                    int32_t core_dumped, const char *message);
    void (*on_closed)(void *user, const char *error);
    int32_t (*verify_host_key)(void *user, const char *hostname, int32_t port,
                               const char *algorithm, const char *openssh_key,
                               const char *fingerprint_sha256, int32_t is_certificate);
    void (*on_banner)(void *user, const char *message);
    void (*on_auth_methods)(void *user, const char *methods_joined);
    void (*on_connection_info)(void *user, const char *kex, const char *host_key,
                               const char *cipher, const char *mac,
                               const char *compression);
    int32_t (*password_needed)(void *user, const char *hostname, const char *username,
                               char *out_buf, int32_t out_cap);
    int32_t (*public_keys_needed)(void *user, const char *hostname, const char *username,
                                  char *out_buf, int32_t out_cap);
    int32_t (*sign_request)(void *user, const char *key_id,
                            const uint8_t *data, int32_t data_len,
                            uint8_t *out_buf, int32_t out_cap);
    int32_t (*keyboard_interactive)(void *user, const char *hostname, const char *name,
                                    const char *instruction, const char *prompts_joined,
                                    const char *echo_flags, char *out_buf, int32_t out_cap);
    void (*on_host_keys_updated)(void *user, const char *added_joined,
                                 const char *removed_joined);
} CbRusshCallbacks;

/*
 * Agent forwarding provider（批四 AGENT_FORWARDING）：
 * - agent_identities 每筆 "id\talgorithm\tbase64blob\tkind\tcomment"
 *   以 '\n' 分隔寫入 out_buf（comment 可省略；kind PLAIN/CERTIFICATE），
 *   回傳長度，-1/0 = 無 identity。
 * - agent_sign 以 key_id 請 app 簽 data，回傳 SSH signature blob
 *   長度，-1 = 拒絕簽名（relay 回 agent failure）。
 * 只服務 identities/sign；add/remove/lock/extension 請求一律
 * agent failure（對齊 cbssh provider 形狀）。
 */
typedef struct CbRusshAgentCallbacks {
    int32_t (*agent_identities)(void *user, char *out_buf, int32_t out_cap);
    int32_t (*agent_sign)(void *user, const char *key_id,
                          const uint8_t *data, int32_t data_len,
                          uint8_t *out_buf, int32_t out_cap);
} CbRusshAgentCallbacks;

/*
 * 連線並開 PTY shell channel，阻塞到認證與 channel 建立完成。
 * 成功回傳 handle（>0）；失敗回傳 -1，錯誤訊息寫入 err_buf（NUL 結尾）。
 * callbacks 結構與 user 指標在連線存活期間必須有效（callback 會在
 * 背景 thread 被呼叫，直到 cb_russh_close 後 on_closed 為止）。
 *
 * 批二 connect options：
 * - crypto_preset：""（不用）或 "DEFAULT"/"FUTURE"/"FIPS"/"LEGACY"
 *   （cbssh preset 名稱對 russh Preferred 清單的對照表；FIPS 只是
 *   演算法清單符合，非 FIPS 認證模組）。
 * - *_order：使用者指定演算法順序，逗號分隔 SSH 名稱；"" = 該類
 *   不指定（用 preset 或預設），非空整類取代 preset 該類。
 *   未知/未編入的演算法名連線失敗並在 err_buf 明確回報。
 *   compression_order 非空時壓過 compression 布林。
 * - rekey_after_ms / rekey_after_bytes：-1 = russh 預設
 *   （3600s / 1GiB），0 = 停用該門檻（近似，russh 無真停用），
 *   正值 = 門檻（bytes 上限 1GiB，超過 clamp）。
 * - ip_version：0 = AUTO，1 = IPv4 only，2 = IPv6 only；
 *   解析後依位址族篩選，篩完無位址明確失敗，不默默改族。
 *   jump 時只套第一跳。
 *
 * 批三 jump_hosts：每跳 "host\tport\tusername"、跳間 '\n' 分隔，
 * "" = 無 jump。逐跳 connect_stream（後續跳走前一跳 direct-tcpip
 * channel）+ 獨立認證/host key 驗證（回呼以該跳 hostname 區分），
 * 失敗錯誤歸因第幾跳（jump hop k/N）。上限 32 跳。
 *
 * 批四認證補完：
 * - host_key_order 可含 *-cert-v01@openssh.com 名稱（HOSTKEY_
 *   CERTIFICATE）；cert 名稱廣告在 plain 名稱之前，只給 cert 名稱
 *   時 plain 清單用 cert 的 base 演算法（cert 優先、plain fallback，
 *   非 cert-only 強制）。host_key_certificates != 0 時把 plain 清單
 *   整份衍生 cert 變體廣告。兩者皆無不廣告 cert（預設，對齊 cbssh）。
 *   協商到 cert 時 verify_host_key 的 algorithm 為 cert 名稱、
 *   openssh_key 為完整 certificate、fingerprint 為 cert blob 的
 *   SHA256、is_certificate=1；CA 信任/validity/principal 由 app
 *   在 callback 判斷（ffi 不代驗）。
 * - external_agent != 0 時以外部 ssh-agent 認證（app 金鑰後、
 *   password 前，含 cert identity）：unix 走 external_agent_socket
 *   UDS（"" = SSH_AUTH_SOCK），Windows 走 named pipe（"" = Pageant）。
 *   Android/iOS 無外部 agent，Kotlin 層明確擋下不進到這裡。
 *
 * 批六 proxy 連出：
 * - proxy_kind：0 = 無，1 = SOCKS5（TCP CONNECT，no-auth 或
 *   username/password），2 = HTTP CONNECT（可選 Basic
 *   Proxy-Authorization）。只套第一跳連線（有 jump 時連第一台
 *   jump host）；目標 hostname 交 proxy 解析、不在本機解析，
 *   ip_version 只篩 proxy 本身位址族。proxy_username "" = 不送
 *   認證。握手失敗/被拒回 -1 + err_buf，不假裝直連。
 */
int64_t cb_russh_connect(const char *host, int32_t port, const char *username,
                         const char *term, int32_t columns, int32_t rows,
                         int32_t width_px, int32_t height_px,
                         int64_t keepalive_ms, int32_t compression,
                         const char *crypto_preset,
                         const char *kex_order, const char *host_key_order,
                         const char *cipher_order, const char *mac_order,
                         const char *compression_order,
                         int64_t rekey_after_ms, int64_t rekey_after_bytes,
                         int32_t ip_version, const char *jump_hosts,
                         int32_t host_key_certificates,
                         int32_t external_agent,
                         const char *external_agent_socket,
                         int32_t proxy_kind, const char *proxy_host,
                         int32_t proxy_port, const char *proxy_username,
                         const char *proxy_password,
                         const CbRusshCallbacks *callbacks, void *user,
                         char *err_buf, int32_t err_cap);

void cb_russh_write(int64_t handle, const uint8_t *data, int32_t len);
void cb_russh_resize(int64_t handle, int32_t columns, int32_t rows,
                     int32_t width_px, int32_t height_px);
void cb_russh_close(int64_t handle);

/*
 * Channel 模型（批一地基）：在已連線 session 上開額外 session channel，
 * PTY/shell/exec/subsystem/env/signal 請求。request 類函數阻塞到
 * server 回 success/failure：成功回 0，被拒/逾時/ channel 不存在回 -1
 * 並把原因寫入 err_buf（不假裝成功）。signal 協定上無 reply，只保證
 * 請求已送出。write/resize/eof/close 非阻塞、依呼叫順序排隊送出。
 * on_closed 每 channel 只觸發一次（含 close 後 server 不回應時的
 * grace abort）；user 指標須有效到 on_closed 為止。
 */
typedef struct CbRusshChannelCallbacks {
    void (*on_data)(void *user, const uint8_t *data, int32_t len, int32_t is_stderr);
    void (*on_exit)(void *user, int32_t status, const char *signal,
                    int32_t core_dumped, const char *message);
    void (*on_closed)(void *user, const char *error);
} CbRusshChannelCallbacks;

/* 開 channel，阻塞到 server 接受/拒絕。成功回 channel id（>0），失敗回 -1。 */
int64_t cb_russh_open_channel(int64_t handle,
                              const CbRusshChannelCallbacks *callbacks,
                              void *user, char *err_buf, int32_t err_cap);

int32_t cb_russh_channel_request_pty(int64_t channel_id, const char *term,
                                     int32_t columns, int32_t rows,
                                     int32_t width_px, int32_t height_px,
                                     char *err_buf, int32_t err_cap);
int32_t cb_russh_channel_request_shell(int64_t channel_id,
                                       char *err_buf, int32_t err_cap);
int32_t cb_russh_channel_exec(int64_t channel_id, const char *command,
                              char *err_buf, int32_t err_cap);
int32_t cb_russh_channel_request_subsystem(int64_t channel_id, const char *name,
                                           char *err_buf, int32_t err_cap);
int32_t cb_russh_channel_set_env(int64_t channel_id, const char *name,
                                 const char *value,
                                 char *err_buf, int32_t err_cap);
/* signal_name 如 "TERM"/"SIGTERM"/"INT"；未知名稱以 custom signal 送出。 */
int32_t cb_russh_channel_signal(int64_t channel_id, const char *signal_name,
                                char *err_buf, int32_t err_cap);

void cb_russh_channel_write(int64_t channel_id, const uint8_t *data, int32_t len);
void cb_russh_channel_resize(int64_t channel_id, int32_t columns, int32_t rows,
                             int32_t width_px, int32_t height_px);
void cb_russh_channel_eof(int64_t channel_id);
void cb_russh_channel_close(int64_t channel_id);

/*
 * Forwarding（批三）：local（本機 listener -> direct-tcpip）、remote
 * （tcpip-forward，server 開埠回連 forwarded-tcpip -> 本機 dest）、
 * dynamic SOCKS5（ffi 自寫 server，TCP CONNECT only、no-auth only，
 * UDP ASSOCIATE/BIND 明確拒絕 REP=7；domain 交 SSH server 解析）。
 * 阻塞到 bind / server reply；成功回 forward id（>0）並把實際綁定
 * port 寫入 *out_bound_port（請求 0 時由系統/伺服器分配），失敗回
 * -1 + err_buf。cb_russh_forward_close 停止新連線（listener 關閉 /
 * route 移除 + cancel-tcpip-forward），進行中 relay 自行結束。
 * bind_address 空字串：local/dynamic 為 127.0.0.1（不默默全介面），
 * remote 原樣交 server 決定。
 */
int64_t cb_russh_forward_local(int64_t handle, const char *bind_address,
                               int32_t bind_port, const char *dest_host,
                               int32_t dest_port, int32_t *out_bound_port,
                               char *err_buf, int32_t err_cap);
int64_t cb_russh_forward_remote(int64_t handle, const char *bind_address,
                                int32_t bind_port, const char *dest_host,
                                int32_t dest_port, int32_t *out_bound_port,
                                char *err_buf, int32_t err_cap);
int64_t cb_russh_forward_dynamic(int64_t handle, const char *bind_address,
                                 int32_t bind_port, int32_t *out_bound_port,
                                 char *err_buf, int32_t err_cap);
void cb_russh_forward_close(int64_t forward_id);

/*
 * Agent forwarding（批四）：裝 provider 後在主 shell channel 送
 * auth-agent-req@openssh.com，阻塞到 server 回覆；成功回 0，
 * 被拒/逾時回 -1 + err_buf（provider 槽同時清除）。server 之後開
 * auth-agent channel 時由 ffi relay identities/sign 給 provider。
 * callbacks 表會被複製，user 指標須有效到 session close 為止。
 * 重複呼叫取代 provider。
 */
int32_t cb_russh_request_agent_forwarding(int64_t handle,
                                          const CbRusshAgentCallbacks *callbacks,
                                          void *user,
                                          char *err_buf, int32_t err_cap);

/*
 * X11 forwarding（批六）：主 channel 送 x11-req
 * （MIT-MAGIC-COOKIE-1 + ffi 產生的 fake cookie），阻塞到 server
 * 回覆；成功回 0，被拒/逾時回 -1 + err_buf（target 槽同時清除）。
 * display "" = 環境 DISPLAY（":0"/"host:0.0"/"unix/:0"），本機
 * display 先試 /tmp/.X11-unix/X<n> 再 TCP 6000+<n>。auth_cookie
 * 為本機 X server 真 cookie（32 hex），給了才在 X11 setup 封包
 * 把 fake 換成真；"" = 原樣 relay。Kotlin 層限定 Desktop，
 * Android/iOS 不進到這裡（capability 明確標示）。
 */
int32_t cb_russh_request_x11(int64_t handle, int32_t single_connection,
                             const char *display, const char *auth_cookie,
                             char *err_buf, int32_t err_cap);

/*
 * Unix socket forwarding（批六）：local 在 local_path listen、
 * relay 到 direct-streamlocal@openssh.com 的 remote_path；remote
 * 以 streamlocal-forward@openssh.com 請 server 在 remote_path
 * listen、forwarded-streamlocal relay 到本機 local_path。成功回
 * forward id（>0），失敗回 -1 + err_buf；close 走
 * cb_russh_forward_close（local 另移除自己建立的 socket 檔，
 * remote 送 cancel-streamlocal-forward）。路徑須為檔案系統路徑
 * （abstract socket 不支援、長度 < 104）；Windows 無 UDS relay，
 * 回 -1 明確報錯。
 */
int64_t cb_russh_forward_unix_local(int64_t handle, const char *local_path,
                                    const char *remote_path,
                                    char *err_buf, int32_t err_cap);
int64_t cb_russh_forward_unix_remote(int64_t handle, const char *remote_path,
                                     const char *local_path,
                                     char *err_buf, int32_t err_cap);

/*
 * SFTP（批五）：三入口 + binary codec（Kotlin RusshSftpCodec，
 * 18 op 編碼在 payload 內）。open_sftp 開 sftp subsystem channel
 * 並完成 SFTP INIT 協商，成功回 sftp id（>0）且 *out_version 為
 * 協商 protocol version，失敗回 -1 + err_buf。sftp_request 阻塞
 * 到 server 回覆：成功回 0，*out/*out_len 為 Rust 配置的 response
 * payload（呼叫端用 cb_russh_sftp_free_buffer 釋放，長度須原樣
 * 傳回）；失敗回 -1，err_buf 前綴 "SFTP_STATUS\t<code>\t<msg>" /
 * "SFTP_PROTOCOL\t<msg>" / "SFTP_IO\t<msg>" 供 Kotlin 分類成
 * SftpResult。sftp_close 關 session 與 channel，重複呼叫無害。
 */
int64_t cb_russh_open_sftp(int64_t handle, int32_t *out_version,
                           char *err_buf, int32_t err_cap);
int32_t cb_russh_sftp_request(int64_t sftp_id, const uint8_t *request,
                              int32_t request_len, uint8_t **out,
                              int32_t *out_len, char *err_buf,
                              int32_t err_cap);
void cb_russh_sftp_free_buffer(uint8_t *ptr, int32_t len);
void cb_russh_sftp_close(int64_t sftp_id);

#ifdef __cplusplus
}
#endif

#endif /* CB_RUSSH_H */
