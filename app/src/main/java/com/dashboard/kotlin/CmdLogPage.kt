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
import com.dashboard.kotlin.MApplication.Companion.KV
import com.dashboard.kotlin.clashhelper.ClashConfig
import com.dashboard.kotlin.clashhelper.ClashStatus
import com.dashboard.kotlin.databinding.FragmentLogBinding
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@DelicateCoroutinesApi
class CmdLogController(
    parent: ViewGroup,
    private val scope: CoroutineScope,
    private val pagerIdleFlow: StateFlow<Boolean>
) {
    private val ctx: Context = parent.context
    private val appCtx: Context = ctx.applicationContext
    private val binding = FragmentLogBinding.inflate(LayoutInflater.from(ctx), parent, false)
    val rootView: View get() = binding.root

    private val logAdapter = DirectLogAdapter()
    private val logLayoutManager = LinearLayoutManager(ctx).apply {
        isItemPrefetchEnabled = true
        initialPrefetchItemCount = 8
    }

    private val isPageActiveFlow = MutableStateFlow(false)
    private var readLogJob: Job? = null
    private var lastClashV: String = ""
    private var lastLogLines: List<String> = emptyList()
    private var lastRenderedLabelVer: Int = -1
    private var lastNightFlag: Boolean = UiKit.isDarkMode(ctx)
    private var palette: LogPalette = resolvePalette(ctx)
    private val lineFormatCache = HashMap<String, CharSequence>(256)

    @Volatile
    private var filterQuery: String = ""
    @Volatile
    private var autoFollowPref = true
    @Volatile
    private var autoStickBottom = true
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
                            if (autoFollowPref && !recyclerView.canScrollVertically(1)) {
                                autoStickBottom = true
                            }
                            userDragging = false
                        }
                    }
                }

                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (userDragging && dy != 0) {
                        autoStickBottom = autoFollowPref && !recyclerView.canScrollVertically(1)
                    }
                }
            })
        }
    }

    fun setPageActive(active: Boolean) {
        isPageActiveFlow.value = active
    }

    fun setAutoFollow(enabled: Boolean) {
        autoFollowPref = enabled
        autoStickBottom = enabled
        if (enabled && logAdapter.itemCount > 0) {
            logLayoutManager.scrollToPositionWithOffset(logAdapter.itemCount - 1, 0)
        }
    }

    fun setFilterQuery(query: String) {
        val next = query.trim()
        if (filterQuery == next) return
        filterQuery = next
        rerenderCachedLines()
    }

    fun refreshThemeColors() {
        val curNight = UiKit.isDarkMode(ctx)
        if (curNight != lastNightFlag) {
            lastNightFlag = curNight
            palette = resolvePalette(ctx)
            lineFormatCache.clear()
            rerenderCachedLines()
        }
    }

    private fun rerenderCachedLines() {
        if (destroyed) return
        scope.launch(Dispatchers.Default) {
            val curLabelVer = labelCacheVersion.get()
            val pal = palette
            val q = filterQuery
            val items = buildLogItems(lastClashV, lastLogLines, curLabelVer, pal, q)
            withContext(Dispatchers.Main) {
                if (destroyed) return@withContext
                logAdapter.replaceAll(items)
                if (autoStickBottom && items.isNotEmpty()) {
                    logLayoutManager.scrollToPositionWithOffset(items.lastIndex, 0)
                }
            }
        }
    }

    fun onHostStart() {
        if (destroyed || readLogJob?.isActive == true) return
        startPolling()
    }

    fun onHostStop() {
        readLogJob?.cancel()
        readLogJob = null
    }

    fun onHostDestroy() {
        destroyed = true
        readLogJob?.cancel()
        readLogJob = null
        lineFormatCache.clear()
        binding.logRecycler.adapter = null
    }

    private suspend fun awaitPagerIdle() {
        if (!pagerIdleFlow.value) {
            pagerIdleFlow.first { it }
        }
    }

    private fun startPolling() {
        readLogJob = scope.launch(Dispatchers.IO) {
            if (!isPageActiveFlow.value) {
                delay(180L)
            }
            awaitPagerIdle()
            if (!isActive || destroyed) return@launch

            ensureCachedLabelsLoaded()
            syncInstalledAppLabelsAsync(appCtx)

            val corePath = ClashConfig.corePath
            val logPath = ClashConfig.logPath

            fetchAndRenderOnce(corePath, logPath, forceInitial = true)

            while (isActive && !destroyed) {
                if (!isPageActiveFlow.value && !ClashStatus.isCmdRunning) {
                    isPageActiveFlow.first { it }
                    if (!isActive || destroyed) break
                    awaitPagerIdle()
                    fetchAndRenderOnce(corePath, logPath, forceInitial = false)
                    continue
                }

                val pollDelayMs = if (ClashStatus.isCmdRunning) 500L else 1200L
                val seenEpoch = ClashStatus.statusEpoch
                withTimeoutOrNull(pollDelayMs) {
                    ClashStatus.statusSignal.first { it != seenEpoch }
                }
                if (!isActive || destroyed) break
                awaitPagerIdle()
                if (!isActive || destroyed) break
                fetchAndRenderOnce(corePath, logPath, forceInitial = false)
            }
        }
    }

    private suspend fun fetchAndRenderOnce(
        corePath: String,
        logPath: String,
        forceInitial: Boolean
    ) {
        val needFetchVersion = lastClashV.isEmpty()
        val (fetchedV, fetchedLines) = if (needFetchVersion) {
            val initOut = Shell.cmd(
                "\"$corePath\" -v 2>/dev/null; echo \"$LOG_SPLIT_MARKER\"; tail -n 200 \"$logPath\" 2>/dev/null || cat \"$logPath\" 2>/dev/null"
            ).exec().out
            val splitIndex = initOut.indexOf(LOG_SPLIT_MARKER)
            val v = if (splitIndex >= 0) {
                initOut.subList(0, splitIndex)
                    .map { it.trimEnd('\r') }
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
            } else {
                ""
            }
            val lines = if (splitIndex >= 0 && splitIndex + 1 < initOut.size) {
                initOut.subList(splitIndex + 1, initOut.size)
            } else {
                emptyList()
            }
            v to lines
        } else {
            val lines = Shell.cmd(
                "tail -n 200 \"$logPath\" 2>/dev/null || cat \"$logPath\" 2>/dev/null"
            ).exec().out
            val v = if (lines.size < lastLogLines.size) {
                Shell.cmd("\"$corePath\" -v 2>/dev/null")
                    .exec()
                    .out
                    .map { it.trimEnd('\r') }
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
            } else {
                lastClashV
            }
            v to lines
        }

        val curLabelVer = labelCacheVersion.get()
        if (!forceInitial &&
            logAdapter.itemCount > 0 &&
            fetchedV == lastClashV &&
            fetchedLines == lastLogLines &&
            curLabelVer == lastRenderedLabelVer
        ) {
            return
        }

        val pal = palette
        val q = filterQuery
        val items = withContext(Dispatchers.Default) {
            buildLogItems(fetchedV, fetchedLines, curLabelVer, pal, q)
        }

        while (!destroyed) {
            awaitPagerIdle()
            val committed = withContext(Dispatchers.Main) {
                if (destroyed) return@withContext true
                if (!pagerIdleFlow.value) return@withContext false
                val firstRender = logAdapter.itemCount == 0
                val stickBottom = (firstRender && autoFollowPref) || (autoFollowPref && autoStickBottom)
                logAdapter.applyTailOrReplace(items)
                if (stickBottom && items.isNotEmpty()) {
                    logLayoutManager.scrollToPositionWithOffset(items.lastIndex, 0)
                }
                true
            }
            if (committed) {
                lastClashV = fetchedV
                lastLogLines = fetchedLines
                lastRenderedLabelVer = curLabelVer
                break
            }
        }
    }

    private fun buildLogItems(
        clashV: String,
        rawLines: List<String>,
        labelVer: Int,
        pal: LogPalette,
        query: String
    ): List<LogLineItem> {
        if (lastRenderedLabelVer != labelVer) {
            lineFormatCache.clear()
        }
        val qLower = query.lowercase(Locale.ROOT)
        val items = ArrayList<LogLineItem>(rawLines.size + 4)
        var headerId = -1L
        if (clashV.isNotEmpty() && qLower.isEmpty()) {
            clashV.split('\n').forEach { hLine ->
                val clean = hLine.trimEnd('\r')
                if (clean.isNotBlank()) {
                    items.add(LogLineItem(id = headerId--, raw = clean, formatted = clean, version = 0))
                }
            }
        }
        var idx = 1L
        for (rawLine in rawLines) {
            val clean = rawLine.trimEnd('\r')
            if (clean.isBlank()) continue
            val formatted = lineFormatCache.getOrPut(clean) {
                formatLineToSpannable(clean, pal)
            }
            if (qLower.isNotEmpty()) {
                val matchRaw = clean.lowercase(Locale.ROOT).contains(qLower)
                val matchDisplay = formatted.toString().lowercase(Locale.ROOT).contains(qLower)
                if (!matchRaw && !matchDisplay) {
                    idx++
                    continue
                }
            }
            items.add(LogLineItem(id = idx++, raw = clean, formatted = formatted, version = labelVer))
        }
        if (lineFormatCache.size > 400) {
            lineFormatCache.clear()
        }
        return items
    }

    private data class LogPalette(
        val time: Int,
        val info: Int,
        val warn: Int,
        val err: Int,
        val debug: Int,
        val actProxy: Int,
        val actReject: Int,
        val actRemove: Int,
        val actDirect: Int,
        val label: Int,
        val cloneTag: Int
    ) {
        fun colorForLevel(lvl: String): Int = when (lvl) {
            "war", "warn" -> warn
            "err", "error" -> err
            "debug" -> debug
            else -> info
        }
    }

    companion object {
        private const val LOG_SPLIT_MARKER = "___DASHBOARD_LOG_SPLIT___"
        private const val KV_APP_LABEL_CACHE = "APP_LABEL_CACHE_JSON"
        private val memLabelCache = ConcurrentHashMap<String, String>()
        private val kvLoaded = AtomicBoolean(false)
        private val pmSyncStarted = AtomicBoolean(false)
        private val labelCacheVersion = AtomicInteger(0)

        private val reLog = Regex("(\\[.+?])(.{3,5}): (.+)")
        private val rePkgToken = Regex(
            "(?<![A-Za-z0-9_./-])(?:(\\d+)>)?([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+)(?:\\[(分身\\d*|双开)\\]|\\((双开|分身\\d*)\\))?"
        )
        private val reRuleStatusLine = Regex(
            "^\\s*(?:(\\d+)>)?([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+)(?:\\[(分身\\d*|双开)\\]|\\((双开|分身\\d*)\\))?(?:\\[(断网|禁止联网|阻断|拦截|拒绝)\\]|\\((断网|禁止联网|阻断|拦截|拒绝)\\))?\\s*(已过滤|不走代理|已直连|直连|已放行|已代理|走代理|代理|已禁止联网|禁止联网|已断网|断网|已阻断|阻断|已拦截|拦截|已拒绝|拒绝|已移除|移除)[.。]?\\s*$"
        )
        private val reTrailingDots = Regex("[.。]+$")

        private fun resolvePalette(context: Context): LogPalette = LogPalette(
            time = ContextCompat.getColor(context, R.color.log_time),
            info = ContextCompat.getColor(context, R.color.log_info),
            warn = ContextCompat.getColor(context, R.color.log_warn),
            err = ContextCompat.getColor(context, R.color.log_error),
            debug = ContextCompat.getColor(context, R.color.log_debug),
            actProxy = ContextCompat.getColor(context, R.color.accent_soft_text),
            actReject = ContextCompat.getColor(context, R.color.signal_danger_text),
            actRemove = ContextCompat.getColor(context, R.color.text_secondary),
            actDirect = ContextCompat.getColor(context, R.color.signal_active_text),
            label = ContextCompat.getColor(context, R.color.text_primary),
            cloneTag = ContextCompat.getColor(context, R.color.accent_primary)
        )

        private fun ensureCachedLabelsLoaded() {
            if (!kvLoaded.compareAndSet(false, true)) return
            val rawJson = KV.getString(KV_APP_LABEL_CACHE, null)
            if (!rawJson.isNullOrEmpty()) {
                runCatching {
                    val obj = JSONObject(rawJson)
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val pkg = keys.next()
                        val label = obj.optString(pkg).trim()
                        if (pkg.isNotEmpty() && label.isNotEmpty()) {
                            memLabelCache[pkg] = label
                        }
                    }
                }
            }
        }

        private fun syncInstalledAppLabelsAsync(appCtx: Context) {
            if (!pmSyncStarted.compareAndSet(false, true)) return
            GlobalScope.launch(Dispatchers.IO) {
                runCatching {
                    val pm = appCtx.packageManager
                    val installed = pm.getInstalledApplications(0)
                    val fresh = HashMap<String, String>(installed.size)
                    for (info in installed) {
                        val pkg = info.packageName ?: continue
                        val label = runCatching { pm.getApplicationLabel(info).toString().trim() }
                            .getOrNull()?.takeIf { it.isNotEmpty() } ?: continue
                        fresh[pkg] = label
                    }
                    if (fresh.isNotEmpty()) {
                        var changed = fresh.size != memLabelCache.size
                        if (!changed) {
                            for ((k, v) in fresh) {
                                if (memLabelCache[k] != v) {
                                    changed = true
                                    break
                                }
                            }
                        }
                        if (changed) {
                            memLabelCache.putAll(fresh)
                            memLabelCache.keys.retainAll(fresh.keys)
                            labelCacheVersion.incrementAndGet()
                            val obj = JSONObject()
                            for ((pkg, label) in fresh) {
                                obj.put(pkg, label)
                            }
                            KV.putString(KV_APP_LABEL_CACHE, obj.toString())
                        }
                    }
                }
            }
        }

        private fun replacePackagesWithAppLabels(msg: String): String {
            if (memLabelCache.isEmpty() || !msg.contains('.')) return msg
            return rePkgToken.replace(msg) { match ->
                val userId = match.groupValues[1]
                val pkg = match.groupValues[2]
                val rawTag = match.groupValues[3].ifEmpty { match.groupValues[4] }
                val label = memLabelCache[pkg] ?: return@replace match.value
                val cloneSuffix = when {
                    rawTag.isNotEmpty() -> {
                        val normalizedTag = if (rawTag == "双开") "分身" else rawTag
                        " [$normalizedTag]"
                    }
                    userId == "999" -> " [分身]"
                    userId.isNotEmpty() -> " [分身$userId]"
                    else -> ""
                }
                val nextChar = msg.getOrNull(match.range.last + 1)
                val needTrailingSpace = nextChar != null &&
                    !nextChar.isWhitespace() &&
                    nextChar !in ".,。，;；:：)]}!！?？"
                val trailingSpace = if (needTrailingSpace) " " else ""
                "$label$cloneSuffix$trailingSpace"
            }
        }

        private fun actionPrefixColor(action: String, pal: LogPalette): Int = when (action) {
            "已代理", "走代理", "代理" -> pal.actProxy
            "已禁止联网", "禁止联网", "已断网", "断网", "已阻断", "阻断", "已拦截", "拦截", "已拒绝", "拒绝" -> pal.actReject
            "已移除", "移除" -> pal.actRemove
            else -> pal.actDirect
        }

        private fun SpannableStringBuilder.appendColored(text: String, color: Int, bold: Boolean = false) {
            val start = length
            append(text)
            val end = length
            setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (bold) {
                setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        private fun appendRuleStatusSpan(sb: SpannableStringBuilder, msg: String, pal: LogPalette): Boolean {
            val m = reRuleStatusLine.matchEntire(msg) ?: return false
            val userId = m.groupValues[1]
            val pkg = m.groupValues[2]
            val rawTag = m.groupValues[3].ifEmpty { m.groupValues[4] }
            val rawBlockTag = m.groupValues[5].ifEmpty { m.groupValues[6] }
            val action = m.groupValues[7]

            val label = memLabelCache[pkg] ?: pkg
            val cloneTag = when {
                rawTag.isNotEmpty() -> if (rawTag == "双开") "分身" else rawTag
                userId == "999" -> "分身"
                userId.isNotEmpty() -> "分身$userId"
                else -> ""
            }

            val isReject = rawBlockTag.isNotEmpty() || action in setOf(
                "已禁止联网", "禁止联网", "已断网", "断网", "已阻断", "阻断", "已拦截", "拦截", "已拒绝", "拒绝"
            )
            val displayAction = if (isReject && action in setOf("已过滤", "不走代理", "已直连", "直连", "已放行")) {
                "已禁止联网"
            } else {
                action
            }
            val actColor = actionPrefixColor(displayAction, pal)

            sb.appendColored("$displayAction - ", actColor, bold = true)
            sb.appendColored(label, pal.label)
            if (cloneTag.isNotEmpty()) {
                sb.append(" ")
                sb.appendColored("[$cloneTag]", pal.cloneTag)
            }
            if (rawBlockTag.isNotEmpty() && !displayAction.contains(rawBlockTag)) {
                sb.append(" ")
                sb.appendColored("[$rawBlockTag]", pal.actReject)
            }
            return true
        }

        private fun stripTrailingDots(text: String): String =
            text.trimEnd().replace(reTrailingDots, "")

        private fun formatLineToSpannable(line: String, pal: LogPalette): CharSequence {
            val rl = reLog.find(line)
                ?: return stripTrailingDots(replacePackagesWithAppLabels(line))

            val g = rl.groupValues
            val color = pal.colorForLevel(g[2])
            val sb = SpannableStringBuilder()
            sb.appendColored(g[1], pal.time)
            sb.appendColored(g[2], color, bold = true)
            sb.append(" ")
            if (!appendRuleStatusSpan(sb, g[3], pal)) {
                sb.append(stripTrailingDots(replacePackagesWithAppLabels(g[3])))
            }
            return sb
        }
    }
}
