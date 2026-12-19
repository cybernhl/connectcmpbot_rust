package com.live.lang.anchor

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import chaintech.videoplayer.util.LocalWindowState
import com.live.lang.UIShow
import com.live.lang.di.NetworkModule
import com.live.lang.di.apiModule
import com.live.lang.di.appInfoModule
import com.live.lang.di.repositoryModule
import com.live.lang.di.viewModelModule
import org.koin.core.context.startKoin
import idv.neo.utils.log.Log

fun main() {
    application {
        Log.init("Desktop")
        initKoin()
        val windowState = rememberWindowState(width = 900.dp, height = 700.dp)
        CompositionLocalProvider(LocalWindowState provides windowState) {
            Window(
                title = "HotAnchors",
                onCloseRequest = {
                    exitApplication()
                },
            ) {
                UIShow()
            }
        }
    }
}

private fun initKoin() {
    startKoin {
        modules(
            appInfoModule,
            NetworkModule,
            apiModule,
            repositoryModule,
            viewModelModule
        )
    }
}
