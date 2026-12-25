/*
 * cb_term: libvterm C ABI wrapper for iOS cinterop.
 *
 * Logic mirrors jvmMain/cpp/Terminal.cpp (the JNI wrapper used on
 * Desktop) so iOS and Desktop share the same VT behavior: screen
 * callbacks, scrollback push/pop, OSC accumulation (incl. OSC 52
 * selection forwarded as an OSC callback, query never reads the
 * clipboard), color resolution, single-cell snapshot, modes bitmask.
 * The vendored libvterm sources are shared with Desktop
 * (jvmMain/cpp/libvterm, MIT).
 */
#include "cb_term.h"

#include <vterm.h>

#include <algorithm>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

namespace {

class CbTerm {
public:
    CbTerm(const CbTermCallbacks &callbacks, void *user, int rows, int cols)
        : mCallbacks(callbacks), mUser(user), mRows(rows), mCols(cols) {
        mVt = vterm_new(mRows, mCols);
        if (!mVt) {
            return;
        }
        vterm_set_utf8(mVt, 1);
        vterm_output_set_callback(mVt, termOutput, this);

        mVts = vterm_obtain_screen(mVt);
        vterm_screen_enable_altscreen(mVts, 1);

        // Callbacks run while mLock may be held by the entrypoint that
        // triggered libvterm; implementations must not re-enter cb_term_*.
        mScreenCallbacks = {
            .damage = termDamage,
            .moverect = termMoverect,
            .movecursor = termMovecursor,
            .settermprop = termSettermprop,
            .bell = termBell,
            .resize = nullptr,
            .sb_pushline = termSbPushline,
            .sb_popline = termSbPopline,
            .sb_clear = termSbClear,
        };
        vterm_screen_set_callbacks(mVts, &mScreenCallbacks, this);

        VTermState *state = vterm_obtain_state(mVt);
        mStateFallbacks = {
            .control = nullptr,
            .csi = nullptr,
            .osc = termOscFallback,
            .dcs = nullptr,
            .apc = nullptr,
            .pm = nullptr,
            .sos = nullptr,
        };
        vterm_state_set_unrecognised_fallbacks(state, &mStateFallbacks, this);

        mSelectionCallbacks = {
            .set = termSelectionSet,
            .query = termSelectionQuery,
        };
        vterm_state_set_selection_callbacks(state, &mSelectionCallbacks, this,
                                            mSelectionBuffer, SELECTION_BUFFER_SIZE);

        vterm_screen_set_damage_merge(mVts, VTERM_DAMAGE_SCROLL);
        vterm_screen_reset(mVts, 1);
    }

    ~CbTerm() {
        std::scoped_lock lock(mLock);
        if (mVt) {
            vterm_free(mVt);
            mVt = nullptr;
        }
    }

    bool valid() const { return mVt != nullptr; }

    int writeInput(const uint8_t *data, size_t length) {
        std::scoped_lock lock(mLock);
        if (!mVt) {
            return 0;
        }
        size_t written = vterm_input_write(mVt, reinterpret_cast<const char *>(data), length);
        vterm_screen_flush_damage(mVts);
        return static_cast<int>(written);
    }

    int resize(int rows, int cols) {
        std::scoped_lock lock(mLock);
        mRows = rows;
        mCols = cols;
        if (mVt) {
            vterm_set_size(mVt, rows, cols);
            vterm_screen_flush_damage(mVts);
        }
        return 0;
    }

    int getCell(int row, int col, CbTermCell *out) {
        std::scoped_lock lock(mLock);
        if (!mVts || row < 0 || row >= mRows || col < 0 || col >= mCols || !out) {
            return 0;
        }
        VTermPos pos = {row, col};
        VTermScreenCell cell;
        vterm_screen_get_cell(mVts, pos, &cell);
        fillCell(cell, out);
        return out->width;
    }

    int getModes() {
        std::scoped_lock lock(mLock);
        if (!mVt) {
            return 0;
        }
        return vterm_state_get_modes(vterm_obtain_state(mVt));
    }

