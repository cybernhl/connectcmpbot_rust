package com.live.lang.ui.splash

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import com.live.lang.event.SplashNavEvent
import com.live.lang.viewmodel.splash.SplashViewModel
import org.jetbrains.compose.resources.painterResource
import com.live.lang.Res
import com.live.lang.compose_multiplatform
import org.koin.compose.koinInject

@Composable
fun SplashScreen(viewModel: SplashViewModel = koinInject(), onNavigateToAnchorList: () -> Unit) {
    val uiState by viewModel.uiState.collectAsState()

    LaunchedEffect(Unit) {
        viewModel.navEvent.collect { event ->
            when (event) {
                is SplashNavEvent.NavigateToAnchorList -> {
                    onNavigateToAnchorList()
                }
            }
        }
    }

     val animatedScale by animateFloatAsState(
         targetValue = uiState.imageScale,
         animationSpec = tween(
             durationMillis = if (uiState.imageScale == 1.0f && uiState.currentImageResource == Res.drawable.compose_multiplatform) {
                 300
             } else {
                 800
             }
         ),
         label = "ImageScaleAnimation"
     )

     Box(
         modifier = Modifier.fillMaxSize(),
         contentAlignment = Alignment.Center
     ) {
         Column(
             horizontalAlignment = Alignment.CenterHorizontally,
             verticalArrangement = Arrangement.Center,
             modifier = Modifier.fillMaxWidth()
         ) {
             if (uiState.isLoadingImage && uiState.currentImageResource == null) {
                 CircularProgressIndicator()
             } else {
                 uiState.currentImageResource?.let { imageRes ->
                     Image(
                         painter = painterResource(imageRes),
                         contentDescription = "Compose Multiplatform Logo",
                         modifier = Modifier.scale(animatedScale)
                     )
                 }
             }

             AnimatedVisibility(visible = true) {
                 Text("Compose : show count down ${uiState.countdownSeconds}")
             }
         }
     }
}