package com.vpnaggregator.client

import android.app.Application
import com.vpnaggregator.client.util.LogStore

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        LogStore.log("Приложение запущено")
    }
}
