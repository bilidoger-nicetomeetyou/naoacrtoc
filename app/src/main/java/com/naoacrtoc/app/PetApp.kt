package com.naoacrtoc.app

import android.app.Application
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.CrashMarkerStore

class PetApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashMarkerStore.install(CrashMarkerStore.fileIn(filesDir))
        AppLog.init(this)
        AppLog.i(TAG, "应用启动；native 库由 LlamaBridge 懒加载")
    }

    companion object {
        private const val TAG = "PetApp"
    }
}