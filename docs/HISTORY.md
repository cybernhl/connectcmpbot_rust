# connectcmpbot_rust 開發歷程

本檔記錄專案發源發想、架構定案與各批里程碑，作為開發 history。
發源討論只整理要點、不抄全文；與目前架構衝突之處只標註、不採用
（使用者原話：「如果有干擾目前的就不要用，只是當作 history」）。
目前計畫與狀態見 [PLAN.md](PLAN.md)。

## 1. 發源發想（ChatGPT 討論兩串）

### 1.1 Rust Terminal Integration（立項決策）

- 連結：https://chatgpt.com/share/6b27f804-fc10-83ec-9262-876c956f2a7f
  （頁面標示 6 月 23 日週二上午 1:17）
- 動機：ConnectBot 的 sshlib/protocol/cbssh 介面不完整、維護普通；
  真正要的不是整套 ConnectBot，而是 Android / Desktop / iOS 共用、
  類似 CLI 的 SSH 介面。保留 ConnectBot 的 Compose Terminal View，
  底層換 Rust，一次編譯多平台共用。
- 定案路線（保守版，最終採用）：保留 termlib 改 CMP 做
  Terminal Emulator + View，砍掉 sshlib/protocol，Rust 只做 SSH
  transport，兩者以 byte stream 接線。
- 排除：termlib + alacritty_terminal（兩套 emulator core 疊床架屋）；
  ssh2-rs（綁 libssh2）；自包 libssh。SSH 首選 russh（純 Rust、async、
  無 libssh2/OpenSSL 依賴、三平台可編）。
- 接線：鍵盤輸入經 termlib 產生 ByteArray → russh channel.data；
  遠端輸出經 russh ChannelMsg::Data → callback → terminal 寫入解析
  ANSI/VT100，不轉字串、不在 Rust 做 emulator；resize 走
  channel.window_change；流程 authenticate → request_pty
  （xterm-256color）→ request_shell。
- 修正誤解：同一份 Rust 原始碼需各平台分別編——Android .so（JNI）、
  Desktop .dll/.so/.dylib（JNI）、iOS .a/.xcframework（C ABI，
  iOS 不能用 JNI）。先做 MVP 只換 SSH 層，不同時動 emulator。

### 1.2 KMP Terminal Input 使用（輸入層探索）

- 連結：https://chatgpt.com/share/6b27f922-b800-83ec-bf10-67bf98594a1f
  （頁面標示 4 月 9 日週四下午 9:26，起點為 isseikz/kmp-terminal-input
  的使用問題，後續轉到 termlib 移植與三平台輸入）
- 方向：termlib 移植 CMP，commonMain 放 TerminalView /
  TerminalEmulator / ScreenBuffer / Renderer 與輸入事件模型，
  平台層只留 IME、clipboard、JNI/FFI 橋接。
- 輸入分工：文字輸入交平台 IME（不自己造 IME），控制鍵
  （Ctrl、Esc、方向鍵、F1–F12）由 terminal 自己攔截轉 escape
  sequence，Desktop 直接吃 KeyEvent，滑鼠/觸控（selection、
  scrollback、paste）走 Compose pointer input。
- 後段收斂：用 BasicTextField / TextFieldValue 承接 IME 與組字，
  terminal 只消費文字變更與特殊鍵事件，避免手刻 InputConnection。
- 移植成本主要來源：Android 專屬依賴（Context、ClipboardManager、
  InputConnection、KeyEvent）；Renderer/Buffer/ANSI 可進 commonMain。
- 讀取限制：此串早期數則回覆在 share 頁未渲染，結論由後續追問回推。

### 1.3 與目前架構對照

兩串與現況無衝突：現行架構即上述路線（termlib CMP + russh
byte stream），再擴充 SSH 可插拔介面，把 cbssh 也納入 capability
聯集，屬擴充而非推翻。輸入層（Desktop 焦點/IME）尚未實作，
做 Desktop termlib 批次時參照 1.2。

## 2. 架構定案

- `shared` = shared UI（CMP，package `org.connectbot.*`），
  `shared-communication` = 通訊層（package `idv.neo.communication`，
  使用者自己的設計）。
- app 宿主殼在 `cybernhl/AppDemo` 的 `connectbot` branch，
  depend 本 repo 經 JitPack 發布的 library，不放 UI 邏輯。
- SSH 可插拔：`SshTransport` byte-stream 核心 + `SshCapability`
  聯集（約 30 項，取 cbssh 與 russh 聯集）；缺功能以
  `UnsupportedSshFeature(feature, engine, platform)` 明確回報
  不支援，絕不假裝成功，UI 先用 capabilities 灰掉選項。
- 簽名一律經 `onSignatureRequest` 外包，引擎不持有私鑰。
- 版號字母遞增（0.0.A、0.0.B…），正式版號由使用者定；
  已推 tag 不覆寫，燒掉的版號勿 depend（見下）。

