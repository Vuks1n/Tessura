package com.tessura.mobile

import android.app.Application
import com.tessura.mobile.core.TessuraCore

/** Starts the core with the process, so an alarm or the keep-alive service finds it running. */
class TessuraApp : Application() {
    override fun onCreate() {
        super.onCreate()
        TessuraCore.get(this)
    }
}
