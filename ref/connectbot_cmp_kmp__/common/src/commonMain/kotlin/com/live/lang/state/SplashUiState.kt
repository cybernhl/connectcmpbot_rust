package com.live.lang.state

import org.jetbrains.compose.resources.DrawableResource

data class SplashUiState(
    val countdownSeconds: Int = 3,
    val currentImageResource: DrawableResource? =null,
    val imageScale: Float = 1.0f,
    val isLoadingImage: Boolean = false
)