## 3. 里程碑

| 版號 | 內容 | 驗證 |
|---|---|---|
| 0.0.A | shared / shared-communication 拆分、FakeTransport echo、JitPack 首發；AppDemo 改 depend JitPack | library CI、JitPack、AppDemo CI 全綠 |
| 0.0.B–0.0.J | **燒版勿 depend**：API 37 SDK minor 版號目錄查找失敗，JitPack 建置 Error | — |
| 0.0.K | 真 termlib（Android，外部依賴 `org.connectbot:termlib:0.4.0`，common 抽象 + expect/actual）；工具鏈升 Kotlin 2.4.21 / AGP 9.1.0 / compileSdk 37.1 | 三邊 CI 綠，APK 含真終端機 |
| 0.0.L | SSH 可插拔介面（SshTransport / 30 項 capability / UnsupportedSshFeature / SshCallbacks）+ russh JNI 引擎（password、publickey 外部簽名、keyboard-interactive、PTY shell、resize） | CI smoke 真連線通過，JitPack 產物實下載驗證，AppDemo 升版 CI 綠 |
| 0.0.M | **燒版勿 depend**：JitPack 無 sudo/apt，native 建置失敗 | — |
| 0.0.N | JVM jar 三平台 native（windows dll、linux x86_64/aarch64 so、macos x86_64/aarch64 dylib 五 target）；CI artifact 上傳與 jar 內容/JNI symbol 驗證；cross 產物在真 Windows/macOS runner 跑 russh smoke | CI 綠、JitPack 產物實下載含五 native、AppDemo 升版 CI 綠 |
| 0.0.O | CbsshTransport（sshlib 0.6.15 純 JVM jar，Android/Desktop 共用）：jump chain、SOCKS5 dynamic、local/remote forwarding、exec/subsystem/env、多 channel、agent forwarding、crypto preset、演算法順序、IP version、compression/keepalive/rekey、cert/sk- 簽名外包、hostkeys 學習；X11/signal/proxy 明確拋不支援。CI 加 cbssh JVM smoke（擴充 smoke server）、Android emulator（KVM，API 35 x86_64）instrumented 驗證 cbssh/russh/termlib；AppDemo 加 Xvfb Desktop 啟動 smoke + 截圖 artifact | CI run 85 全綠（build cbssh 八測 + android-emulator + Windows/macOS smoke-cross；run 84 macOS 因 runner capacity 未取得取消）；tag 0.0.O、JitPack ok，實下載 JVM jar 五 native + CbsshTransport、AAR jniLibs、sshlib 0.6.15 依賴雙 variant 傳遞皆驗；AppDemo connectbot 4ec154b 升 0.0.O，CI run 22 成功（APK + Xvfb 截圖 artifact） |
| 0.0.P | **燒版勿 depend**：Desktop 真終端機首版（純 Kotlin VT emulator，eff8e42/538dad6），但 JitPack 落舊 default build image，舊 sdkmanager 在 JDK21 缺 JAXB 裝不了 NDK、ubuntu-22.04 版 llvm-mingw 在舊 glibc 跑不了，建置失敗且被快取 | CI run 88 build/android-emulator 綠（DESKTOP-TERMLIB-TEST-OK）、smoke-cross 被後續 push 取代；JitPack 失敗 |
| 0.0.Q | jitpack.yml 修兩種 build image 都能建：NDK 裝失敗直下載官方 r27c zip 備援、llvm-mingw 改 ubuntu-20.04 版；Desktop 終端機同 P | CI run 89 build/android-emulator/Windows smoke-cross 綠（macOS runner capacity 未取得）；JitPack ok，實下載 shared-jvm 含 JvmTerminalEmulator/VtSnapshot/Terminal_jvmKt、comm-jvm 五 native；AppDemo Xvfb 抓到 IME 首字重複（echo-hello 變 eecho-hello） |
| 0.0.R | Desktop IME 輸入改增量送出修首字重複（BasicTextField 每字清空重設在 Desktop 有 race） | CI run 90 build/android-emulator/Windows smoke-cross 綠、macOS smoke-cross 無 failure annotation；JitPack ok 實下載驗證同 Q；AppDemo connectbot d6faf54 升 0.0.R，CI run 24 成功：desktop-xvfb 鍵盤 echo OK（exact marker）、截圖相異顏色 809、screenshot artifact |
| 0.0.S | 路線調整（2026-12-25 使用者定）：純 Kotlin VT emulator 抽到 `kotlin-terminal` branch 保留（自 0.0.R 4dba931），主線 Desktop 改回 libvterm JNI——ref Terminal.cpp wrapper + vendored libvterm 五 target（linux/windows/macos，windows mingw、其餘 zig cc/c++）進 shared JVM jar `/native/<os>-<arch>/`，Canvas 渲染資料來源改 nativeGetCell snapshot；Android 真 termlib、russh/cbssh 不動 | CI run 94（3f7f15f）：build 綠（五 cb_term native 建成、shared jar 五 native + JNI symbol 驗證、DesktopTerminalTest 9 測 DESKTOP-TERMLIB-TEST-OK、russh/cbssh smoke、publishToMavenLocal）、android-emulator 綠、Windows smoke-cross 綠（mingw dll 真載入跑終端機測試，notice `windows cross cb_term dll smoke OK`）；macOS smoke-cross 因 runner capacity 未取得取消（同 run 84/89 前例），macos-aarch64 dylib 載入未驗，待重跑。run 92 紅於 zig macos `-gnu` 無 libc（改 `-none`）、run 93 紅於 onKeyboardInput 參數與 callback 同名遞迴（改名修復，皆已修） |

