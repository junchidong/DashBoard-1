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
import androidx.navigation.fragment.NavHostFragment
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    @Volatile
    internal var isLaunchingQsTileWebView: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        val isQsLaunch = savedInstanceState == null && isQsTilePreferencesIntent(intent)
        if (isQsLaunch) {
            isLaunchingQsTileWebView = true
        }
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        val rootView = findViewById<View>(R.id.main_root)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(rootView)

        if (isQsLaunch) {
            findViewById<View>(R.id.fragmentContainerView).visibility = View.INVISIBLE
            handleQsTileIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleQsTileIntent(intent)
    }

    private fun isQsTilePreferencesIntent(targetIntent: Intent?): Boolean {
        if (targetIntent?.action != TileService.ACTION_QS_TILE_PREFERENCES) return false
        val componentName = IntentCompat.getParcelableExtra(
            targetIntent,
            Intent.EXTRA_COMPONENT_NAME,
            ComponentName::class.java
        )
        return componentName?.className == TileButtonService::class.java.name
    }

    private fun handleQsTileIntent(targetIntent: Intent?) {
        if (!isQsTilePreferencesIntent(targetIntent)) return
        val navContainer = findViewById<View>(R.id.fragmentContainerView)
        isLaunchingQsTileWebView = true
        navContainer.visibility = View.INVISIBLE

        // 在协程 IO 中读取控制端口与密钥并构造带参数面板链接，避免主线程读取 ClashConfig
        lifecycleScope.launch {
            try {
                val bundle = WebViewPage.getWebViewBundle(this@MainActivity)
                if (isFinishing || isDestroyed) return@launch
                val navHostFragment =
                    supportFragmentManager.findFragmentById(R.id.fragmentContainerView) as? NavHostFragment
                val navController = navHostFragment?.navController ?: return@launch
                if (navController.currentDestination?.id == R.id.mainPage) {
                    runCatching {
                        navController.navigate(
                            R.id.action_mainPage_to_webViewPage_withoutBackStack,
                            bundle
                        )
                    }
                }
            } finally {
                isLaunchingQsTileWebView = false
                if (!isFinishing && !isDestroyed) {
                    navContainer.visibility = View.VISIBLE
                }
            }
        }
    }
}