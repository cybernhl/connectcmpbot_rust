package com.live.lang.anchor

import com.live.lang.api.ApiResult
import com.live.lang.model.Anchor
import com.live.lang.repository.LangRepository
import com.live.lang.state.AnchorListUiStateSwing
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.swing.Swing
import java.awt.Image
import java.net.URL
import javax.imageio.ImageIO
import javax.swing.ImageIcon
import kotlin.concurrent.read

class AnchorsViewModel(
    private val langRepository: LangRepository ,
) {
    private val viewModelScope = CoroutineScope(Dispatchers.Swing + SupervisorJob())

    private val _uiState = MutableStateFlow<AnchorListUiStateSwing>(AnchorListUiStateSwing.Loading)
    val uiState: StateFlow<AnchorListUiStateSwing> = _uiState.asStateFlow()
    private val _imageCache = MutableStateFlow<Map<String, ImageIcon>>(emptyMap())
    val imageCache: StateFlow<Map<String, ImageIcon>> = _imageCache.asStateFlow()
    init {
        fetchAnchors()
    }


    fun fetchAnchors() {
        // 使用與 KMP ViewModel 類似的 Flow 處理方式
        langRepository.fetchAllHotLiveList() // 假設此方法返回 Flow<ApiResult<List<Anchor>>>
            .onStart {
                // 這個 onStart 回調會在 langRepository.fetchAllHotLiveList() Flow 開始收集時立即執行
                // 並且它將在其收集器所在的 CoroutineContext 上執行。
                // 由於我們將在 viewModelScope (Dispatchers.Swing) 中 launchIn，
                // 這個 _uiState.value 的更新是安全的。
                _uiState.value = AnchorListUiStateSwing.Loading
            }
            .map { apiResult -> // 將 ApiResult 轉換為 AnchorListUiStateSwing
                when (apiResult) {
                    is ApiResult.Success -> {
                        val anchors = apiResult.result
                        if (anchors.isNullOrEmpty()) {
                            AnchorListUiStateSwing.Empty
                        } else {
                            // 觸發圖片加載
                            loadImagesForAnchorsAsync(anchors) // <--- 新增調用
                            AnchorListUiStateSwing.Success(anchors)
                        }
                    }
                    is ApiResult.Exception -> {
                        AnchorListUiStateSwing.Error(
                            apiResult.throwable.message ?: "An unknown error occurred (Exception)"
                        )
                    }
                    is ApiResult.Loading -> {
                        // 如果 ApiResult 內部也發射 Loading 狀態，我們可以再次設置
                        // 但通常 onStart 已經處理了初始加載
                        AnchorListUiStateSwing.Loading
                    }
                    // 根據您的 ApiResult 實際情況處理其他 case
                    // is ApiResult.Error -> AnchorListUiStateSwing.Error(apiResult.message ?: "An unknown error occurred")
                    else -> AnchorListUiStateSwing.Error("Unhandled API result state") // 或者一個更合適的默認錯誤
                }
            }
            .onEach { newState ->
                // 每當 map 操作符發射一個新的 AnchorListUiStateSwing 時，
                // 這個 onEach 將被調用，在其收集器的 CoroutineContext 上。
                _uiState.value = newState
            }
            .catch { e ->
                // 如果 Flow 在上游（包括 langRepository 或 map）拋出異常，
                // catch 操作符會捕獲它。
                // 它也在其收集器的 CoroutineContext 上執行。
                _uiState.value = AnchorListUiStateSwing.Error(
                    e.message ?: "Failed to fetch anchors due to an unexpected error"
                )
                // 根據需要，您可以選擇重新拋出某些特定異常，如果不想在這裡處理它們
                // if (e is CancellationException) throw e
            }
            // launchIn(viewModelScope) 將在 viewModelScope (Dispatchers.Swing) 上啟動對此 Flow 的收集。
            // 這意味著 onStart, map (如果其內部沒有切換調度器), onEach, catch 中的代碼
            // (尤其是那些更新 _uiState.value 的代碼) 都將在 Swing EDT 上安全執行。
            .launchIn(viewModelScope)
    }

    private fun loadImagesForAnchorsAsync(anchors: List<Anchor>) {
        anchors.forEach { anchor ->
            if (anchor.img.isNotBlank() && !_imageCache.value.containsKey(anchor.img)) {
                viewModelScope.launch { // 使用 viewModelScope，它包含 Dispatchers.Swing
                    try {
                        // 在 IO 線程執行網絡請求和圖片解碼
                        val image = withContext(Dispatchers.IO) {
                            val url = URL(anchor.img)
                            ImageIO.read(url) // 這可能會返回 null 如果 URL 無效或圖片格式不支持
                        }

                        if (image != null) {
                            // 創建 ImageIcon (通常在 EDT 上做比較安全，但 ImageIcon 構造函數本身不直接操作 UI)
                            // 為了適應 JLabel，可能需要縮放圖片
                            val scaledImage = image.getScaledInstance(
                                60, // 目標寬度 (與 imagePlaceholder.preferredSize 一致)
                                60, // 目標高度
                                Image.SCALE_SMOOTH // 縮放算法
                            )
                            val icon = ImageIcon(scaledImage)
                            println("Successfully loaded and created ImageIcon for: ${anchor.img}") // 調試

                            // 更新緩存，確保在 Swing EDT (viewModelScope 已經是 Dispatchers.Swing)
                            _imageCache.value = _imageCache.value + (anchor.img to icon)
                        } else {
                            println("Warning: Could not load image from ${anchor.img} (ImageIO.read returned null)")
                            // 可選：為加載失敗的圖片設置一個默認的錯誤圖標到緩存
                            // _imageCache.value = _imageCache.value + (anchor.img to errorIcon)
                        }
                    } catch (e: Exception) {
                        println("Error loading image ${anchor.img}: ${e.message}")
                        // e.printStackTrace() // For debugging
                        // 可選：為加載失敗的圖片設置一個默認的錯誤圖標到緩存
                    }
                }
            }
        }
    }

    fun onCleared() {
        viewModelScope.cancel("ViewModel cleared")
    }
}