| 0.0.T | Desktop 開箱真連線（使用者實測連不上後修）：sshEngine 預設 FAKE 改 RUSSH + Host 列表可選引擎；Adapter 注入 SshCallbacks 接 PromptManager/ConsoleScreen 對話框（host key/password/keyboard-interactive）；密碼儲存接線（程序內記憶體不落盤）；連線錯誤顯示橫幅+終端機、reconnect 真重連 | CI run 96 build/android 綠（DESKTOP-CONNECT-TEST-OK/ERROR-OK marker gate）；JitPack ok。smoke-cross 被 0.0.U push 取代取消 |
| 0.0.U | bridge 競態修復（openConnectionForHostId 改 suspend 同步建 bridge 綁 Transport 後回傳）+ known-hosts 記錄（首次 fingerprint 確認後寫 Room known_hosts，相同 key 免 prompt、變更 WARNING；除錯自動通過開關預設關）+ PromptManager 規格 API（requestPrompt/respondHostKey/respondPassword/respondKeyboardInteractive） | CI run 100 全綠（build markers termlib/connect/knownhosts/hostkey=1、android、Windows+macOS smoke-cross，notice `macOS cross cb_term dylib smoke OK`）；run 101 build/android/Windows 綠、macOS capacity 取消。JitPack ok 實下載 shared-jvm 3,178,841B 五 cb_term native、comm-jvm 13,792,636B 五 russh native。AppDemo 3f12e7f 升 0.0.U + main 顯式 RUSSH，CI run 27 全綠（Xvfb 渲染/鍵盤 echo + sshd 真連線 CONNECT-SMOKE-OK） |

| 0.0.V（燒版勿 depend） | iOS 批：shared + shared-communication 開 iosArm64/iosSimulatorArm64（macOS host 才開）；russh-ffi 露 C ABI（cb_russh_*，JNI/cinterop 共用 callback trait 與 connect/auth 邏輯）Rust staticlib cinterop 接入，RusshTransport 移 commonMain、prompt 流程一致；cbssh iOS 明確拋 UnsupportedSshFeature（CBSSH/IOS）capabilities 空集合；終端機 iOS 用 libvterm staticlib + cb_term C ABI cinterop（Desktop 渲染/emulator 抽 libvtermMain 共用，非純 Kotlin emulator），IME sentinel 退格/雙擊貼上；russh 升使用者 fork v0.67.1（Config non-exhaustive 適配）；termlib fork 最新 0.4.0（Android only）、cbssh fork 最新 0.6.15 皆與現用相同無影響 | CI run 125：build/android-emulator/Windows smoke-cross 綠、ios job（macos-26，Xcode 26）全綠——cb_term host test、simulator test marker IOS-CAPABILITIES-OK/IOS-CBSSH-UNSUPPORTED-OK/IOS-RUSSH-SMOKE-OK（真連 host smoke server echo）/IOS-LIBVTERM-TEST-OK、iosArm64 編譯、Shared framework simulator+device link、macOS publishToMavenLocal iOS klib 四 artifact 驗證 + artifact 上傳；macOS smoke-cross 該 run capacity 取消（前 run 已綠）。JitPack 為 Linux 建置不含 iOS variant，iOS klib 以 macOS CI artifact 為證據，AppDemo iosApp sibling checkout 原始碼建 framework，AppDemo CI run 37 ios-simulator 成功（xcodebuild rc=0、bundle id org.connectbot.app、simulator 安裝啟動截圖 artifact）；同 run desktop-xvfb 鍵盤 smoke 抓到 IME sentinel 游標 bug，0.0.V 因此燒版、0.0.W 修復 |

| 0.0.W（燒版勿 depend） | 修 IME sentinel 游標位置：TextFieldValue 預設游標在開頭，打字插在 sentinel 前被誤判刪除送 DEL（AppDemo Xvfb keyboard smoke 抓到，buffer 全控制字元）；游標改 sentinel 之後，版號進 W 重發；JitPack 建置環境失敗（dlltool/zigbuild 全平台 exit，V 同碼成功）且失敗快取，改 0.0.X 重發 |