    int setPaletteColors(const uint32_t *colors, int count) {
        std::scoped_lock lock(mLock);
        if (!mVt) {
            return -1;
        }
        VTermState *state = vterm_obtain_state(mVt);
        if (!state) {
            return -1;
        }
        int colorCount = std::min(count, 16);
        for (int i = 0; i < colorCount; i++) {
            VTermColor vtColor;
            vterm_color_rgb(&vtColor,
                            (colors[i] >> 16) & 0xFF,
                            (colors[i] >> 8) & 0xFF,
                            colors[i] & 0xFF);
            vterm_state_set_palette_color(state, i, &vtColor);
        }
        return colorCount;
    }

    int setDefaultColors(uint32_t fgColor, uint32_t bgColor) {
        std::scoped_lock lock(mLock);
        if (!mVt) {
            return -1;
        }
        VTermScreen *screen = vterm_obtain_screen(mVt);
        if (!screen) {
            return -1;
        }
        VTermColor vtFg;
        vterm_color_rgb(&vtFg, (fgColor >> 16) & 0xFF, (fgColor >> 8) & 0xFF, fgColor & 0xFF);
        VTermColor vtBg;
        vterm_color_rgb(&vtBg, (bgColor >> 16) & 0xFF, (bgColor >> 8) & 0xFF, bgColor & 0xFF);
        vterm_screen_set_default_colors(screen, &vtFg, &vtBg);
        return 0;
    }

    int setBoldHighbright(int enabled) {
        std::scoped_lock lock(mLock);
        if (!mVt) {
            return -1;
        }
        VTermState *state = vterm_obtain_state(mVt);
        if (!state) {
            return -1;
        }
        vterm_state_set_bold_highbright(state, enabled);
        return 0;
    }

private:
    // ---- cell conversion (mirrors Terminal.cpp getCell / scrollback) ----

    void resolveColor(const VTermColor &color, uint8_t &r, uint8_t &g, uint8_t &b) {
        if (VTERM_COLOR_IS_INDEXED(&color)) {
            VTermColor resolved;
            VTermState *state = vterm_obtain_state(mVt);
            vterm_state_get_palette_color(state, color.indexed.idx, &resolved);
            r = resolved.rgb.red;
            g = resolved.rgb.green;
            b = resolved.rgb.blue;
        } else if (VTERM_COLOR_IS_RGB(&color)) {
            r = color.rgb.red;
            g = color.rgb.green;
            b = color.rgb.blue;
        } else if (VTERM_COLOR_IS_DEFAULT_FG(&color)) {
            VTermState *state = vterm_obtain_state(mVt);
            VTermColor fg, bg;
            vterm_state_get_default_colors(state, &fg, &bg);
            r = fg.rgb.red;
            g = fg.rgb.green;
            b = fg.rgb.blue;
        } else if (VTERM_COLOR_IS_DEFAULT_BG(&color)) {
            VTermState *state = vterm_obtain_state(mVt);
            VTermColor fg, bg;
            vterm_state_get_default_colors(state, &fg, &bg);
            r = bg.rgb.red;
            g = bg.rgb.green;
            b = bg.rgb.blue;
        } else {
            r = g = b = 128;
        }
    }

    void fillCell(const VTermScreenCell &cell, CbTermCell *out) {
        std::memset(out, 0, sizeof(*out));
        int charCount = 0;
        int width = cell.width;
        if (cell.chars[0] == static_cast<uint32_t>(-1)) {
            // Placeholder half of a wide character.
            width = 0;
        } else if (cell.chars[0] == 0) {
            out->chars[charCount++] = ' ';
            width = 1;
        } else {
            for (int i = 0; i < VTERM_MAX_CHARS_PER_CELL && cell.chars[i]; i++) {
                uint32_t codepoint = cell.chars[i];
                if (codepoint <= 0xFFFF) {
                    if (charCount < 64) {
                        out->chars[charCount++] = static_cast<uint16_t>(codepoint);
                    }
                } else {
                    codepoint -= 0x10000;
                    if (charCount < 63) {
                        out->chars[charCount++] = static_cast<uint16_t>(0xD800 + (codepoint >> 10));
                        out->chars[charCount++] = static_cast<uint16_t>(0xDC00 + (codepoint & 0x3FF));
                    }
                }
            }
        }
        uint8_t fgRed, fgGreen, fgBlue;
        uint8_t bgRed, bgGreen, bgBlue;
        resolveColor(cell.fg, fgRed, fgGreen, fgBlue);
        resolveColor(cell.bg, bgRed, bgGreen, bgBlue);
        out->fg_red = fgRed;
        out->fg_green = fgGreen;
        out->fg_blue = fgBlue;
        out->bg_red = bgRed;
        out->bg_green = bgGreen;
        out->bg_blue = bgBlue;
        out->bold = cell.attrs.bold;
        out->underline = cell.attrs.underline;
        out->italic = cell.attrs.italic;
        out->blink = cell.attrs.blink;
        out->reverse = cell.attrs.reverse;
        out->strike = cell.attrs.strike;
        out->conceal = cell.attrs.conceal;
        out->font = cell.attrs.font;
        out->dwl = cell.attrs.dwl;
        out->dhl = cell.attrs.dhl;
        out->width = width;
        out->char_count = charCount;
    }

