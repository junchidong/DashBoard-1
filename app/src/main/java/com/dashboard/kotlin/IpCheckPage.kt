package com.dashboard.kotlin

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.res.ResourcesCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.dashboard.kotlin.databinding.FragmentIpCheckPageBinding
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

@DelicateCoroutinesApi
class IpCheckPage : Fragment(), SwipeRefreshLayout.OnRefreshListener {

    private var _binding: FragmentIpCheckPageBinding? = null
    private val binding get() = _binding!!

    private var checkJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentIpCheckPageBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.swipeView.setOnRefreshListener(this)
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

    private fun updateWebsiteResult(
        result: String,
        applyText: (FragmentIpCheckPageBinding, String, Int) -> Unit
    ) {
        val b = _binding ?: return
        if (!isAdded) return
        val colorRes = if (result == "无法访问") R.color.orange else R.color.green
        val color = ResourcesCompat.getColor(resources, colorRes, context?.theme)
        applyText(b, result, color)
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
                        "${dataObj.optString("ip")}\n" +
                            "${dataObj.optString("country")} " +
                            "${dataObj.optString("province")} " +
                            "${dataObj.optString("city")} " +
                            "${dataObj.optString("distinct")} " +
                            dataObj.optString("isp")
                    }.getOrDefault("error")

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
                            .ifEmpty { "error" }
                    }.getOrDefault("error")

                    withContext(Dispatchers.Main) {
                        _binding?.layoutIp?.ipipNetResult?.text = tempStr
                    }
                }

                // 3. IP.SB API (国外)
                launch {
                    val tempStr = runCatching {
                        val ipsbObj = JSONObject(fetchText("https://api.ip.sb/geoip"))
                        "${ipsbObj.optString("ip")}\n" +
                            "${ipsbObj.optString("country_code")} ${ipsbObj.optString("organization")}"
                    }.getOrDefault("error")

                    withContext(Dispatchers.Main) {
                        _binding?.layoutIp?.ipSbResult?.text = tempStr
                    }
                }

                // 4. Sukka API + ipinfo.io (国外，已去掉国家码)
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
                    }.getOrDefault("error")

                    withContext(Dispatchers.Main) {
                        _binding?.layoutIp?.sukkaApiGlobalResult?.text = tempStr
                    }
                }

                // 网站访问检测
                launch {
                    val tempStr = checkWebsiteLatency("https://baidu.com/")
                    withContext(Dispatchers.Main) {
                        updateWebsiteResult(tempStr) { b, text, color ->
                            b.layoutWeb.baiduCheck.text = text
                            b.layoutWeb.baiduCheck.setTextColor(color)
                        }
                    }
                }

                launch {
                    val tempStr = checkWebsiteLatency("https://music.163.com/")
                    withContext(Dispatchers.Main) {
                        updateWebsiteResult(tempStr) { b, text, color ->
                            b.layoutWeb.neteaseMusicCheck.text = text
                            b.layoutWeb.neteaseMusicCheck.setTextColor(color)
                        }
                    }
                }

                launch {
                    val tempStr = checkWebsiteLatency("https://github.com/")
                    withContext(Dispatchers.Main) {
                        updateWebsiteResult(tempStr) { b, text, color ->
                            b.layoutWeb.githubCheck.text = text
                            b.layoutWeb.githubCheck.setTextColor(color)
                        }
                    }
                }

                launch {
                    val tempStr = checkWebsiteLatency("https://www.youtube.com/")
                    withContext(Dispatchers.Main) {
                        updateWebsiteResult(tempStr) { b, text, color ->
                            b.layoutWeb.youtubeCheck.text = text
                            b.layoutWeb.youtubeCheck.setTextColor(color)
                        }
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
        binding.layoutIp.sukkaApiResult.text = ""
        binding.layoutIp.ipipNetResult.text = ""
        binding.layoutIp.ipSbResult.text = ""
        binding.layoutIp.sukkaApiGlobalResult.text = ""
        binding.layoutWeb.baiduCheck.text = ""
        binding.layoutWeb.neteaseMusicCheck.text = ""
        binding.layoutWeb.githubCheck.text = ""
        binding.layoutWeb.youtubeCheck.text = ""
        startCheck()
    }
}