| 0.0.X | 同 0.0.W 內容（IME sentinel 游標修復），JitPack 環境失敗燒 W 後重發 | 待 JitPack/AppDemo 驗證 |
| 0.0.Y | russh 補齊批一（地基 channel 模型）：russh-ffi 從單一 shell channel 擴成 session+channel 模型——JNI 與 C ABI（iOS cinterop）共用邏輯，額外 channel 的 PTY/shell/exec/subsystem/env/signal；russh request 只 enqueue，ffi 以 FIFO pending queue 對應 read half 的 Success/Failure reply，request 阻塞等 server 回覆、被拒/逾時（30s）拋例外不假裝成功，signal 協定無 reply 只保證送出；channel write/resize/eof/close 走單一 writer task 依序排隊，close 後 server 不回應有 5s grace abort 保證 on_closed 只觸發一次。Kotlin RusshTransport.openChannel/RusshChannel 接通（stdout/stderr 分流、exitInfo），capabilities russh 5→10 項（+MULTI_CHANNEL/CHANNEL_EXEC/CHANNEL_SUBSYSTEM/CHANNEL_ENV/CHANNEL_SIGNAL）。smoke server 擴充 env 記錄/拒絕（SMOKE_REJECT）、exec exit-7/signal-wait、signal handler；JVM/iOS simulator/Android emulator 真連線 smoke 驗證 exec exit code、env、subsystem 成功/拒絕、signal、multi-channel 並行 | CI run 134 全綠（badge passing，35m47s）：build（assemble+test 拆 step、markers 全 1、RUSSH-SMOKE-CHANNEL-OK gate、native artifacts 五 target+JNI symbol 驗證、publishToMavenLocal）、smoke-cross Windows+macOS（channel marker gate）、android-emulator（rc=0 含 channel instrumented）、ios（IOS-RUSSH-CHANNEL-OK、klib publish）。過程：run 130-133 build/test timeout 根因是 JVM channel smoke 的 Collector 子協程 collect 永不結束、runBlocking 等待掛死（非冷 cache；cache 服務故障與 macOS capacity 為同期 infra 雜訊，run 129 改動前已 plugin 解析失敗），拆 step 後定位在 test、取消子協程修復（0ce8e18）。tag 0.0.Y（40e4727）JitPack status ok（commit 40e4727、6 modules、BUILD SUCCESSFUL 6m6s），實下載 shared-communication-jvm jar 含五 target native、windows dll 含 channel JNI symbol（openChannel/channelExec/channelSignal）、RusshChannel 類別在包內；AppDemo connectbot 升 0.0.Y（3d7c204）CI 兩 workflow 完成無失敗 annotation：desktop-xvfb CONNECT-SMOKE-OK、ios-simulator launch OK、distributable linux/windows display name ConnectBot verified |
| 0.0.Z | russh 補齊批二（便宜項）：crypto preset 對照表（cbssh DEFAULT/FUTURE/FIPS/LEGACY 名稱映射 russh Preferred 清單，FIPS 只清單符合非認證、LEGACY 限編入範圍無 3des/aes-cbc，LEGACY/FIPS 合成 policy warning）、algorithm order 五類使用者順序傳入 ffi（非空整類取代 preset，未知/未編入/none cipher 明確拋錯，kex 自動補 ext-info/strict-kex）、rekey 門檻接 russh Config.limits（0 停用近似、bytes 上限 1GiB）、IP version 解析後依位址族篩選 connect_stream；JNI+C ABI（iOS cinterop）同步，capabilities russh 10→14（+CRYPTO_POLICY_PRESET/ALGORITHM_ORDER/REKEY_CONFIG/IP_VERSION_SELECT）；connectionInfo 演算法名改乾淨 SSH 名稱。真連線 smoke：四 preset 連線+協商斷言、algorithm order 生效（curve25519/aes128-ctr/hmac-sha2-256）、未知演算法失敗、V4 連通/V6 篩選失敗、rekey 700ms 門檻存活 | CI run 137（d826c46，21m47s）：build test step 過 RUSSH-SMOKE-BATCH2-OK gate、native artifacts verified、markers 全 1；smoke-cross Windows+macOS、android-emulator 無失敗 annotation（僅 cache 服務故障警告）；ios job 連續兩 run（137/138）macos-26 runner 未取得（capacity，非程式失敗），改 macos-latest 後 run 139（0e141d4，32m16s）全 job 無失敗 annotation（build native artifacts verified+markers、smoke-cross Windows、android-emulator、ios BUILD SUCCESSFUL+IOS-RUSSH-SMOKE-OK+BATCH2 gate；僅 cache 服務故障警告）。tag 0.0.Z（0e141d4）JitPack 實下載 shared-communication-jvm/shared-jvm jar 皆含五 target native、RusshTransport 類別在包內；AppDemo connectbot 升 0.0.Z（b26ae1b，desktop distributable #14 Success、desktop-xvfb CONNECT-SMOKE-OK；ios-simulator 首跑 macos-26 runner 未取得，sibling checkout 升 tag 0.0.Z+改 macos-latest e913192 後 Success、iOS simulator launch OK） |

