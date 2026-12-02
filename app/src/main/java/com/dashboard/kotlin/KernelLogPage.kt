package com.dashboard.kotlin

import android.text.TextUtils
import androidx.core.text.HtmlCompat
import androidx.lifecycle.lifecycleScope
import com.dashboard.kotlin.clashhelper.ClashConfig
import com.dashboard.kotlin.clashhelper.WebUiUrlHelper
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener

class KernelLogPage : BaseLogPage() {
    data class WSLog(val type: String?, val payload: String?)

    private val gson = Gson()
    private val client = OkHttpClient()
    private var webSocket: WebSocket? = null
    private var logJob: Job? = null
    private var activeChannel: Channel<String>? = null
    private val logs = ArrayDeque<String>(MAX_LENGTH)

    override fun onResume() {
        super.onResume()
        stopStreaming()

        // 有界通道 + 丢弃最旧积压，防止内核刷屏导致内存与队列雪崩
        val channel = Channel<String>(
            capacity = CHANNEL_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
        activeChannel = channel

        logJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            val wsUrl = withContext(Dispatchers.IO) {
                val endpoint = WebUiUrlHelper.parseController(ClashConfig.extController)
                val token = WebUiUrlHelper.encodeRfc3986(ClashConfig.secret)
                val level = WebUiUrlHelper.encodeRfc3986(ClashConfig.logLevel)
                "ws://${endpoint.originHost}:${endpoint.port}/logs?token=$token&level=$level"
            }
            if (!isActive || activeChannel !== channel) {
                channel.close()
                return@launch
            }
            val request = Request.Builder()
                .url(wsUrl)
                .build()
            webSocket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    channel.trySend(text)
                }
            })
            handleLog(channel)
        }
    }

    override fun onPause() {
        super.onPause()
        stopStreaming()
    }

    override fun onDestroyView() {
        stopStreaming()
        super.onDestroyView()
    }

    override fun onDestroy() {
        stopStreaming()
        client.dispatcher.executorService.shutdownNow()
        super.onDestroy()
    }

    private fun stopStreaming() {
        logJob?.cancel()
        logJob = null
        webSocket?.cancel()
        webSocket = null
        activeChannel?.close()
        activeChannel = null
    }

    private suspend fun handleLog(channel: Channel<String>) {
        renderToMain()
        while (true) {
            val first = channel.receiveCatching().getOrNull() ?: break
            appendRawLog(first)

            // 批量排空当前队列中积压的日志，合并为一次渲染
            var drained = 0
            while (drained < MAX_BATCH_DRAIN) {
                val next = channel.tryReceive().getOrNull() ?: break
                appendRawLog(next)
                drained++
            }

            renderToMain()
            // 节流间隔，保证高频刷屏时主线程始终流畅不 ANR
            delay(UI_REFRESH_INTERVAL_MS)
        }
    }

    private fun appendRawLog(rawLog: String) {
        val parsed = runCatching { gson.fromJson(rawLog, WSLog::class.java) }.getOrNull()
        val type = parsed?.type?.takeIf { it.isNotBlank() } ?: "error"
        val payload = parsed?.payload ?: rawLog
        val safeType = TextUtils.htmlEncode(type)
        val safePayload = TextUtils.htmlEncode(payload)
        val color = levelToColor[type] ?: "#58C3F2"
        val html = "<span style='color:$color'><strong>$safeType</strong></span>" +
            "&nbsp;<span>$safePayload</span><br/>"
        if (logs.size >= MAX_LENGTH) {
            logs.removeLast()
        }
        logs.addFirst(html)
    }

    private suspend fun renderToMain() {
        val snapshotHtml = logs.joinToString("")
        val spanned = HtmlCompat.fromHtml(
            snapshotHtml,
            HtmlCompat.FROM_HTML_MODE_LEGACY
        )
        withContext(Dispatchers.Main) {
            if (!isAdded || view == null) return@withContext
            val b = bindingOrNull ?: return@withContext
            b.logCat.text = spanned
        }
    }

    companion object {
        private const val MAX_LENGTH = 100
        private const val CHANNEL_CAPACITY = 200
        private const val MAX_BATCH_DRAIN = 200
        private const val UI_REFRESH_INTERVAL_MS = 250L

        private val levelToColor = mapOf(
            "info" to "#58C3F2",
            "warning" to "#CC5ABB",
            "error" to "#C11C1C",
            "debug" to "#389D3D",
        )
    }
}