    void cellFromCb(const CbTermCell &in, VTermScreenCell *cell) {
        std::memset(cell, 0, sizeof(*cell));
        // Decode UTF-16 units (with surrogate pairs) into codepoints.
        int outIndex = 0;
        int count = std::min<int>(in.char_count, 64);
        for (int i = 0; i < count && outIndex < VTERM_MAX_CHARS_PER_CELL; i++) {
            uint32_t unit = in.chars[i];
            if (unit >= 0xD800 && unit <= 0xDBFF && i + 1 < count) {
                uint32_t low = in.chars[i + 1];
                if (low >= 0xDC00 && low <= 0xDFFF) {
                    cell->chars[outIndex++] =
                        0x10000 + ((unit - 0xD800) << 10) + (low - 0xDC00);
                    i++;
                    continue;
                }
            }
            cell->chars[outIndex++] = unit;
        }
        if (outIndex == 0) {
            cell->chars[0] = ' ';
        }
        vterm_color_rgb(&cell->fg,
                        static_cast<uint8_t>(in.fg_red),
                        static_cast<uint8_t>(in.fg_green),
                        static_cast<uint8_t>(in.fg_blue));
        vterm_color_rgb(&cell->bg,
                        static_cast<uint8_t>(in.bg_red),
                        static_cast<uint8_t>(in.bg_green),
                        static_cast<uint8_t>(in.bg_blue));
        cell->attrs.bold = in.bold;
        cell->attrs.underline = in.underline;
        cell->attrs.italic = in.italic;
        cell->attrs.blink = in.blink;
        cell->attrs.reverse = in.reverse;
        cell->attrs.strike = in.strike;
        cell->attrs.conceal = in.conceal;
        cell->attrs.font = in.font;
        cell->attrs.dwl = in.dwl;
        cell->attrs.dhl = in.dhl;
        cell->width = in.width > 0 ? in.width : 1;
    }

    // ---- libvterm callbacks ----

    static int termDamage(VTermRect rect, void *user) {
        auto *term = static_cast<CbTerm *>(user);
        if (term->mCallbacks.damage) {
            term->mCallbacks.damage(term->mUser, rect.start_row, rect.end_row,
                                    rect.start_col, rect.end_col);
        }
        return 1;
    }

    static int termMoverect(VTermRect dest, VTermRect src, void *user) {
        auto *term = static_cast<CbTerm *>(user);
        if (!term->mCallbacks.moverect) {
            return 0;
        }
        return term->mCallbacks.moverect(
            term->mUser,
            dest.start_row, dest.end_row, dest.start_col, dest.end_col,
            src.start_row, src.end_row, src.start_col, src.end_col);
    }

    static int termMovecursor(VTermPos pos, VTermPos oldpos, int visible, void *user) {
        auto *term = static_cast<CbTerm *>(user);
        if (term->mCallbacks.move_cursor) {
            term->mCallbacks.move_cursor(term->mUser, pos.row, pos.col,
                                         oldpos.row, oldpos.col, visible);
        }
        return 1;
    }

