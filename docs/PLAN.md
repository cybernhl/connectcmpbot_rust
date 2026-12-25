# connectcmpbot_rust 主計畫

最後更新：2026-12-25
開發歷程（發源發想、里程碑、未驗證項）見 [HISTORY.md](HISTORY.md)。
狀態：階段 0、1 完成；階段 2 真 termlib（Android，0.0.K）、SSH 可插拔介面 + russh JNI 引擎（0.0.N，JVM jar 三平台 native 五 target）、Cbssh 引擎（0.0.O，sshlib 0.6.15 純 JVM jar，Android/Desktop 共用，22 項 capability）與 Desktop 真終端機（0.0.R 純 Kotlin VT emulator 首版；0.0.S 路線調整改回 libvterm JNI 五 target + Canvas cell 網格渲染，純 Kotlin 版保留在 `kotlin-terminal` branch）完成；0.0.T/U Desktop 開箱真連線（預設 russh、prompt UI、known-hosts、bridge suspend 競態修復）；0.0.V iOS 批（iosArm64/iosSimulatorArm64、russh cinterop staticlib、libvterm staticlib、AppDemo iosApp 殼，證據見 HISTORY）；0.0.W/X 修 IME sentinel 游標（0.0.V 打字誤判刪除；W JitPack 環境失敗，現行 X）。0.0.B–J、0.0.M、0.0.P、0.0.V、0.0.W 燒版勿 depend。

## 1. 目標

把 ConnectBot 的 Compose terminal UI 做成 CMP/KMP 跨平台（Android / Desktop / iOS），
SSH 底層傳輸不使用 ConnectBot 內建的 cbssh（只吃單一平台），改接 russh（Rust）。

理由：網路上的 SSH library 都只有連線、沒有 UI；ConnectBot 已把 terminal UI 用
Compose 寫好並做過 UI 轉換，所以 UI 用它的，底層傳輸換 Rust，Desktop 與
Android（之後 iOS）才能共用同一套。

## 2. 來源與版本差異（重要）

| 來源 | 說明 |
|---|---|
| `cybernhl/connectbot` | 使用者 fork 的 ConnectBot（Android SSH client，Apache-2.0）。**已跟 upstream 同步**，與 ref 裡的舊版不同。 |
| `cybernhl/russh` | 使用者 fork 的 russh（Rust async SSH client/server library，Apache-2.0）。**已跟 upstream 同步**，與 ref 裡的舊版不同。 |
| `ref/connectbot_cmp_kmp_rust_ok_20260628` | 2026-06 的半成功版：Desktop 已連通、可以打字，焦點修法在裡面。**只當參考**，其 ConnectBot / russh 版本皆為舊版，搬程式碼時須對照已同步的 fork 重新核對 API，不可整包照抄。 |
| `ref/` 其他目錄 | 更早的嘗試（connectbot_Shadow、connectbot_cmp_kmp 多份複製），僅供對照，不進建置。 |
| `cybernhl/AppDemo` | app 宿主層（public，履歷作品集，一個 app demo 一個 branch）。`connectbot` branch 為本專案 app 殼，depend 本 repo 經 JitPack 發布的 library；`trilivechat` branch 是最完整範本（androidApp / desktopApp / iosApp / webApp + `.github/workflows/build-app.yml`）。 |

歷史脈絡：ConnectBot 做過兩三次，第一次用 Shadow 做法有成功，後來改 CMP/KMP；
Desktop 版焦點問題有修、堪用（已連通可打字），但細節未仔細測過。

## 3. 命名定案

- `shared` 直接就是 **shared UI**，不改名、不再拆。package `org.connectbot.*`、
  Android namespace `org.connectbot` 不動。
- 新建 **shared-communication** 放通訊層，package `idv.neo.communication`
  （通訊層是使用者自己想出來的設計，用他的名字 idv；AppDemo 其他 branch
  亦用 `idv.neo.*`）。
- Android applicationId 沿用原版 ConnectBot：`org.connectbot`（debug 加 `.debug` 後綴）。
  注意：與手機上原版 ConnectBot 同 ID 會互相覆蓋，debug 後綴就是為此區分。
  （ref 的 rust_ok 版 androidApp 用 `org.connectbot.app`，本次不用。）
