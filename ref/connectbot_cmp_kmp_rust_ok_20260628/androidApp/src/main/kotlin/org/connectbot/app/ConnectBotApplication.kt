package org.connectbot.app

import android.app.Application
import org.connectbot.data.setAppContext

class ConnectBotApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        setAppContext(this)
    }
}
