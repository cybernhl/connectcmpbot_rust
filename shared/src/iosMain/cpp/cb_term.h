/*
 * cb_term C ABI：libvterm 給 Kotlin/Native cinterop（iOS）的入口。
 *
 * Desktop/JVM 走 JNI（jvmMain/cpp/Terminal.cpp），iOS 不能 JNI，改走
 * 本 C ABI + libvterm staticlib（vendored libvterm 原始碼與 Desktop
 * 共用同一份，見 jvmMain/cpp/libvterm）。邏輯對齊 Terminal.cpp：
 * screen callbacks、scrollback push/pop、OSC 累積（含 OSC 52 selection
 * 轉 OSC callback、query 不回讀剪貼簿）、顏色 resolve、getCell 單格
 * snapshot、modes bitmask。Kotlin 側對接 common 抽象
 * org.connectbot.terminal.ui（LibvtermNative / TerminalCallbacks）。
 *
 * 約定：
 * - callback 在 native 呼叫（write_input/resize）期間同步觸發，
 *   不得在 callback 內重入 cb_term_*（與 JNI 版相同）。
 * - CbTermCell.chars 為 UTF-16 units（char_count 個），與 JNI 版
 *   CellRun.chars 形狀一致；width=0 為寬字元續格（char_count=0）。
 * - sb_pushline 只給實際 cell（跳過寬字元續格，cell_count 個），
 *   與 JNI 版 pushScrollbackLine 相同。
 * - sb_popline 由 callback 填滿 cols 格並回傳 1；無 scrollback 回 0。
 * - 字串參數 UTF-8 NUL 結尾，只在 callback 期間有效。
 */
#ifndef CB_TERM_H
#define CB_TERM_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct CbTermCell {
    int32_t fg_red, fg_green, fg_blue;
    int32_t bg_red, bg_green, bg_blue;
    int32_t bold;
    int32_t underline;
    int32_t italic;
    int32_t blink;
    int32_t reverse;
    int32_t strike;
    int32_t conceal;
    int32_t font;
    int32_t dwl;
    int32_t dhl;
    int32_t width;
    int32_t char_count;
    uint16_t chars[64];
} CbTermCell;

typedef struct CbTermCallbacks {
    void (*damage)(void *user, int32_t start_row, int32_t end_row,
                   int32_t start_col, int32_t end_col);
    int32_t (*moverect)(void *user,
                        int32_t dest_start_row, int32_t dest_end_row,
                        int32_t dest_start_col, int32_t dest_end_col,
                        int32_t src_start_row, int32_t src_end_row,
                        int32_t src_start_col, int32_t src_end_col);
    void (*move_cursor)(void *user, int32_t row, int32_t col,
                        int32_t old_row, int32_t old_col, int32_t visible);
    void (*set_term_prop_bool)(void *user, int32_t prop, int32_t value);
    void (*set_term_prop_int)(void *user, int32_t prop, int32_t value);
    void (*set_term_prop_string)(void *user, int32_t prop, const char *value);
    void (*set_term_prop_color)(void *user, int32_t prop,
                                int32_t red, int32_t green, int32_t blue);
    void (*bell)(void *user);
    int32_t (*sb_pushline)(void *user, int32_t cols, const CbTermCell *cells,
                           int32_t cell_count, int32_t soft_wrapped);
    int32_t (*sb_popline)(void *user, int32_t cols, CbTermCell *cells);
    void (*sb_clear)(void *user);
    void (*keyboard_output)(void *user, const uint8_t *data, int32_t len);
    int32_t (*osc)(void *user, int32_t command, const char *payload,
                   int32_t cursor_row, int32_t cursor_col);
} CbTermCallbacks;

/* callbacks 結構內容會被複製；user 指標在 destroy 前必須有效。 */
void *cb_term_create(const CbTermCallbacks *callbacks, void *user,
                     int32_t rows, int32_t cols);
void cb_term_destroy(void *term);

int32_t cb_term_write_input(void *term, const uint8_t *data, int32_t len);
int32_t cb_term_resize(void *term, int32_t rows, int32_t cols);

/* 單格讀取填入 out，回傳 cell 寬度（2 寬字元 / 1 一般 / 0 續格）。 */
int32_t cb_term_get_cell(void *term, int32_t row, int32_t col, CbTermCell *out);

/* Mode bitmask：1 DECCKM、2 bracketed paste、4 alt screen、8 app keypad。 */
int32_t cb_term_get_modes(void *term);

int32_t cb_term_set_palette_colors(void *term, const uint32_t *colors, int32_t count);
int32_t cb_term_set_default_colors(void *term, uint32_t fg_color, uint32_t bg_color);
int32_t cb_term_set_bold_highbright(void *term, int32_t enabled);

#ifdef __cplusplus
}
#endif

#endif /* CB_TERM_H */
