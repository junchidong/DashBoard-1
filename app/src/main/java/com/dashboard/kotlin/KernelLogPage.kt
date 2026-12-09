package com.dashboard.kotlin

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.ReplacementSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dashboard.kotlin.clashhelper.ClashConfig
import com.dashboard.kotlin.clashhelper.ClashStatus
import com.dashboard.kotlin.clashhelper.WebUiUrlHelper
import com.dashboard.kotlin.databinding.FragmentLogBinding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

@OptIn(DelicateCoroutinesApi::class)
class KernelLogController(
    parent: ViewGroup,
    private val scope: CoroutineScope,
    private val pagerIdleFlow: StateFlow<Boolean>
) {
    private val binding = FragmentLogBinding.inflate(LayoutInflater.from(parent.context), parent, false)
    val rootView: View get() = binding.root

    private val density = parent.context.resources.displayMetrics.density
    // 15sp + Headline6 + tnum + sans-serif-medium 下：第 2 列（级别）与第 3 列（正文）固定垂直基准线
    private val infoColumnPx = 88f * density
    private val payloadColumnPx = 148f * density
    private val minGapPx = 6f * density

    private val logAdapter = DirectLogAdapter()
    private val logLayoutManager = LinearLayoutManager(parent.context).apply {
        isItemPrefetchEnabled = true
        initialPrefetchItemCount = 8
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val pendingLock = Any()
    private val pendingNewestFirst = ArrayDeque<LogLineItem>(MAX_LENGTH)
    private var nextLogId = 1L

    private var webSocket: WebSocket? = null
    private var streamJob: Job? = null
    private var renderJob: Job? = null
    private var activeChannel: Channel<String>? = null

    private val isPageActiveFlow = MutableStateFlow(false)
    private val flushSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var autoStickTop = true
    private var userDragging = false
    @Volatile
    private var destroyed = false

    init {
        binding.logRecycler.apply {
            layoutManager = logLayoutManager
            adapter = logAdapter
            itemAnimator = null
            setHasFixedSize(true)
            setItemViewCacheSize(24)
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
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
    }

    fun setPageActive(active: Boolean) {
        isPageActiveFlow.value = active
        if (active) {
            flushSignal.trySend(Unit)
        }
    }

    fun onHostStart() {
        if (destroyed || streamJob?.isActive == true) return
        startStreaming()
    }

    fun onHostStop() {
        stopStreaming()
    }

    fun onHostDestroy() {
        destroyed = true
        stopStreaming()
        binding.logRecycler.adapter = null
        runCatching { client.dispatcher.executorService.shutdownNow() }
    }

    private suspend fun awaitPagerIdle() {
        if (!pagerIdleFlow.value) {
            pagerIdleFlow.first { it }
        }
    }

    private fun startStreaming() {
        stopStreaming()

        val channel = Channel<String>(
            capacity = CHANNEL_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
        activeChannel = channel

        streamJob = scope.launch(Dispatchers.Default) {
            val consumerJob = launch {
                consumeLogs(channel)
            }
            try {
                while (isActive && !destroyed && activeChannel === channel) {
                    val wsUrl = withContext(Dispatchers.IO) {
                        val endpoint = WebUiUrlHelper.parseController(ClashConfig.extController)
                        val token = WebUiUrlHelper.encodeRfc3986(ClashConfig.secret)
                        val level = WebUiUrlHelper.encodeRfc3986(ClashConfig.logLevel)
                        "ws://${endpoint.originHost}:${endpoint.port}/logs?token=$token&level=$level"
                    }
                    if (!isActive || destroyed || activeChannel !== channel) break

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

                    if (!isActive || destroyed || activeChannel !== channel) break
                    val retryEpoch = ClashStatus.statusEpoch
                    withTimeoutOrNull(RECONNECT_DELAY_MS) {
                        ClashStatus.statusSignal.first { it != retryEpoch }
                    }
                }
            } finally {
                consumerJob.cancel()
            }
        }

        renderJob = scope.launch(Dispatchers.Default) {
            while (isActive && !destroyed) {
                if (pendingCount() == 0) {
                    flushSignal.receiveCatching().getOrNull() ?: break
                }
                if (!isActive || destroyed) break

                if (!isPageActiveFlow.value && logAdapter.itemCount > 0) {
                    withTimeoutOrNull(BG_SYNC_INTERVAL_MS) {
                        isPageActiveFlow.first { it }
                    }
                    if (!isActive || destroyed) break
                }

                awaitPagerIdle()
                if (!isActive || destroyed) break

                val flushed = withContext(Dispatchers.Main) {
                    if (destroyed) return@withContext true
                    if (!pagerIdleFlow.value) return@withContext false
                    val batch = drainPendingBatch()
                    if (batch.isNotEmpty()) {
                        logAdapter.prependBatch(batch, MAX_LENGTH)
                        if (autoStickTop) {
                            logLayoutManager.scrollToPositionWithOffset(0, 0)
                        }
                    }
                    true
                }

                if (!flushed) {
                    flushSignal.trySend(Unit)
                    continue
                }

                if (isPageActiveFlow.value) {
                    delay(UI_REFRESH_INTERVAL_MS)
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
            val parsedBatch = ArrayList<LogLineItem>(16)
            parsedBatch.add(parseLogItem(first))

            var drained = 0
            while (drained < MAX_BATCH_DRAIN) {
                val next = channel.tryReceive().getOrNull() ?: break
                parsedBatch.add(parseLogItem(next))
                drained++
            }

            synchronized(pendingLock) {
                for (item in parsedBatch) {
                    if (pendingNewestFirst.size >= MAX_LENGTH) {
                        pendingNewestFirst.removeLast()
                    }
                    pendingNewestFirst.addFirst(item)
                }
            }
            flushSignal.trySend(Unit)
        }
    }

    private fun pendingCount(): Int = synchronized(pendingLock) { pendingNewestFirst.size }

    private fun drainPendingBatch(): List<LogLineItem> = synchronized(pendingLock) {
        if (pendingNewestFirst.isEmpty()) return emptyList()
        val list = ArrayList<LogLineItem>(pendingNewestFirst)
        pendingNewestFirst.clear()
        list
    }

    /**
     * 使用 org.json.JSONObject 零反射解析，彻底免疫 Release R8 混淆并自动解码 \u003e -> '>'
     */
    private fun parseLogItem(rawLog: String): LogLineItem {
        val obj = runCatching { JSONObject(rawLog) }.getOrNull()
        val type = obj?.optString("type")?.takeIf { it.isNotBlank() } ?: "error"
        val payload = if (obj != null && obj.has("payload") && !obj.isNull("payload")) {
            obj.optString("payload")
        } else {
            rawLog
        }
        val color = levelToColor[type] ?: COLOR_INFO

        val sb = SpannableStringBuilder()
        val tsMatch = reLeadingTimestamp.find(payload)
        if (tsMatch != null) {
            val tsPrefix = tsMatch.value.trimEnd()
            val restPayload = payload.substring(tsMatch.range.last + 1).trimStart()
            sb.append(tsPrefix)

            val tab1Start = sb.length
            sb.append('\t')
            sb.setSpan(
                ExactTabSpan(infoColumnPx, minGapPx),
                tab1Start,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            val typeStart = sb.length
            sb.append(type)
            sb.setSpan(ForegroundColorSpan(color), typeStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), typeStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val tab2Start = sb.length
            sb.append('\t')
            sb.setSpan(
                ExactTabSpan(payloadColumnPx, minGapPx),
                tab2Start,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            sb.append(restPayload)
        } else {
            sb.append(type)
            sb.setSpan(ForegroundColorSpan(color), 0, type.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, type.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val tabStart = sb.length
            sb.append('\t')
            sb.setSpan(
                ExactTabSpan(payloadColumnPx, minGapPx),
                tabStart,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            sb.append(payload)
        }

        return LogLineItem(id = nextLogId++, raw = rawLog, formatted = sb)
    }

    private class ExactTabSpan(
        private val targetColumnPx: Float,
        private val minGapPx: Float
    ) : ReplacementSpan() {
        override fun getSize(
            paint: Paint,
            text: CharSequence,
            start: Int,
            end: Int,
            fm: Paint.FontMetricsInt?
        ): Int {
            if (fm != null) {
                val pfm = paint.fontMetricsInt
                fm.ascent = pfm.ascent
                fm.descent = pfm.descent
                fm.top = pfm.top
                fm.bottom = pfm.bottom
                fm.leading = pfm.leading
            }
            val currentX = paint.measureText(text, 0, start)
            val width = (targetColumnPx - currentX).coerceAtLeast(minGapPx)
            return width.roundToInt()
        }

        override fun draw(
            canvas: Canvas,
            text: CharSequence,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint
        ) {
            // 仅占位推进横向坐标至 targetColumnPx，不绘制可见字符
        }
    }

    companion object {
        private const val MAX_LENGTH = 100
        private const val CHANNEL_CAPACITY = 200
        private const val MAX_BATCH_DRAIN = 200
        private const val UI_REFRESH_INTERVAL_MS = 100L
        private const val BG_SYNC_INTERVAL_MS = 1000L
        private const val RECONNECT_DELAY_MS = 1500L

        private val reLeadingTimestamp = Regex("^\\[[^\\]]+\\]\\s*")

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