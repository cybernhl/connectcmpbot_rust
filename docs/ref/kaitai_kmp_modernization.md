# Kaitai Struct KMP 現代化策略報告

## 1. 最初發想 (User's Vision)
在 KMP 專案中，Kaitai Struct 目前主要產出 Java 代碼，導致核心邏輯被鎖死在 `androidMain` 或 `jvmMain`。
**發想：** 是否能將 Kaitai 產出的穩定 Java 代碼當作中間產物，將其「翻譯」成純 Kotlin 代碼放入 `commonMain`？既然 `.ksy` 檔不常變動，我們可以在一個穩定的階段完成翻譯，從而讓整個協定層完全走 KMP 路線，脫離對 Java Runtime 的依賴。

## 2. 技術回答與原理 (Architectural Response)
**可行性：極高。**
Kaitai 生成的 Java 代碼具有「高度模式化」特徵：
*   **變數對應：** `private byte[] data` $\rightarrow$ `var data: ByteArray`。
*   **讀取邏輯：** 所有的 `_read()` 都透過一個基礎的 `KaitaiStream` 進行。
*   **核心方案：** 
    1.  在 `commonMain` 定義一個輕量級的 `IKaitaiStream` 介面。
    2.  將 Java 邏輯翻譯為 Kotlin Class，繼承自這個介面。
    3.  各平台實作高效的 `KaitaiStream` (如 JVM 使用 `ByteBuffer`)。

## 3. 中間嘗試結果報告 (Proof of Concept)
**測試案例：** `SshMsgPing` & `ByteString`
**驗證過程：**
1.  手動將 `ByteString.java` 與 `SshMsgPing.java` 的讀寫邏輯轉譯為 Kotlin。
2.  在 `protocolk` 中建立 `KMPKaitaiRuntime.kt` (介面) 與 `JvmKaitaiStream.kt` (實作)。
3.  **編譯結果：** 成功通過 `gradle :protocolk:assembleDebug`。
4.  **結論：** 這種「轉譯」策略可以讓協定類別 100% 存在於 `commonMain`，且上層代碼 (SSH 邏輯) 不需要再處理任何 Java 互操作問題。

## 4. 執行計畫
1.  **全面轉譯：** 將核心 SSH 訊息 (`Kexinit`, `ChannelOpen` 等) 從 Java 翻譯成純 Kotlin。
2.  **建立 `shadow/cbsshk`**：全新的 KMP 模組，直接依賴 `protocolk` 的 Common 代碼。
3.  **自動化生成**：利用 AI 強大的代碼理解能力，直接掃描 Java 生成最終的 `CommonProtocol.kt`。
