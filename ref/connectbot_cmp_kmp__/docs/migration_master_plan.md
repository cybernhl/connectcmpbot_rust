# ConnectBot KMP 遷移大師計畫

本文件定義了將原版 ConnectBot (Android)(E:\workspace\AndroidStudioProjects\connectbot_cmp_kmp\ref\connectbot) 遷移至 Compose Multiplatform (Shared)(E:\workspace\AndroidStudioProjects\connectbot_cmp_kmp\shared\src\commonMain) 的路徑。

## 遷移策略：由內而外 (Inside-Out)
我們不採取一次性重寫，而是逐步將邏輯與 UI 抽離至 `commonMain`。

### 階段 1：基礎建設 (Foundations) - [已完成]
*   **Theme & Styling**: 遷移顏色、字體、主題定義。
*   **Core Models**: 遷移 `Host`, `Pubkey`, `Profile` 等數據實體。
*   **App Shell**: 建立 KMP 版的 `App.kt` 入口。

### 階段 2：資源共享化 (Resources & Assets) - [已完成]
*   **Strings**: 將 `res/values/strings.xml` 轉換為 `composeResources`。
*   **Icons**: 將 Vector Drawables 搬移至 `commonMain` 並使用 `Res.drawable`。

### 階段 3：資料持久層 (Data & Repository) - [已完成]
*   **SQLDelight/Room KMP**: 已實作 Room KMP。
*   **Repository 抽離**: `HostRepository`, `PubkeyRepository`, `ProfileRepository`, `ColorSchemeRepository` 已搬移至 `commonMain`。

### 階段 4：共用組件 (Common UI) - [進行中]
*   建立跨平台的 `TerminalView` 封裝。 (待處理)
*   遷移通用 Dialog 與 ListItem 組件。 (使用 Material3)
*   遷移 UI 工具類 (IconColors, ColorSchemeUtils 等)。 (已完成)

### 階段 5：畫面與邏輯 (Screens & ViewModels) - [進行中]
*   **HostList**: 主機列表。 (已完成)
*   **HostEditor**: 主機編輯。 (已完成)
*   **Console**: 終端機主畫面。 (待處理)
*   使用 KMP ViewModels (已採用 `androidx.lifecycle.ViewModel`)。

### 階段 6：平台整合 (Platform Integration) - [待處理]
*   **Android**: 恢復背景 Service、生物辨識、通知。
*   **Desktop**: 實作桌面端專屬導覽與視窗管理。

---
*Last Updated: 2024-05-20*
*Created by AI Migration Agent*
