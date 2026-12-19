package com.tvfileserver

import android.app.Application
import com.tvfileserver.model.AppConfig

class TvFileServerApp : Application() {
    lateinit var config: AppConfig
        private set

    override fun onCreate() {
        super.onCreate()
        config = AppConfig(this)
    }
}