| 0.A.A | russh 補齊批三（forwarding + jump）：local forwarding（本機 TCP listener relay 到 direct-tcpip，空 bind = 127.0.0.1 不默默全介面）、remote forwarding（tcpip-forward 請求、Handler 只接受有 live route 的 forwarded-tcpip 並 relay 到本機 dest、close 移除 route + cancel-tcpip-forward）、SOCKS5 dynamic（ffi 自寫 server，TCP CONNECT only、IPv4/domain/IPv6、domain 交 SSH server 解析、no-auth only，UDP ASSOCIATE/BIND 明確拒絕 REP=7）、jump host 多跳（connect_stream + direct-tcpip 遞迴、每跳獨立認證/host key 驗證、上限 32 與 cycle 檢查對齊 cbssh、錯誤歸因 jump hop k/N；ipVersion 只套第一跳）；relay 走 copy_bidirectional（SSH window + TCP 背壓），主 shell write 與 extra channel 統一 bounded ordered writer queue（64 訊息，close 走 side channel 不卡在滿 queue 後）。JNI + C ABI（iOS cinterop）同步，capabilities russh 14→18（+JUMP_HOST/FORWARD_LOCAL/FORWARD_REMOTE/FORWARD_DYNAMIC_SOCKS5）。真連線 smoke：local forward 經 SSH 連本機 echo、remote 回連、SOCKS5 CONNECT（domain）+ UDP 拒絕、jump 一跳（第二台 smoke server）+ 兩種錯誤歸因；iOS simulator jump 真連 + forwarding 開關 boundPort | CI run 141（c577ab8）：build/android-emulator/smoke-cross macOS 成功（BATCH3/JUMP gate 過、native artifacts verified），ios job cancelled（runner capacity，job was cancelled），smoke-cross Windows 批三 smoke Connection reset——SOCKS5 不支援命令在讀完位址前就回 REP 並關 socket，未讀 request bytes 觸發 RST 丟棄 reply（Windows 顯現）；修法先消費完整位址+port 再回 REP=7、smoke method reply 改 readFully；run 142（2e7e7bd）build/android-emulator/smoke-cross Windows 成功（Windows RST 修復驗證），ios 與 smoke-cross macOS 皆 cancelled（runner capacity；macOS smoke 已於 run 141 成功，iOS 連兩 run 未取得 runner），run 143（0cfea4d）build/android-emulator/smoke-cross Windows+macOS 成功，ios compileKotlinIosSimulatorArm64 失敗：IntVarOf<Int>.value 缺 kotlinx.cinterop.value import（run 141/142 ios 未取得 runner 未暴露）；補 import 後 run 144（0cac0b3）全綠（badge passing）：build（BATCH3/JUMP gate、native artifacts verified）、android-emulator、smoke-cross Windows+macOS、ios（IOS-RUSSH-JUMP-OK/IOS-RUSSH-FORWARD-OK、marker gate 過）。tag 0.A.A（0cac0b3）JitPack ok 實下載：shared-communication-jvm jar 14,901,085B 五 target native + RusshTransport/RusshForwarding 類別、windows dll 含 forwardLocal/forwardRemote/forwardDynamic/forwardClose JNI symbol、shared-jvm jar 3,188,240B 五 cb_term native、shared-communication-android AAR jniLibs arm64/x86_64 librussh_ffi.so（JitPack Linux 建置不含 iOS variant，iOS 以 CI ios job 為證據）。AppDemo connectbot 升 0.A.A（4669c91，sibling checkout ref 同步）：Build App run 51997761451 android/desktop-xvfb（CONNECT-SMOKE-OK）/ios-simulator（launch OK）全成功、Desktop Distributable run 51997761586 成功（display name ConnectBot verified） |
| 0.A.B | russh 補齊批四（認證補完）：AUTH_CERTIFICATE（authenticate_certificate_with，簽名外包 app callback、私鑰不進 Rust）、HOSTKEY_CERTIFICATE（algorithm order cert 名稱不再擋下；hostKeyCertificates opt-in 廣告 cert 變體、預設不廣告對齊 cbssh，verifyHostKey 收 cert algorithm/完整 blob/blob SHA256 指紋/isCertificate，connectionInfo 報 cert 名稱，CA 信任由 app 判斷）、HOSTKEY_UPDATE_LEARNING（hostkeys-00 宣告先 prove 驗證，通過才 diff added/removed 經 onHostKeysUpdated 回報）、AUTH_EXTERNAL_AGENT（Desktop 限定：unix UDS/SSH_AUTH_SOCK、Windows named pipe/Pageant，含 cert identity、session-bind best-effort；Android/iOS 開啟明確拋 UnsupportedSshFeature，cbssh 開啟同樣明確不支援）、AGENT_FORWARDING（主 channel auth-agent-req 等 server reply、pending FIFO 預塞 PTY/shell reply 對齊，ffi 手寫 agent protocol relay identities/sign，add/remove/lock/extension 回 agent failure，jump hop 拿不到 provider）。C ABI + JNI + iOS cinterop 同步；capability russh 共通 18→22、Desktop 23（+AUTH_EXTERNAL_AGENT）；FIDO2/PIV 無真金鑰不標。smoke server cert 模式（確定性 test-only CA/host/user、cert-only 認證）+ agent-sign exec（server 開 agent channel 請求簽名並驗 Ed25519） | CI run 146（3316386）build/android compile 失敗（RusshNativeBridge 批四介面未寫入）、run 147（8688bb1）compileTestKotlinJvm 失敗（hostname 版 constructor 無批四參數，補 secondary constructor）、run 148（22118f1）build 成功（Linux BATCH4/EXTAGENT/EXTAGENT-CERT/HOSTKEYS gate 全過，含真 sshd hostkeys 學習）、android-emulator 失敗（KeyFactory Ed25519 走 AndroidKeyStore provider 擋 PKCS8 import，測試改純 Kotlin RFC8032 簽名）、run 149（34e104e）build/android-emulator/smoke-cross Windows+macOS 成功（macOS EXTAGENT gate 過、Windows BATCH4 gate 過、Pageant 未建置明確 skip），ios cancelled（未取得 runner，capacity）、run 150（1576ada）ios compileTestKotlinIosSimulatorArm64 失敗（local variable 不可標 @Volatile）、run 151（79d06a0）全綠：build/android-emulator/smoke-cross Windows+macOS/ios（IOS-RUSSH-BATCH4-OK marker gate 過）。tag 0.A.B（79d06a0）JitPack ok 實下載：shared-communication-jvm jar 15,567,345B 五 target native + RusshAgentCallbacks/requestAgentForwarding 類別、windows dll 含 requestAgentForwarding JNI symbol、shared-jvm jar 3,188,253B、shared-communication-android AAR 4,676,962B jniLibs arm64/x86_64 librussh_ffi.so（JitPack Linux 建置不含 iOS variant，iOS 以 CI ios job 為證據）。AppDemo connectbot 升 0.A.B（2b487dd，sibling checkout ref 同步）：Build App run 52013972406 android/desktop-xvfb/ios-simulator 全成功、Desktop Distributable run 52013972424 成功 |
| 0.A.C | russh 補齊批五（SFTP 介面）：先定 Kotlin 介面形狀對齊 cbssh sshlib openSftp（SftpClient handle 制、offset read/write、attrs 全 optional、SftpResult 三分類、EOF=Success(null)、listdir 預設迴圈、symlink(target,link) 參數序，見 Sftp.kt 與 docs/SFTP.md 選型）；russh 用 russh-sftp 4.0.0 RawSftpSession（不自寫：與 sshlib 形狀 1:1、russh 只在其 dev-deps 與 fork rev 無版本衝突、server Handler 當 smoke subsystem），ffi 三入口 openSftp/sftpRequest/sftpClose + binary codec（18 op，JNI/C ABI/iOS cinterop 同步，錯誤前綴 SFTP_STATUS/PROTOCOL/IO 保留 status code）；cbssh 接 sshlib openSftp（token handle identity map）。capability SFTP 兩引擎實接才標：russh 共通 22→23、Desktop 24、cbssh 22→23。smoke server in-memory FS sftp subsystem + Linux CI 真 OpenSSH sshd internal-sftp，兩引擎共用 runSftpRoundTrip 往返斷言（mkdir/100KiB 上傳/fstat/stat/listdir/readdir/下載比對/EOF/symlink/rename/remove/rmdir/錯誤分類），iOS/Android 同跑 | CI run 153（fe5be24）build/android 失敗：capability 計數斷言未更新（Desktop 23→24、Android/iOS 22→23），且兩引擎 SFTP 對真 sshd symlink FAILURE——OpenSSH sftp-server 保留反轉 wire 序 (targetpath,linkpath)，russh-sftp/sshlib 送 spec 序，adapter/ffi 交換成 OpenSSH 慣例、smoke FS 同步（51d109f）；run 154 build（兩引擎 smoke+真 sshd SFTP gate）/android-emulator（兩引擎 SFTP marker）/smoke-cross Windows 成功，ios 與 smoke-cross macOS cancelled（runner capacity，未取得 runner）。run 155（7ce7aa2）全綠：build/android-emulator/smoke-cross Windows+macOS/ios（IOS-RUSSH-SFTP-OK marker gate 過）。tag 0.A.C（7ce7aa2）JitPack ok 實下載：shared-communication-jvm jar 17,521,313B 五 target native + SftpClient/RusshSftpCodec/CbsshSftpClient 類別、windows dll 含 openSftp/sftpRequest JNI symbol、shared-jvm jar 3,188,255B、shared-communication-android AAR 5,120,892B jniLibs arm64/x86_64 librussh_ffi.so（JitPack Linux 建置不含 iOS variant，iOS 以 CI ios job 為證據）。AppDemo connectbot 升 0.A.C（abf195c，sibling checkout ref 同步）：Build App run 52026630078 全成功，Desktop Distributable run 52026629998 distributable-macos capacity cancelled（macos-26 未取得 runner）→ 改 macos-latest（c6baf41，同 build-app 前例）後 Build App run 52029346256 與 Desktop Distributable run 52029346271 全成功 |
| 0.A.D | russh 補齊批六（長尾 X11 / Unix socket / GSSAPI / proxy，ffi 六批收尾）：X11 forwarding（Desktop 限定，x11-req + server x11 channel relay 到本機 X，display 解析 UDS /tmp/.X11-unix 優先、TCP 6000+n fallback，ffi 產生 fake MIT-MAGIC-COOKIE-1、authCookie 給真 cookie 才在 X11 setup 封包換 cookie，不解析 ~/.Xauthority；Android/iOS 開啟明確拋 UnsupportedSshFeature）、FORWARD_UNIX_SOCKET（direct-streamlocal + streamlocal-forward 雙向，檔案系統路徑、abstract 不支援、bind 已存在即失敗、close 移除自己 socket 檔/cancel；Windows 無 UDS relay 明確報錯）、PROXY 連出兩引擎（SOCKS5 TCP CONNECT no-auth/username-password + HTTP CONNECT 可選 Basic，SshProxy 增 password 欄位；只套第一跳、目標 hostname 交 proxy 解析、ipVersion 只篩 proxy 位址族；russh ffi 手寫 client，cbssh 以 TransportFactory 注入 blocking socket transport，形狀一致）。GSSAPI 查證定案誠實標不支援：russh 本體只有 gssapi-with-mic 協定層 + GssapiAuthenticator trait、未內建 Kerberos 機制（libgssapi_krb5/SSPI/JGSS 須呼叫端自備）、server 無 GSSAPI auth，cbssh sshlib 無 GSSAPI API；config 增 gssapi 欄位保留形狀、兩引擎開啟即拋 UnsupportedSshFeature 附原因。FIDO2/PIV russh 需真金鑰標不支援（authenticate 明確跳過並記 auth detail，cbssh FIDO2 既有接通、PIV 未接）；ed448 russh 本體無 host key 演算法，文件註明、algorithmOrder 指定明確拋未知演算法不默默降級。C ABI + JNI + iOS cinterop 同步（connect 增 proxy 五參數、requestX11/forwardUnixLocal/forwardUnixRemote 三入口）。capability 最終：russh 共通 23→26（+FORWARD_UNIX_SOCKET/PROXY_SOCKS/PROXY_HTTP）、Desktop 28（+X11_FORWARDING 與外部 agent）、cbssh 23→25（+proxy 兩項；X11/unix/signal/外部 agent/PIV/GSSAPI 仍缺，屬後續 C 批次）。smoke server 擴充 x11_request/x11 channel echo（含 cookie swap 驗證）與 streamlocal 雙向；本機 proxy smoke server（SOCKS5/HTTP 含認證與目標記錄）兩引擎共用。ffi 本機端到端 throwaway 整合測試（C ABI 對 smoke server，驗完刪除未進 commit）X11 swap/plain、unix 雙向、SOCKS5/HTTP proxy、密碼錯誤拒絕全通；Rust unit 16 項全過 | CI run 158（e18ed12）build test compileTestKotlinJvm 失敗：ProxySmokeSupport 407 回應字串串接 precedence（encodeToByteArray 只綁第二段）；修復 da1a7c8 後 run 159 全綠：build（Linux 批六 marker gate：RUSSH BATCH6/X11/UNIX/PROXY + CBSSH BATCH6/PROXY）、android-emulator、smoke-cross Windows（BATCH6/X11/PROXY gate + UNIX-SKIP-WINDOWS 明確跳過）+ macOS（BATCH6/X11/UNIX/PROXY gate）、ios（IOS-RUSSH-BATCH6-OK gate）。tag 0.A.D（da1a7c8）JitPack ok 實下載：shared-communication-jvm jar 18,012,107B 五 target native + CbsshProxyTransportFactory/SshUnixForwarding 類別、windows dll 含 requestX11/forwardUnixLocal/forwardUnixRemote JNI symbol、shared-jvm jar 3,188,252B、shared-communication-android AAR 5,369,473B jniLibs arm64/x86_64 librussh_ffi.so（JitPack Linux 建置不含 iOS variant，iOS 以 CI ios job 為證據）。AppDemo connectbot 升 0.A.D（d6e6edc，sibling checkout ref 同步）：Build App run 52039483598 全成功（build-android-desktop/desktop-xvfb/ios-simulator）；Desktop Distributable run 52039483606 與 52042311535 distributable-macos 兩度 capacity cancelled（runner 未取得，非程式失敗），重觸發後 run 52044109251 三平台全成功 |

