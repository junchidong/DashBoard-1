package com.dashboard.kotlin

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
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
import java.util.Locale
import java.util.concurrent.TimeUnit

@OptIn(DelicateCoroutinesApi::class)
class KernelLogController(
    parent: ViewGroup,
    private val scope: CoroutineScope,
    private val pagerIdleFlow: StateFlow<Boolean>
) {
    private val ctx: Context = parent.context
    private val binding = FragmentLogBinding.inflate(LayoutInflater.from(ctx), parent, false)
    val rootView: View get() = binding.root

    private val logAdapter = DirectLogAdapter()
    private val logLayoutManager = LinearLayoutManager(ctx).apply {
        isItemPrefetchEnabled = true
        initialPrefetchItemCount = 8
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val pendingLock = Any()
    private val historyNewestFirst = ArrayDeque<RawKernelEntry>(MAX_LENGTH)
    private val pendingNewestFirst = ArrayDeque<LogLineItem>(MAX_LENGTH)
    private var nextLogId = 1L

    private var webSocket: WebSocket? = null
    private var streamJob: Job? = null
    private var renderJob: Job? = null
    private var activeChannel: Channel<String>? = null

    private val isPageActiveFlow = MutableStateFlow(false)
    private val flushSignal = Channel<Unit>(Channel.CONFLATED)

    private var lastNightFlag: Boolean = UiKit.isDarkMode(ctx)
    private var levelColors: Map<String, Int> = resolveLevelColors(ctx)

    @Volatile
    private var filterQuery: String = ""
    @Volatile
    private var autoFollowPref = true
    @Volatile
    private var autoStickTop = true
    private var userDragging = false
    @Volatile
    private var destroyed = false

    private data class RawKernelEntry(
        val id: Long,
        val type: String,
        val payload: String,
        val raw: String
    )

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
                            if (autoFollowPref && !recyclerView.canScrollVertically(-1)) {
                                autoStickTop = true
                            }
                            userDragging = false
                        }
                    }
                }

                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (userDragging && dy != 0) {
                        autoStickTop = autoFollowPref && !recyclerView.canScrollVertically(-1)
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

    fun setAutoFollow(enabled: Boolean) {
        autoFollowPref = enabled
        autoStickTop = enabled
        if (enabled && logAdapter.itemCount > 0) {
            logLayoutManager.scrollToPositionWithOffset(0, 0)
        }
    }

    fun setFilterQuery(query: String) {
        val next = query.trim()
        if (filterQuery == next) return
        filterQuery = next
        rebuildVisibleHistory()
    }

    fun refreshThemeColors() {
        val curNight = UiKit.isDarkMode(ctx)
        if (curNight != lastNightFlag) {
            lastNightFlag = curNight
            levelColors = resolveLevelColors(ctx)
            rebuildVisibleHistory()
        }
    }

    private fun rebuildVisibleHistory() {
        if (destroyed) return
        val qLower = filterQuery.lowercase(Locale.ROOT)
        val snapshot = synchronized(pendingLock) {
            historyNewestFirst.toList()
        }
        val items = ArrayList<LogLineItem>(snapshot.size)
        for (entry in snapshot) {
            if (qLower.isEmpty() ||
                entry.type.lowercase(Locale.ROOT).contains(qLower) ||
                entry.payload.lowercase(Locale.ROOT).contains(qLower)
            ) {
                items.add(formatEntry(entry))
            }
        }
        logAdapter.replaceAll(items)
        if (autoStickTop && items.isNotEmpty()) {
            logLayoutManager.scrollToPositionWithOffset(0, 0)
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
            val parsedBatch = ArrayList<RawKernelEntry>(16)
            parsedBatch.add(parseRawEntry(first))

            var drained = 0
            while (drained < MAX_BATCH_DRAIN) {
                val next = channel.tryReceive().getOrNull() ?: break
                parsedBatch.add(parseRawEntry(next))
                drained++
            }

            val qLower = filterQuery.lowercase(Locale.ROOT)
            synchronized(pendingLock) {
                for (entry in parsedBatch) {
                    if (historyNewestFirst.size >= MAX_LENGTH) {
                        historyNewestFirst.removeLast()
                    }
                    historyNewestFirst.addFirst(entry)

                    if (qLower.isEmpty() ||
                        entry.type.lowercase(Locale.ROOT).contains(qLower) ||
                        entry.payload.lowercase(Locale.ROOT).contains(qLower)
                    ) {
                        if (pendingNewestFirst.size >= MAX_LENGTH) {
                            pendingNewestFirst.removeLast()
                        }
                        pendingNewestFirst.addFirst(formatEntry(entry))
                    }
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

    private fun parseRawEntry(rawLog: String): RawKernelEntry {
        val obj = runCatching { JSONObject(rawLog) }.getOrNull()
        val type = obj?.optString("type")?.takeIf { it.isNotBlank() } ?: "error"
        val payload = if (obj != null && obj.has("payload") && !obj.isNull("payload")) {
            obj.optString("payload")
        } else {
            rawLog
        }
        return RawKernelEntry(id = nextLogId++, type = type, payload = payload, raw = rawLog)
    }

    private fun formatEntry(entry: RawKernelEntry): LogLineItem {
        val color = levelColors[entry.type] ?: levelColors["info"] ?: ContextCompat.getColor(ctx, R.color.log_info)
        val sb = SpannableStringBuilder()
        sb.append(entry.type)
        sb.setSpan(ForegroundColorSpan(color), 0, entry.type.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, entry.type.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append('\u00A0')
        sb.append(entry.payload)
        return LogLineItem(id = entry.id, raw = entry.raw, formatted = sb)
    }

    companion object {
        private const val MAX_LENGTH = 100
        private const val CHANNEL_CAPACITY = 200
        private const val MAX_BATCH_DRAIN = 200
        private const val UI_REFRESH_INTERVAL_MS = 100L
        private const val BG_SYNC_INTERVAL_MS = 1000L
        private const val RECONNECT_DELAY_MS = 1500L

        private fun resolveLevelColors(context: Context): Map<String, Int> = mapOf(
            "info" to ContextCompat.getColor(context, R.color.log_info),
            "warning" to ContextCompat.getColor(context, R.color.log_warn),
            "error" to ContextCompat.getColor(context, R.color.log_error),
            "debug" to ContextCompat.getColor(context, R.color.log_debug)
        )
    }
}