- Desktop：packageName `org.connectbot`、mainClass `org.connectbot.MainKt`（照 ref）。
- iOS bundle id `org.connectbot.app`（0.0.V 定案；ref 用 `org.connectbot.Connectbot_cmp_kmp`）。

## 4. 模組切法

```
connectcmpbot_rust/
├── shared/                  # shared UI（CMP）：畫面、ViewModel、data、service
│                            #   依賴 :shared-communication，不直接碰 SSH 實作
├── shared-communication/    # 通訊層（idv.neo.communication）：byte-stream transport 介面
│                            #   階段 1 先放介面 + FakeTransport
│                            #   階段 2 接 russh（JVM/Android 走 JNI，iOS 走 cinterop + C ABI）
├── docs/                    # 本計畫 + docs/ref/ 舊文件對照
└── ref/                     # 先前嘗試，唯讀參考，不進建置
```

通訊介面形狀（byte-stream，不做 ANSI 解析、不做字串轉換）：
連線（config：hostname / port / username / 認證 / 終端機尺寸）、
輸入（write ByteArray）、輸出（incoming SharedFlow<ByteArray>）、
resize、斷線、狀態流（Disconnected / Connecting / Connected / Closed / Error）。
形狀參考 shared 原有 `transport/AbsTransport.kt`、`Transport.kt`，
但介面本身不依賴 ConnectBot 的 Host entity 與 TerminalBridge，避免通訊層反向依賴 UI 層。

SSH 實作可插拔（2026-12-19 使用者補充方向）：`CommunicationTransport`
byte-stream 介面是換實作的接縫，實作可插拔——FakeTransport（現行）、
Russh（Rust，已接，0.0.L）、Cbssh（ConnectBot sshlib，已接，0.0.O，Android/Desktop 可選）——
讓 Android 上可換 SSH 實作，library 因此多一個用途（同一 UI/通訊介面、
底層 SSH 可替換）。注意 byte-stream 之外 SSH 專屬能力需要在介面層預留：
認證（password / publickey / keyboard-interactive）、host key 驗證、
port forwarding、channel（session / exec / subsystem）等，下一批接 russh
時一併設計介面形狀，不要只用 byte-stream 硬湊。

termlib（terminal emulator 與 Compose Terminal 元件）：已同步的 connectbot
fork 內沒有 termlib 原始碼，它以 Maven 依賴 `org.connectbot:termlib:0.4.0`
（Apache-2.0、libvterm native）引入，且該 artifact 只有 Android 版、無 KMP
variant。階段 2 第一批因此在 shared 內以 expect/actual 切分
（`org.connectbot.terminal.ui` common 抽象）：Android actual 接真 termlib。
JVM/Desktop actual 0.0.P–0.0.R 為純 Kotlin VT emulator，2026-12-25
使用者定路線調整：純 Kotlin 版抽到 `kotlin-terminal` branch 保留
（自 0.0.R 的 4dba931 開出），主線 0.0.S 改回 russh + termlib
（libvterm JNI）路線——Desktop 與 Android 共用同一 libvterm 行為。
實作：ref KMP termlib 移植的 Terminal.cpp JNI wrapper +
vendored libvterm（`shared/src/jvmMain/cpp`，含本地擴充
nativeGetCell/nativeGetModes 與 vterm_state_get_modes）+
Canvas cell 網格渲染（`Terminal.jvm.kt`，snapshot 逐格拉取）+
隱藏 BasicTextField 承接 IME 組字。五 target（linux/windows/macos
× x86_64/aarch64，windows 只有 x86_64）進 shared JVM jar
`/native/<os>-<arch>/`：linux/macos 以 zig cc/c++ cross、windows
以 mingw/llvm-mingw（export 保證，比照 russh-ffi 分工）。
取捨：selection/hyperlink 點擊、inline image 未接，OSC 52 不回讀
剪貼簿，dim（SGR 2）libvterm 無對應 attr。
iOS actual（0.0.V）：emulator/渲染抽到 `libvtermMain` source set
（Desktop + iOS 共用，Android 不進），平台差異只在 LibvtermNative
actual——JVM 經 JNI、iOS 經 cinterop 接 libvterm staticlib C ABI
（`shared/src/iosMain/cpp/cb_term.*`，邏輯對齊 Terminal.cpp，
vendored libvterm 同一份原始碼；不用純 Kotlin emulator）。

