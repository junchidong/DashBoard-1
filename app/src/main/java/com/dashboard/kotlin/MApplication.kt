package com.dashboard.kotlin

import android.app.Application
import com.tencent.mmkv.MMKV
import com.topjohnwu.superuser.Shell
import java.io.File

class MApplication : Application() {
    companion object {
        lateinit var internalCacheDir: File
        lateinit var KV: MMKV
    }

    init {
        Shell.setDefaultBuilder(
            Shell.Builder.create()
                .setInitializers(Shell.Initializer::class.java)
        )
        Shell.enableLegacyStderrRedirection = true
    }

    override fun onCreate() {
        super.onCreate()
        internalCacheDir = applicationContext.cacheDir
        MMKV.initialize(applicationContext)
        KV = MMKV.defaultMMKV(MMKV.MULTI_PROCESS_MODE, null)
    }
}