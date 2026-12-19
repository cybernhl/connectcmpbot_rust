# Russh 現代化 SSH 整合計畫 (KMP)

本計畫旨在將 Rust 編寫的 `russh` 庫整合進 `Connectbot_cmp_kmp` 專案，取代現有的 `cbssh_sshlib`。整合將採用「Byte-stream based FFI」架構，確保效能與跨平台一致性。

## 1. 架構設計

整合將分為三層：
1.  **Russh (Rust Core)**: 位於 `/russh`，維持原樣，作為底層 SSH 實現。
2.  **Russh-FFI (Bridge Layer)**: 
    *   **Rust 部分**: 新建 `russh-ffi/rust`，透過 JNI 提供接口，並作為 `russh` 的消費者。
    *   **Kotlin 部分**: 新建 `russh-ffi` (KMP Module)，提供對應的 Kotlin 介面。
3.  **Termlib (Consumer)**: 修改 `termlib` 以調用 `russh-ffi` 進行連線，並將資料流導入終端引擎。

## 2. 執行進度與步驟

### 階段一：建立基礎設施 (Current)
- [x] 建立 `docs/russh_kmp_integration_plan.md` 規劃文件 (Done)
- [x] 建立 `russh-ffi` 子專案目錄與 Gradle 配置 (Done)
- [x] 配置 `settings.gradle.kts` 納入新模組 (Done)
- [x] 初始化 Rust 橋接專案 `russh-ffi/rust` (Done)

### 階段二：Rust FFI 實作
- [x] 定義 Rust 側的 JNI 函式 (Connect, Write, Resize) (Done)
- [x] 實作 `russh::client::Handler` 將資料透過 JNI callback 傳回 Kotlin (Done)
- [ ] 配置 Windows (MinGW) 與 Android (NDK) 的 Rust 編譯腳本 (Pending: Build process refinement)

### 階段三：Kotlin FFI 介面封裝
- [x] 定義 `SshCallback` 介面 (Done)
- [x] 實作 `RusshSession` 封裝外部 (external) 函式 (Done)
- [x] 處理 Native Library 載入邏輯 (Done)

### 階段四：Termlib 整合
- [x] 在 `termlib` 中建立使用 `RusshSession` 的連線範例 (Done: `SshTerminalBridge`)
- [x] 實作數據流對接：`SshCallback.onData` -> `Terminal.writeInput` (Done)
- [x] 實作輸入對接：`Terminal.onOutput` -> `RusshSession.write` (Done)

### 階段五：Shared Module 與 Transport 整合
- [x] 在 `shared` 模組中引入 `russh-ffi` (Done)
- [x] 實作 `RusshSSH` 繼承自 `AbsTransport` (Done)
- [x] 修改 `Transport.Ssh` 工廠方法切換至 `RusshSSH` (Done)
- [ ] 移除舊有的 `cbssh_sshlib` 相關代碼與依賴 (Pending verification)

## 3. 數據流向圖

### 輸出 (Terminal -> Remote)
`User Input` -> `termlib` -> `ByteArray` -> `RusshSession.write (JNI)` -> `russh (Rust)` -> `TCP/SSH`

### 輸入 (Remote -> Terminal)
`TCP/SSH` -> `russh (Rust)` -> `JNI Callback (onData)` -> `termlib.writeInput` -> `Terminal Renderer`

---

## 4. 關鍵技術點
- **Tokio Runtime**: Rust 側需要啟動一個靜態的 Tokio runtime 來處理非同步工作。
- **Raw Bytes**: 完全不進行 ANSI 解析或字串轉換，直接傳輸 `ByteArray`。
- **Memory Safety**: 確保 JNI GlobalRef 在連線斷開時正確釋放。
