package com.live.lang.event

sealed class SplashNavEvent {
    data object NavigateToAnchorList : SplashNavEvent()
}