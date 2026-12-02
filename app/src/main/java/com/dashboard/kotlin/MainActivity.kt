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
    override fun onCreate(savedInstanceState: Bundle?) {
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

        if (savedInstanceState == null) {
            handleQsTileIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleQsTileIntent(intent)
    }

    private fun handleQsTileIntent(targetIntent: Intent?) {
        if (targetIntent?.action != TileService.ACTION_QS_TILE_PREFERENCES) return
        val componentName = IntentCompat.getParcelableExtra(
            targetIntent,
            Intent.EXTRA_COMPONENT_NAME,
            ComponentName::class.java
        )

        if (componentName?.className == TileButtonService::class.java.name) {
            // 在协程 IO 中读取控制端口与密钥并构造带参数面板链接，避免主线程读取 ClashConfig
            lifecycleScope.launch {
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
            }
        }
    }
}