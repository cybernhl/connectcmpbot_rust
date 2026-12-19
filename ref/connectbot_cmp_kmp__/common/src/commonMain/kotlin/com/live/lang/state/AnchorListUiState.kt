package com.live.lang.state

import com.live.lang.model.Anchor

//sealed class or  sealed interface
public sealed interface AnchorListUiState {
    public  data object Loading : AnchorListUiState
    public  data object Refresh : AnchorListUiState
    public  data object Empty : AnchorListUiState
    public  data class Success(val anchors: List<Anchor>) : AnchorListUiState
    public  data class Error(val message: String?) : AnchorListUiState
}