package com.dashboard.kotlin

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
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
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dashboard.kotlin.MApplication.Companion.KV
import com.dashboard.kotlin.clashhelper.ClashConfig
import com.dashboard.kotlin.clashhelper.ClashStatus
import com.dashboard.kotlin.databinding.FragmentWifiConfPageBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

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
        val bgColorRes: Int,
        val textColorRes: Int
    ) {
        NODE(
            "node", "切换节点", "切节点", true,
            "目标节点 (如 PROXY:节点)", R.color.accent_soft_bg, R.color.accent_soft_text
        ),
        DIRECT(
            "direct", "真直连", "真直连", false,
            "", R.color.signal_active_bg, R.color.signal_active_text
        ),
        GLOBAL(
            "global", "全局代理", "全局代理", true,
            "可选节点 (如 GLOBAL:节点)", R.color.badge_purple_bg, R.color.badge_purple_text
        ),
        RULE(
            "rule", "规则模式", "规则模式", false,
            "", R.color.badge_neutral_bg, R.color.badge_neutral_text
        ),
        AUTO_ISP(
            "auto_isp", "热点识别", "热点识别", true,
            "兜底目标 (如 PROXY:节点)", R.color.badge_teal_bg, R.color.badge_teal_text
        );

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
    private var activeSheetDialog: BottomSheetDialog? = null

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
        loadInitialData()
        loadProxyCandidatesAsync()
    }

    override fun onResume() {
        super.onResume()
        registerRealtimeNetworkCallbacks()
        scheduleNetworkAndHotspotRefresh(delayMs = 0L)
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
        activeSheetDialog?.dismiss()
        activeSheetDialog = null
        super.onDestroyView()
        _binding = null
    }

    private fun setupVisualStyle() {
        val ctx = requireContext()
        binding.viewNetDot.background = UiKit.dotDrawable(ctx, R.color.text_secondary)
        binding.btnReset.background = UiKit.pillDrawable(
            ctx,
            R.color.bg_surface_secondary,
            R.color.border_subtle,
            radiusDp = 22f
        )
        binding.btnFillSsid.background = UiKit.pillDrawable(ctx, R.color.accent_soft_bg, radiusDp = 19f)
        binding.btnFillBssid.background = UiKit.pillDrawable(ctx, R.color.accent_soft_bg, radiusDp = 19f)
        binding.btnFillCell.background = UiKit.pillDrawable(ctx, R.color.accent_soft_bg, radiusDp = 19f)
        applyHotspotIconUI()
    }

    private fun applyHotspotIconUI() {
        if (_binding == null) return
        binding.btnHotspotProxy.setImageResource(
            if (hotspotState.isActive) R.drawable.ic_hotspot_on else R.drawable.ic_hotspot_off
        )
    }

    private fun applyNetworkHeaderUI() {
        val ctx = context ?: return
        if (_binding == null) return
        val dot = binding.viewNetDot.background as? GradientDrawable
        when (netState.kind) {
            NetKind.WIFI -> {
                dot?.setColor(ContextCompat.getColor(ctx, R.color.signal_active_dot))
                binding.tvCurSsid.text = netState.ssid.ifEmpty { "已连接 Wi-Fi" }
                binding.tvCurBssid.text = netState.bssid.ifEmpty { "未获取到 BSSID" }
                binding.btnFillSsid.visibility = if (netState.ssid.isNotEmpty()) View.VISIBLE else View.GONE
                binding.btnFillBssid.visibility = if (netState.bssid.isNotEmpty()) View.VISIBLE else View.GONE
                binding.btnFillCell.visibility = View.GONE
                binding.rowQuickPick.visibility =
                    if (netState.ssid.isNotEmpty() || netState.bssid.isNotEmpty()) View.VISIBLE else View.GONE
            }
            NetKind.CELLULAR -> {
                dot?.setColor(ContextCompat.getColor(ctx, R.color.accent_primary))
                binding.tvCurSsid.text = netState.cellLabel.ifEmpty { "移动数据" }
                binding.tvCurBssid.text = netState.cellRuleKey
                binding.btnFillSsid.visibility = View.GONE
                binding.btnFillBssid.visibility = View.GONE
                binding.btnFillCell.visibility = View.VISIBLE
                binding.rowQuickPick.visibility = View.VISIBLE
            }
            NetKind.NONE -> {
                dot?.setColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                binding.tvCurSsid.text = "当前无可用网络"
                binding.tvCurBssid.text = "未连接 Wi-Fi 或移动数据"
                binding.btnFillSsid.visibility = View.GONE
                binding.btnFillBssid.visibility = View.GONE
                binding.btnFillCell.visibility = View.GONE
                binding.rowQuickPick.visibility = View.GONE
            }
        }
    }

    private fun setupControls() {
        binding.btnHotspotProxy.setOnClickListener { buttonView ->
            buttonView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            toggleHotspotProxy()
        }

        binding.btnReset.setOnClickListener { showResetOptionsSheet() }
        binding.btnReset.setOnLongClickListener {
            updateBaselineFromDisk()
            true
        }

        binding.btnSave.setOnClickListener { saveWifiConf() }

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
            if (targetAdapter.count > 0) binding.etTarget.showDropDown()
        }
        binding.etTarget.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && targetAdapter.count > 0) binding.etTarget.showDropDown()
        }

        binding.btnAddRule.setOnClickListener { addOrUpdateRule() }

        ruleAdapter = RuleAdapter(
            onItemClick = { rule ->
                binding.etMatchKey.setText(rule.key)
                binding.etMatchKey.setSelection(rule.key.length)
                binding.spAction.setSelection(rule.action.ordinal)
                binding.etTarget.setText(rule.target, false)
                binding.etRemark.setText(rule.remark)
                Toast.makeText(context, "已填充到编辑区，修改后点击「添加」更新", Toast.LENGTH_SHORT).show()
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
     * 显性展示重置选项 Sheet（消除原先必须长按重置键的隐藏规则）
     */
    private fun showResetOptionsSheet() {
        val ctx = context ?: return
        val baseline = KV.getString(KV_WIFI_CONF_BASELINE, "") ?: ""
        val dp = ctx.resources.displayMetrics.density
        fun dpInt(v: Float) = (v * dp).toInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(20f), dpInt(10f), dpInt(20f), dpInt(24f))
        }
        root.addView(
            View(ctx).apply {
                setBackgroundResource(R.drawable.bg_sheet_grabber)
                layoutParams = LinearLayout.LayoutParams(dpInt(36f), dpInt(4f)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dpInt(14f)
                }
            }
        )
        root.addView(
            TextView(ctx).apply {
                text = "网络联动基准管理"
                textSize = 18f
                setTypeface(null, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            }
        )
        root.addView(
            TextView(ctx).apply {
                text = "可选择恢复为历史基准，或将当前已保存规则更新为新基准"
                textSize = 13.5f
                setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dpInt(4f)
                    bottomMargin = dpInt(16f)
                }
            }
        )

        lateinit var sheet: BottomSheetDialog

        fun addSheetOption(title: String, subtitle: String, danger: Boolean, enabled: Boolean, onClick: () -> Unit) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                minimumHeight = dpInt(58f)
                isEnabled = enabled
                alpha = if (enabled) 1f else 0.45f
                setPadding(dpInt(16f), dpInt(12f), dpInt(16f), dpInt(12f))
                background = UiKit.pillDrawable(
                    ctx,
                    if (danger) R.color.signal_danger_bg else R.color.bg_surface_secondary,
                    null,
                    14f
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dpInt(10f)
                }
                setOnClickListener {
                    sheet.dismiss()
                    onClick()
                }
            }
            row.addView(
                TextView(ctx).apply {
                    text = title
                    textSize = 15.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(
                        ContextCompat.getColor(
                            ctx,
                            if (danger) R.color.signal_danger_text else R.color.text_primary
                        )
                    )
                }
            )
            row.addView(
                TextView(ctx).apply {
                    text = subtitle
                    textSize = 12.5f
                    setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dpInt(2f)
                    }
                }
            )
            root.addView(row)
        }

        addSheetOption(
            title = "恢复为基准配置",
            subtitle = if (baseline.isBlank()) "暂无已保存基准，请先点击下方保存新基准" else "将覆盖当前编辑中的规则并热生效",
            danger = true,
            enabled = baseline.isNotBlank()
        ) {
            resetToBaselineConf(baseline)
        }

        addSheetOption(
            title = "将当前生效规则设为新基准",
            subtitle = "备份当前系统中的联动配置文件以便日后一键回滚",
            danger = false,
            enabled = true
        ) {
            updateBaselineFromDisk()
        }

        activeSheetDialog?.dismiss()
        sheet = UiKit.createAppleSheet(ctx, root)
        sheet.setOnDismissListener {
            if (activeSheetDialog === sheet) activeSheetDialog = null
        }
        activeSheetDialog = sheet
        sheet.show()
    }

    /**
     * 切换 /data/clash/run/proxy_hotspot.lock，并在 Clash 运行期实时热刷新热点防火墙规则链
     */
    private fun toggleHotspotProxy() {
        val ctx = context ?: return
        if (ClashStatus.isCmdRunning || isHotspotToggling) {
            applyHotspotIconUI()
            Toast.makeText(ctx, "当前有命令正在执行，请稍后再试", Toast.LENGTH_SHORT).show()
            return
        }
        if (hotspotState.configFixedOn) {
            applyHotspotIconUI()
            Toast.makeText(ctx, "热点代理已在配置文件中设为常开", Toast.LENGTH_SHORT).show()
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

            withContext(Dispatchers.Main) {
                isHotspotToggling = false
                if (_binding == null || !isAdded) return@withContext
                hotspotState = latestHotspot
                applyHotspotIconUI()
                if (ok) {
                    val tip = if (targetOn) "已开启热点共享代理" else "已关闭热点共享代理"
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
        networkCallback?.let { cb -> runCatching { cm.unregisterNetworkCallback(cb) } }
        networkCallback = null
        transportCallback?.let { cb -> runCatching { cm.unregisterNetworkCallback(cb) } }
        transportCallback = null
    }

    private fun scheduleNetworkAndHotspotRefresh(delayMs: Long) {
        if (_binding == null || !isAdded) return
        val appCtx = context?.applicationContext ?: return
        networkRefreshJob?.cancel()
        networkRefreshJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            if (delayMs > 0L) delay(delayMs)
            val latestNet = probeCurrentNetworkState(appCtx)
            val latestHotspot = probeHotspotState()
            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                netState = latestNet
                hotspotState = latestHotspot
                applyNetworkHeaderUI()
                applyHotspotIconUI()
                recomputeHighlightAndNotify()
            }
        }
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
        return HotspotState(lockExists = lockOn, configFixedOn = cfgLine == "true")
    }

    private fun probeCurrentNetworkState(appCtx: Context): NetProbeState {
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeCaps = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
        val hasWifiCap = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val hasCellCap = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true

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
            return NetProbeState(kind = NetKind.WIFI, ssid = rawSsid, bssid = rawBssid)
        }

        val plmn = probeDefaultDataPlmn(appCtx)
        val hasCellular = isCellRoute || hasCellCap || plmn.isNotEmpty()
        if (hasCellular) {
            val (carrier, label) = mapPlmnToCarrier(plmn)
            return NetProbeState(kind = NetKind.CELLULAR, cellCarrier = carrier, cellLabel = label)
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
                wd=$(dumpsys wifi 2>/dev/null | grep "mWifiInfo" | grep "Supplicant state: COMPLETED" | head -n 1)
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

    private fun probeDefaultDataPlmn(appCtx: Context): String {
        val sysPlmn = runCatching {
            val subId = SubscriptionManager.getDefaultDataSubscriptionId()
            val baseTm = appCtx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            val tm = if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                baseTm?.createForSubscriptionId(subId) ?: baseTm
            } else {
                baseTm
            }
            extractValidPlmn(tm?.simOperator) ?: extractValidPlmn(tm?.networkOperator)
        }.getOrNull()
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

    private fun mapPlmnToCarrier(plmn: String): Pair<String, String> = when (plmn) {
        "46000", "46002", "46004", "46007", "46008" -> "mobile" to "中国移动"
        "46001", "46006", "46009" -> "unicom" to "中国联通"
        "46003", "46005", "46011" -> "telecom" to "中国电信"
        "46015" -> "broadnet" to "中国广电"
        "" -> "" to "移动数据"
        else -> "other_$plmn" to "其他运营商 ($plmn)"
    }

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
            Toast.makeText(context, "请先输入 Wi-Fi 名称、BSSID 或运营商规则", Toast.LENGTH_SHORT).show()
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
            Toast.makeText(context, "切换节点需要填写目标节点", Toast.LENGTH_SHORT).show()
            return
        }

        val existing = allLines.filterIsInstance<ConfLine.Rule>()
            .firstOrNull { it.key.equals(key, ignoreCase = true) }

        if (existing != null) {
            existing.key = key
            existing.action = action
            existing.target = target
            existing.remark = remark
            Toast.makeText(context, "已更新规则，点击「保存」即可生效", Toast.LENGTH_SHORT).show()
        } else {
            allLines.add(ConfLine.Rule(key, action, target, remark))
            Toast.makeText(context, "已添加规则，点击「保存」即可生效", Toast.LENGTH_SHORT).show()
        }

        if (target.isNotEmpty() && targetCandidates.add(target)) {
            updateTargetAdapter()
        }

        binding.etMatchKey.setText("")
        binding.etRemark.setText("")
        refreshRuleList()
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

    private fun refreshRuleList() {
        displayedRules.clear()
        displayedRules.addAll(allLines.filterIsInstance<ConfLine.Rule>())
        binding.tvRuleCount.text = "已配置规则 (${displayedRules.size})"
        recomputeHighlightAndNotify()
    }

    private fun collectTargetsFromParsed(lines: List<ConfLine>) {
        lines.filterIsInstance<ConfLine.Rule>().forEach { rule ->
            if (rule.target.isNotEmpty()) targetCandidates.add(rule.target)
        }
    }

    private fun loadInitialData() {
        val appCtx = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val latestHotspot = probeHotspotState()
            val latestNet = probeCurrentNetworkState(appCtx)

            val confLines = Shell.cmd("cat \"$NETWORK_CONF_PATH\" 2>/dev/null").exec().out
            val rawText = confLines.joinToString("\n").trimEnd('\n')
            if (rawText.isNotBlank() && KV.getString(KV_WIFI_CONF_BASELINE, null) == null) {
                KV.putString(KV_WIFI_CONF_BASELINE, rawText)
            }
            val parsed = parseConfLines(confLines)

            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                hotspotState = latestHotspot
                netState = latestNet
                applyHotspotIconUI()
                applyNetworkHeaderUI()
                allLines.clear()
                allLines.addAll(parsed)
                collectTargetsFromParsed(parsed)
                refreshRuleList()
                updateTargetAdapter()
            }
        }
    }

    private fun resetToBaselineConf(baseline: String) {
        binding.btnReset.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val ok = writeConfContent(baseline)
            val parsed = parseConfLines(baseline.lines())
            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                binding.btnReset.isEnabled = true
                if (ok) {
                    allLines.clear()
                    allLines.addAll(parsed)
                    collectTargetsFromParsed(parsed)
                    binding.etMatchKey.setText("")
                    binding.etTarget.setText("", false)
                    binding.etRemark.setText("")
                    refreshRuleList()
                    updateTargetAdapter()
                    Toast.makeText(context, "已恢复基准规则，0.5 秒后热生效", Toast.LENGTH_SHORT).show()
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
            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                binding.btnReset.isEnabled = true
                if (rawText.isNotBlank()) {
                    KV.putString(KV_WIFI_CONF_BASELINE, rawText)
                    allLines.clear()
                    allLines.addAll(parsed)
                    collectTargetsFromParsed(parsed)
                    refreshRuleList()
                    updateTargetAdapter()
                    Toast.makeText(context, "已将当前配置保存为最新重置基准", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "当前配置为空或读取失败", Toast.LENGTH_SHORT).show()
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
                            if (node.isNotEmpty()) fetched.add("$groupName:$node")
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
            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                binding.btnSave.isEnabled = true
                if (ok) {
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
            val btnDelete: ImageButton,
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

            // 左侧容器预留 8dp + 胶囊内边距 8dp，确保生效与未生效行文字垂直对齐零位移
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dpInt(54f)
                setPadding(dpInt(8f), dpInt(8f), dpInt(6f), dpInt(8f))
                val outValue = TypedValue()
                ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                setBackgroundResource(outValue.resourceId)
            }

            val leftCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val tvKey = TextView(ctx).apply {
                setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dpInt(8f), dpInt(2.5f), dpInt(8f), dpInt(2.5f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val tvRemark = TextView(ctx).apply {
                setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dpInt(8f), 0, dpInt(8f), 0)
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
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setPadding(dpInt(9f), dpInt(4f), dpInt(9f), dpInt(4f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dpInt(8f)
                }
            }

            val btnDelete = ImageButton(ctx).apply {
                setImageResource(R.drawable.ic_delete)
                contentDescription = ctx.getString(R.string.cd_delete_rule)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dpInt(12f), dpInt(12f), dpInt(12f), dpInt(12f))
                val outVal = TypedValue()
                ctx.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outVal, true)
                setBackgroundResource(outVal.resourceId)
                layoutParams = LinearLayout.LayoutParams(dpInt(44f), dpInt(44f)).apply {
                    marginStart = dpInt(2f)
                }
            }

            val divider = View(ctx).apply {
                setBackgroundColor(ContextCompat.getColor(ctx, R.color.divider_hairline))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dpInt(0.8f).coerceAtLeast(1)
                ).apply {
                    marginStart = dpInt(16f)
                    marginEnd = dpInt(16f)
                }
            }

            row.addView(leftCol)
            row.addView(tvBadge)
            row.addView(btnDelete)
            container.addView(row)
            container.addView(divider)
            return VH(container, tvKey, tvRemark, tvBadge, btnDelete, divider)
        }

        override fun getItemCount(): Int = displayedRules.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ctx = holder.root.context
            val dp = ctx.resources.displayMetrics.density
            fun dpInt(v: Float) = (v * dp).toInt()
            val rule = displayedRules[position]
            val isActive = position == activeRuleIndex

            holder.tvKey.text = rule.key
            if (isActive) {
                holder.tvKey.setTextColor(ContextCompat.getColor(ctx, R.color.signal_active_text))
                holder.tvKey.background = UiKit.pillDrawable(
                    ctx,
                    R.color.signal_active_bg,
                    R.color.signal_active_stroke,
                    radiusDp = 999f
                )
            } else {
                holder.tvKey.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                holder.tvKey.background = null
            }
            holder.tvKey.setPadding(dpInt(8f), dpInt(2.5f), dpInt(8f), dpInt(2.5f))

            if (rule.remark.isNotEmpty()) {
                holder.tvRemark.visibility = View.VISIBLE
                holder.tvRemark.text = rule.remark
            } else {
                holder.tvRemark.visibility = View.GONE
            }

            val badgeText = if (rule.action.needTarget && rule.target.isNotEmpty()) {
                "${rule.action.shortLabel} · ${rule.target.substringAfter(':')}"
            } else {
                rule.action.shortLabel
            }
            holder.tvBadge.text = badgeText

            if (isActive) {
                holder.tvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.signal_active_text))
                holder.tvBadge.background = UiKit.pillDrawable(
                    ctx,
                    R.color.signal_active_bg,
                    R.color.signal_active_stroke,
                    radiusDp = 999f
                )
            } else {
                holder.tvBadge.setTextColor(ContextCompat.getColor(ctx, rule.action.textColorRes))
                holder.tvBadge.background = UiKit.pillDrawable(
                    ctx,
                    rule.action.bgColorRes,
                    null,
                    radiusDp = 999f
                )
            }
            holder.tvBadge.setPadding(dpInt(9f), dpInt(4f), dpInt(9f), dpInt(4f))

            holder.divider.visibility = if (position == displayedRules.lastIndex) View.GONE else View.VISIBLE
            holder.root.getChildAt(0).setOnClickListener { onItemClick(rule) }
            holder.btnDelete.setOnClickListener { onDeleteClick(rule) }
        }
    }

    companion object {
        private const val NETWORK_CONF_PATH = "/data/clash/network.conf"
        private const val HOTSPOT_LOCK_PATH = "/data/clash/run/proxy_hotspot.lock"
        private const val KV_WIFI_CONF_BASELINE = "WIFI_CONF_BASELINE"
        private val BSSID_KEY_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
    }
}
