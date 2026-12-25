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
 *   多筆以 '\n' 分隔（與 JNI 版相同）。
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
} CbRusshCallbacks;

/*
 * 連線並開 PTY shell channel，阻塞到認證與 channel 建立完成。
 * 成功回傳 handle（>0）；失敗回傳 -1，錯誤訊息寫入 err_buf（NUL 結尾）。
 * callbacks 結構與 user 指標在連線存活期間必須有效（callback 會在
 * 背景 thread 被呼叫，直到 cb_russh_close 後 on_closed 為止）。
 */
int64_t cb_russh_connect(const char *host, int32_t port, const char *username,
                         const char *term, int32_t columns, int32_t rows,
                         int32_t width_px, int32_t height_px,
                         int64_t keepalive_ms, int32_t compression,
                         const CbRusshCallbacks *callbacks, void *user,
                         char *err_buf, int32_t err_cap);

void cb_russh_write(int64_t handle, const uint8_t *data, int32_t len);
void cb_russh_resize(int64_t handle, int32_t columns, int32_t rows,
                     int32_t width_px, int32_t height_px);
void cb_russh_close(int64_t handle);

#ifdef __cplusplus
}
#endif

#endif /* CB_RUSSH_H */
