package com.live.lang.viewmodel.splash

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.live.lang.Res
import com.live.lang.compose_multiplatform
import com.live.lang.compose_multiplatform_old
import com.live.lang.event.SplashNavEvent
import com.live.lang.state.SplashUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class SplashViewModel : ViewModel() {
    private val _uiState = MutableStateFlow(SplashUiState())
    val uiState = _uiState.asStateFlow()
    private val _navEvent = MutableSharedFlow<SplashNavEvent>()
    val navEvent = _navEvent.asSharedFlow()
    private val initialScale = 1.0f
    private val finalScaleBeforeChange = 0.1f
    private val countdownDurationSeconds = 3

    init {
         loadImage()
        startCountdown()
    }

     private fun loadImage() {
         _uiState.value = _uiState.value.copy(
             currentImageResource = Res.drawable.compose_multiplatform_old,
             isLoadingImage = false
         )
     }

    private fun startCountdown() {
        viewModelScope.launch {
            for (i in countdownDurationSeconds downTo 1) {
                val progress = (countdownDurationSeconds - i + 1) / countdownDurationSeconds.toFloat()
                val currentScale = initialScale - (initialScale - finalScaleBeforeChange) * progress

                _uiState.value = _uiState.value.copy(
                    countdownSeconds = i,
                    imageScale = currentScale.coerceIn(finalScaleBeforeChange, initialScale) // 確保在範圍內
                )
                delay(1000L)
            }

            _uiState.value = _uiState.value.copy(
                countdownSeconds = 0,
                imageScale = finalScaleBeforeChange
            )

             delay(200L)


            _uiState.value = _uiState.value.copy(
                currentImageResource = Res.drawable.compose_multiplatform,
                imageScale = initialScale // 立即恢復到原始大小
            )


            // _uiState.value = _uiState.value.copy(currentImageResource = Res.drawable.compose_multiplatform, imageScale = finalScaleBeforeChange)
            // delay(50L)
            // _uiState.value = _uiState.value.copy(imageScale = initialScale)
            _navEvent.emit(SplashNavEvent.NavigateToAnchorList)
        }
    }
}