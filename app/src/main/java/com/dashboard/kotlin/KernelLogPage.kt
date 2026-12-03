package com.dashboard.kotlin

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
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
    private val logs = ArrayDeque<LogLineItem>(MAX_LENGTH)
    private var nextLogId = 1L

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
            // 等待 ViewPager2 翻页动画完全静止后再建连与更新列表，保证 100% 丝滑不掉帧
            awaitPagerIdle()
            if (!isActive || activeChannel !== channel) {
                channel.close()
                return@launch
            }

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
        if (logs.isNotEmpty() && logAdapter.itemCount == 0) {
            renderToMain()
        }
        while (true) {
            val first = channel.receiveCatching().getOrNull() ?: break
            appendRawLog(first)

            // 批量排空当前队列中积压的日志，合并为一次列表差异提交
            var drained = 0
            while (drained < MAX_BATCH_DRAIN) {
                val next = channel.tryReceive().getOrNull() ?: break
                appendRawLog(next)
                drained++
            }

            awaitPagerIdle()
            renderToMain()
            delay(UI_REFRESH_INTERVAL_MS)
        }
    }

    private fun appendRawLog(rawLog: String) {
        val parsed = runCatching { gson.fromJson(rawLog, WSLog::class.java) }.getOrNull()
        val type = parsed?.type?.takeIf { it.isNotBlank() } ?: "error"
        val payload = parsed?.payload ?: rawLog
        val color = levelToColor[type] ?: COLOR_INFO

        val sb = SpannableStringBuilder()
        sb.append(type)
        sb.setSpan(ForegroundColorSpan(color), 0, type.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, type.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append('\u00A0')
        sb.append(payload)

        if (logs.size >= MAX_LENGTH) {
            logs.removeLast()
        }
        logs.addFirst(LogLineItem(id = nextLogId++, raw = rawLog, formatted = sb))
    }

    private suspend fun renderToMain() {
        val snapshot = logs.toList()
        withContext(Dispatchers.Main) {
            if (!isAdded || view == null || bindingOrNull == null) return@withContext
            val stickTop = isRecyclerNearTop()
            logAdapter.submitList(snapshot) {
                val b = bindingOrNull ?: return@submitList
                if (stickTop && snapshot.isNotEmpty() && isAdded) {
                    b.logRecycler.scrollToPosition(0)
                }
            }
        }
    }

    companion object {
        private const val MAX_LENGTH = 100
        private const val CHANNEL_CAPACITY = 200
        private const val MAX_BATCH_DRAIN = 200
        private const val UI_REFRESH_INTERVAL_MS = 250L

        private const val COLOR_INFO = 0xFF58C3F2.toInt()
        private const val COLOR_WARN = 0xFFCC5ABB.toInt()
        private const val COLOR_ERR = 0xFFC11C1C.toInt()
        private const val COLOR_DEBUG = 0xFF389D3D.toInt()

        private val levelToColor = mapOf(
            "info" to COLOR_INFO,
            "warning" to COLOR_WARN,
            "error" to COLOR_ERR,
            "debug" to COLOR_DEBUG,
        )
    }
}