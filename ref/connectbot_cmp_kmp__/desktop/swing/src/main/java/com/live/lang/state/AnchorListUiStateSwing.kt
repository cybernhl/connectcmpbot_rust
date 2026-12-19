package com.live.lang.state

import com.live.lang.model.Anchor

sealed interface AnchorListUiStateSwing {
    data object Loading : AnchorListUiStateSwing
    data class Success(val anchors: List<Anchor>) : AnchorListUiStateSwing
    data class Error(val message: String) : AnchorListUiStateSwing
    data object Empty : AnchorListUiStateSwing
}