    static int termSettermprop(VTermProp prop, VTermValue *val, void *user) {
        auto *term = static_cast<CbTerm *>(user);
        switch (vterm_get_prop_type(prop)) {
            case VTERM_VALUETYPE_BOOL:
                if (term->mCallbacks.set_term_prop_bool) {
                    term->mCallbacks.set_term_prop_bool(term->mUser, prop, val->boolean);
                }
                break;
            case VTERM_VALUETYPE_INT:
                if (term->mCallbacks.set_term_prop_int) {
                    term->mCallbacks.set_term_prop_int(term->mUser, prop, val->number);
                }
                break;
            case VTERM_VALUETYPE_STRING:
                if (term->mCallbacks.set_term_prop_string && val->string.str) {
                    std::string value(val->string.str, val->string.len);
                    term->mCallbacks.set_term_prop_string(term->mUser, prop, value.c_str());
                }
                break;
            case VTERM_VALUETYPE_COLOR: {
                if (term->mCallbacks.set_term_prop_color) {
                    uint8_t r, g, b;
                    term->resolveColor(val->color, r, g, b);
                    term->mCallbacks.set_term_prop_color(term->mUser, prop, r, g, b);
                }
                break;
            }
            case VTERM_N_VALUETYPES:
                break;
        }
        return 1;
    }

    static int termBell(void *user) {
        auto *term = static_cast<CbTerm *>(user);
        if (term->mCallbacks.bell) {
            term->mCallbacks.bell(term->mUser);
        }
        return 1;
    }

    static int termSbPushline(int cols, const VTermScreenCell *cells, void *user) {
        auto *term = static_cast<CbTerm *>(user);
        if (!term->mCallbacks.sb_pushline) {
            return 1;
        }
        // Soft wrap detection mirrors Terminal.cpp: row 1 continuation
        // means the pushed line ended with a soft wrap.
        bool softWrapped = false;
        VTermState *state = vterm_obtain_state(term->mVt);
        if (state && term->mRows > 1) {
            const VTermLineInfo *nextLineInfo = vterm_state_get_lineinfo(state, 1);
            if (nextLineInfo) {
                softWrapped = nextLineInfo->continuation != 0;
            }
        }
        std::vector<CbTermCell> out;
        out.reserve(cols);
        for (int i = 0; i < cols; i++) {
            CbTermCell cell;
            term->fillCell(cells[i], &cell);
            if (cell.width == 0) {
                continue;  // wide-char placeholder, like the JNI wrapper
            }
            if (cell.char_count == 0) {
                cell.chars[0] = ' ';
                cell.char_count = 1;
            }
            out.push_back(cell);
            if (cells[i].width == 2) {
                i++;  // skip placeholder
            }
        }
        term->mCallbacks.sb_pushline(term->mUser, static_cast<int>(out.size()),
                                     out.data(), static_cast<int>(out.size()),
                                     softWrapped ? 1 : 0);
        return 1;
    }

    static int termSbPopline(int cols, VTermScreenCell *cells, void *user) {
        auto *term = static_cast<CbTerm *>(user);
        if (!term->mCallbacks.sb_popline) {
            return 0;
        }
        std::vector<CbTermCell> in(cols);
        std::memset(in.data(), 0, sizeof(CbTermCell) * cols);
        int result = term->mCallbacks.sb_popline(term->mUser, cols, in.data());
        if (result == 0) {
            return 0;
        }
        for (int i = 0; i < cols; i++) {
            term->cellFromCb(in[i], &cells[i]);
        }
        return 1;
    }

    static int termSbClear(void *user) {
        auto *term = static_cast<CbTerm *>(user);
        if (term->mCallbacks.sb_clear) {
            term->mCallbacks.sb_clear(term->mUser);
        }
        return 1;
    }

    static void termOutput(const char *s, size_t len, void *user) {
        auto *term = static_cast<CbTerm *>(user);
        if (term->mCallbacks.keyboard_output) {
            term->mCallbacks.keyboard_output(
                term->mUser, reinterpret_cast<const uint8_t *>(s),
                static_cast<int>(len));
        }
    }

