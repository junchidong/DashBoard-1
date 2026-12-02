package com.dashboard.kotlin

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.service.quicksettings.TileService
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.dashboard.kotlin.MApplication.Companion.KV
import com.dashboard.kotlin.clashhelper.ClashStatus
import com.dashboard.kotlin.clashhelper.RootShellHelper
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(DelicateCoroutinesApi::class)
class QsTileWebViewActivity : AppCompatActivity() {

    private var loadJob: Job? = null
    private var lastUrl: String? = null
    private var lastSecret: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!isAllowedTileIntent(intent)) {
            finish()
            return
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_qs_tile_webview)

        val rootView = findViewById<View>(R.id.qs_root)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(rootView)

        if (savedInstanceState == null ||
            supportFragmentManager.findFragmentById(R.id.qs_webview_container) == null
        ) {
            loadWebViewPanel()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!isAllowedTileIntent(intent)) return
        loadWebViewPanel()
    }

    private fun isAllowedTileIntent(targetIntent: Intent?): Boolean {
        if (targetIntent?.action != TileService.ACTION_QS_TILE_PREFERENCES) return false
        val componentName = IntentCompat.getParcelableExtra(
            targetIntent,
            Intent.EXTRA_COMPONENT_NAME,
            ComponentName::class.java
        )
        return componentName == null || componentName.className == TileButtonService::class.java.name
    }

    private fun loadWebViewPanel() {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val bundle = withContext(Dispatchers.IO) {
                RootShellHelper.ensureRootShell(forceVerify = false)
                WebViewPage.getWebViewBundle(this@QsTileWebViewActivity)
            }
            if (isFinishing || isDestroyed) return@launch

            val newUrl = bundle.getString("URL")
            val newSecret = bundle.getString("API_SECRET")
            val needReset = KV.getBoolean(ClashStatus.KEY_WEBUI_CACHE_DIRTY, false) ||
                !bundle.getString("SETUP_FP").isNullOrBlank()
            val existing = supportFragmentManager.findFragmentById(R.id.qs_webview_container) as? WebViewPage
            val curUrl = lastUrl ?: existing?.arguments?.getString("URL")
            val curSecret = lastSecret ?: existing?.arguments?.getString("API_SECRET")

            if (existing != null && !needReset && newUrl == curUrl && newSecret == curSecret) {
                lastUrl = curUrl
                lastSecret = curSecret
                return@launch
            }

            lastUrl = newUrl
            lastSecret = newSecret

            val fragment = WebViewPage().apply {
                arguments = bundle
            }
            val tx = supportFragmentManager.beginTransaction()
                .replace(R.id.qs_webview_container, fragment)
            if (!supportFragmentManager.isStateSaved) {
                tx.commitNow()
            } else {
                tx.commitAllowingStateLoss()
            }
        }
    }
}