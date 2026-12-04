package com.dashboard.kotlin

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.dashboard.kotlin.databinding.FragmentIpCheckPageBinding
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

@DelicateCoroutinesApi
class IpCheckPage : Fragment(), SwipeRefreshLayout.OnRefreshListener {

    private var _binding: FragmentIpCheckPageBinding? = null
    private val binding get() = _binding!!

    private var checkJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentIpCheckPageBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.swipeView.setOnRefreshListener(this)
        resetPendingIndicators()
        startCheck()
        Log.d("ViewCreated", "ipCheckPageViewCreated")
    }

    private fun fetchText(
        url: String,
        timeoutMs: Int = 10_000,
        userAgent: String? = null
    ): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            if (!userAgent.isNullOrEmpty()) {
                setRequestProperty("User-Agent", userAgent)
            }
        }
        return try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun checkWebsiteLatency(url: String): String {
        return runCatching {
            val start = System.currentTimeMillis()
            val body = fetchText(url, timeoutMs = 10_000)
            if (body.isNotEmpty()) "${System.currentTimeMillis() - start}ms" else "无法访问"
        }.getOrDefault("无法访问")
    }

    /**
     * 按原版图 1 居中样式渲染网站连通性结果：成功仅显示高对比等宽延迟，异常附带警告三角图标。
     */
    private fun applyLatencyStatus(
        iconView: ImageView,
        textView: TextView,
        result: String
    ) {
        val ctx = context ?: return
        val ok = result != "无法访问"
        textView.text = result
        if (ok) {
            iconView.visibility = View.GONE
            textView.setTextColor(ContextCompat.getColor(ctx, R.color.signal_active_text))
        } else {
            iconView.setImageResource(R.drawable.ic_warning_triangle)
            iconView.visibility = View.VISIBLE
            textView.setTextColor(ContextCompat.getColor(ctx, R.color.signal_danger_text))
        }
    }

    private fun resetPendingIndicators() {
        val ctx = context ?: return
        val pendingColor = ContextCompat.getColor(ctx, R.color.text_secondary)

        binding.layoutIp.run {
            sukkaApiResult.text = "检测中…"
            ipipNetResult.text = "检测中…"
            ipSbResult.text = "检测中…"
            sukkaApiGlobalResult.text = "检测中…"
        }
        binding.layoutWeb.run {
            listOf(
                baiduIcon to baiduCheck,
                neteaseIcon to neteaseMusicCheck,
                githubIcon to githubCheck,
                youtubeIcon to youtubeCheck
            ).forEach { (iv, tv) ->
                iv.visibility = View.GONE
                tv.text = "检测中…"
                tv.setTextColor(pendingColor)
            }
        }
    }

    private fun startCheck() {
        checkJob?.cancel()
        binding.swipeView.isRefreshing = true

        checkJob = lifecycleScope.launch(Dispatchers.IO) {
            supervisorScope {
                // 1. SpeedTest (国内)
                launch {
                    val tempStr = runCatching {
                        val rootObj = JSONObject(fetchText("https://nodes-api.speedtest.cn/ip"))
                        val dataObj = rootObj.getJSONObject("data")
                        val ip = dataObj.optString("ip")
                        val region = listOf(
                            dataObj.optString("country"),
                            dataObj.optString("province"),
                            dataObj.optString("city"),
                            dataObj.optString("distinct"),
                            dataObj.optString("isp")
                        ).filter { it.isNotBlank() }.joinToString(" ")
                        if (region.isNotEmpty()) "$ip\n$region" else ip
                    }.getOrDefault("查询失败")

                    withContext(Dispatchers.Main) {
                        _binding?.layoutIp?.sukkaApiResult?.text = tempStr
                    }
                }

                // 2. IPIP.NET (国内)
                launch {
                    val tempStr = runCatching {
                        fetchText("https://myip.ipip.net")
                            .replace("当前 IP：", "")
                            .replace("来自于：", "\n")
                            .trim()
                            .ifEmpty { "查询失败" }
                    }.getOrDefault("查询失败")

                    withContext(Dispatchers.Main) {
                        _binding?.layoutIp?.ipipNetResult?.text = tempStr
                    }
                }

                // 3. IP.SB API (国外)
                launch {
                    val tempStr = runCatching {
                        val ipsbObj = JSONObject(fetchText("https://api.ip.sb/geoip"))
                        val ip = ipsbObj.optString("ip")
                        val region = listOf(
                            ipsbObj.optString("country_code"),
                            ipsbObj.optString("organization")
                        ).filter { it.isNotBlank() }.joinToString(" ")
                        if (region.isNotEmpty()) "$ip\n$region" else ip
                    }.getOrDefault("查询失败")

                    withContext(Dispatchers.Main) {
                        _binding?.layoutIp?.ipSbResult?.text = tempStr
                    }
                }

                // 4. Sukka API + ipinfo.io (国外)
                launch {
                    val tempStr = runCatching {
                        val trace = fetchText("https://ip.skk.moe/cdn-cgi/trace")
                        val ipSkkRip = trace.lineSequence()
                            .firstOrNull { it.startsWith("ip=") }
                            ?.removePrefix("ip=")
                            ?.trim()
                            .orEmpty()
                        if (ipSkkRip.isEmpty()) error("empty ip")

                        runCatching {
                            val text = fetchText(
                                url = "https://ipinfo.io/$ipSkkRip/json/",
                                userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_5) AppleWebKit/537.36 " +
                                    "(KHTML, like Gecko) Chrome/91.0.4472.101 Safari/537.36"
                            )
                            val ipInfoObj = JSONObject(text)
                            val info = listOf(
                                ipInfoObj.optString("city"),
                                ipInfoObj.optString("org")
                            ).filter { it.isNotBlank() }.joinToString(" ")

                            if (info.isNotEmpty()) "$ipSkkRip\n$info" else ipSkkRip
                        }.onFailure {
                            Log.e("TAG", "startCheck: $it")
                        }.getOrDefault(ipSkkRip)
                    }.getOrDefault("查询失败")

                    withContext(Dispatchers.Main) {
                        _binding?.layoutIp?.sukkaApiGlobalResult?.text = tempStr
                    }
                }

                // 网站访问检测
                launch {
                    val res = checkWebsiteLatency("https://baidu.com/")
                    withContext(Dispatchers.Main) {
                        val b = _binding ?: return@withContext
                        if (!isAdded) return@withContext
                        applyLatencyStatus(b.layoutWeb.baiduIcon, b.layoutWeb.baiduCheck, res)
                    }
                }

                launch {
                    val res = checkWebsiteLatency("https://music.163.com/")
                    withContext(Dispatchers.Main) {
                        val b = _binding ?: return@withContext
                        if (!isAdded) return@withContext
                        applyLatencyStatus(b.layoutWeb.neteaseIcon, b.layoutWeb.neteaseMusicCheck, res)
                    }
                }

                launch {
                    val res = checkWebsiteLatency("https://github.com/")
                    withContext(Dispatchers.Main) {
                        val b = _binding ?: return@withContext
                        if (!isAdded) return@withContext
                        applyLatencyStatus(b.layoutWeb.githubIcon, b.layoutWeb.githubCheck, res)
                    }
                }

                launch {
                    val res = checkWebsiteLatency("https://www.youtube.com/")
                    withContext(Dispatchers.Main) {
                        val b = _binding ?: return@withContext
                        if (!isAdded) return@withContext
                        applyLatencyStatus(b.layoutWeb.youtubeIcon, b.layoutWeb.youtubeCheck, res)
                    }
                }
            }

            withContext(Dispatchers.Main) {
                _binding?.swipeView?.isRefreshing = false
            }
        }
    }

    override fun onDestroyView() {
        checkJob?.cancel()
        checkJob = null
        _binding = null
        Log.d("ViewDestroy", "ipCheckPageDestroyView")
        super.onDestroyView()
    }

    override fun onRefresh() {
        resetPendingIndicators()
        startCheck()
    }
}
