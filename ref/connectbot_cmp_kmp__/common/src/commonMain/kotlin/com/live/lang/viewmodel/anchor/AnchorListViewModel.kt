package com.live.lang.viewmodel.anchor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.live.lang.api.ApiResult
import com.live.lang.repository.LangRepository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import com.live.lang.state.AnchorListUiState
import kotlinx.coroutines.flow.asStateFlow

class AnchorListViewModel(private val repo: LangRepository): ViewModel() {
    //Ref : https://developer.android.com/kotlin/flow/stateflow-and-sharedflow?hl=zh-tw
    //      https://medium.com/@chn_dr/fetching-api-using-retrofit-a44906a8499d
    private val _uiState = MutableStateFlow<AnchorListUiState>(AnchorListUiState.Loading)
    val uiState: StateFlow<AnchorListUiState> = _uiState.asStateFlow()

    init {
        fetchAnchors() // 在 ViewModel 初始化時開始獲取數據
    }

    fun fetchAnchors() {
        // 使用 fetchAllHotLiveList 作為示例，因為它似乎是獲取完整列表的
        repo.fetchAllHotLiveList()
            .onStart {
                _uiState.value = AnchorListUiState.Loading
            }
            .onEach { apiResult ->
                when (apiResult) {
                    is ApiResult.Success -> {
                        val anchors = apiResult.result
                        if (anchors.isNullOrEmpty()) {
                            _uiState.value = AnchorListUiState.Empty
                        } else {
                            _uiState.value = AnchorListUiState.Success(anchors)
                        }
                    }
                    is ApiResult.Exception -> {
                        _uiState.value = AnchorListUiState.Error(
                            apiResult.throwable.message ?: "An unknown error occurred"
                        )
                    }
                    is ApiResult.Loading -> {
                        // 可以選擇在這裡再次設置 Loading 狀態，但 onStart 通常已處理
                        _uiState.value = AnchorListUiState.Loading
                    }

                    is ApiResult.Empty<*> -> TODO()
                    is ApiResult.Loaded<*> -> TODO()
                }
            }
            .catch { e ->
                _uiState.value = AnchorListUiState.Error(
                    e.message ?: "Failed to fetch anchors"
                )
            }
            .launchIn(viewModelScope)
    }

    // 可選：提供一個刷新功能
    fun refreshAnchors() {
        fetchAnchors()
    }

//    private fun fetchHotLiveList() {
//        repo.fetchHotLiveList()
//            .onStart {
//                // 显示加载状态
//                _uiState.value = AnchorListUiState.Loading
//            }
//            .onEach { emitresult ->
//                when (emitresult) {
//                    is ApiResult.Success -> {
//                        _uiState.value = if (emitresult.result.isNullOrEmpty()) {
//                            AnchorListUiState.Empty
//                        } else {
//                            AnchorListUiState.Success(emitresult.result)
//                        }
//                    }
//                    is ApiResult.Exception -> {
//                        _uiState.value = AnchorListUiState.Error(emitresult.throwable.message)
//                    }
//                    else -> {
//
//                    }
//                }
//            }
//            .catch { e ->
//                // 处理异常
//                Log.e( "Show Exception  ${e}")
//                _uiState.value = AnchorListUiState.Error(e.message)
//            }
//            .launchIn(viewModelScope)
//    }
//
//    private fun fetchAllHotLiveList() {
//        repo.fetchAllHotLiveList()
//            .onStart {
//                // 显示加载状态
//                _uiState.value = AnchorListUiState.Loading
//            }
//            .onEach { emitresult ->
//                when (emitresult) {
//                    is ApiResult.Success -> {
//                        _uiState.value = if (emitresult.result.isNullOrEmpty()) {
//                            AnchorListUiState.Empty
//                        } else {
//                            AnchorListUiState.Success(emitresult.result)
//                        }
//                    }
//                    is ApiResult.Exception -> {
//                        _uiState.value = AnchorListUiState.Error(emitresult.throwable.message)
//                    }
//                    else -> {
//
//                    }
//                }
//            }
//            .catch { e ->
//                // 处理异常
//                Log.e ( "Show Exception  ${e}")
//                _uiState.value = AnchorListUiState.Error(e.message)
//            }
//            .launchIn(viewModelScope)
//    }
}