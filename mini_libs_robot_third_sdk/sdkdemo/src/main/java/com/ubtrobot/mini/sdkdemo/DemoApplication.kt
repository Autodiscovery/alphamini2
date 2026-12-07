package com.ubtrobot.mini.sdkdemo

import android.app.Application
import com.ubtrobot.api.WkSdk
import java.util.Locale

class DemoApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        Locale.setDefault(Locale.US)
        // Initialize UBTECH Wukong SDK
        WkSdk.init(this)
    }
}