    static int termOscFallback(int command, VTermStringFragment frag, void *user) {
        auto *term = static_cast<CbTerm *>(user);
        if (frag.initial) {
            term->mOscData.clear();
            term->mOscCommand = command;
            if (command == 8) {
                VTermState *state = vterm_obtain_state(term->mVt);
                vterm_state_get_cursorpos(state, &term->mOscCursorPos);
            }
        }
        if (frag.len > 0) {
            term->mOscData.append(frag.str, frag.len);
        }
        if (frag.final) {
            int cursorRow, cursorCol;
            if (term->mOscCommand == 8) {
                cursorRow = term->mOscCursorPos.row;
                cursorCol = term->mOscCursorPos.col;
            } else {
                VTermState *state = vterm_obtain_state(term->mVt);
                VTermPos cursorPos;
                vterm_state_get_cursorpos(state, &cursorPos);
                cursorRow = cursorPos.row;
                cursorCol = cursorPos.col;
            }
            int result = 0;
            if (term->mCallbacks.osc) {
                result = term->mCallbacks.osc(term->mUser, term->mOscCommand,
                                              term->mOscData.c_str(),
                                              cursorRow, cursorCol);
            }
            term->mOscData.clear();
            term->mOscCommand = -1;
            return result;
        }
        return 1;
    }

    static int termSelectionSet(VTermSelectionMask, VTermStringFragment frag, void *user) {
        auto *term = static_cast<CbTerm *>(user);
        if (frag.initial) {
            term->mSelectionData.clear();
        }
        if (frag.len > 0) {
            term->mSelectionData.append(frag.str, frag.len);
        }
        if (frag.final && !term->mSelectionData.empty()) {
            std::string payload = "c;" + term->mSelectionData;
            if (term->mCallbacks.osc) {
                term->mCallbacks.osc(term->mUser, 52, payload.c_str(), 0, 0);
            }
            term->mSelectionData.clear();
        }
        return 1;
    }

    static int termSelectionQuery(VTermSelectionMask, void *) {
        // Clipboard read is not supported (security), like the JNI wrapper.
        return 0;
    }

    CbTermCallbacks mCallbacks;
    void *mUser;
    int mRows;
    int mCols;

    VTerm *mVt = nullptr;
    VTermScreen *mVts = nullptr;
    VTermScreenCallbacks mScreenCallbacks{};
    VTermStateFallbacks mStateFallbacks{};
    VTermSelectionCallbacks mSelectionCallbacks{};

    static constexpr size_t SELECTION_BUFFER_SIZE = 8192;
    char mSelectionBuffer[SELECTION_BUFFER_SIZE]{};
    std::string mSelectionData;

    std::string mOscData;
    int mOscCommand{-1};
    VTermPos mOscCursorPos{0, 0};

    mutable std::mutex mLock;
};

CbTerm *asTerm(void *term) { return static_cast<CbTerm *>(term); }

}  // namespace

extern "C" {

void *cb_term_create(const CbTermCallbacks *callbacks, void *user,
                     int32_t rows, int32_t cols) {
    if (!callbacks) {
        return nullptr;
    }
    auto *term = new CbTerm(*callbacks, user, rows > 0 ? rows : 24, cols > 0 ? cols : 80);
    if (!term->valid()) {
        delete term;
        return nullptr;
    }
    return term;
}

void cb_term_destroy(void *term) {
    delete asTerm(term);
}

int32_t cb_term_write_input(void *term, const uint8_t *data, int32_t len) {
    if (!term || !data || len <= 0) {
        return 0;
    }
    return asTerm(term)->writeInput(data, static_cast<size_t>(len));
}

int32_t cb_term_resize(void *term, int32_t rows, int32_t cols) {
    if (!term) {
        return -1;
    }
    return asTerm(term)->resize(rows, cols);
}

int32_t cb_term_get_cell(void *term, int32_t row, int32_t col, CbTermCell *out) {
    if (!term) {
        return 0;
    }
    return asTerm(term)->getCell(row, col, out);
}

int32_t cb_term_get_modes(void *term) {
    if (!term) {
        return 0;
    }
    return asTerm(term)->getModes();
}

int32_t cb_term_set_palette_colors(void *term, const uint32_t *colors, int32_t count) {
    if (!term || !colors) {
        return -1;
    }
    return asTerm(term)->setPaletteColors(colors, count);
}

int32_t cb_term_set_default_colors(void *term, uint32_t fg_color, uint32_t bg_color) {
    if (!term) {
        return -1;
    }
    return asTerm(term)->setDefaultColors(fg_color, bg_color);
}

int32_t cb_term_set_bold_highbright(void *term, int32_t enabled) {
    if (!term) {
        return -1;
    }
    return asTerm(term)->setBoldHighbright(enabled);
}

}  // extern "C"
