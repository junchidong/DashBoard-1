package com.dashboard.kotlin.clashhelper

import com.dashboard.kotlin.MApplication.Companion.KV

enum class WebUI(
    val downloadUrl: String? = null
) {
    Zashboard("https://github.com/Zephyruso/zashboard/releases/latest/download/dist.zip") {
        override var url: String
            get() = "${ClashConfig.baseURL}/ui/"
            set(_) {}
    },
    `Meta-Yacd`("https://github.com/MetaCubeX/Yacd-meta/archive/refs/heads/gh-pages.zip") {
        override var url: String
            get() = "${ClashConfig.baseURL}/ui/"
            set(_) {}
    },
    MetaCubeXD("https://github.com/MetaCubeX/metacubexd/releases/latest/download/compressed-dist.tgz") {
        override var url: String
            get() = "${ClashConfig.baseURL}/ui/"
            set(_) {}
    },
    Other(null) {
        override var url: String
            get() = KV.getString("Web_UI_Other", "") ?: ""
            set(value) {
                KV.putString("Web_UI_Other", value)
            }
    };

    abstract var url: String
}
