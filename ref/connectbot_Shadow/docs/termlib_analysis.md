# Termlib 專案分析報告

本文件旨在深入分析 `termlib` 子專案的用途、程式碼結構及測試應用程式的實作方式。

## 1. 專案用途概述

`termlib` 是一個專為 Android 平台設計的終端機模擬器庫（Terminal Emulator Library）。它是從 ConnectBot 核心功能中抽離出來的現代化版本，具有以下特點：
*   **介面分離**：狀態管理（Emulator）與 UI 渲染（Compose）完全解耦。
*   **Compose 優先**：提供原生支援 Jetpack Compose 的 `Terminal` 元件。
*   **高效能**：底層使用 C++ 編寫的 `libvterm` 進行終端狀態處理，並透過 JNI 與 Kotlin 層互動。
*   **反應式狀態**：使用 `StateFlow` 和不可變的 `TerminalSnapshot` 進行狀態更新，符合現代 Android 開發典範。

---

## 2. 核心程式碼詳細說明 (lib 模組)

### 2.1 終端狀態管理：`TerminalEmulator` 與 `TerminalEmulatorImpl`
這是庫的核心邏輯層，負責維護終端的緩衝區、游標位置、顏色屬性等。
*   **`TerminalEmulator` 介面**：定義了外部與終端互動的 API，如 `writeInput`（寫入資料到終端）、`resize`（調整大小）、`dispatchKey`（發送按鍵）等。
*   **`TerminalEmulatorImpl` 實作**：
    *   **執行緒模型**：設計上可以在 Android Service 中執行。它使用 `Handler` 將來自 JNI 的回調轉發到特定的 `Looper`（通常是 Main Looper），以避免在 native 層持有鎖的時間過長。
    *   **狀態快照 (Snapshot)**：每當終端內容發生變化（稱為 "damage"），它會建立一個 `TerminalSnapshot` 並透過 `StateFlow` 發送給 UI。這種方式確保了 UI 渲染的是一個一致的、不可變的狀態。
    *   **回傳回調**：包含 `onKeyboardInput`（當使用者在終端輸入時呼叫，應將資料寫入 PTY 或 SSH 通道）和 `onResize` 等。

### 2.2 Native 橋接：`TerminalNative` 與 C++ 層
*   **`TerminalNative.kt`**：宣告了所有 `external` 函式，作為 JNI 的入口。
*   **C++ 部分 (`lib/src/main/cpp`)**：
    *   整合了 **`libvterm`**：這是一個抽象的終端模擬庫，不處理 IO，只處理終端狀態機（ANSI/VT 轉義序列解析）。
    *   `Terminal.cpp`：負責將 `libvterm` 的事件（如字元寫入、游標移動、顏色變更）轉發回 Java/Kotlin 層。

### 2.3 UI 元件：`Terminal.kt` (Compose)
這是庫提供給開發者使用的主要 UI 元件。
*   **渲染邏輯**：使用 Compose 的 `Canvas` 進行自定義繪製。它會讀取 `TerminalSnapshot` 中的 `TerminalLine` 和 `Cell` 資料，使用 `nativeCanvas.drawText` 手動繪製每個字元。
*   **手勢處理**：
    *   支援 **捲動 (Scroll)**：處理歷史緩衝區的查看。
    *   支援 **選取 (Selection)**：透過 `SelectionManager` 處理長按拖曳選取文字。
    *   支援 **縮放 (Zoom)**：支援捏合手勢動態調整字體大小。
*   **軟鍵盤整合**：透過 `ImeInputView` 與 Android 軟鍵盤 API 深度整合，支援特殊按鍵發送。

### 2.4 其他組件
*   **`OscParser.kt`**：專門處理 OSC (Operating System Command) 序列，例如設定視窗標題、滑鼠追蹤、或透過 OSC 52 進行剪貼簿複製。
*   **`AccessibilityStateManager.kt`**：提供 TalkBack 支援，確保視覺障礙使用者也能讀取終端內容。

---

## 3. 測試應用程式說明 (test-app 模組)

`test-app` 展示了如何正確整合與使用 `termlib`。

### 3.1 核心實作：`ShellScreen.kt`
*   **多會話 (Session) 管理**：
    *   定義了 `TerminalSession` 資料類別，包含名稱、`TerminalEmulator` 實例及測試資料資源。
    *   展示了如何同時維護多個獨立的終端實例（類似 ConnectBot 的多標籤功能）。
*   **文字輸入與交互機制 (真實邏輯說明)**：
    *   **輸入路徑**：`test-app` 具備文字輸入功能。其邏輯是在 `createTerminalEmulator` 函式中，定義了 `onKeyboardInput = { data -> manager.writeInput(data) }`。這代表它會捕捉 Compose UI 層的按鍵事件，轉換為位元組後，**直接回寫 (Echo)** 到模擬器緩衝區。
    *   **測試用途**：這種「自我循環」的設計是用來驗證轉義序列編碼（Keyboard -> Bytes）與解碼（Bytes -> Terminal Display）是否正確，而不需要依賴外部 Shell 環境。
*   **介面操作說明 (Settings 選單)**：
    *   **⚙ Settings 按鈕**：位於畫面上方（Tab Bar 下方）的右側。
    *   **開啟輸入**：在 Settings 下拉選單中，必須手動將 **"Keyboard Input"** 開關切換為 **On**，此時點擊終端區域才會觸發輸入焦點。
    *   **軟鍵盤呼叫**：若使用實體設備測試，選單內還有 **"Show Soft Keyboard"** 開關，可用於強制彈出 Android 軟鍵盤。
*   **動態配置展示**：
    *   **配色方案 (Color Schemes)**：展示如何使用 `applyColorScheme` 切換預設配色或 Solarized 配色。
    *   **字體切換**：展示如何動態更換終端使用的 `Typeface`（如自定義的 Nerd Font）。
    *   **尺寸調整**：提供了固定尺寸（如 24x80）與自動填滿容器的切換功能。
*   **整合測試案例**：
    *   透過讀取 `raw` 資源檔（如 `test_output`, `test_attributes`, `test_unicode`）並寫入模擬器，來驗證終端對 256 色、粗體/斜體、及 Unicode 跨碼位字元的解析能力。

---

## 4. 總結

`termlib` 是一個功能完整且模組化程度極高的終端機開發包。它將複雜的轉義序列解析邏輯封裝在 Native 層，並在 Kotlin 層提供了極具彈性的介面與現代化的 Compose UI 實作，非常適合用於開發遠端連線工具、本地 Shell 或任何需要文字終端介面的 Android 應用。
