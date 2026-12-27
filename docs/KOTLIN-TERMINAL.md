# kotlin-terminal-all branch：全平台純 Kotlin emulator

狀態：0.A.F-kt（branch 專用版號，tag 同名，與 master 主線版號不混淆）。
0.A.E-kt 燒版勿 depend：CI run 163 全綠，但 JitPack 落 default
build image，russh native cross 全失敗（windows dlltool getrandom、
zig targets exit=1；主線 0.A.B/C/D 皆 latest image 成功），與終端機
改動無關，依慣例跳下一字母重發。
基底 master 3e18fdc（0.A.D）；舊 `kotlin-terminal` branch @4dba931
（0.0.R Desktop 純 Kotlin 版）原樣保留未動，本 branch 為新切
`kotlin-terminal-all`，emulator 原始碼自舊 branch 取出移入 commonMain。

## 做法

- `shared/src/commonMain/.../terminal/ui/VtTerminalEmulator.kt`：
  純 Kotlin VT/xterm emulator，三平台共用。去 JVM 專屬 API：
  `synchronized` → `TermLock` expect/actual（JVM/Android synchronized、
  iOS NSLock）、`Character.toChars` → 手寫 surrogate pair、
  `sortedSetOf` → 一般 Set。`VtTerminalEmulator/VtCell/VtSnapshot`
  為公開型別（各平台測試與宿主 app 讀 snapshot）。
- `KotlinTerminal.kt`（commonMain）：Canvas 渲染 + IME（隱藏
  BasicTextField sentinel）+ 控制鍵 escape + 滾輪/Page 捲 scrollback，
  自主線 libvtermMain 渲染層移入並換 backend。新增 selection：
  拖曳選取高亮、Ctrl+Shift+C / 長按複製、Ctrl+Shift+V /
  Shift+Insert / 雙擊 / 無選取長按貼上（bracketed paste 加標記），
  剪貼簿經 LocalClipboardManager 三平台共用。
- `Terminal.kt`：不再 expect/actual，`createTerminalEmulator` 與
  `Terminal` composable 直接在 commonMain 實作；平台檔只剩 TermLock。
- 斷開 libvterm/termlib：移除 libvtermMain source set、cb_term JNI
  native 建置、iOS cb_term cinterop、Android `org.connectbot:termlib`
  依賴。cpp/ 原始碼保留在 repo 不參與建置；切回 master 即主線路線。
  shared JVM jar 不再含 jni_cb_term 五 target native，AAR 不再帶
  termlib（russh native 不受影響）。
- AppDemo 不切 branch depend（預設不動 master 線）；驗證靠本 repo CI
  三平台 job + JitPack 0.A.F-kt 實下載。AppDemo 要試時把 shared
  座標換 0.A.F-kt 即可，API 形狀與主線相同（factory/Terminal 簽名不變）。

## 與 libvterm 版差異 / 缺項

- resize 不 reflow（保留左上；縮列且 cursor 會被切掉時上方行進
  scrollback），libvterm 會 reflow 並與 scrollback 交換行。
- 進 alt screen（1049）歸零 cursor 並存還原；libvterm 不自動歸零
  （主線測試需明示 home）。
- dim（SGR 2）有實作；libvterm 版 snapshot dim 恆 false。
- 雙擊貼上三平台皆啟用（主線只有 iOS）。
- 缺項：mouse reporting（模式有記錄不送出）、hyperlink 點擊、
  inline image（kitty/sixel）、grapheme shaping/bidi、cursor style、
  OSC 52 忽略（安全）、觸控滑動捲 scrollback（拖曳給 selection，
  捲動靠滾輪/Shift+Page 鍵）、寬字元為精簡 East Asian Width 表、
  emoji ZWJ 不合併。
- 未驗證：Android/iOS 真機 IME 手感與 selection 手勢、Desktop 真
  視窗繪製手感（CI 為 jvmTest + emulator/simulator，非真機）。

## 驗證（CI，push kotlin-terminal-all 觸發）

- build（ubuntu）：assemble + jvmTest（commonTest emulator 擴充測試
  KOTLIN-TERMINAL-COMMON-OK + Desktop 鍵盤/echo
  DESKTOP-KOTLIN-TERMINAL-OK）+ jar 含 Vt classes 且無 cb_term 驗證
  + publishToMavenLocal。
- smoke-cross（windows/macos-latest）：russh smoke + :shared:jvmTest
  純 Kotlin 終端機 marker。
- android-emulator（KVM）：instrumented 純 Kotlin emulator
  ANDROID-KOTLIN-TERMINAL-OK + russh/cbssh smoke。
- ios（macos-latest）：iosSimulatorArm64Test
  IOS-KOTLIN-TERMINAL-OK + iosArm64 編譯 + framework link + klib publish。
