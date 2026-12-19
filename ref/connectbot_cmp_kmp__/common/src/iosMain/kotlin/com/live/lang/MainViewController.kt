package com.live.lang

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.ComposeUIViewController
import com.live.lang.di.NetworkModule
import com.live.lang.di.apiModule
import com.live.lang.di.appInfoModule
import com.live.lang.di.repositoryModule
import com.live.lang.di.viewModelModule
import idv.neo.utils.log.Log
import org.koin.core.context.startKoin

public fun MainViewController() = ComposeUIViewController {
    Log.init("iOS")
    startKoin {
        modules(
            appInfoModule,
            NetworkModule,
            apiModule,
            repositoryModule,
            viewModelModule
        )
    }
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
            ) {
                UIShow()
                //App()
            }
        }
    }
}

