package com.dashboard.kotlin

import android.app.Application
import com.dashboard.kotlin.clashhelper.RootShellHelper
import com.tencent.mmkv.MMKV
import com.topjohnwu.superuser.Shell
import java.io.File

class MApplication : Application() {
    companion object {
        lateinit var internalCacheDir: File
        lateinit var KV: MMKV
    }

    init {
        Shell.setDefaultBuilder(RootShellHelper.createBuilder())
        Shell.enableLegacyStderrRedirection = true
    }

    override fun onCreate() {
        super.onCreate()
        internalCacheDir = applicationContext.cacheDir
        MMKV.initialize(applicationContext)
        KV = MMKV.defaultMMKV(MMKV.MULTI_PROCESS_MODE, null)
    }
}