## 5. 分階段規劃與驗收標準

### 階段 0：文件校正（本文件）
- ref 的規劃文件抄到 `docs/ref/` 原樣保留，主計畫重寫校正。
- 驗收：本文件存在且標明哪些舊資訊已過時（見第 7 節）。

### 階段 1：shared UI 切開通訊依賴、Android 先跑
- 新建 `shared-communication`（介面 + FakeTransport）。
- `shared` 改依賴 `:shared-communication`，拿掉不存在的
  `:termlib` / `:russh-ffi` / `:cbssh_sshlib` 依賴；直接引用 termlib 型別處以 stub 隔離。
- `settings.gradle.kts` 只 include `:shared` 與 `:shared-communication`。
- GitHub Actions 編譯驗證兩個模組的 JVM 與 Android 目標，真綠才算過。
- 之後（下一批）：假 app 嫁接 AppDemo `connectbot` branch 的 Android 層，Android 先跑起來，
  用 FakeTransport 驗證 UI 流程（HostList → Console → echo 輸入）。
- 驗收：Actions 全綠；假 app 在 Android 能開、能進 Console、打字有 echo。

### 階段 2：Desktop / iOS + russh
- Desktop：參考 ref 的焦點修法，細測輸入（特殊鍵、中文輸入、焦點切換）。
- iOS（0.0.V 完成）：shared + shared-communication 開
  iosArm64/iosSimulatorArm64（macOS host 才開，見下發布說明），
  expect/actual 補齊（SshPlatform.IOS、createSshTransport、
  createTerminalEmulator/Terminal、getDatabaseBuilder、
  ConnectBotTheme、IME sentinel 退格/雙擊貼上），Compose UI 接
  AppDemo iosApp 殼（bundle id `org.connectbot.app`）。
  CI 注意：Compose 1.11 ui-uikit 需 Xcode 26 iOS SDK
  （UIViewLayoutRegion/UIUtilities，Xcode 16.4 連結失敗實證）；
  iOS job 用 macos-26 並選 runner 上最新 Xcode（macos-15 排隊多次被容量取消）。
  參考 fork（2026-12-25 使用者 sync）：termlib 最新 release 0.4.0
  （Android library、無 KMP/iOS，與現用相同）、cbssh 最新
  release 0.6.15（與現用相同、純 JVM）、russh 已到 v0.67.1，
  本批升 rev（Config 改 non-exhaustive 已適配）。
- russh 整合進 `shared-communication`：JVM/Android 經 JNI；iOS 經
  Kotlin/Native cinterop 接 Rust staticlib C ABI（`cb_russh_*`，
  russh-ffi 兩入口共用同一 connect/auth 邏輯與 callback trait，
  prompt 流程 hostkey/password/keyboard-interactive 一致）。
  RusshTransport 移 commonMain，平台差異只在 RusshNativeBridge
  actual。cbssh 為純 JVM jar，iOS 明確不支援：capabilities 空
  集合、呼叫拋 UnsupportedSshFeature（engine=CBSSH、platform=IOS）。
- 以真 termlib 換掉階段 1 的 stub（第一批：Android 接
  `org.connectbot:termlib:0.4.0` 真實作，Desktop 暫純文字 fallback，
  KMP 移植為後續批次）。
- 驗收：三平台皆能以 russh 連真 SSH server、打字、resize、斷線重連。

### 階段 3：獨立編譯 / 發布（發布設定已於階段 1 先行）
- `shared` 與 `shared-communication` 各自能獨立用 JitPack 發布或 GitHub Actions 編譯驗證。
  發布設定（maven-publish + 根層 `jitpack.yml`）已在階段 1 先加上，
  版號字母遞增 `0.0.A` 起步，正式版號由專案主人自己改；
  座標 `com.github.cybernhl.connectcmpbot_rust:shared:<tag>` 與
  `com.github.cybernhl.connectcmpbot_rust:shared-communication:<tag>`。
  JitPack 實際建置需打 tag 才觸發，tag 由專案主人決定時機，不擅自打。
