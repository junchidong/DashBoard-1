package com.dashboard.kotlin

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.widget.ScrollView
import androidx.core.text.HtmlCompat
import androidx.lifecycle.lifecycleScope
import com.dashboard.kotlin.MApplication.Companion.KV
import com.dashboard.kotlin.clashhelper.ClashConfig
import com.dashboard.kotlin.clashhelper.ClashStatus
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

@DelicateCoroutinesApi
class CmdLogPage : BaseLogPage() {
    private var readLogJob: Job? = null

    override fun onResume() {
        super.onResume()
        readLogJob?.cancel()
        readLogJob = null
        start()
    }

    override fun onPause() {
        super.onPause()
        readLogJob?.cancel()
        readLogJob = null
    }

    override fun onDestroyView() {
        readLogJob?.cancel()
        readLogJob = null
        super.onDestroyView()
    }

    fun start() {
        val appCtx = context?.applicationContext
        // 严格绑定 viewLifecycleOwner，滑离页签或销毁视图时立即停止轮询
        readLogJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            ensureLabelCache(appCtx)
            val corePath = ClashConfig.corePath
            val logPath = ClashConfig.logPath

            val initOut = Shell.cmd(
                "\"$corePath\" -v 2>/dev/null; echo \"$LOG_SPLIT_MARKER\"; tail -n 200 \"$logPath\" 2>/dev/null || cat \"$logPath\" 2>/dev/null"
            ).exec().out

            if (!isActive) return@launch

            val splitIndex = initOut.indexOf(LOG_SPLIT_MARKER)
            var clashV = if (splitIndex >= 0) {
                initOut.subList(0, splitIndex)
                    .map { it.trimEnd('\r') }
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
            } else {
                ""
            }
            var lastLogLines = if (splitIndex >= 0 && splitIndex + 1 < initOut.size) {
                initOut.subList(splitIndex + 1, initOut.size)
            } else {
                emptyList()
            }

            val initialText = buildDisplayText(clashV, lastLogLines)
            withContext(Dispatchers.Main) {
                if (isActive && view != null) {
                    binding.logCat.text = initialText
                    binding.scrollView.post {
                        if (view != null) {
                            binding.scrollView.fullScroll(ScrollView.FOCUS_DOWN)
                        }
                    }
                }
            }

            while (isActive) {
                val pollDelayMs = if (ClashStatus.isCmdRunning) 500L else 1200L
                delay(pollDelayMs)
                val newLines = Shell.cmd(
                    "tail -n 200 \"$logPath\" 2>/dev/null || cat \"$logPath\" 2>/dev/null"
                ).exec().out

                if (!isActive) break
                if (newLines == lastLogLines) continue

                if (newLines.size < lastLogLines.size || clashV.isEmpty()) {
                    clashV = Shell.cmd("\"$corePath\" -v 2>/dev/null")
                        .exec()
                        .out
                        .map { it.trimEnd('\r') }
                        .filter { it.isNotBlank() }
                        .joinToString("\n")
                }

                lastLogLines = newLines
                val displayText = buildDisplayText(clashV, lastLogLines)
                withContext(Dispatchers.Main) {
                    if (isActive && view != null) {
                        binding.logCat.text = displayText
                        binding.scrollView.post {
                            if (view != null) {
                                binding.scrollView.fullScroll(ScrollView.FOCUS_DOWN)
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val LOG_SPLIT_MARKER = "___DASHBOARD_LOG_SPLIT___"
        private const val KV_APP_LABEL_CACHE = "APP_LABEL_CACHE_JSON"
        private val memLabelCache = ConcurrentHashMap<String, String>()
        @Volatile
        private var pmSyncedInProcess = false

        private val reLog = Regex("(\\[.+?])(.{3,5}): (.+)")
        private val rePkgToken = Regex(
            "(?<![A-Za-z0-9_./-])(?:(\\d+)>)?([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+)(?:\\[(分身\\d*|双开)\\]|\\((双开|分身\\d*)\\))?"
        )
        private val reRuleStatusLine = Regex(
            "^\\s*(?:(\\d+)>)?([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+)(?:\\[(分身\\d*|双开)\\]|\\((双开|分身\\d*)\\))?(?:\\[(断网|禁止联网|阻断|拦截|拒绝)\\]|\\((断网|禁止联网|阻断|拦截|拒绝)\\))?\\s*(已过滤|不走代理|已直连|直连|已放行|已代理|走代理|代理|已禁止联网|禁止联网|已断网|断网|已阻断|阻断|已拦截|拦截|已拒绝|拒绝|已移除|移除)[.。]?\\s*$"
        )
        private val levelToColor = mapOf(
            "info" to "#58C3F2",
            "war" to "#CC5ABB",
            "warn" to "#CC5ABB",
            "err" to "#C11C1C",
            "error" to "#C11C1C",
            "debug" to "#389D3D",
        )

        private fun ensureLabelCache(appCtx: Context?) {
            if (memLabelCache.isEmpty()) {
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
            if (!pmSyncedInProcess && appCtx != null) {
                pmSyncedInProcess = true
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
                        memLabelCache.putAll(fresh)
                        memLabelCache.keys.retainAll(fresh.keys)
                        val obj = JSONObject()
                        for ((pkg, label) in fresh) {
                            obj.put(pkg, label)
                        }
                        KV.putString(KV_APP_LABEL_CACHE, obj.toString())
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

        private fun buildDisplayText(clashV: String, rawLines: List<String>): CharSequence {
            val sb = SpannableStringBuilder()
            if (clashV.isNotEmpty()) {
                sb.append(clashV)
            }
            val htmlLines = rawLines.mapNotNull { formatLineToHtml(it) }
            if (htmlLines.isNotEmpty()) {
                if (sb.isNotEmpty()) {
                    sb.append("\n")
                }
                val logsSpanned = HtmlCompat.fromHtml(
                    htmlLines.joinToString("<br/>"),
                    HtmlCompat.FROM_HTML_MODE_LEGACY
                )
                sb.append(logsSpanned)
            }
            return sb
        }

        private fun actionPrefixColor(action: String): String = when (action) {
            "已代理", "走代理", "代理" -> "#2B5B84"
            "已禁止联网", "禁止联网", "已断网", "断网", "已阻断", "阻断", "已拦截", "拦截", "已拒绝", "拒绝" -> "#DC2626"
            "已移除", "移除" -> "#6B7280"
            else -> "#10B981"
        }

        private fun formatRuleStatusHtml(msg: String): String? {
            val m = reRuleStatusLine.matchEntire(msg) ?: return null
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
            val actColor = actionPrefixColor(displayAction)

            val sb = StringBuilder()
            sb.append("<span style='color:$actColor'>${TextUtils.htmlEncode(displayAction)} - </span>")
            sb.append("<span style='color:#111827'>${TextUtils.htmlEncode(label)}</span>")
            if (cloneTag.isNotEmpty()) {
                sb.append(" <span style='color:#3B6FA0'>[${TextUtils.htmlEncode(cloneTag)}]</span>")
            }
            if (rawBlockTag.isNotEmpty() && !displayAction.contains(rawBlockTag)) {
                sb.append(" <span style='color:#DC2626'>[${TextUtils.htmlEncode(rawBlockTag)}]</span>")
            }
            return sb.toString()
        }

        private val reTrailingDots = Regex("[.。]+$")

        private fun stripTrailingDots(text: String): String {
            return text.trimEnd().replace(reTrailingDots, "")
        }

        private fun formatLineToHtml(rawLine: String): String? {
            val line = rawLine.trimEnd('\r')
            if (line.isBlank()) return null

            val rl = reLog.find(line)
            if (rl == null) {
                return TextUtils.htmlEncode(stripTrailingDots(replacePackagesWithAppLabels(line)))
            }

            val g = rl.groupValues
            val color = levelToColor[g[2]] ?: "#58C3F2"
            val ruleHtml = formatRuleStatusHtml(g[3])
            val bodyHtml = ruleHtml ?: "<span>${TextUtils.htmlEncode(stripTrailingDots(replacePackagesWithAppLabels(g[3])))}</span>"
            return "<span style='color:#fb923c'>${TextUtils.htmlEncode(g[1])}</span>" +
                "<span style='color:$color'><strong>${TextUtils.htmlEncode(g[2])}</strong></span> " +
                bodyHtml
        }
    }
}
