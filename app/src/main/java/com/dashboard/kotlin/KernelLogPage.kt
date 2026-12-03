package com.dashboard.kotlin

import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.dashboard.kotlin.clashhelper.ClashConfig
import com.dashboard.kotlin.clashhelper.ClashStatus
import com.dashboard.kotlin.clashhelper.WebUiUrlHelper
import com.google.gson.Gson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(DelicateCoroutinesApi::class)
class KernelLogPage : BaseLogPage() {
    data class WSLog(val type: String?, val payload: String?)

    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val logsLock = Any()
    private val logs = ArrayDeque<LogLineItem>(MAX_LENGTH)
    private var nextLogId = 1L

    private var webSocket: WebSocket? = null
    private var streamJob: Job? = null
    private var renderJob: Job? = null
    private var activeChannel: Channel<String>? = null

    private val isPageResumed = MutableStateFlow(false)
    private val hasPendingUpdate = AtomicBoolean(false)
    private val updateSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var autoStickTop = true
    private var userDragging = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.logRecycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                when (newState) {
                    RecyclerView.SCROLL_STATE_DRAGGING -> userDragging = true
                    RecyclerView.SCROLL_STATE_IDLE -> {
                        if (!recyclerView.canScrollVertically(-1)) {
                            autoStickTop = true
                        }
                        userDragging = false
                    }
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (userDragging && dy != 0) {
                    autoStickTop = !recyclerView.canScrollVertically(-1)
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        startStreaming()
    }

    override fun onResume() {
        super.onResume()
        isPageResumed.value = true
        hasPendingUpdate.set(true)
        updateSignal.trySend(Unit)
    }

    override fun onPause() {
        isPageResumed.value = false
        super.onPause()
    }

    override fun onStop() {
        isPageResumed.value = false
        stopStreaming()
        super.onStop()
    }

    override fun onDestroyView() {
        isPageResumed.value = false
        stopStreaming()
        super.onDestroyView()
    }

    override fun onDestroy() {
        stopStreaming()
        client.dispatcher.executorService.shutdownNow()
        super.onDestroy()
    }

    private fun startStreaming() {
        if (streamJob?.isActive == true) return
        stopStreaming()

        val channel = Channel<String>(
            capacity = CHANNEL_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
        activeChannel = channel

        // 1. 后台常驻采集与自动重连（仅 App 前台处于 STARTED 时运行，退后台自动断开）
        streamJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            val consumerJob = launch {
                consumeLogs(channel)
            }
            try {
                while (isActive && activeChannel === channel) {
                    val wsUrl = withContext(Dispatchers.IO) {
                        val endpoint = WebUiUrlHelper.parseController(ClashConfig.extController)
                        val token = WebUiUrlHelper.encodeRfc3986(ClashConfig.secret)
                        val level = WebUiUrlHelper.encodeRfc3986(ClashConfig.logLevel)
                        "ws://${endpoint.originHost}:${endpoint.port}/logs?token=$token&level=$level"
                    }
                    if (!isActive || activeChannel !== channel) break

                    val closedSignal = CompletableDeferred<Unit>()
                    val request = Request.Builder().url(wsUrl).build()
                    val ws = client.newWebSocket(request, object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            channel.trySend(text)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            closedSignal.complete(Unit)
                        }

                        override fun onFailure(
                            webSocket: WebSocket,
                            t: Throwable,
                            response: Response?
                        ) {
                            closedSignal.complete(Unit)
                        }
                    })
                    webSocket = ws

                    val seenEpoch = ClashStatus.statusEpoch
                    val statusWatchJob = launch {
                        ClashStatus.statusSignal.first { it != seenEpoch }
                        closedSignal.complete(Unit)
                    }
                    try {
                        closedSignal.await()
                    } finally {
                        statusWatchJob.cancel()
                        if (webSocket === ws) {
                            webSocket = null
                        }
                        runCatching { ws.cancel() }
                    }

                    if (!isActive || activeChannel !== channel) break
                    val retryEpoch = ClashStatus.statusEpoch
                    withTimeoutOrNull(RECONNECT_DELAY_MS) {
                        ClashStatus.statusSignal.first { it != retryEpoch }
                    }
                }
            } finally {
                consumerJob.cancel()
            }
        }

        // 2. 独立渲染协程：滑动期间严格冻结，静止后立即同步最新快照
        renderJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            while (isActive) {
                if (!hasPendingUpdate.getAndSet(false)) {
                    updateSignal.receiveCatching().getOrNull() ?: break
                    hasPendingUpdate.set(false)
                }

                awaitPagerIdle()
                if (!isActive) break

                val resumed = isPageResumed.value
                val shouldRender = resumed || logAdapter.itemCount == 0
                if (shouldRender) {
                    renderToMain()
                    delay(if (resumed) UI_REFRESH_INTERVAL_MS else BG_SYNC_INTERVAL_MS)
                } else {
                    // 非当前页低频空闲预同步，确保滑入第 3 页瞬间即可看到最新日志
                    val wokeByResume = withTimeoutOrNull(BG_SYNC_INTERVAL_MS) {
                        isPageResumed.first { it }
                        true
                    } == true
                    awaitPagerIdle()
                    if (!isActive) break
                    if (wokeByResume || hasPendingUpdate.getAndSet(false) || logAdapter.itemCount != getLogCount()) {
                        renderToMain()
                    }
                }
            }
        }
    }

    private fun stopStreaming() {
        streamJob?.cancel()
        streamJob = null
        renderJob?.cancel()
        renderJob = null
        webSocket?.cancel()
        webSocket = null
        activeChannel?.close()
        activeChannel = null
    }

    private suspend fun consumeLogs(channel: Channel<String>) {
        while (true) {
            val first = channel.receiveCatching().getOrNull() ?: break
            appendRawLog(first)

            var drained = 0
            while (drained < MAX_BATCH_DRAIN) {
                val next = channel.tryReceive().getOrNull() ?: break
                appendRawLog(next)
                drained++
            }

            hasPendingUpdate.set(true)
            updateSignal.trySend(Unit)
        }
    }

    private fun getLogCount(): Int = synchronized(logsLock) { logs.size }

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

        synchronized(logsLock) {
            if (logs.size >= MAX_LENGTH) {
                logs.removeLast()
            }
            logs.addFirst(LogLineItem(id = nextLogId++, raw = rawLog, formatted = sb))
        }
    }

    private suspend fun renderToMain() {
        val snapshot = synchronized(logsLock) { logs.toList() }
        withContext(Dispatchers.Main) {
            if (!isAdded || view == null || bindingOrNull == null) return@withContext
            val stickTop = autoStickTop
            logAdapter.submitList(snapshot) {
                if (stickTop && snapshot.isNotEmpty() && isAdded && bindingOrNull != null) {
                    logLayoutManager.scrollToPositionWithOffset(0, 0)
                }
            }
        }
    }

    companion object {
        private const val MAX_LENGTH = 100
        private const val CHANNEL_CAPACITY = 200
        private const val MAX_BATCH_DRAIN = 200
        private const val UI_REFRESH_INTERVAL_MS = 120L
        private const val BG_SYNC_INTERVAL_MS = 1200L
        private const val RECONNECT_DELAY_MS = 1500L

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