過程紀要：

- 2026-12-19 立項與分階段定案（階段 0 文件、1 UI 拆 shared +
  假 app 嫁接、2 Desktop/iOS + russh、3 兩 library 獨立發布）。
- cbssh vs russh 對照研究：兩邊演算法等級相當，差異在周邊功能；
  cbssh 獨有 jump chain、SOCKS5、FIDO2 sk-、agent forwarding、
  crypto preset；russh 獨有外部 ssh-agent、OpenSSH cert、GSSAPI 等。
  聯集介面據此設計。
- 2026-12-20 專案一度遞延至 2027-01-02，2026-12-25 使用者提前
  解除遞延，直接繼續。
- JVM 三平台 native 的教訓：cross 失敗被 try/catch 吞掉會讓 jar
  靜默缺 native；required target 失敗必須讓 CI 紅。zigbuild 的
  Windows dll 不 export JNI symbol，改 mingw / llvm-mingw 路線。
- 2026-12-25 路線調整：Desktop 終端機由純 Kotlin VT emulator
  （0.0.P–0.0.R）改回 libvterm JNI（0.0.S），與 Android 真
  termlib 共用同一 emulator 行為；純 Kotlin 版完整保留在
  `kotlin-terminal` branch（4dba931，含 emulator 與 9 項 JVM
  測試），主線移除不留兩套。

