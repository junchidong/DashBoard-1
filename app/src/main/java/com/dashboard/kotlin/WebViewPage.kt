package com.dashboard.kotlin

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.ServiceWorkerController
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.fragment.app.Fragment
import com.dashboard.kotlin.MApplication.Companion.KV
import com.dashboard.kotlin.clashhelper.ClashConfig
import com.dashboard.kotlin.clashhelper.ClashStatus
import com.dashboard.kotlin.clashhelper.WebUI
import com.dashboard.kotlin.clashhelper.WebUiUrlHelper
import com.dashboard.kotlin.databinding.FragmentWebviewPageBinding
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(DelicateCoroutinesApi::class)
class WebViewPage : Fragment() {
    private var uploadMessage: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (uploadMessage == null) return@registerForActivityResult

        var results: Array<Uri>? = null

        if (result.resultCode == Activity.RESULT_OK) {
            val dataString = result.data?.dataString
            val clipData = result.data?.clipData

            if (clipData != null) {
                results = Array(clipData.itemCount) { i ->
                    clipData.getItemAt(i).uri
                }
            } else if (dataString != null) {
                results = arrayOf(dataString.toUri())
            }
        }

        uploadMessage?.onReceiveValue(results)
        uploadMessage = null
    }

    private var _binding: FragmentWebviewPageBinding? = null
    private val binding get() = _binding!!
    private val mainHandler = Handler(Looper.getMainLooper())
    private var resetTimeoutRunnable: Runnable? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentWebviewPageBinding.inflate(inflater, container, false)
        return binding.root
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val targetUrl = arguments?.getString("URL")
        val apiBase = arguments?.getString(EXTRA_API_BASE).orEmpty()
        val apiSecret = arguments?.getString(EXTRA_API_SECRET).orEmpty()
        var pendingSetupFingerprint = arguments?.getString(EXTRA_SETUP_FP)
        Log.d("ViewCreated", "WebViewPageViewCreated: $targetUrl")

        val nonBlankUrl = targetUrl?.takeIf { it.isNotBlank() }
        val needCacheReset = nonBlankUrl != null && (
            KV.getBoolean(ClashStatus.KEY_WEBUI_CACHE_DIRTY, false) ||
                !pendingSetupFingerprint.isNullOrBlank()
        )
        val resetOrigin = if (needCacheReset) extractHttpOrigin(nonBlankUrl) else null
        val resetUrlPrefix = resetOrigin?.let { "$it/$WEBUI_RESET_PATH" }
        val resetIntercepted = AtomicBoolean(false)
        val clearHistoryOnFinish = AtomicBoolean(false)
        var mainFrameFailed = false

        runCatching {
            ServiceWorkerController.getInstance().serviceWorkerWebSettings.cacheMode =
                WebSettings.LOAD_NO_CACHE
        }

        fun clearResetTimeout() {
            resetTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            resetTimeoutRunnable = null
        }

        fun fallbackFromResetError(view: WebView?, request: WebResourceRequest?) {
            if (resetUrlPrefix != null &&
                nonBlankUrl != null &&
                request?.isForMainFrame == true &&
                request.url?.toString()?.startsWith(resetUrlPrefix) == true
            ) {
                clearResetTimeout()
                clearHistoryOnFinish.set(true)
                KV.putBoolean(ClashStatus.KEY_WEBUI_CACHE_DIRTY, false)
                view?.loadUrl(nonBlankUrl)
            }
        }

        binding.webView.apply {
            settings.apply {
                javaScriptEnabled = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                domStorageEnabled = true
                databaseEnabled = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            }
            if (needCacheReset) {
                // 在进程内通过官方 API 清理内存与磁盘 HTTP 缓存，避免外部强删目录引起状态不一致
                clearCache(true)
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val url = request?.url?.toString()
                    if (resetUrlPrefix != null &&
                        nonBlankUrl != null &&
                        request?.isForMainFrame == true &&
                        url?.startsWith(resetUrlPrefix) == true &&
                        resetIntercepted.compareAndSet(false, true)
                    ) {
                        clearHistoryOnFinish.set(true)
                        val html = buildResetHtml(nonBlankUrl, apiBase, apiSecret)
                        val headers = mapOf(
                            "Cache-Control" to "no-store, no-cache, must-revalidate",
                            "Pragma" to "no-cache"
                        )
                        return WebResourceResponse(
                            "text/html",
                            "UTF-8",
                            200,
                            "OK",
                            headers,
                            ByteArrayInputStream(html.toByteArray(Charsets.UTF_8))
                        )
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (url != null && (resetUrlPrefix == null || !url.startsWith(resetUrlPrefix))) {
                        mainFrameFailed = false
                        clearResetTimeout()
                        if (needCacheReset) {
                            KV.putBoolean(ClashStatus.KEY_WEBUI_CACHE_DIRTY, false)
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url != null && (resetUrlPrefix == null || !url.startsWith(resetUrlPrefix))) {
                        if (clearHistoryOnFinish.compareAndSet(true, false)) {
                            view?.clearHistory()
                        }
                        if (!mainFrameFailed) {
                            // 仅在目标页面主文档实际加载成功时落盘指纹，避免端口未就绪误跳自动配置
                            pendingSetupFingerprint?.let { fp ->
                                KV.putString(ClashStatus.KEY_WEBUI_SETUP_FP, fp)
                                pendingSetupFingerprint = null
                            }
                        }
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true &&
                        (resetUrlPrefix == null || request.url?.toString()?.startsWith(resetUrlPrefix) != true)
                    ) {
                        mainFrameFailed = true
                    }
                    fallbackFromResetError(view, request)
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    if (request?.isForMainFrame == true &&
                        (resetUrlPrefix == null || request.url?.toString()?.startsWith(resetUrlPrefix) != true)
                    ) {
                        mainFrameFailed = true
                    }
                    fallbackFromResetError(view, request)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: WebChromeClient.FileChooserParams?
                ): Boolean {
                    if (uploadMessage != null) {
                        uploadMessage?.onReceiveValue(null)
                        uploadMessage = null
                    }

                    uploadMessage = filePathCallback

                    val intent = fileChooserParams?.createIntent()
                    if (intent == null) {
                        uploadMessage?.onReceiveValue(null)
                        uploadMessage = null
                        return false
                    }

                    return try {
                        fileChooserLauncher.launch(intent)
                        true
                    } catch (e: Exception) {
                        uploadMessage?.onReceiveValue(null)
                        uploadMessage = null
                        false
                    }
                }
            }
        }

        if (nonBlankUrl != null) {
            if (resetUrlPrefix != null) {
                // 主线程兜底超时：防止 Android 10 旧版 WebView 清理脚本未按预期跳转时卡白屏
                clearResetTimeout()
                val timeoutTask = Runnable {
                    resetTimeoutRunnable = null
                    val b = _binding ?: return@Runnable
                    if (!isAdded) return@Runnable
                    clearHistoryOnFinish.set(true)
                    KV.putBoolean(ClashStatus.KEY_WEBUI_CACHE_DIRTY, false)
                    b.webView.loadUrl(nonBlankUrl)
                }
                resetTimeoutRunnable = timeoutTask
                mainHandler.postDelayed(timeoutTask, RESET_FALLBACK_TIMEOUT_MS)

                // 先在同源但非 /ui/ 作用域下注销旧面板 Service Worker 并清空 CacheStorage，再无痕跳往目标页
                binding.webView.loadUrl("$resetUrlPrefix?ts=${System.currentTimeMillis()}")
            } else {
                if (needCacheReset) {
                    KV.putBoolean(ClashStatus.KEY_WEBUI_CACHE_DIRTY, false)
                }
                binding.webView.loadUrl(nonBlankUrl)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val b = _binding ?: return
        val isNight = (context?.resources?.configuration?.uiMode
            ?.and(Configuration.UI_MODE_NIGHT_MASK)) == Configuration.UI_MODE_NIGHT_YES
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            b.webView.settings.isAlgorithmicDarkeningAllowed = isNight
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            b.webView.settings.forceDark = if (isNight) {
                WebSettings.FORCE_DARK_ON
            } else {
                WebSettings.FORCE_DARK_OFF
            }
        }
    }

    override fun onDestroyView() {
        resetTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        resetTimeoutRunnable = null
        uploadMessage?.onReceiveValue(null)
        uploadMessage = null
        _binding?.webView?.apply {
            stopLoading()
            webViewClient = WebViewClient()
            webChromeClient = null
            (parent as? ViewGroup)?.removeView(this)
            destroy()
        }
        _binding = null
        Log.d("Destroy", "WebViewPageDestroyView")
        super.onDestroyView()
    }

    companion object {
        private const val WEBUI_RESET_PATH = "__dashboard_webui_reset__"
        private const val RESET_FALLBACK_TIMEOUT_MS = 1500L
        private const val EXTRA_SETUP_FP = "SETUP_FP"
        private const val EXTRA_API_BASE = "API_BASE"
        private const val EXTRA_API_SECRET = "API_SECRET"

        /**
         * 提取 HTTP/HTTPS 地址的同源前缀（如 http://127.0.0.1:9090）
         */
        private fun extractHttpOrigin(url: String): String? {
            val uri = Uri.parse(url)
            val scheme = uri.scheme?.lowercase() ?: return null
            val authority = uri.encodedAuthority ?: return null
            if ((scheme != "http" && scheme != "https") || authority.isBlank()) {
                return null
            }
            return "$scheme://$authority"
        }

        /**
         * 生成同源清理页 HTML：注销旧面板遗留的 Service Worker 并清理 CacheStorage 后跳回目标面板
         */
        private fun buildResetHtml(targetUrl: String, apiBase: String, apiSecret: String): String {
            val quotedTarget = JSONObject.quote(targetUrl)
            val quotedApiBase = JSONObject.quote(apiBase)
            val quotedApiSecret = JSONObject.quote(apiSecret)
            return """
                <!doctype html>
                <html>
                <head><meta charset="utf-8"></head>
                <body>
                <script>
                (function () {
                  var target = $quotedTarget;
                  var apiBase = $quotedApiBase;
                  var apiSecret = $quotedApiSecret;
                  var done = false;
                  function go() {
                    if (done) return;
                    done = true;
                    window.location.replace(target);
                  }
                  function normUrl(u) {
                    return typeof u === 'string' ? u.replace(/\/+${'$'}/, '') : '';
                  }
                  function syncLocalSecret() {
                    if (!apiBase || !apiSecret || !window.localStorage) return;
                    var want = normUrl(apiBase);
                    try {
                      var yacdRaw = localStorage.getItem('yacd.haishan.me');
                      if (yacdRaw) {
                        var yacd = JSON.parse(yacdRaw);
                        if (yacd && Array.isArray(yacd.clashAPIConfigs)) {
                          var yChanged = false;
                          for (var i = 0; i < yacd.clashAPIConfigs.length; i++) {
                            var c = yacd.clashAPIConfigs[i];
                            if (c && normUrl(c.baseURL) === want) {
                              if (c.secret !== apiSecret) {
                                c.secret = apiSecret;
                                yChanged = true;
                              }
                              if (yacd.selectedClashAPIConfigIndex !== i) {
                                yacd.selectedClashAPIConfigIndex = i;
                                yChanged = true;
                              }
                              break;
                            }
                          }
                          if (yChanged) localStorage.setItem('yacd.haishan.me', JSON.stringify(yacd));
                        }
                      }
                    } catch (e) {}
                    try {
                      var xdRaw = localStorage.getItem('endpointList');
                      if (xdRaw) {
                        var xdList = JSON.parse(xdRaw);
                        if (Array.isArray(xdList)) {
                          var xChanged = false;
                          for (var j = 0; j < xdList.length; j++) {
                            var ep = xdList[j];
                            if (ep && normUrl(ep.url) === want) {
                              if (ep.secret !== apiSecret) {
                                ep.secret = apiSecret;
                                xChanged = true;
                              }
                              if (ep.id) localStorage.setItem('selectedEndpoint', ep.id);
                              break;
                            }
                          }
                          if (xChanged) localStorage.setItem('endpointList', JSON.stringify(xdList));
                        }
                      }
                    } catch (e) {}
                  }
                  var timer = setTimeout(go, 1500);
                  (async function () {
                    try {
                      syncLocalSecret();
                      if (window.navigator && navigator.serviceWorker) {
                        var regs = await navigator.serviceWorker.getRegistrations();
                        await Promise.all(regs.map(function (r) { return r.unregister(); }));
                      }
                      if (window.caches) {
                        var keys = await caches.keys();
                        await Promise.all(keys.map(function (k) { return caches.delete(k); }));
                      }
                    } catch (e) {
                    } finally {
                      clearTimeout(timer);
                      go();
                    }
                  })();
                })();
                </script>
                </body>
                </html>
            """.trimIndent()
        }
        suspend fun getWebViewBundle(
            context: Context,
            preDetectedPanel: String? = null
        ): Bundle = withContext(Dispatchers.IO) {
            val bundle = Bundle()
            val defaultWebUI = WebUI.Zashboard
            val savedRaw = KV.getString("DB_NAME", defaultWebUI.name) ?: defaultWebUI.name
            val savedWebUI = WebUI.entries.firstOrNull { it.name == savedRaw } ?: defaultWebUI

            val effectivePanel = if (savedWebUI == WebUI.Other) {
                WebUI.Other.name
            } else {
                val candidate = preDetectedPanel?.takeIf {
                    it.isNotBlank() && it != "EMPTY" && it != "UNKNOWN"
                } ?: ClashStatus.detectInstalledWebUI().takeIf {
                    it.isNotBlank() && it != "EMPTY" && it != "UNKNOWN"
                }
                if (candidate != null && WebUI.entries.any { it.name == candidate && it != WebUI.Other }) {
                    candidate
                } else {
                    savedWebUI.name
                }
            }

            val isNight = (context.resources?.configuration?.uiMode
                ?.and(Configuration.UI_MODE_NIGHT_MASK)) == Configuration.UI_MODE_NIGHT_YES
            val theme = if (isNight) "dark" else "light"

            val extController = ClashConfig.extController
            val secret = ClashConfig.secret
            val endpoint = WebUiUrlHelper.parseController(extController)
            val plan = WebUiUrlHelper.buildUrlPlan(
                panelName = effectivePanel,
                customOtherUrl = WebUI.Other.url,
                extController = extController,
                secret = secret,
                theme = theme,
                lastSetupFingerprint = KV.getString(ClashStatus.KEY_WEBUI_SETUP_FP, null),
                cacheDirty = KV.getBoolean(ClashStatus.KEY_WEBUI_CACHE_DIRTY, false)
            )

            bundle.putString("URL", plan.targetUrl)
            bundle.putString(EXTRA_API_BASE, "http://${endpoint.originHost}:${endpoint.port}")
            bundle.putString(EXTRA_API_SECRET, secret)
            plan.setupFingerprint?.let { bundle.putString(EXTRA_SETUP_FP, it) }
            bundle
        }
    }
}
