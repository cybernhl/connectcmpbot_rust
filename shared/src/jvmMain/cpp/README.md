# Desktop libvterm JNI native（cb_term）

0.0.S 路線調整：Desktop 終端機主線改回 termlib/libvterm JNI
（純 Kotlin VT emulator 保留在 `kotlin-terminal` branch）。
本目錄是 shared JVM jar 內五 target native 的原始碼：

- `Terminal.cpp` / `Terminal.h` / `mutf8.*`：JNI wrapper，來自 ref
  的 KMP termlib 移植
  （`ref/connectbot_cmp_kmp_rust_ok_20260628/termlib/termlib/src/androidMain/cpp`，
  Apache-2.0，Copyright 2025 Kenny Root；使用者舊 Windows MinGW
  版即此路線）。本地修改：
  - 新增 `getCell`（單格 snapshot）與 `getModes`
    （DECCKM/bracketed paste/alt screen bitmask）兩個 JNI 入口，
    共 14 個 JNIEXPORT。
  - CellRun 新增 `conceal` 欄位（SGR 8）。
  - Desktop 非 Android 的 LOGD 預設靜音（`-DCB_TERM_DEBUG` 開啟）。
- `libvterm/`：vendored libvterm（MIT，見 `libvterm/LICENSE`），
  只收 include + src（上游 `t/*.test` 未收）。本地修改：
  `vterm_state_get_modes()`（上游無公開 mode getter，UI 需要
  DECCKM/bracketed paste 狀態），標記於 vterm.h/state.c。
- `jni-md/<platform>/jni_md.h`：cross compile 用的最小平台 header。
  建置時把 JDK 的 `jni.h` 複製到 build 目錄與目標平台的
  `jni_md.h` 並排（jni.h 以引號 include 同目錄的 jni_md.h），
  Linux JDK 因此能 cross 出 Windows/macOS native 且 JNIEXPORT
  定義正確（Windows 需 `__declspec(dllexport)`）。

建置：`shared/build.gradle.kts` 的 `buildCbTermNativeJvm` task。
五 target 進 JVM jar `/native/<os>-<arch>/`：

| target | compiler |
|---|---|
| linux-x86_64 / linux-aarch64 | zig cc/c++ cross（host linux x86_64 非 cross 模式用 host cc/c++） |
| macos-x86_64 / macos-aarch64 | zig cc/c++ cross |
| windows-x86_64 | mingw-w64 / llvm-mingw g++（export 保證，比照 russh-ffi 分工；JitPack 無 sudo 用 llvm-mingw tarball） |

Android 不用這份：Android actual 接真 termlib 0.4.0 AAR
（底層同為 libvterm），本目錄只進 JVM variant。