## 4. 未驗證 / 未做

- Android 實機 russh 真連線與 termlib 渲染/輸入。
- Desktop 真終端機已做（0.0.S libvterm JNI，Xvfb 驗 ANSI 渲染/
  鍵盤 echo/方向鍵 escape）；真桌面 IME 組字、GPU、焦點手感、
  Desktop shell 操作與打包發行未驗；selection、hyperlink 點擊、
  inline image 未接。macOS x86_64 dylib 與 linux-aarch64 so
  （russh 與 cb_term 皆然）只驗生出 + symbol，未在對應架構載入。
- iOS 真機、簽章/provisioning、App Store 未做未驗；IME 手感、
  selection/hyperlink/inline image 未驗；JitPack 不含 iOS
  variant（Linux 建置），iOS klib 僅 macOS CI artifact 證據。
- cbssh 未接：X11、channel signal（sshlib 無 API）、外部
  ssh-agent 認證、PIV、GSSAPI、unix socket forwarding（後續
  C 批次）；proxy 連出批六已接兩引擎（0.A.D），SFTP 批五已接。
  cert host key 需 opt-in，agent forwarding 對開啟後 channel
  生效；FIDO2 sk- / cert 認證為簽名外包接線，未以真硬體/真
  cert 驗證。russh X11 已接（Desktop 限定，真 X server/Xauthority
  流程未驗，smoke 只驗 echo relay + cookie swap）；GSSAPI 兩引擎
  誠實標不支援（russh 只有協定層 + trait、無內建 Kerberos）；
  FIDO2/PIV russh 未接、ed448 russh 無；unix socket Windows 明確
  不支援（無 UDS relay）、Android 真機/iOS sandbox 路徑未驗；
  proxy 真外部 proxy、SOCKS5 UDP/BIND、HTTP 407 挑戰流程未驗；
  SFTP posix-rename/hardlink 等 extension 未暴露。
- Android emulator（KVM）與 Xvfb Desktop 為 CI 模擬證據，
  不等於實機/真桌面（GPU、真鍵盤、IME 未驗）。
- publickey 認證 UI 未接 adapter（callbacks 介面已備）；
  密碼持久化安全儲存未做（現程序內記憶體，關閉即失）；
  known-hosts 已接 Room 記錄，管理/刪除 UI 未做。

## russh-ffi 抽獨立 repo（2026-12-28）

ffi 六批補齊測穩定後，依定案抽出為
[cybernhl/russh-ffi](https://github.com/cybernhl/russh-ffi)
（版號 0.0.B 起（0.0.A CI symbol 檢查誤殺燒版），來源 master 3e18fdc / 0.A.D）。本 repo 不再內嵌
crate：CI 以 actions/checkout 釘版到 russh-ffi/，JitPack
before_install clone 釘版 tag，本機以 -PrusshFfiDir=<path> 指
checkout 或 clone 到 russh-ffi/（缺目錄時 Gradle 明確報錯）。
connectcmpbot 版號 0.A.F（0.A.E 燒版勿 depend），JitPack
0.A.F ok、shared-communication-jvm jar 含五 native 實下載驗證，
AppDemo 已升 0.A.F。
