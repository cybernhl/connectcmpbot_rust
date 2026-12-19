# ConnectBot 操作流程與程式碼對應分析

根據提供的截圖（01.PNG 至 05.PNG），以下是從主畫面新增主機到啟動連線的完整流程分析，包含對應的 Class 與程式碼位置。

---

## 1. 畫面切換點與對應類別 (Navigation Flow)

### 步驟 A：主頁面 (Host List) - [對應 01.PNG]
*   **功能**：顯示已儲存的主機列表，右下角有一個 "+" 浮動操作按鈕 (FAB)。
*   **對應類別**：`org.connectbot.ui.screens.hostlist.HostListScreen.kt`
*   **進入點程式碼**：
    ```kotlin
    // HostListScreen.kt
    floatingActionButton = {
        FloatingActionButton(
            onClick = { onNavigateToEditHost(null) }, // 點擊 "+" 進入編輯頁面
            // 其他屬性...
        ) {
            Icon(Icons.Default.Add, contentDescription = null)
        }
    }
    ```

### 步驟 B：新增/編輯主機頁面 (Host Editor) - [對應 02.PNG, 03.PNG]
*   **功能**：填寫通訊協定 (Protocol)、使用者名稱、主機位址、連接埠及暱稱。
*   **對應類別**：`org.connectbot.ui.screens.hosteditor.HostEditorScreen.kt`
*   **導覽定義 (NavGraph)**：
    ```kotlin
    // NavGraph.kt
    composable(route = "${NavDestinations.HOST_EDITOR}...") {
        HostEditorScreen(onNavigateBack = { /* 導回邏輯 */ })
    }
    ```

### 步驟 C：連線終端頁面 (Console) - [對應 05.PNG]
*   **功能**：執行實際的 SSH/Telnet 連線並顯示終端畫面。
*   **對應類別**：`org.connectbot.ui.screens.console.ConsoleScreen.kt`
*   **觸發機制**：點擊主頁列表中的項目後導向此處。

---

## 2. 資料儲存機制 (Data Storage)

當使用者在 `HostEditorScreen` 點擊「新增」或「儲存」按鈕時：

1.  **UI 層觸發**：`HostEditorScreen.kt` 的 `TextButton` 呼叫 `viewModel.saveHost(expandedMode)`。
2.  **邏輯層處理**：`org.connectbot.ui.screens.hosteditor.HostEditorViewModel.kt`
    *   負責將 UI 狀態轉換為 `Host` Entity 物件。
3.  **持久化儲存**：`org.connectbot.data.HostRepository.kt`
    *   呼叫 `hostDao.insert(host)` 或 `hostDao.update(host)`。
    *   ConnectBot 使用 **Room Database**，資料庫定義在 `org.connectbot.data.ConnectBotDatabase.kt`。

---

## 3. 連線觸發機制 (Connection Trigger)

當使用者在主頁點擊剛新增的主機時（如 04.PNG 到 05.PNG 的切換）：

1.  **列表點擊事件**：
    *   在 `HostListScreen.kt` 中，`HostListItem` 的 `Modifier.clickable` 會觸發 `onNavigateToConsole(host)`。
2.  **Activity 攔截與導覽**：
    *   在 `MainActivity.kt` 中，`onNavigateToConsole` 回調會執行 `navController.navigate("${NavDestinations.CONSOLE}/${host.id}")`。
3.  **連線初始化**：
    *   當進入 `ConsoleScreen` 時，其對應的 `ConsoleViewModel.kt` 會執行：
    ```kotlin
    // ConsoleViewModel.kt
    private suspend fun ensureBridgeExists() {
        // ...
        // 透過 TerminalManager 根據 hostId 開啟真正的連線
        val bridge = terminalManager?.openConnectionForHostId(hostId)
    }
    ```
4.  **背景服務處理**：
    *   `org.connectbot.service.TerminalManager` 會建立一個 `TerminalBridge`。
    *   `TerminalBridge` 負責處理底層的 SSH/Telnet 協議與 `termlib` 終端模擬器的互動。

---

## 4. 移植建議 (Porting Tips)

如果您要將此功能移植到其他應用，請重點參考以下元件：
*   **`Host` Entity**: `org.connectbot.data.entity.Host.kt` (定義資料欄位)。
*   **`HostRepository`**: 處理資料存取邏輯。
*   **`TerminalManager`**: 這是最重要的背景服務，負責管理所有的連線生命週期。
*   **`NavGraph.kt`**: 參考其導覽架構，確保 `hostId` 能正確傳遞給連線頁面。
