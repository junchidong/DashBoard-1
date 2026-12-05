package com.dashboard.kotlin

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dashboard.kotlin.MApplication.Companion.KV
import com.dashboard.kotlin.clashhelper.ClashConfig
import com.dashboard.kotlin.clashhelper.ClashStatus
import com.dashboard.kotlin.databinding.FragmentWifiConfPageBinding
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

@DelicateCoroutinesApi
class WifiConfPage : Fragment() {

    private var _binding: FragmentWifiConfPageBinding? = null
    private val binding get() = _binding!!

    private enum class NetKind {
        WIFI, CELLULAR, NONE
    }

    private data class NetProbeState(
        val kind: NetKind = NetKind.NONE,
        val ssid: String = "",
        val bssid: String = "",
        val cellCarrier: String = "",
        val cellLabel: String = ""
    ) {
        val cellRuleKey: String
            get() = if (cellCarrier.isNotEmpty()) "cell:$cellCarrier" else "cell:any"
    }

    private data class HotspotState(
        val lockExists: Boolean = false,
        val configFixedOn: Boolean = false
    ) {
        val isActive: Boolean get() = lockExists || configFixedOn
    }

    private enum class WifiAction(
        val confKey: String,
        val label: String,
        val shortLabel: String,
        val needTarget: Boolean,
        val targetHint: String,
        val bgColor: Int,
        val textColor: Int
    ) {
        NODE("node", "切换节点", "切节点", true, "目标节点 (如 PROXY:Tencent)", 0xFFE8F1FA.toInt(), 0xFF2B5B84.toInt()),
        DIRECT("direct", "真直连", "真直连", false, "", 0xFFE6F6EC.toInt(), 0xFF15803D.toInt()),
        GLOBAL("global", "全局代理", "全局代理", true, "可选节点 (如 GLOBAL:节点)", 0xFFF3E8FF.toInt(), 0xFF7E22CE.toInt()),
        RULE("rule", "规则模式", "规则模式", false, "", 0xFFF3F4F6.toInt(), 0xFF374151.toInt()),
        AUTO_ISP("auto_isp", "热点识别", "热点识别", true, "兜底目标 (如 PROXY:Aliyun-HK)", 0xFFE0F7F4.toInt(), 0xFF0F766E.toInt());

        companion object {
            fun fromConf(raw: String): WifiAction {
                return entries.firstOrNull { it.confKey.equals(raw.trim(), ignoreCase = true) } ?: NODE
            }
        }
    }

    private sealed class ConfLine {
        data class Raw(val text: String) : ConfLine()
        data class Rule(
            var key: String,
            var action: WifiAction,
            var target: String,
            var remark: String
        ) : ConfLine() {
            fun toConfString(): String {
                return when {
                    remark.isNotEmpty() -> "$key|${action.confKey}|$target|$remark"
                    target.isNotEmpty() -> "$key|${action.confKey}|$target"
                    else -> "$key|${action.confKey}"
                }
            }
        }
    }

    private val allLines = mutableListOf<ConfLine>()
    private val displayedRules = mutableListOf<ConfLine.Rule>()
    private val targetCandidates = LinkedHashSet<String>()
    private lateinit var targetAdapter: ArrayAdapter<String>
    private lateinit var ruleAdapter: RuleAdapter

    private var netState = NetProbeState()
    private var hotspotState = HotspotState()
    private var activeRuleIndex: Int = -1

