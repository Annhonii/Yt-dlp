package com.annhonii.dhaara

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        YouTube.init()
        Downloads.init(this)
    }
}