- app 層維持 AppDemo 薄殼，Actions 把 app 編出來。
- iOS 發布替代路線（0.0.V）：JitPack 為 Linux 建置，Kotlin/Native
  iOS target 只能在 macOS host 建置，故 JitPack 產物不含 iOS
  variant（不假裝有）。iOS klib 由本 repo macOS CI job
  publishToMavenLocal 產出並上傳 artifact 驗證；AppDemo iosApp
  以 sibling checkout 本 repo（tag 對齊）原始碼建 Shared
  framework。Android/Desktop 仍走 JitPack 座標。
- 驗收：兩個 library 各自 tag 後 JitPack 建置成功，AppDemo 改吃發布版仍能編。

## 5.1 最終形態（2026-12-19 定案）

- **app 從 AppDemo 的 `connectbot` branch 由其 GitHub Actions 產生**；
  AppDemo 那邊只有 demo / 宿主殼，實際 UI 全在 connectcmpbot_rust。
- **connectcmpbot_rust 經 JitPack 發布成 library**，讓其他 app / library
  直接 depend 使用。AppDemo 已 depend JitPack 產生的 library
  （`0.0.A`，2026-12-19 建置與 CI 驗證通過），
  **不是** submodule 原始碼嫁接；原 submodule（`app/`）已移除。

## 6. 已知問題

- **Desktop 焦點**：Compose Desktop 的焦點行為與 Android 不同，ref 版有修法、堪用
  （已連通可打字），但未仔細測；階段 2 須細測特殊鍵 / IME / 焦點切換。
- **舊 docs 進度不可信**：`docs/ref/` 內 README 寫 45%、`migration_status.json` 寫 65%，
  日期寫 2024，互相矛盾。舊文件只當架構參考，進度一律以本文件與實際建置結果為準。
- **版本落差**：ref 內的 ConnectBot / russh 是舊版，兩個 fork 已同步 upstream；
  搬任何程式碼前先對照新版 API。
- **commonMain 內的 java.io / slf4j**：舊 transport 程式碼在 commonMain 用了
  `java.io.IOException` 與 slf4j，JVM/Android 能編、iOS 不能；階段 1 切分時一併移除，
  通訊介面保持純 common。
- **Room KSP 設定**：shared 原本用單一 `ksp(...)` 掛 Room compiler，KMP 需 per-target
  （kspCommonMainMetadata / kspAndroid / kspJvm），階段 1 一併修正。

## 7. 舊文件（docs/ref/）哪些已過時

| 文件 | 狀態 |
|---|---|
| `migration_master_plan.md` | 階段切法（由內而外）仍可參考；完成狀態與日期（2024）過時，以本文件第 5 節為準。 |
| `migration_status.json` | 進度百分比不可信（與 README 矛盾），僅留對照。 |
| `russh_kmp_integration_plan.md` | 三層架構（russh → russh-ffi → termlib）與 byte-stream 方向仍成立；「多數 Done」是舊版狀態，russh 已同步 upstream，階段 2 須重核。 |
| `connectbot_architecture_and_library_plan.md` | 模組化構想可參考；其 `ssh-console-core` 切法已被本文件的 shared / shared-communication 切法取代。 |
| `termlib_analysis.md`、`termlib_jni_jvm_porting.md` | termlib 分析可參考；移植對象改為已同步的 connectbot fork，細節須重核。 |
| `integration_notes.md`、`shadow_refactor_log.md` | Shadow 時期紀錄，歷史對照用，不再適用於現行建置。 |
| `connectbot_flow_analysis.md`、`ssh_manager_headless_design.md`、`kaitai_kmp_modernization.md` | 分析類文件，僅供參考，未納入現行規劃。 |

## 8. 工作規矩

- 一步一 commit、message 寫清楚；CI 綠要是真綠，不用 continue-on-error 遮失敗。
- 不污染 `ref/`，不直接改 fork 的 upstream 程式碼來湊編譯；需要改的在新模組裡做。
- stub 必須標 TODO 與所屬階段，不留無聲的假實作。