    @Volatile
    private var isHotspotToggling = false

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var transportCallback: ConnectivityManager.NetworkCallback? = null
    private var networkRefreshJob: Job? = null
    private var activeDialog: AlertDialog? = null
    private var skipNextResumeRefresh = false
    private var lastLoadedRawConf: String? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentWifiConfPageBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupVisualStyle()
        setupControls()
        applyFastInitialSnapshot()
        skipNextResumeRefresh = true
        loadInitialData()
        loadProxyCandidatesAsync()
    }

    override fun onResume() {
        super.onResume()
        registerRealtimeNetworkCallbacks()
        if (skipNextResumeRefresh) {
            skipNextResumeRefresh = false
        } else {
            scheduleNetworkAndHotspotRefresh(delayMs = 0L)
        }
    }

    override fun onPause() {
        unregisterRealtimeNetworkCallbacks()
        networkRefreshJob?.cancel()
        networkRefreshJob = null
        super.onPause()
    }

    override fun onDestroyView() {
        unregisterRealtimeNetworkCallbacks()
        networkRefreshJob?.cancel()
        networkRefreshJob = null
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroyView()
        _binding = null
    }

    private fun setupVisualStyle() {
        val density = resources.displayMetrics.density
        fun pillBg(fillColor: Int, strokeColor: Int = Color.TRANSPARENT, radiusDp: Float = 12f): GradientDrawable {
            return GradientDrawable().apply {
                setColor(fillColor)
                cornerRadius = radiusDp * density
                if (strokeColor != Color.TRANSPARENT) {
                    setStroke((1f * density).toInt(), strokeColor)
                }
            }
        }

        binding.viewNetDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFF9CA3AF.toInt())
        }
        binding.btnHotspotProxy.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
            setStroke((1f * density).toInt(), 0xFFE5E7EB.toInt())
        }
        binding.btnReset.background = pillBg(0xFFF3F4F6.toInt(), 0xFFE5E7EB.toInt(), 18f)
        binding.btnFillSsid.background = pillBg(0xFFE8F1FA.toInt(), Color.TRANSPARENT, 15f)
        binding.btnFillBssid.background = pillBg(0xFFE8F1FA.toInt(), Color.TRANSPARENT, 15f)
        binding.btnFillCell.background = pillBg(0xFFE8F1FA.toInt(), Color.TRANSPARENT, 15f)
        binding.etMatchKey.background = pillBg(0xFFF3F4F6.toInt(), 0xFFE5E7EB.toInt(), 12f)
        binding.spAction.background = pillBg(0xFFF3F4F6.toInt(), 0xFFE5E7EB.toInt(), 12f)
        binding.etTarget.background = pillBg(0xFFF3F4F6.toInt(), 0xFFE5E7EB.toInt(), 12f)
        binding.etRemark.background = pillBg(0xFFF3F4F6.toInt(), 0xFFE5E7EB.toInt(), 12f)
        applyHotspotButtonUI()
    }

    private fun applyHotspotButtonUI() {
        if (_binding == null) return
        val density = resources.displayMetrics.density
        binding.btnHotspotProxy.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
            setStroke((1f * density).toInt(), 0xFFE5E7EB.toInt())
        }
        binding.btnHotspotProxy.setImageResource(
            if (hotspotState.isActive) R.drawable.ic_hotspot_on else R.drawable.ic_hotspot_off
        )
    }

    private fun applyNetworkHeaderUI() {
        if (_binding == null) return
        val dot = binding.viewNetDot.background as? GradientDrawable
        when (netState.kind) {
            NetKind.WIFI -> {
                dot?.setColor(0xFF22C55E.toInt())
                binding.tvCurSsid.text = netState.ssid.ifEmpty { "已连接 Wi-Fi" }
                binding.tvCurBssid.text = netState.bssid.ifEmpty { "未获取到 BSSID" }
                binding.btnFillSsid.visibility = if (netState.ssid.isNotEmpty()) View.VISIBLE else View.GONE
                binding.btnFillBssid.visibility = if (netState.bssid.isNotEmpty()) View.VISIBLE else View.GONE
                binding.btnFillCell.visibility = View.GONE
            }
            NetKind.CELLULAR -> {
                dot?.setColor(0xFF3B6FA0.toInt())
                binding.tvCurSsid.text = netState.cellLabel.ifEmpty { "移动数据" }
                binding.tvCurBssid.text = netState.cellRuleKey
                binding.btnFillSsid.visibility = View.GONE
                binding.btnFillBssid.visibility = View.GONE
                binding.btnFillCell.visibility = View.VISIBLE
            }
            NetKind.NONE -> {
                dot?.setColor(0xFF9CA3AF.toInt())
                binding.tvCurSsid.text = "当前无可用网络"
                binding.tvCurBssid.text = "未连接 Wi-Fi 或移动数据"
                binding.btnFillSsid.visibility = View.GONE
                binding.btnFillBssid.visibility = View.GONE
                binding.btnFillCell.visibility = View.GONE
            }
        }
    }

    private fun setupControls() {
        binding.btnHotspotProxy.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            toggleHotspotProxy()
        }
        binding.btnHotspotProxy.setOnLongClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            val statusText = if (hotspotState.isActive) "热点代理（已开启）" else "热点代理（已关闭）"
            Toast.makeText(context, statusText, Toast.LENGTH_SHORT).show()
            true
        }

        binding.btnReset.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            val baseline = KV.getString(KV_WIFI_CONF_BASELINE, "") ?: ""
            if (baseline.isBlank()) {
                Toast.makeText(ctx, "暂无重置基准，可先长按「重置」保存当前配置", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            activeDialog?.dismiss()
            activeDialog = AlertDialog.Builder(ctx)
                .setTitle("重置 network.conf")
                .setMessage("将恢复至已保存的基准配置并覆盖当前 /data/clash/network.conf（长按「重置」可将当前配置设为新基准），是否继续？")
                .setNegativeButton("取消", null)
                .setPositiveButton("确定重置") { _, _ ->
                    resetToBaselineConf(baseline)
                }
                .show()
        }

        binding.btnReset.setOnLongClickListener {
            val ctx = context ?: return@setOnLongClickListener true
            activeDialog?.dismiss()
            activeDialog = AlertDialog.Builder(ctx)
                .setTitle("更新重置基准")
                .setMessage("将当前已生效的 /data/clash/network.conf 设为新的重置基准，是否继续？")
                .setNegativeButton("取消", null)
                .setPositiveButton("确定更新") { _, _ ->
                    updateBaselineFromDisk()
                }
                .show()
            true
        }

        binding.btnSave.setOnClickListener {
            saveWifiConf()
        }

        binding.btnFillSsid.setOnClickListener {
            if (netState.kind == NetKind.WIFI && netState.ssid.isNotEmpty()) {
                binding.etMatchKey.setText(netState.ssid)
                binding.etMatchKey.setSelection(netState.ssid.length)
            } else {
                Toast.makeText(context, "当前未连接 Wi-Fi", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnFillBssid.setOnClickListener {
            if (netState.kind == NetKind.WIFI && netState.bssid.isNotEmpty()) {
                binding.etMatchKey.setText(netState.bssid)
                binding.etMatchKey.setSelection(netState.bssid.length)
                if (binding.etRemark.text.isNullOrBlank() && netState.ssid.isNotEmpty()) {
                    binding.etRemark.setText(netState.ssid)
                }
            } else {
                Toast.makeText(context, "未获取到当前 BSSID", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnFillCell.setOnClickListener {
            if (netState.kind == NetKind.CELLULAR) {
                val key = netState.cellRuleKey
                binding.etMatchKey.setText(key)
                binding.etMatchKey.setSelection(key.length)
            } else {
                Toast.makeText(context, "当前未处于移动数据网络", Toast.LENGTH_SHORT).show()
            }
        }

        val actionLabels = WifiAction.entries.map { it.label }
        val actionAdapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_item,
            actionLabels
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        binding.spAction.adapter = actionAdapter
        binding.spAction.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) {
                val action = WifiAction.entries[position]
                binding.etTarget.visibility = if (action.needTarget) View.VISIBLE else View.GONE
                if (action.needTarget) {
                    binding.etTarget.hint = action.targetHint
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        targetAdapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_dropdown_item_1line,
            mutableListOf()
        )
        binding.etTarget.setAdapter(targetAdapter)
        binding.etTarget.setOnClickListener {
            if (targetAdapter.count > 0) {
                binding.etTarget.showDropDown()
            }
        }
        binding.etTarget.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && targetAdapter.count > 0) {
                binding.etTarget.showDropDown()
            }
        }

        binding.btnAddRule.setOnClickListener {
            addOrUpdateRule()
        }

        ruleAdapter = RuleAdapter(
            onItemClick = { rule ->
                binding.etMatchKey.setText(rule.key)
                binding.etMatchKey.setSelection(rule.key.length)
                binding.spAction.setSelection(rule.action.ordinal)
                binding.etTarget.setText(rule.target, false)
                binding.etRemark.setText(rule.remark)
                Toast.makeText(context, "已回填，修改后点添加即可更新", Toast.LENGTH_SHORT).show()
            },
            onDeleteClick = { rule ->
                allLines.remove(rule)
                refreshRuleList()
            }
        )
        binding.rvRules.layoutManager = LinearLayoutManager(requireContext())
        binding.rvRules.adapter = ruleAdapter
    }

    /**
     * 切换 /data/clash/run/proxy_hotspot.lock，并在 Clash 运行期实时热刷新热点防火墙规则链
     */
    private fun toggleHotspotProxy() {
        val ctx = context ?: return
        if (ClashStatus.isCmdRunning || isHotspotToggling) {
            Toast.makeText(ctx, "正在执行其他命令，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        if (hotspotState.configFixedOn) {
            Toast.makeText(ctx, "已在 clash.config 中设为常开", Toast.LENGTH_SHORT).show()
            return
        }

        isHotspotToggling = true
        val targetOn = !hotspotState.lockExists

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val scriptsPath = ClashConfig.scriptsPath
            val pidPath = ClashConfig.pidPath
            val cmd = if (targetOn) {
                """
                    mkdir -p /data/clash/run 2>/dev/null
                    : > "$HOTSPOT_LOCK_PATH"
                    chown 0:3005 "$HOTSPOT_LOCK_PATH" 2>/dev/null
                    chmod 0644 "$HOTSPOT_LOCK_PATH" 2>/dev/null
                    if [ -f "$HOTSPOT_LOCK_PATH" ]; then
                        echo OK_LOCK
                        cpid=$(cat "$pidPath" 2>/dev/null | tr -cd '0-9')
                        if [ -n "${'$'}cpid" ] && kill -0 "${'$'}cpid" 2>/dev/null; then
                            sh "$scriptsPath/clash.iptables" -h >/dev/null 2>&1
                            echo CLASH_RUNNING
                        fi
                    fi
                """.trimIndent()
            } else {
                """
                    rm -f "$HOTSPOT_LOCK_PATH" 2>/dev/null
                    if [ ! -e "$HOTSPOT_LOCK_PATH" ]; then
                        echo OK_LOCK
                        cpid=$(cat "$pidPath" 2>/dev/null | tr -cd '0-9')
                        if [ -n "${'$'}cpid" ] && kill -0 "${'$'}cpid" 2>/dev/null; then
                            sh "$scriptsPath/clash.iptables" -h >/dev/null 2>&1
                            echo CLASH_RUNNING
                        fi
                    fi
                """.trimIndent()
            }
            val res = Shell.cmd(cmd).exec()
            val ok = res.isSuccess && res.out.any { it.trim() == "OK_LOCK" }
            val latestHotspot = probeHotspotState()
            persistHotspotSnapshot(latestHotspot)

            withContext(Dispatchers.Main) {
                isHotspotToggling = false
                if (_binding == null || !isAdded) return@withContext
                hotspotState = latestHotspot
                applyHotspotButtonUI()
                if (ok) {
                    val tip = if (targetOn) "已开启热点代理" else "已关闭热点代理"
                    Toast.makeText(context, tip, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "操作失败，请检查 Root 权限", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun registerRealtimeNetworkCallbacks() {
        val appCtx = context?.applicationContext ?: return
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        if (networkCallback != null) return

        val defaultCb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleNetworkAndHotspotRefresh(700L)
            override fun onLost(network: Network) = scheduleNetworkAndHotspotRefresh(700L)
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
                scheduleNetworkAndHotspotRefresh(700L)
        }
        val transportCb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleNetworkAndHotspotRefresh(700L)
            override fun onLost(network: Network) = scheduleNetworkAndHotspotRefresh(700L)
        }

        runCatching {
            cm.registerDefaultNetworkCallback(defaultCb)
            networkCallback = defaultCb
        }
        runCatching {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .build()
            cm.registerNetworkCallback(req, transportCb)
            transportCallback = transportCb
        }
    }

    private fun unregisterRealtimeNetworkCallbacks() {
        val appCtx = context?.applicationContext ?: return
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        networkCallback?.let { cb ->
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        transportCallback?.let { cb ->
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        transportCallback = null
    }

    private fun scheduleNetworkAndHotspotRefresh(delayMs: Long) {
        if (_binding == null || !isAdded) return
        val appCtx = context?.applicationContext ?: return
        networkRefreshJob?.cancel()
        networkRefreshJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            val (latestNet, latestHotspot) = coroutineScope {
                val netTask = async { probeCurrentNetworkState(appCtx) }
                val hotspotTask = async { probeHotspotState() }
                netTask.await() to hotspotTask.await()
            }
            persistNetSnapshot(latestNet)
            persistHotspotSnapshot(latestHotspot)
            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                val netChanged = netState != latestNet
                val hotspotChanged = hotspotState != latestHotspot
                if (hotspotChanged) {
                    hotspotState = latestHotspot
                    applyHotspotButtonUI()
                }
                if (netChanged) {
                    netState = latestNet
                    applyNetworkHeaderUI()
                    recomputeHighlightAndNotify()
                }
            }
        }
    }

    /**
     * 主线程同步回填内存预热或 MMKV 快照：第 1 帧直接显示规则列表与网络头，不等待耗时 Root Shell
     */
    private fun applyFastInitialSnapshot() {
        val appCtx = context?.applicationContext ?: return
        val snapHotspot = memHotspotState ?: readHotspotFromKV()
        if (snapHotspot != null) {
            hotspotState = snapHotspot
            applyHotspotButtonUI()
        }

        val snapNet = buildFastCachedNetState(appCtx)
        if (snapNet != null) {
            netState = snapNet
            applyNetworkHeaderUI()
        }

        val cachedLines = memConfLines ?: KV.getString(KV_WIFI_CONF_CACHE, null)
            ?.takeIf { it.isNotEmpty() }
            ?.lines()
        if (cachedLines != null) {
            val rawText = cachedLines.joinToString("\n").trimEnd('\n')
            lastLoadedRawConf = rawText
            val parsed = parseConfLines(cachedLines)
            allLines.clear()
            allLines.addAll(parsed)
            collectTargetsFromParsed(parsed)
            refreshRuleList()
            updateTargetAdapter()
        }
    }

    /**
     * 按模块实际匹配优先级唯一计算当前生效规则下标（BSSID 精确 > SSID 精确 > SSID 最长前缀 > 精确 cell: > cell:any）
     */
    private fun resolveActiveRuleIndex(): Int {
        if (displayedRules.isEmpty()) return -1
        return when (netState.kind) {
            NetKind.WIFI -> {
                if (netState.bssid.isNotEmpty()) {
                    val idx = displayedRules.indexOfFirst { it.key.equals(netState.bssid, ignoreCase = true) }
                    if (idx >= 0) return idx
                }
                if (netState.ssid.isNotEmpty()) {
                    val exactIdx = displayedRules.indexOfFirst { it.key.equals(netState.ssid, ignoreCase = true) }
                    if (exactIdx >= 0) return exactIdx

                    // 第 3 优先级：不区分大小写的 SSID 前缀匹配（排除 cell:* 与 MAC BSSID，多条命中取最长前缀）
                    var bestIdx = -1
                    var bestLen = 0
                    for (i in displayedRules.indices) {
                        val key = displayedRules[i].key
                        if (key.isBlank()) continue
                        if (key.startsWith("cell:", ignoreCase = true)) continue
                        if (BSSID_KEY_REGEX.matches(key)) continue
                        if (netState.ssid.startsWith(key, ignoreCase = true) && key.length > bestLen) {
                            bestLen = key.length
                            bestIdx = i
                        }
                    }
                    return bestIdx
                }
                -1
            }
            NetKind.CELLULAR -> {
                if (netState.cellCarrier.isNotEmpty()) {
                    val wantKey = "cell:${netState.cellCarrier}"
                    val idx = displayedRules.indexOfFirst { it.key.equals(wantKey, ignoreCase = true) }
                    if (idx >= 0) return idx
                }
                displayedRules.indexOfFirst { it.key.equals("cell:any", ignoreCase = true) }
            }
            NetKind.NONE -> -1
        }
    }

    private fun recomputeHighlightAndNotify() {
        if (_binding == null) return
        activeRuleIndex = resolveActiveRuleIndex()
        ruleAdapter.notifyDataSetChanged()
    }

    private fun addOrUpdateRule() {
        val key = binding.etMatchKey.text.toString().trim()
        if (key.isEmpty()) {
            Toast.makeText(context, "请先输入 SSID / BSSID 或 cell:规则", Toast.LENGTH_SHORT).show()
            return
        }
        val action = WifiAction.entries[binding.spAction.selectedItemPosition]
        val target = if (action.needTarget) binding.etTarget.text.toString().trim() else ""
        val remark = binding.etRemark.text.toString().trim()

        if (key.contains('|') || target.contains('|') || remark.contains('|')) {
            Toast.makeText(context, "输入内容不能包含竖线 | 字符", Toast.LENGTH_SHORT).show()
            return
        }

        if (action == WifiAction.NODE && target.isEmpty()) {
            Toast.makeText(context, "切换节点需要填写目标节点 (如 PROXY:Tencent)", Toast.LENGTH_SHORT).show()
            return
        }

        val existing = allLines.filterIsInstance<ConfLine.Rule>()
            .firstOrNull { it.key.equals(key, ignoreCase = true) }

        if (existing != null) {
            existing.key = key
            existing.action = action
            existing.target = target
            existing.remark = remark
            Toast.makeText(context, "已更新规则，点击右上角保存生效", Toast.LENGTH_SHORT).show()
        } else {
            allLines.add(ConfLine.Rule(key, action, target, remark))
            Toast.makeText(context, "已添加规则，点击右上角保存生效", Toast.LENGTH_SHORT).show()
        }

        if (target.isNotEmpty() && targetCandidates.add(target)) {
            updateTargetAdapter()
        }

        binding.etMatchKey.setText("")
        binding.etRemark.setText("")
        refreshRuleList()
    }

    private fun loadInitialData() {
        val appCtx = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            coroutineScope {
                val confTask = async { probeHotspotAndConfSingleShell() }
                val netTask = async { probeCurrentNetworkState(appCtx) }

                val (latestHotspot, confLines) = confTask.await()
                val rawText = confLines.joinToString("\n").trimEnd('\n')
                if (rawText.isNotBlank() && KV.getString(KV_WIFI_CONF_BASELINE, null) == null) {
                    KV.putString(KV_WIFI_CONF_BASELINE, rawText)
                }
                persistHotspotSnapshot(latestHotspot)
                persistConfSnapshot(rawText, confLines)

                val needUpdateConf = rawText != lastLoadedRawConf
                val parsed = if (needUpdateConf) parseConfLines(confLines) else null

                withContext(Dispatchers.Main) {
                    if (_binding == null || !isAdded) return@withContext
                    if (hotspotState != latestHotspot) {
                        hotspotState = latestHotspot
                        applyHotspotButtonUI()
                    }
                    if (needUpdateConf && parsed != null) {
                        lastLoadedRawConf = rawText
                        allLines.clear()
                        allLines.addAll(parsed)
                        collectTargetsFromParsed(parsed)
                        refreshRuleList()
                        updateTargetAdapter()
                    }
                }

                val latestNet = netTask.await()
                persistNetSnapshot(latestNet)
                withContext(Dispatchers.Main) {
                    if (_binding == null || !isAdded) return@withContext
                    if (netState != latestNet) {
                        netState = latestNet
                        applyNetworkHeaderUI()
                        recomputeHighlightAndNotify()
                    }
                }
            }
        }
    }

    private fun resetToBaselineConf(baseline: String) {
        binding.btnReset.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val ok = writeConfContent(baseline)
            val lines = baseline.lines()
            if (ok) {
                persistConfSnapshot(baseline.trimEnd('\n'), lines)
            }
            val parsed = parseConfLines(lines)
            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                binding.btnReset.isEnabled = true
                if (ok) {
                    lastLoadedRawConf = baseline.trimEnd('\n')
                    allLines.clear()
                    allLines.addAll(parsed)
                    collectTargetsFromParsed(parsed)
                    binding.etMatchKey.setText("")
                    binding.etTarget.setText("", false)
                    binding.etRemark.setText("")
                    refreshRuleList()
                    updateTargetAdapter()
                    Toast.makeText(context, "已恢复基准 network.conf，0.5 秒后热生效", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "重置失败，请检查 Root 权限", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun updateBaselineFromDisk() {
        binding.btnReset.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val confLines = Shell.cmd("cat \"$NETWORK_CONF_PATH\" 2>/dev/null").exec().out
            val rawText = confLines.joinToString("\n").trimEnd('\n')
            val parsed = parseConfLines(confLines)
            if (rawText.isNotBlank()) {
                persistConfSnapshot(rawText, confLines)
            }
            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                binding.btnReset.isEnabled = true
                if (rawText.isNotBlank()) {
                    KV.putString(KV_WIFI_CONF_BASELINE, rawText)
                    lastLoadedRawConf = rawText
                    allLines.clear()
                    allLines.addAll(parsed)
                    collectTargetsFromParsed(parsed)
                    refreshRuleList()
                    updateTargetAdapter()
                    Toast.makeText(context, "已将当前 network.conf 设为最新重置基准", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "当前 network.conf 为空或读取失败", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun loadProxyCandidatesAsync() {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val fetched = LinkedHashSet<String>()
            runCatching {
                val conn = (URL("${ClashConfig.baseURL}/proxies").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 1500
                    readTimeout = 1500
                    if (ClashConfig.secret.isNotEmpty()) {
                        setRequestProperty("Authorization", "Bearer ${ClashConfig.secret}")
                    }
                }
                val text = try {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } finally {
                    conn.disconnect()
                }

                val proxies = JSONObject(text).optJSONObject("proxies") ?: return@runCatching
                val keys = proxies.keys()
                while (keys.hasNext()) {
                    val groupName = keys.next()
                    val obj = proxies.optJSONObject(groupName) ?: continue
                    val type = obj.optString("type")
                    if (type.equals("Selector", ignoreCase = true) || groupName == "GLOBAL") {
                        val allArr = obj.optJSONArray("all") ?: continue
                        for (i in 0 until allArr.length()) {
                            val node = allArr.optString(i).trim()
                            if (node.isNotEmpty()) {
                                fetched.add("$groupName:$node")
                            }
                        }
                    }
                }
            }

            if (fetched.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    if (_binding == null || !isAdded) return@withContext
                    targetCandidates.addAll(fetched)
                    updateTargetAdapter()
                }
            }
        }
    }

    private fun updateTargetAdapter() {
        targetAdapter.clear()
        targetAdapter.addAll(targetCandidates.toList())
        targetAdapter.notifyDataSetChanged()
    }

    private suspend fun writeConfContent(content: String): Boolean {
        val normalized = content.replace("\r\n", "\n").replace("\r", "\n").trimEnd('\n') + "\n"
        val b64 = Base64.encodeToString(normalized.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val tmpPath = "$NETWORK_CONF_PATH.tmp"
        val cmd = """
            mkdir -p /data/clash 2>/dev/null
            rm -f "$tmpPath" 2>/dev/null
            bb=""
            for p in /data/adb/magisk/busybox /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /system/bin/busybox; do
                if [ -x "${'$'}p" ]; then bb="${'$'}p"; break; fi
            done
            if command -v base64 >/dev/null 2>&1; then
                printf '%s\n' '$b64' | base64 -d > "$tmpPath" 2>/dev/null
            fi
            if [ ! -s "$tmpPath" ] && [ -n "${'$'}bb" ]; then
                printf '%s\n' '$b64' | "${'$'}bb" base64 -d > "$tmpPath" 2>/dev/null
            elif [ ! -s "$tmpPath" ] && command -v busybox >/dev/null 2>&1; then
                printf '%s\n' '$b64' | busybox base64 -d > "$tmpPath" 2>/dev/null
            fi
            if [ -s "$tmpPath" ]; then
                chown 0:3005 "$tmpPath" 2>/dev/null
                chmod 0644 "$tmpPath" 2>/dev/null
                if mv -f "$tmpPath" "$NETWORK_CONF_PATH" 2>/dev/null && [ -s "$NETWORK_CONF_PATH" ]; then
                    echo OK_WRITTEN
                fi
            fi
        """.trimIndent()
        val res = Shell.cmd(cmd).exec()
        return res.isSuccess && res.out.any { it.trim() == "OK_WRITTEN" }
    }

    private fun saveWifiConf() {
        val content = allLines.joinToString("\n") { line ->
            when (line) {
                is ConfLine.Raw -> line.text
                is ConfLine.Rule -> line.toConfString()
            }
        }

        binding.btnSave.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val ok = writeConfContent(content)
            if (ok) {
                val normalized = content.replace("\r\n", "\n").replace("\r", "\n").trimEnd('\n')
                persistConfSnapshot(normalized, normalized.lines())
            }
            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                binding.btnSave.isEnabled = true
                if (ok) {
                    lastLoadedRawConf = content.replace("\r\n", "\n").replace("\r", "\n").trimEnd('\n')
                    Toast.makeText(context, "已保存，0.5 秒后自动热生效", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "保存失败，请检查 Root 权限", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private inner class RuleAdapter(
        private val onItemClick: (ConfLine.Rule) -> Unit,
        private val onDeleteClick: (ConfLine.Rule) -> Unit
    ) : RecyclerView.Adapter<RuleAdapter.VH>() {

        inner class VH(
            val root: ViewGroup,
            val tvKey: TextView,
            val tvRemark: TextView,
            val tvBadge: TextView,
            val tvDelete: TextView,
            val divider: View
        ) : RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density
            fun dpInt(v: Float) = (v * dp).toInt()

            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            // 方案 1：取消左侧外包胶囊后，直接按 14dp 左基准线对齐，移除原 6dp+8dp 胶囊间距
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dpInt(14f), dpInt(10f), dpInt(8f), dpInt(10f))
                val outValue = TypedValue()
                ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                setBackgroundResource(outValue.resourceId)
            }

            val leftCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val tvKey = TextView(ctx).apply {
                setTextColor(0xFF111827.toInt())
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val tvRemark = TextView(ctx).apply {
                setTextColor(0xFF6B7280.toInt())
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dpInt(2f)
                }
            }

            leftCol.addView(tvKey)
            leftCol.addView(tvRemark)

            val tvBadge = TextView(ctx).apply {
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setPadding(dpInt(9f), dpInt(4f), dpInt(9f), dpInt(4f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dpInt(8f)
                }
            }

            val tvDelete = TextView(ctx).apply {
                text = "×"
                textSize = 18f
                setTextColor(0xFF9CA3AF.toInt())
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dpInt(34f), dpInt(34f)).apply {
                    marginStart = dpInt(4f)
                }
            }

            val divider = View(ctx).apply {
                setBackgroundColor(0xFFF3F4F6.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dpInt(1f)
                ).apply {
                    marginStart = dpInt(14f)
                    marginEnd = dpInt(14f)
                }
            }

            row.addView(leftCol)
            row.addView(tvBadge)
            row.addView(tvDelete)
            container.addView(row)
            container.addView(divider)
            return VH(container, tvKey, tvRemark, tvBadge, tvDelete, divider)
        }

        override fun getItemCount(): Int = displayedRules.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val rule = displayedRules[position]
            val dp = holder.root.resources.displayMetrics.density
            fun dpInt(v: Float) = (v * dp).toInt()
            val strokePx = dpInt(1f).coerceAtLeast(1)
            val isActive = position == activeRuleIndex
            val emeraldText = 0xFF059669.toInt()

            holder.tvKey.text = rule.key
            // 方案 1：取消左侧胶囊背景与边框，当前生效行左侧主标题与备注均改为高对比翡翠绿
            holder.tvKey.background = null
            holder.tvKey.setPadding(0, 0, 0, 0)
            holder.tvKey.setTextColor(if (isActive) emeraldText else 0xFF111827.toInt())

            if (rule.remark.isNotEmpty()) {
                holder.tvRemark.visibility = View.VISIBLE
                holder.tvRemark.text = rule.remark
            } else {
                holder.tvRemark.visibility = View.GONE
            }
            holder.tvRemark.setTextColor(if (isActive) emeraldText else 0xFF6B7280.toInt())
            holder.tvRemark.setPadding(0, 0, 0, 0)

            val badgeText = if (rule.action.needTarget && rule.target.isNotEmpty()) {
                "${rule.action.shortLabel} · ${rule.target.substringAfter(':')}"
            } else {
                rule.action.shortLabel
            }
            holder.tvBadge.text = badgeText
            if (isActive) {
                holder.tvBadge.setTextColor(0xFF0F766E.toInt())
                holder.tvBadge.background = GradientDrawable().apply {
                    setColor(0xFFECFDF5.toInt())
                    cornerRadius = 999f * dp
                    setStroke(strokePx, 0xFF10B981.toInt())
                }
            } else {
                holder.tvBadge.setTextColor(rule.action.textColor)
                holder.tvBadge.background = GradientDrawable().apply {
                    setColor(rule.action.bgColor)
                    cornerRadius = 999f * dp
                }
            }
            holder.tvBadge.setPadding(dpInt(9f), dpInt(4f), dpInt(9f), dpInt(4f))

            holder.divider.visibility = if (position == displayedRules.lastIndex) View.GONE else View.VISIBLE
            holder.root.getChildAt(0).setOnClickListener { onItemClick(rule) }
            holder.tvDelete.setOnClickListener { onDeleteClick(rule) }
        }
    }

    private fun refreshRuleList() {
        displayedRules.clear()
        displayedRules.addAll(allLines.filterIsInstance<ConfLine.Rule>())
        binding.tvRuleCount.text = "已配置规则 (${displayedRules.size})"
        recomputeHighlightAndNotify()
    }

    private fun collectTargetsFromParsed(lines: List<ConfLine>) {
        lines.filterIsInstance<ConfLine.Rule>().forEach { rule ->
            if (rule.target.isNotEmpty()) {
                targetCandidates.add(rule.target)
            }
        }
    }

    companion object {
        private const val NETWORK_CONF_PATH = "/data/clash/network.conf"
        private const val HOTSPOT_LOCK_PATH = "/data/clash/run/proxy_hotspot.lock"
        private const val KV_WIFI_CONF_BASELINE = "WIFI_CONF_BASELINE"
        private const val KV_WIFI_CONF_CACHE = "WIFI_CONF_LAST_CACHE"
        private const val KV_WIFI_HOTSPOT_LOCK = "WIFI_HOTSPOT_LOCK_CACHE"
        private const val KV_WIFI_HOTSPOT_FIXED = "WIFI_HOTSPOT_FIXED_CACHE"
        private const val KV_WIFI_NET_KIND = "WIFI_NET_KIND_CACHE"
        private const val KV_WIFI_NET_SSID = "WIFI_NET_SSID_CACHE"
        private const val KV_WIFI_NET_BSSID = "WIFI_NET_BSSID_CACHE"
        private const val KV_WIFI_NET_CARRIER = "WIFI_NET_CARRIER_CACHE"
        private const val KV_WIFI_NET_CELL_LABEL = "WIFI_NET_CELL_LABEL_CACHE"
        private const val HOTSPOT_CONF_SPLIT = "___HOTSPOT_CONF_SPLIT___"
        private const val PREFETCH_THROTTLE_MS = 1500L
        private val BSSID_KEY_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

        @Volatile
        private var memConfLines: List<String>? = null
        @Volatile
        private var memHotspotState: HotspotState? = null
        @Volatile
        private var memNetState: NetProbeState? = null
        @Volatile
        private var lastPrefetchElapsedMs: Long = 0L

        private val prefetchInFlight = AtomicBoolean(false)
        private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * 在主页空闲时无感并发预热联动规则、热点与当前网络状态，进入页面即可零等待展示
         */
        fun prefetchAsync(appCtx: Context) {
            val now = SystemClock.elapsedRealtime()
            if (memConfLines != null && memNetState != null && now - lastPrefetchElapsedMs < PREFETCH_THROTTLE_MS) {
                return
            }
            if (!prefetchInFlight.compareAndSet(false, true)) return
            prefetchScope.launch {
                try {
                    coroutineScope {
                        val confTask = async { probeHotspotAndConfSingleShell() }
                        val netTask = async { probeCurrentNetworkState(appCtx) }
                        val (hotspot, confLines) = confTask.await()
                        val net = netTask.await()
                        persistHotspotSnapshot(hotspot)
                        persistConfSnapshot(confLines.joinToString("\n").trimEnd('\n'), confLines)
                        persistNetSnapshot(net)
                        lastPrefetchElapsedMs = SystemClock.elapsedRealtime()
                    }
                } catch (_: Throwable) {
                } finally {
                    prefetchInFlight.set(false)
                }
            }
        }

        private fun parseConfLines(confLines: List<String>): MutableList<ConfLine> {
            val parsed = mutableListOf<ConfLine>()
            confLines.forEach { rawLine ->
                val clean = rawLine.trimEnd('\r')
                val trimmed = clean.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    parsed.add(ConfLine.Raw(clean))
                } else {
                    val parts = clean.split("|")
                    if (parts.size >= 2) {
                        val key = parts[0].trim()
                        val act = WifiAction.fromConf(parts[1])
                        val tgt = parts.getOrNull(2)?.trim().orEmpty()
                        val rmk = parts.getOrNull(3)?.trim().orEmpty()
                        if (key.isNotEmpty()) {
                            parsed.add(ConfLine.Rule(key, act, tgt, rmk))
                        } else {
                            parsed.add(ConfLine.Raw(clean))
                        }
                    } else {
                        parsed.add(ConfLine.Raw(clean))
                    }
                }
            }
            return parsed
        }

        private fun persistConfSnapshot(rawText: String, lines: List<String>) {
            memConfLines = lines.toList()
            if (rawText.isNotEmpty()) {
                KV.putString(KV_WIFI_CONF_CACHE, rawText)
            }
        }

        private fun persistHotspotSnapshot(state: HotspotState) {
            memHotspotState = state
            KV.putBoolean(KV_WIFI_HOTSPOT_LOCK, state.lockExists)
            KV.putBoolean(KV_WIFI_HOTSPOT_FIXED, state.configFixedOn)
        }

        private fun persistNetSnapshot(state: NetProbeState) {
            memNetState = state
            KV.putString(KV_WIFI_NET_KIND, state.kind.name)
            KV.putString(KV_WIFI_NET_SSID, state.ssid)
            KV.putString(KV_WIFI_NET_BSSID, state.bssid)
            KV.putString(KV_WIFI_NET_CARRIER, state.cellCarrier)
            KV.putString(KV_WIFI_NET_CELL_LABEL, state.cellLabel)
        }

        private fun readHotspotFromKV(): HotspotState? {
            if (!KV.containsKey(KV_WIFI_HOTSPOT_LOCK)) return null
            return HotspotState(
                lockExists = KV.getBoolean(KV_WIFI_HOTSPOT_LOCK, false),
                configFixedOn = KV.getBoolean(KV_WIFI_HOTSPOT_FIXED, false)
            )
        }

        /**
         * 零耗时构建首帧缓存网络态：结合 ConnectivityManager 当前活跃传输通道校验，避免显示过期异类网络
         */
        private fun buildFastCachedNetState(appCtx: Context): NetProbeState? {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
            val hasWifiCap = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val hasCellCap = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true

            val cached = memNetState ?: run {
                val kindName = KV.getString(KV_WIFI_NET_KIND, null) ?: return@run null
                val kind = NetKind.entries.firstOrNull { it.name == kindName } ?: return@run null
                NetProbeState(
                    kind = kind,
                    ssid = KV.getString(KV_WIFI_NET_SSID, "").orEmpty(),
                    bssid = KV.getString(KV_WIFI_NET_BSSID, "").orEmpty(),
                    cellCarrier = KV.getString(KV_WIFI_NET_CARRIER, "").orEmpty(),
                    cellLabel = KV.getString(KV_WIFI_NET_CELL_LABEL, "").orEmpty()
                )
            }

            if (hasCellCap && !hasWifiCap) {
                val sysPlmn = probeSystemPlmnFast(appCtx)
                if (!sysPlmn.isNullOrEmpty()) {
                    val (carrier, label) = mapPlmnToCarrier(sysPlmn)
                    return NetProbeState(kind = NetKind.CELLULAR, cellCarrier = carrier, cellLabel = label)
                }
                if (cached?.kind == NetKind.CELLULAR) return cached
                return NetProbeState(kind = NetKind.CELLULAR, cellCarrier = "", cellLabel = "移动数据")
            }

            if (hasWifiCap) {
                return if (cached?.kind == NetKind.WIFI && (cached.ssid.isNotEmpty() || cached.bssid.isNotEmpty())) {
                    cached
                } else {
                    null
                }
            }

            return cached
        }

        private fun probeHotspotAndConfSingleShell(): Pair<HotspotState, List<String>> {
            val cfgPath = ClashConfig.clashConfigFilePath
            val cmd = """
                [ -f "$HOTSPOT_LOCK_PATH" ] && echo LOCK_ON || echo LOCK_OFF
                awk '/^[[:space:]]*#/ {next} /^[[:space:]]*(export[[:space:]]+)?proxy_hotspot[[:space:]]*=/ {sub(/#.*$/, ""); sub(/^[^=]*=/, ""); gsub(/["'\'' \t\r]/, ""); val=tolower(${'$'}0)} END {print "CFG=" val}' "$cfgPath" 2>/dev/null
                echo "$HOTSPOT_CONF_SPLIT"
                cat "$NETWORK_CONF_PATH" 2>/dev/null
            """.trimIndent()
            val out = Shell.cmd(cmd).exec().out
            val splitIdx = out.indexOf(HOTSPOT_CONF_SPLIT)
            val header = if (splitIdx >= 0) out.subList(0, splitIdx) else out
            val confLines = if (splitIdx >= 0 && splitIdx + 1 <= out.size) {
                out.subList(splitIdx + 1, out.size).toList()
            } else {
                emptyList()
            }
            val lockOn = header.any { it.trim() == "LOCK_ON" }
            val cfgLine = header.firstOrNull { it.startsWith("CFG=") }?.removePrefix("CFG=")?.trim().orEmpty()
            return HotspotState(lockExists = lockOn, configFixedOn = cfgLine == "true") to confLines
        }

        private fun probeHotspotState(): HotspotState {
            val cfgPath = ClashConfig.clashConfigFilePath
            val out = Shell.cmd(
                """
                [ -f "$HOTSPOT_LOCK_PATH" ] && echo LOCK_ON || echo LOCK_OFF
                awk '/^[[:space:]]*#/ {next} /^[[:space:]]*(export[[:space:]]+)?proxy_hotspot[[:space:]]*=/ {sub(/#.*$/, ""); sub(/^[^=]*=/, ""); gsub(/["'\'' \t\r]/, ""); val=tolower(${'$'}0)} END {print "CFG=" val}' "$cfgPath" 2>/dev/null
                """.trimIndent()
            ).exec().out
            val lockOn = out.any { it.trim() == "LOCK_ON" }
            val cfgLine = out.firstOrNull { it.startsWith("CFG=") }?.removePrefix("CFG=")?.trim().orEmpty()
            return HotspotState(
                lockExists = lockOn,
                configFixedOn = cfgLine == "true"
            )
        }

        private fun probeCurrentNetworkState(appCtx: Context): NetProbeState {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val activeCaps = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
            val hasWifiCap = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val hasCellCap = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true

            // 若系统连接能力已明确仅移动数据，跳过 Wi-Fi Shell 与重型 dumpsys wifi，直接走蜂窝分支
            if (hasCellCap && !hasWifiCap) {
                val plmn = probeDefaultDataPlmn(appCtx)
                val (carrier, label) = mapPlmnToCarrier(plmn)
                return NetProbeState(
                    kind = NetKind.CELLULAR,
                    cellCarrier = carrier,
                    cellLabel = label
                )
            }

            val (routeDev, rawSsid, rawBssid) = probeWifiAndRouteViaShell()
            val isCellRoute = routeDev.contains("rmnet") ||
                routeDev.contains("ccmni") ||
                routeDev.startsWith("seth_lte") ||
                routeDev.startsWith("ppp") ||
                routeDev.startsWith("wwan")

            val isWifiActive = when {
                routeDev.startsWith("wlan") -> true
                isCellRoute -> false
                hasWifiCap && !hasCellCap -> true
                rawSsid.isNotEmpty() || rawBssid.isNotEmpty() -> true
                else -> false
            }

            if (isWifiActive && (rawSsid.isNotEmpty() || rawBssid.isNotEmpty() || hasWifiCap || routeDev.startsWith("wlan"))) {
                return NetProbeState(
                    kind = NetKind.WIFI,
                    ssid = rawSsid,
                    bssid = rawBssid
                )
            }

            val plmn = probeDefaultDataPlmn(appCtx)
            val hasCellular = isCellRoute || hasCellCap || plmn.isNotEmpty()
            if (hasCellular) {
                val (carrier, label) = mapPlmnToCarrier(plmn)
                return NetProbeState(
                    kind = NetKind.CELLULAR,
                    cellCarrier = carrier,
                    cellLabel = label
                )
            }

            return NetProbeState(kind = NetKind.NONE)
        }

        private fun probeWifiAndRouteViaShell(): Triple<String, String, String> {
            val cmd = """
                rdev=$(ip -4 route get 223.5.5.5 2>/dev/null | sed -n 's/.* dev \([^ ]*\).*/\1/p' | head -n 1)
                printf 'ROUTE=%s\n' "${'$'}rdev"
                ws=$(cmd wifi status 2>/dev/null)
                ssid=""
                bssid=""
                if echo "${'$'}ws" | grep -q "Wifi is connected to"; then
                    ssid=$(echo "${'$'}ws" | sed -n 's/.*[[:space:]]SSID:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1)
                    bssid=$(echo "${'$'}ws" | sed -n 's/.*BSSID:[[:space:]]*\([0-9a-fA-F:][0-9a-fA-F:]*\).*/\1/p' | head -n 1)
                fi
                if [ -z "${'$'}ssid" ] || [ -z "${'$'}bssid" ]; then
                    wd=$(dumpsys wifi 2>/dev/null | grep -m 1 "mWifiInfo.*Supplicant state: COMPLETED")
                    [ -z "${'$'}wd" ] && wd=$(dumpsys wifi 2>/dev/null | grep "mWifiInfo" | grep "Supplicant state: COMPLETED" | head -n 1)
                    if [ -n "${'$'}wd" ]; then
                        ds=$(echo "${'$'}wd" | sed -n 's/.*[[:space:]]SSID:[[:space:]]*\(.*\),[[:space:]]*BSSID:.*/\1/p' | head -n 1 | sed 's/^"//; s/"$//')
                        [ -z "${'$'}ds" ] && ds=$(echo "${'$'}wd" | sed -n 's/.*[[:space:]]SSID:[[:space:]]*"\{0,1\}\([^",]*\)"\{0,1\}.*/\1/p' | head -n 1)
                        db=$(echo "${'$'}wd" | sed -n 's/.*BSSID:[[:space:]]*\([0-9a-fA-F:][0-9a-fA-F:]*\).*/\1/p' | head -n 1)
                        [ -z "${'$'}ssid" ] && ssid="${'$'}ds"
                        [ -z "${'$'}bssid" ] && bssid="${'$'}db"
                    fi
                fi
                printf 'SSID=%s\n' "${'$'}ssid"
                printf 'BSSID=%s\n' "${'$'}bssid"
            """.trimIndent()
            val out = Shell.cmd(cmd).exec().out
            var routeDev = ""
            var ssid = ""
            var bssid = ""
            for (line in out) {
                when {
                    line.startsWith("ROUTE=") -> routeDev = line.removePrefix("ROUTE=").trim()
                    line.startsWith("SSID=") -> ssid = line.removePrefix("SSID=").trim()
                    line.startsWith("BSSID=") -> bssid = line.removePrefix("BSSID=").trim().lowercase()
                }
            }
            if (ssid in setOf("<unknown ssid>", "<none>", "null")) ssid = ""
            if (bssid in setOf("00:00:00:00:00:00", "<none>", "null")) bssid = ""
            return Triple(routeDev, ssid, bssid)
        }

        private fun probeSystemPlmnFast(appCtx: Context): String? {
            return runCatching {
                val subId = SubscriptionManager.getDefaultDataSubscriptionId()
                val baseTm = appCtx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                val tm = if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    baseTm?.createForSubscriptionId(subId) ?: baseTm
                } else {
                    baseTm
                }
                extractValidPlmn(tm?.simOperator) ?: extractValidPlmn(tm?.networkOperator)
            }.getOrNull()
        }

        private fun probeDefaultDataPlmn(appCtx: Context): String {
            val sysPlmn = probeSystemPlmnFast(appCtx)
            if (!sysPlmn.isNullOrEmpty()) return sysPlmn

            val shellCmd = """
                sim_num=$(getprop gsm.sim.operator.numeric 2>/dev/null | tr -d ' \r\n')
                op_num=$(getprop gsm.operator.numeric 2>/dev/null | tr -d ' \r\n')
                c_isub=$(dumpsys isub 2>/dev/null | sed '/Local logs/,${'$'}d')
                c_tel=$(dumpsys telephony.registry 2>/dev/null)
                dsub=$(printf '%s\n' "${'$'}c_tel" | sed -n 's/.*mActiveDataSubId=\([0-9][0-9]*\).*/\1/p' | head -n 1)
                [ -z "${'$'}dsub" ] && dsub=$(printf '%s\n' "${'$'}c_isub" | sed -n 's/.*defaultDataSubId=\([0-9][0-9]*\).*/\1/p' | head -n 1)
                [ -z "${'$'}dsub" ] && dsub=$(settings get global multi_sim_data_call 2>/dev/null | tr -cd '0-9')
                case "${'$'}dsub" in ""|0|2147483647) dsub="" ;; esac
                slot=""
                c_line=""
                if [ -n "${'$'}dsub" ]; then
                    c_line=$(printf '%s\n' "${'$'}c_isub" | grep -E "(^|[^A-Za-z0-9_])(id|subId)=${'$'}dsub([^0-9]|$)" | grep -E "simSlotIndex=[0-9]" | head -n 1)
                    slot=$(printf '%s\n' "${'$'}c_line" | sed -n 's/.*simSlotIndex=\([0-9][0-9]*\).*/\1/p')
                fi
                [ -z "${'$'}slot" ] && slot=$(printf '%s\n' "${'$'}c_isub" | sed -n 's/.*defaultDataPhoneId=\([0-9][0-9]*\).*/\1/p' | head -n 1)
                case "${'$'}slot" in
                    0|1|2|3)
                        slot_idx=$((slot + 1))
                        s_plmn=$(printf '%s' "${'$'}sim_num" | cut -d',' -f"${'$'}slot_idx" | tr -cd '0-9')
                        n_plmn=$(printf '%s' "${'$'}op_num" | cut -d',' -f"${'$'}slot_idx" | tr -cd '0-9')
                        [ -n "${'$'}s_plmn" ] && [ "${'$'}s_plmn" != "00000" ] && [ "${'$'}s_plmn" != "000000" ] && echo "PLMN=${'$'}s_plmn" && exit 0
                        [ -n "${'$'}n_plmn" ] && [ "${'$'}n_plmn" != "00000" ] && [ "${'$'}n_plmn" != "000000" ] && echo "PLMN=${'$'}n_plmn" && exit 0
                        ;;
                esac
                if [ -n "${'$'}c_line" ]; then
                    c_mcc=$(printf '%s\n' "${'$'}c_line" | sed -n 's/.*mcc=\([0-9][0-9]*\).*/\1/p')
                    [ -z "${'$'}c_mcc" ] && c_mcc=$(printf '%s\n' "${'$'}c_line" | sed -n 's/.*mcc_string=\([0-9][0-9]*\).*/\1/p')
                    c_mnc=$(printf '%s\n' "${'$'}c_line" | sed -n 's/.*mnc=\([0-9][0-9]*\).*/\1/p')
                    [ -z "${'$'}c_mnc" ] && c_mnc=$(printf '%s\n' "${'$'}c_line" | sed -n 's/.*mnc_string=\([0-9][0-9]*\).*/\1/p')
                    if [ "${'$'}{#c_mcc}" -eq 3 ] && [ "${'$'}c_mcc" != "000" ] && [ -n "${'$'}c_mnc" ] && [ "${'$'}{#c_mnc}" -le 3 ]; then
                        [ ${'$'}{#c_mnc} -eq 1 ] && c_mnc="0${'$'}c_mnc"
                        echo "PLMN=${'$'}c_mcc${'$'}c_mnc" && exit 0
                    fi
                fi
                fallback=$(printf '%s\n' "${'$'}sim_num" | tr ',' '\n' | tr -cd '0-9\n' | grep -E '^460[0-9][0-9]$' | head -n 1)
                [ -z "${'$'}fallback" ] && fallback=$(printf '%s\n' "${'$'}op_num" | tr ',' '\n' | tr -cd '0-9\n' | grep -E '^460[0-9][0-9]$' | head -n 1)
                [ -z "${'$'}fallback" ] && fallback=$(printf '%s\n%s\n' "${'$'}sim_num" "${'$'}op_num" | tr ',' '\n' | tr -cd '0-9\n' | grep -E '^[0-9]{5,6}$' | grep -vx '00000' | grep -vx '000000' | head -n 1)
                echo "PLMN=${'$'}fallback"
            """.trimIndent()
            val out = Shell.cmd(shellCmd).exec().out
            val raw = out.firstOrNull { it.startsWith("PLMN=") }?.removePrefix("PLMN=").orEmpty()
            return extractValidPlmn(raw).orEmpty()
        }

        private fun extractValidPlmn(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val digits = raw.filter { it.isDigit() }
            if (digits.length !in 5..6 || digits == "00000" || digits == "000000") return null
            return digits
        }

        private fun mapPlmnToCarrier(plmn: String): Pair<String, String> {
            return when (plmn) {
                "46000", "46002", "46004", "46007", "46008" -> "mobile" to "中国移动"
                "46001", "46006", "46009" -> "unicom" to "中国联通"
                "46003", "46005", "46011" -> "telecom" to "中国电信"
                "46015" -> "broadnet" to "中国广电"
                "" -> "" to "移动数据"
                else -> "other_$plmn" to "其他运营商 ($plmn)"
            }
        }
    }
}
