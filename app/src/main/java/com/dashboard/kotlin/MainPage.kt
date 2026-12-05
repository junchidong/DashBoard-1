package com.dashboard.kotlin

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextPaint
import android.util.Log
import android.util.TypedValue
import android.view.*
import android.webkit.WebView
import android.widget.*
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.widget.TextViewCompat
import androidx.core.widget.addTextChangedListener
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.navigation.findNavController
import com.dashboard.kotlin.MApplication.Companion.KV
import com.dashboard.kotlin.clashhelper.ClashConfig
import com.dashboard.kotlin.clashhelper.ClashStatus
import com.dashboard.kotlin.clashhelper.CommandHelper
import com.dashboard.kotlin.clashhelper.RootShellHelper
import com.dashboard.kotlin.clashhelper.WebUI
import com.dashboard.kotlin.databinding.FragmentMainPageBinding
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@DelicateCoroutinesApi
class MainPage : Fragment(), androidx.appcompat.widget.Toolbar.OnMenuItemClickListener,
    View.OnLongClickListener {

    private enum class MainCardState {
        NoRoot, CmdRunning, Running, Stop
    }

    private var _binding: FragmentMainPageBinding? = null
    private val binding get() = _binding!!
    private var autoReturnAfterCmd = false
    private var pendingReturnPage: Int? = null
    private var autoReturnJob: Job? = null
    private var isDetectingWebUI = false
    private var isSwitchingTun = false
    private var webUiMismatchDialog: AlertDialog? = null

    @Volatile
    private var hasRootAccess = false
    private var lastCardState: MainCardState? = null
    private val rootRetrySignal = MutableSharedFlow<Unit>(extraBufferCapacity = 2)

    private val _pagerIdleFlow = MutableStateFlow(true)
    val pagerIdleFlow: StateFlow<Boolean> = _pagerIdleFlow.asStateFlow()
    private var pendingResourceText: String? = null
    private var lastSavedPageIndex: Int = -1

    private var cmdLogController: CmdLogController? = null
    private var kernelLogController: KernelLogController? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentMainPageBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        cmdLogController?.onHostStart()
        kernelLogController?.onHostStart()
    }

    override fun onStop() {
        cmdLogController?.onHostStop()
        kernelLogController?.onHostStop()
        super.onStop()
    }

    override fun onDestroyView() {
        cmdLogController?.onHostDestroy()
        cmdLogController = null
        kernelLogController?.onHostDestroy()
        kernelLogController = null
        _binding?.layoutPages?.viewPager?.apply {
            onPageChanged = null
            onIdleStateChanged = null
        }
        pendingResourceText = null
        _pagerIdleFlow.value = true
        super.onDestroyView()
        autoReturnJob?.cancel()
        autoReturnJob = null
        runningStatusScope?.cancel()
        runningStatusScope = null
        webUiMismatchDialog?.dismiss()
        webUiMismatchDialog = null
        isDetectingWebUI = false
        lastCardState = null
        _binding = null
    }

    @SuppressLint("SetTextI18n")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        Log.d("ViewCreated", "MainPageViewCreated")

        binding.mToolbar.setOnMenuItemClickListener(this)
        binding.tvToolbarTitle.text = getString(R.string.app_name) +
                "-V" +
                BuildConfig.VERSION_NAME.replace(Regex(".r.+$"), "")
        initTunBadgeStyle()
        applyAdaptiveMainTheme()
        refreshWebDashboardSubtitle()

        binding.layoutToolbarTitle.setOnLongClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (!hasRootAccess) {
                Toast.makeText(context, "暂无 Root 权限", Toast.LENGTH_SHORT).show()
                rootRetrySignal.tryEmit(Unit)
                return@setOnLongClickListener true
            }
            if (ClashStatus.isCmdRunning || isSwitchingTun) {
                Toast.makeText(context, "正在执行其他命令，请稍候", Toast.LENGTH_SHORT).show()
                return@setOnLongClickListener true
            }
            isSwitchingTun = true
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val runStatus = ClashStatus.getRunStatus()
                    if (runStatus == ClashStatus.Status.CmdRunning) {
                        context?.let {
                            Toast.makeText(it, "正在执行其他命令，请稍候", Toast.LENGTH_SHORT).show()
                        }
                        return@launch
                    }
                    val currentTun = withContext(Dispatchers.IO) {
                        ClashConfig.invalidateCache()
                        ClashConfig.tunEnabled
                    }
                    val targetTun = !currentTun
                    val modeLabel = if (targetTun) "TUN 模式" else "TPROXY 模式"
                    val wasRunning = (runStatus == ClashStatus.Status.Running)

                    if (wasRunning) {
                        autoReturnJob?.cancel()
                        pendingReturnPage = binding.layoutPages.viewPager.currentItem
                        autoReturnAfterCmd = true
                        context?.let {
                            Toast.makeText(it, "正在切换至 $modeLabel 并重启...", Toast.LENGTH_SHORT).show()
                        }
                        binding.layoutPages.viewPager.setCurrentItem(1, true)
                    }

                    val result = ClashStatus.switchTunAndRestart(
                        targetTunEnabled = targetTun,
                        wasRunning = wasRunning
                    )
                    if (_binding == null) return@launch
                    val latestTun = withContext(Dispatchers.IO) { ClashConfig.tunEnabled }
                    if (_binding == null) return@launch
                    updateTunBadge(latestTun)

                    val msg = when {
                        result.success && !wasRunning -> "已切换为 $modeLabel（下次启动生效）"
                        result.success -> "已切换至 $modeLabel"
                        result.rolledBack -> "切换 $modeLabel 失败，已回滚原配置"
                        else -> "切换 $modeLabel 失败：${result.errorMessage}"
                    }
                    context?.let { Toast.makeText(it, msg, Toast.LENGTH_SHORT).show() }
                } finally {
                    isSwitchingTun = false
                }
            }
            true
        }

        // 按每台手机实际可用宽度，一次性计算最大不折行字号并锁定
        binding.layoutButtons.resourcesStatusText.apply {
            TextViewCompat.setAutoSizeTextTypeWithDefaults(
                this,
                TextViewCompat.AUTO_SIZE_TEXT_TYPE_NONE
            )
            maxLines = 2
            includeFontPadding = false
            fontFeatureSettings = "tnum"
            letterSpacing = -0.02f
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)

            val density = resources.displayMetrics.density
            val minPx = 6.5f * density
            val maxPx = 11.2f * density
            val safeMarginPx = (2f * density).toInt()
            var lastAvailWidth = -1

            addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
                val availWidth = (right - left) - paddingLeft - paddingRight - safeMarginPx
                if (availWidth <= 0 || availWidth == lastAvailWidth) return@addOnLayoutChangeListener
                lastAvailWidth = availWidth

                val testPaint = TextPaint(paint)
                val sample1 = "↑ 999.9MB/S ↓ 999.9MB/S"
                val sample2 = "RES 999.99MB · CPU 999.9%"

                var low = minPx
                var high = maxPx
                repeat(12) {
                    val mid = (low + high) / 2f
                    testPaint.textSize = mid
                    val needWidth = maxOf(
                        testPaint.measureText(sample1),
                        testPaint.measureText(sample2)
                    )
                    if (needWidth <= availWidth) {
                        low = mid
                    } else {
                        high = mid
                    }
                }
                if (abs(textSize - low) > 0.5f) {
                    post {
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, low)
                    }
                }
            }
        }

        binding.layoutButtons.run {
            clashStatus.setOnClickListener {
                if (!hasRootAccess) {
                    Toast.makeText(context, "正在重新检测 Root 权限...", Toast.LENGTH_SHORT).show()
                    rootRetrySignal.tryEmit(Unit)
                    return@setOnClickListener
                }
                autoReturnJob?.cancel()
                pendingReturnPage = binding.layoutPages.viewPager.currentItem
                autoReturnAfterCmd = true
                ClashStatus.switch()
            }
            clashStatus.setOnLongClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                if (!hasRootAccess) {
                    Toast.makeText(context, "暂无 Root 权限", Toast.LENGTH_SHORT).show()
                    rootRetrySignal.tryEmit(Unit)
                    return@setOnLongClickListener true
                }
                if (ClashStatus.isCmdRunning || !v.isClickable) {
                    Toast.makeText(context, "正在执行其他命令，请稍候", Toast.LENGTH_SHORT).show()
                    return@setOnLongClickListener true
                }
                autoReturnJob?.cancel()
                pendingReturnPage = binding.layoutPages.viewPager.currentItem
                autoReturnAfterCmd = true
                Toast.makeText(context, "正在重启 Clash...", Toast.LENGTH_SHORT).show()
                binding.layoutPages.viewPager.setCurrentItem(1, true)
                ClashStatus.restart()
                true
            }

            menuIpCheck.setOnClickListener {
                runCatching {
                    it.findNavController().navigate(R.id.action_mainPage_to_ipCheckPage)
                }
            }
            menuIpCheck.setOnLongClickListener {
                runCatching {
                    it.findNavController().navigate(R.id.action_mainPage_to_packagesConfPage)
                }
                true
            }

            menuWebDashboard.setOnLongClickListener(this@MainPage)
            menuWebDashboard.setOnClickListener {
                openWebDashboard()
            }

            menuSpeedTest.setOnClickListener {
                runCatching {
                    it.findNavController().navigate(R.id.action_mainPage_to_speedTestPage)
                }
            }
            menuSpeedTest.setOnLongClickListener {
                runCatching {
                    it.findNavController().navigate(R.id.action_mainPage_to_wifiConfPage)
                }
                true
            }
        }

        val pager = binding.layoutPages.viewPager
        val emptyPage = View(requireContext())
        val cmdCtrl = CmdLogController(pager, viewLifecycleOwner.lifecycleScope, pagerIdleFlow)
        val kernelCtrl = KernelLogController(pager, viewLifecycleOwner.lifecycleScope, pagerIdleFlow)
        cmdLogController = cmdCtrl
        kernelLogController = kernelCtrl

        val savedIdx = KV.getInt("ViewPagerIndex", 0).coerceIn(0, 2)
        lastSavedPageIndex = savedIdx
        _pagerIdleFlow.value = true

        pager.setPages(emptyPage, cmdCtrl.rootView, kernelCtrl.rootView)
        pager.setCurrentItem(savedIdx, false)
        cmdCtrl.setPageActive(savedIdx == 1)
        kernelCtrl.setPageActive(savedIdx == 2)
        updatePagerDots(savedIdx)
        binding.layoutPages.dot0.setOnClickListener { pager.setCurrentItem(0, true) }
        binding.layoutPages.dot1.setOnClickListener { pager.setCurrentItem(1, true) }
        binding.layoutPages.dot2.setOnClickListener { pager.setCurrentItem(2, true) }

        pager.onPageChanged = { pos ->
            cmdCtrl.setPageActive(pos == 1)
            kernelCtrl.setPageActive(pos == 2)
            updatePagerDots(pos)
        }
        pager.onIdleStateChanged = { isIdle ->
            _pagerIdleFlow.value = isIdle
            if (isIdle) {
                val cur = pager.currentItem
                if (cur != lastSavedPageIndex) {
                    lastSavedPageIndex = cur
                    KV.putInt("ViewPagerIndex", cur)
                }
                val pending = pendingResourceText
                if (pending != null) {
                    pendingResourceText = null
                    _binding?.layoutButtons?.resourcesStatusText?.let { tv ->
                        if (tv.text?.toString() != pending) {
                            tv.text = pending
                        }
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
            delay(800)
            _pagerIdleFlow.first { it }
            if (_binding == null || !isAdded) return@launch
            if (!webViewPrewarmed) {
                Looper.myQueue().addIdleHandler {
                    if (_binding == null || !isAdded) return@addIdleHandler false
                    if (!_pagerIdleFlow.value) return@addIdleHandler true
                    if (!webViewPrewarmed) {
                        webViewPrewarmed = true
                        context?.let { ctx ->
                            runCatching { WebView(ctx).destroy() }
                        }
                    }
                    false
                }
            }
        }
    }

    private var webViewNavJob: Job? = null

    private fun navigateToWebView(preDetectedPanel: String? = null) {
        if (_binding == null || !isAdded) return
        if (webViewNavJob?.isActive == true) return
        val appCtx = context?.applicationContext ?: return
        webViewNavJob = viewLifecycleOwner.lifecycleScope.launch {
            val bundle = WebViewPage.getWebViewBundle(appCtx, preDetectedPanel)
            val b = _binding ?: return@launch
            if (!isAdded) return@launch
            runCatching {
                b.root.findNavController().navigate(
                    R.id.action_mainPage_to_webViewPage,
                    bundle
                )
            }
        }
    }

    private fun openWebDashboard() {
        val selected = ensureValidWebUI()
        if (selected.downloadUrl == null) {
            navigateToWebView(WebUI.Other.name)
            return
        }
        if (ClashStatus.isCmdRunning) {
            Toast.makeText(context, "正在执行命令或更新面板，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        if (isDetectingWebUI || webUiMismatchDialog?.isShowing == true) {
            return
        }

        isDetectingWebUI = true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val installed = ClashStatus.detectInstalledWebUI()
                val ctx = context ?: return@launch
                if (_binding == null || !isAdded) return@launch

                if (installed == selected.name) {
                    navigateToWebView(installed)
                    return@launch
                }

                val message = if (installed == "EMPTY") {
                    "本地目录暂无面板文件，是否立即下载 ${selected.name}？"
                } else {
                    val currentLabel = if (installed == "UNKNOWN") "未知面板" else installed
                    "当前本地面板为 $currentLabel，与已选的 ${selected.name} 不一致。\n是否立即下载覆盖为 ${selected.name}？"
                }

                val dialog = AlertDialog.Builder(ctx).apply {
                    setTitle("面板未匹配")
                    setMessage(message)
                    setPositiveButton("立即下载") { _, _ ->
                        if (ClashStatus.isCmdRunning) {
                            Toast.makeText(ctx, "正在执行其他命令，请稍后再试", Toast.LENGTH_SHORT).show()
                            return@setPositiveButton
                        }
                        val appCtx = ctx.applicationContext
                        Toast.makeText(appCtx, "开始下载 ${selected.name}...", Toast.LENGTH_SHORT).show()
                        binding.layoutPages.viewPager.setCurrentItem(1, true)
                        ClashStatus.downloadWebUI(selected) { ok, msg ->
                            Handler(Looper.getMainLooper()).post {
                                Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                                if (ok && isAdded && isResumed && _binding != null) {
                                    navigateToWebView(selected.name)
                                }
                            }
                        }
                    }
                    if (installed != "EMPTY") {
                        setNeutralButton("直接打开当前") { _, _ ->
                            navigateToWebView(installed)
                        }
                    }
                    setNegativeButton("取消", null)
                }.create()
                dialog.setOnDismissListener {
                    if (webUiMismatchDialog === dialog) {
                        webUiMismatchDialog = null
                    }
                }
                webUiMismatchDialog = dialog
                dialog.show()
            } finally {
                isDetectingWebUI = false
            }
        }
    }

    private fun ensureValidWebUI(): WebUI {
        val defaultWebUI = WebUI.Zashboard
        val saved = KV.getString("DB_NAME", defaultWebUI.name) ?: defaultWebUI.name
        return WebUI.entries.firstOrNull { it.name == saved } ?: run {
            KV.putString("DB_NAME", defaultWebUI.name)
            defaultWebUI
        }
    }

    private fun compactSpeed(raw: String): String {
        val match = Regex("^(\\d+(?:\\.\\d+)?)(.*)$").matchEntire(raw.trim()) ?: return raw
        val value = match.groupValues[1].toDoubleOrNull() ?: return raw
        val unit = match.groupValues[2]
        return when {
            value >= 999.95 -> String.format(Locale.US, "%.0f%s", value, unit)
            value >= 100.0 -> String.format(Locale.US, "%.1f%s", value, unit)
            else -> raw
        }
    }

    private fun stopStatusScope() {
        ClashStatus.stopGetStatus()
    }

    private fun startStatusScope() {
        ClashStatus.startGetStatus { statusText ->
            val b = _binding ?: return@startGetStatus
            if (!isAdded) return@startGetStatus
            runCatching {
                val jsonObject = JSONObject(statusText)
                val upText: String =
                    compactSpeed(CommandHelper.autoUnitForSpeed(jsonObject.optString("up")))
                val downText: String =
                    compactSpeed(CommandHelper.autoUnitForSpeed(jsonObject.optString("down")))
                val res = CommandHelper.autoUnitForSize(jsonObject.optString("RES"))
                val cpu = jsonObject.optString("CPU")
                val formatted = "↑ $upText ↓ $downText\nRES $res · CPU $cpu"
                if (!_pagerIdleFlow.value) {
                    pendingResourceText = formatted
                } else if (b.layoutButtons.resourcesStatusText.text?.toString() != formatted) {
                    b.layoutButtons.resourcesStatusText.text = formatted
                }
            }
        }
    }

    var runningStatusScope: Job? = null

    override fun onPause() {
        _binding?.layoutPages?.viewPager?.resetIdleState()
        _pagerIdleFlow.value = true
        super.onPause()
        Log.d("onPause", "MainPagePause")
        stopStatusScope()
        autoReturnJob?.cancel()
        autoReturnJob = null
        runningStatusScope?.cancel()
        runningStatusScope = null
    }

    private fun isDarkMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun applyAdaptiveMainTheme() {
        val b = _binding ?: return
        val dark = isDarkMode()
        val canvasColor = if (dark) 0xFF000000.toInt() else ResourcesCompat.getColor(resources, R.color.hig_bg_canvas, context?.theme)
        val surfaceColor = if (dark) 0xFF1C1C1E.toInt() else ResourcesCompat.getColor(resources, R.color.hig_bg_surface, context?.theme)
        val borderColor = if (dark) 0xFF38383A.toInt() else ResourcesCompat.getColor(resources, R.color.hig_border_subtle, context?.theme)
        val primaryText = if (dark) 0xFFF5F5F7.toInt() else ResourcesCompat.getColor(resources, R.color.hig_text_primary, context?.theme)
        val secondaryText = if (dark) 0xFF8E8E93.toInt() else ResourcesCompat.getColor(resources, R.color.hig_text_secondary, context?.theme)
        val softIconBg = if (dark) 0xFF1E3A5F.toInt() else ResourcesCompat.getColor(resources, R.color.hig_accent_soft_bg, context?.theme)

        b.mainPageRoot.setBackgroundColor(canvasColor)
        b.tvToolbarTitle.setTextColor(primaryText)

        // 确保顶栏菜单图标随系统深浅模式保持清晰对比度
        val menu = b.mToolbar.menu
        for (i in 0 until menu.size()) {
            menu.getItem(i).icon?.mutate()?.let { DrawableCompat.setTint(it, primaryText) }
        }
        b.mToolbar.overflowIcon?.mutate()?.let { DrawableCompat.setTint(it, primaryText) }

        val buttons = b.layoutButtons
        val cards = listOf(buttons.menuWebDashboard, buttons.menuIpCheck, buttons.menuSpeedTest)
        cards.forEach { card ->
            card.setCardBackgroundColor(surfaceColor)
            card.strokeColor = borderColor
        }
        val iconHolders = listOf(buttons.iconBgWebDashboard, buttons.iconBgIpCheck, buttons.iconBgSpeedTest)
        iconHolders.forEach { holder ->
            holder.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(softIconBg)
            }
        }
        val titles = listOf(buttons.tvWebDashboardTitle, buttons.tvIpCheckTitle, buttons.tvSpeedTestTitle)
        titles.forEach { it.setTextColor(primaryText) }
        buttons.tvWebDashboardSubtitle.setTextColor(secondaryText)

        val arrows = listOf(buttons.arrowWebDashboard, buttons.arrowIpCheck, buttons.arrowSpeedTest)
        arrows.forEach { it.setColorFilter(secondaryText, PorterDuff.Mode.SRC_IN) }
    }

    private fun refreshWebDashboardSubtitle() {
        _binding?.layoutButtons?.tvWebDashboardSubtitle?.text = ensureValidWebUI().name
    }

    private fun updatePagerDots(activeIndex: Int) {
        val pagesBinding = _binding?.layoutPages ?: return
        val dp = resources.displayMetrics.density
        val activeColor = ResourcesCompat.getColor(resources, R.color.hig_accent_primary, context?.theme)
        val inactiveColor = if (isDarkMode()) 0xFF48484A.toInt() else ResourcesCompat.getColor(resources, R.color.hig_dot_inactive, context?.theme)
        val dots = listOf(pagesBinding.dot0, pagesBinding.dot1, pagesBinding.dot2)
        dots.forEachIndexed { idx, dot ->
            val isActive = idx == activeIndex
            val lp = dot.layoutParams as LinearLayout.LayoutParams
            lp.width = ((if (isActive) 14f else 6f) * dp).roundToInt()
            lp.height = (6f * dp).roundToInt()
            dot.layoutParams = lp
            dot.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f * dp
                setColor(if (isActive) activeColor else inactiveColor)
            }
        }
    }

    private fun initTunBadgeStyle() {
        val density = resources.displayMetrics.density
        val strokePx = (1f * density).roundToInt().coerceAtLeast(1)
        val dark = isDarkMode()
        val bgColor = if (dark) 0xFF2C2C2E.toInt() else ResourcesCompat.getColor(resources, R.color.hig_badge_neutral_bg, context?.theme)
        val strokeColor = if (dark) 0xFF3A3A3C.toInt() else ResourcesCompat.getColor(resources, R.color.hig_badge_neutral_stroke, context?.theme)
        val textColor = if (dark) 0xFFAEAEB2.toInt() else ResourcesCompat.getColor(resources, R.color.hig_badge_neutral_text, context?.theme)

        binding.tvTunBadge.setTextColor(textColor)
        binding.tvTunBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f * density
            setColor(bgColor)
            setStroke(strokePx, strokeColor)
        }
    }

    private fun updateTunBadge(tunEnabled: Boolean) {
        // TUN 与 TPROXY 模式保持完全一致的中性浅灰胶囊风格与常显展示
        binding.tvTunBadge.visibility = View.VISIBLE
        binding.tvTunBadge.text = if (tunEnabled) "TUN" else "TPROXY"
    }

    override fun onResume() {
        _pagerIdleFlow.value = true
        super.onResume()
        Log.d("onResume", "MainPageResume")
        refreshWebDashboardSubtitle()

        runningStatusScope?.cancel()
        runningStatusScope = viewLifecycleOwner.lifecycleScope.launch {
            var lastTunEnabled: Boolean? = null
            var lastTunCheckEpoch = -1L
            var lastViewPage: Int? = null
            var needForceVerifyRoot = true

            while (isActive) {
                if (lastCardState != null && !_pagerIdleFlow.value) {
                    _pagerIdleFlow.first { it }
                    if (!isActive || _binding == null || !isAdded) break
                }

                val rootOk = withContext(Dispatchers.IO) {
                    RootShellHelper.ensureRootShell(forceVerify = needForceVerifyRoot)
                }
                needForceVerifyRoot = false

                if (!isActive || _binding == null || !isAdded) break

                if (!rootOk) {
                    hasRootAccess = false
                    if (lastCardState != MainCardState.NoRoot) {
                        lastCardState = MainCardState.NoRoot
                        stopStatusScope()
                        binding.layoutButtons.run {
                            clashStatus.isClickable = true
                            clashStatus.setCardBackgroundColor(
                                ResourcesCompat.getColor(resources, R.color.hig_hero_error, context?.theme)
                            )
                            clashStatusIcon.setImageDrawable(
                                ResourcesCompat.getDrawable(
                                    resources,
                                    R.drawable.ic_main_status_stop,
                                    context?.theme
                                )
                            )
                            clashStatusText.text = getString(R.string.sui_disable)
                            resourcesStatusText.visibility = View.GONE
                        }
                    }
                    withTimeoutOrNull(3000L) {
                        rootRetrySignal.first()
                    }
                    needForceVerifyRoot = true
                    continue
                }

                if (!hasRootAccess) {
                    hasRootAccess = true
                    withContext(Dispatchers.IO) {
                        ClashStatus.onRootRestored()
                    }
                    lastTunEnabled = null
                    lastTunCheckEpoch = -1L
                }

                val seenEpoch = ClashStatus.statusEpoch
                val status = ClashStatus.getRunStatus()
                if (!isActive || _binding == null || !isAdded) break

                // 命令执行期间仅在首次或状态 epoch 变更时同步 TUN 徽标，避免高频无效磁盘/锁探测
                if (lastTunEnabled == null || status != ClashStatus.Status.CmdRunning || seenEpoch != lastTunCheckEpoch) {
                    val tunEnabled = withContext(Dispatchers.IO) { ClashConfig.tunEnabled }
                    lastTunCheckEpoch = seenEpoch
                    if (lastTunEnabled != tunEnabled && _binding != null) {
                        lastTunEnabled = tunEnabled
                        updateTunBadge(tunEnabled)
                    }
                }

                val nextCardState = when (status) {
                    ClashStatus.Status.CmdRunning -> MainCardState.CmdRunning
                    ClashStatus.Status.Running -> MainCardState.Running
                    ClashStatus.Status.Stop -> MainCardState.Stop
                }

                if (lastCardState == nextCardState) {
                    if (nextCardState == MainCardState.Running) {
                        startStatusScope()
                    }
                    val waitMs = if (status == ClashStatus.Status.CmdRunning || ClashStatus.isCmdRunning) 350L else 1000L
                    withTimeoutOrNull(waitMs) {
                        ClashStatus.statusSignal.first { it != seenEpoch }
                    }
                    continue
                }

                lastCardState = nextCardState

                binding.layoutButtons.run {
                    clashStatus.isClickable = status != ClashStatus.Status.CmdRunning
                    if (status == ClashStatus.Status.Running) {
                        resourcesStatusText.visibility = View.VISIBLE
                        startStatusScope()
                    } else {
                        resourcesStatusText.visibility = View.INVISIBLE
                        stopStatusScope()
                    }
                    clashStatus.setCardBackgroundColor(
                        ResourcesCompat.getColor(
                            resources,
                            when (status) {
                                ClashStatus.Status.Running -> R.color.hig_hero_running
                                ClashStatus.Status.CmdRunning -> R.color.hig_hero_busy
                                ClashStatus.Status.Stop -> R.color.hig_hero_stop
                            }, context?.theme
                        )
                    )
                    clashStatusIcon.setImageDrawable(
                        ResourcesCompat.getDrawable(
                            resources,
                            when (status) {
                                ClashStatus.Status.CmdRunning -> R.drawable.ic_main_status_busy
                                ClashStatus.Status.Running -> R.drawable.ic_main_status_running
                                ClashStatus.Status.Stop -> R.drawable.ic_main_status_stop
                            }, context?.theme
                        )
                    )
                    clashStatusText.text = when (status) {
                        ClashStatus.Status.CmdRunning -> getString(R.string.clash_charging)
                        ClashStatus.Status.Running -> getString(R.string.clash_enable)
                        ClashStatus.Status.Stop -> getString(R.string.clash_disable)
                    }
                }
                if (status == ClashStatus.Status.CmdRunning) {
                    autoReturnJob?.cancel()
                    val originPage = pendingReturnPage ?: binding.layoutPages.viewPager.currentItem
                    pendingReturnPage = null
                    lastViewPage = if (autoReturnAfterCmd) {
                        originPage
                    } else {
                        null
                    }
                    binding.layoutPages.viewPager.setCurrentItem(1, true)
                } else {
                    val targetPage = if (autoReturnAfterCmd) lastViewPage else null
                    autoReturnAfterCmd = false
                    pendingReturnPage = null
                    lastViewPage = null
                    if (targetPage != null) {
                        autoReturnJob?.cancel()
                        autoReturnJob = launch {
                            delay(3000)
                            if (_binding != null) {
                                binding.layoutPages.viewPager.setCurrentItem(targetPage, true)
                            }
                        }
                    }
                }
                val waitMs = if (status == ClashStatus.Status.CmdRunning || ClashStatus.isCmdRunning) 350L else 1000L
                withTimeoutOrNull(waitMs) {
                    ClashStatus.statusSignal.first { it != seenEpoch }
                }
            }
        }
    }

    override fun onMenuItemClick(item: MenuItem): Boolean =
        when (item.itemId) {
            R.id.menu_update_kernel -> {
                viewLifecycleOwner.lifecycleScope.launch {
                    val hasSu = withContext(Dispatchers.IO) {
                        RootShellHelper.ensureRootShell(forceVerify = false)
                    }
                    if (!isAdded || _binding == null) return@launch
                    val status = ClashStatus.getRunStatus()
                    if (!hasSu) {
                        Toast.makeText(context, "莫得权限呢", Toast.LENGTH_SHORT).show()
                    } else if (status == ClashStatus.Status.CmdRunning) {
                        Toast.makeText(context, "现在不可以哦", Toast.LENGTH_SHORT).show()
                    } else {
                        autoReturnJob?.cancel()
                        pendingReturnPage = null
                        autoReturnAfterCmd = false
                        binding.layoutPages.viewPager.setCurrentItem(1, true)
                        ClashStatus.updateGeox()
                    }
                }
                true
            }

            R.id.menu_update_config -> {
                viewLifecycleOwner.lifecycleScope.launch {
                    val status = ClashStatus.getRunStatus()
                    if (!isAdded || _binding == null) return@launch
                    when (status) {
                        ClashStatus.Status.Running -> {
                            autoReturnJob?.cancel()
                            pendingReturnPage = null
                            autoReturnAfterCmd = false
                            binding.layoutPages.viewPager.setCurrentItem(1, true)
                            ClashStatus.reloadConfig()
                        }
                        ClashStatus.Status.CmdRunning -> {
                            Toast.makeText(context, "现在不可以哦", Toast.LENGTH_SHORT).show()
                        }
                        ClashStatus.Status.Stop -> {
                            Toast.makeText(context, "Clash没启动呢", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                true
            }

            else -> false
        }

    override fun onLongClick(p0: View?): Boolean {
        val ctx = context ?: return true
        val items = WebUI.entries.toTypedArray()
        val currentWebUI = ensureValidWebUI()
        val dp = ctx.resources.displayMetrics.density
        fun dpInt(v: Float) = (v * dp).toInt()

        var activeDialog: AlertDialog? = null
        var selectedWebUI = currentWebUI
        var installedPanel: String? = null

        val badgeDot = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dpInt(6f), dpInt(6f)).apply {
                marginEnd = dpInt(6f)
            }
        }
        val badgeText = TextView(ctx).apply {
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
        }
        val statusBadge = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(10f), dpInt(5f), dpInt(10f), dpInt(5f))
            addView(badgeDot)
            addView(badgeText)
        }

        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                TextView(ctx).apply {
                    text = "选择Web面板"
                    textSize = 18f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(0xFF111827.toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                }
            )
            addView(statusBadge)
        }

        val tvCaption = TextView(ctx).apply {
            textSize = 12.5f
            setTextColor(0xFF6B7280.toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpInt(10f)
            }
        }

        val editOther = EditText(ctx).apply {
            visibility = if (currentWebUI == WebUI.Other) View.VISIBLE else View.GONE
            setText(WebUI.Other.url)
            hint = "输入自定义面板地址"
            textSize = 14f
            setTextColor(0xFF111827.toInt())
            setHintTextColor(0xFF9CA3AF.toInt())
            setSingleLine()
            setPadding(dpInt(12f), dpInt(10f), dpInt(12f), dpInt(10f))
            background = GradientDrawable().apply {
                setColor(0xFFF8FAFC.toInt())
                cornerRadius = 12f * dp
                setStroke(dpInt(1f), 0xFFD1D5DB.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dpInt(44f)
            ).apply {
                topMargin = dpInt(12f)
            }
            addTextChangedListener { text ->
                WebUI.Other.url = text.toString()
            }
        }

        fun applyBadge(bgColor: Int, dotColor: Int, textColor: Int, label: String) {
            statusBadge.background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = 999f * dp
            }
            badgeDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
            }
            badgeText.setTextColor(textColor)
            badgeText.text = label
        }

        fun refreshStatusUI() {
            if (selectedWebUI.downloadUrl == null) {
                statusBadge.visibility = View.GONE
                tvCaption.visibility = View.GONE
                return
            }
            statusBadge.visibility = View.VISIBLE
            tvCaption.visibility = View.VISIBLE
            when (val cur = installedPanel) {
                null -> {
                    applyBadge(0xFFF3F4F6.toInt(), 0xFF9CA3AF.toInt(), 0xFF6B7280.toInt(), "检测中")
                    tvCaption.text = "正在检测本地面板..."
                }
                "EMPTY" -> {
                    applyBadge(0xFFFEF3C7.toInt(), 0xFFD97706.toInt(), 0xFFB45309.toInt(), "未安装")
                    tvCaption.text = "当前本地：无面板文件（点右侧圆圈下载）"
                }
                selectedWebUI.name -> {
                    applyBadge(0xFFDCFCE7.toInt(), 0xFF16A34A.toInt(), 0xFF15803D.toInt(), "本地已匹配")
                    tvCaption.text = "当前本地：$cur"
                }
                else -> {
                    val label = if (cur == "UNKNOWN") "未知面板" else cur
                    applyBadge(0xFFFEF3C7.toInt(), 0xFFD97706.toInt(), 0xFFB45309.toInt(), "本地未匹配")
                    tvCaption.text = "当前本地：$label（点右侧圆圈下载 ${selectedWebUI.name}）"
                }
            }
        }

        val btnDownloadCircle = ImageButton(ctx).apply {
            setImageResource(R.drawable.ic_refresh)
            setColorFilter(0xFF3B6FA0.toInt(), PorterDuff.Mode.SRC_IN)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dpInt(9f), dpInt(9f), dpInt(9f), dpInt(9f))
            contentDescription = "手动更新面板"
            visibility = if (currentWebUI.downloadUrl != null) View.VISIBLE else View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFEEF4FA.toInt())
                setStroke(dpInt(1.5f), 0xFF3B6FA0.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(dpInt(42f), dpInt(42f)).apply {
                marginStart = dpInt(10f)
            }
            setOnClickListener {
                val target = selectedWebUI
                if (target.downloadUrl == null) return@setOnClickListener
                if (ClashStatus.isCmdRunning) {
                    Toast.makeText(ctx, "正在执行其他命令，请稍后再试", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val appCtx = ctx.applicationContext
                KV.putString("DB_NAME", target.name)
                activeDialog?.dismiss()
                Toast.makeText(appCtx, "开始下载 ${target.name}...", Toast.LENGTH_SHORT).show()
                binding.layoutPages.viewPager.setCurrentItem(1, true)
                ClashStatus.downloadWebUI(target) { _, msg ->
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        val spinnerAdapter = object : ArrayAdapter<WebUI>(ctx, 0, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dpInt(14f), dpInt(10f), dpInt(12f), dpInt(10f))
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dpInt(44f)
                    )
                }
                row.addView(
                    TextView(ctx).apply {
                        text = items[position].name
                        textSize = 15f
                        setTextColor(0xFF111827.toInt())
                        layoutParams = LinearLayout.LayoutParams(
                            0,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            1f
                        )
                    }
                )
                row.addView(
                    TextView(ctx).apply {
                        text = "▾"
                        textSize = 14f
                        setTextColor(0xFF6B7280.toInt())
                        gravity = Gravity.CENTER
                    }
                )
                return row
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val isSelected = items[position] == selectedWebUI
                val wrapper = FrameLayout(ctx).apply {
                    setPadding(dpInt(8f), dpInt(4f), dpInt(8f), dpInt(4f))
                }
                val itemRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dpInt(12f), dpInt(11f), dpInt(12f), dpInt(11f))
                    if (isSelected) {
                        background = GradientDrawable().apply {
                            setColor(0xFFE0F2FE.toInt())
                            cornerRadius = 10f * dp
                        }
                    }
                }
                if (isSelected) {
                    itemRow.addView(
                        View(ctx).apply {
                            background = GradientDrawable().apply {
                                shape = GradientDrawable.OVAL
                                setColor(0xFF2563EB.toInt())
                            }
                            layoutParams = LinearLayout.LayoutParams(dpInt(6f), dpInt(6f)).apply {
                                marginEnd = dpInt(8f)
                            }
                        }
                    )
                }
                itemRow.addView(
                    TextView(ctx).apply {
                        text = items[position].name
                        textSize = 15f
                        setTextColor(if (isSelected) 0xFF0F172A.toInt() else 0xFF1F2937.toInt())
                        if (isSelected) {
                            setTypeface(null, Typeface.BOLD)
                        }
                    }
                )
                wrapper.addView(itemRow)
                return wrapper
            }
        }

        val spinner = Spinner(ctx, Spinner.MODE_DROPDOWN).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                dpInt(44f),
                1f
            )
            background = GradientDrawable().apply {
                setColor(0xFFF8FAFC.toInt())
                cornerRadius = 12f * dp
                setStroke(dpInt(1f), 0xFFD1D5DB.toInt())
            }
            setPopupBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = 16f * dp
                    setStroke(dpInt(1f), 0xFFE5E7EB.toInt())
                }
            )
            dropDownVerticalOffset = dpInt(6f)
            adapter = spinnerAdapter
            val idx = items.indexOf(currentWebUI)
            if (idx >= 0) setSelection(idx)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    adapterView: AdapterView<*>, v: View?,
                    index: Int, id: Long
                ) {
                    val chosen = items[index]
                    selectedWebUI = chosen
                    KV.putString("DB_NAME", chosen.name)
                    refreshWebDashboardSubtitle()
                    editOther.visibility = if (chosen == WebUI.Other) {
                        View.VISIBLE
                    } else {
                        View.GONE
                    }
                    btnDownloadCircle.visibility = if (chosen.downloadUrl != null) {
                        View.VISIBLE
                    } else {
                        View.GONE
                    }
                    spinnerAdapter.notifyDataSetChanged()
                    refreshStatusUI()
                }

                override fun onNothingSelected(p0: AdapterView<*>) {
                    KV.putString("DB_NAME", WebUI.Zashboard.name)
                }
            }
        }

        val selectorRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpInt(16f)
            }
            addView(spinner)
            addView(btnDownloadCircle)
        }

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(20f), dpInt(20f), dpInt(20f), dpInt(20f))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = 22f * dp
                setStroke(dpInt(1f), 0xFFE5E7EB.toInt())
            }
            addView(headerRow)
            addView(selectorRow)
            addView(tvCaption)
            addView(editOther)
        }

        val outerWrap = FrameLayout(ctx).apply {
            setPadding(dpInt(16f), 0, dpInt(16f), 0)
            addView(
                card,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        refreshStatusUI()
        viewLifecycleOwner.lifecycleScope.launch {
            installedPanel = ClashStatus.detectInstalledWebUI()
            refreshStatusUI()
        }

        val dialog = AlertDialog.Builder(ctx)
            .setView(outerWrap)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        activeDialog = dialog
        dialog.show()
        return true
    }

    companion object {
        @Volatile
        private var webViewPrewarmed = false
    }
}