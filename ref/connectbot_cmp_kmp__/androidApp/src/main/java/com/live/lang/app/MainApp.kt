package com.live.lang.app

import android.app.Application
import com.live.lang.di.NetworkModule
import com.live.lang.di.apiModule

import com.live.lang.di.appInfoModule
import com.live.lang.di.repositoryModule

import com.live.lang.di.viewModelModule
import idv.neo.utils.log.Log
import org.koin.core.context.startKoin

class MainApp : Application() {
    companion object {
        lateinit var instance: MainApp
            private set
    }
    override fun onCreate() {
        super.onCreate()
        Log.init(packageName)
        instance = this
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
}