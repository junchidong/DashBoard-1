package com.dashboard.kotlin

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.widget.addTextChangedListener
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dashboard.kotlin.MApplication.Companion.KV
import com.dashboard.kotlin.clashhelper.ClashConfig
import com.dashboard.kotlin.clashhelper.ClashStatus
import com.dashboard.kotlin.databinding.FragmentPackagesConfPageBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.Collator
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

@DelicateCoroutinesApi
class PackagesConfPage : Fragment() {

    private var _binding: FragmentPackagesConfPageBinding? = null
    private val binding get() = _binding!!

    private data class PackageKey(
        val userId: String?,
        val packageName: String
    ) {
        val targetString: String get() = if (userId != null) "$userId>$packageName" else packageName
    }

    private enum class RuleAction(val prefix: String) {
        DIRECT("direct:"),
        PROXY("proxy:"),
        REJECT("reject:")
    }

    private sealed class ConfLine {
        data class Raw(val text: String) : ConfLine()
        data class Rule(
            var userId: String?,
            var packageName: String,
            var action: RuleAction,
            var trailingComment: String = ""
        ) : ConfLine() {
            val uniqueKey: PackageKey get() = PackageKey(userId, packageName)
            val targetString: String get() = if (userId != null) "$userId>$packageName" else packageName

            fun toConfString(): String {
                val core = "${action.prefix}$targetString"
                return if (trailingComment.isNotEmpty()) "$core $trailingComment" else core
            }
        }
    }

    private data class AppCandidate(
        val label: String,
        val packageName: String,
        val userId: String?,
        val isSystem: Boolean
    ) {
        val targetKey: String get() = if (userId != null) "$userId>$packageName" else packageName
        val displayTitle: String
            get() = when {
                userId == MIUI_CLONE_USER_ID -> "$label [分身]"
                userId != null -> "$label [分身$userId]"
                else -> label
            }
    }

    private val allLines = mutableListOf<ConfLine>()
    private val displayedRules = mutableListOf<ConfLine.Rule>()
    private val allCandidates = mutableListOf<AppCandidate>()
    private val appLabelCache = HashMap<String, String>()

    private lateinit var ruleAdapter: PackageRuleAdapter

    private var isWhitelistMode = false
    private var includeSystemApps = false
    private var selectedTarget: PackageKey? = null
    private var cloneToggleEnabled = false

    @Volatile
    private var isBusy = false

    private var activeSheetDialog: BottomSheetDialog? = null
    private var pickerDialogAdapter: PickerCandidateAdapter? = null
    private var pickerSearchQuery: String = ""

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentPackagesConfPageBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onDestroyView() {
        activeSheetDialog?.dismiss()
        activeSheetDialog = null
        pickerDialogAdapter = null
        super.onDestroyView()
        _binding = null
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupVisualStyle()
        setupControls()
        loadInitialDataAsync()
        loadInstalledAppsAsync()
    }

    private fun setupVisualStyle() {
        val ctx = requireContext()
        binding.viewModeDot.background = UiKit.dotDrawable(ctx, R.color.signal_active_dot)
        binding.btnReset.background = UiKit.pillDrawable(
            ctx,
            R.color.bg_surface_secondary,
            R.color.border_subtle,
            radiusDp = 22f
        )
        binding.tvSwitchHint.background = UiKit.pillDrawable(
            ctx,
            R.color.bg_surface_secondary,
            R.color.border_subtle,
            radiusDp = 20f
        )
        applyCloneToggleStyle()
    }

    private fun applyModeHeaderUI() {
        val ctx = context ?: return
        if (_binding == null) return
        if (isWhitelistMode) {
            (binding.viewModeDot.background as? GradientDrawable)
                ?.setColor(ContextCompat.getColor(ctx, R.color.accent_primary))
            binding.tvModeTitle.text = "白名单模式"
            binding.tvModeSubtitle.text = "仅名单内应用走代理"
        } else {
            (binding.viewModeDot.background as? GradientDrawable)
                ?.setColor(ContextCompat.getColor(ctx, R.color.signal_active_dot))
            binding.tvModeTitle.text = "黑名单模式"
            binding.tvModeSubtitle.text = "名单内不走代理"
        }
        updateActionSpinnerAdapter(keepSelection = true)
    }

    private fun updateActionSpinnerAdapter(keepSelection: Boolean) {
        val ctx = context ?: return
        val prevPos = if (keepSelection) binding.spAction.selectedItemPosition.coerceIn(0, 1) else 0
        val actionLabels = listOf(
            if (isWhitelistMode) "走代理" else "不走代理",
            "禁止联网"
        )
        val adapter = ArrayAdapter(
            ctx,
            android.R.layout.simple_spinner_item,
            actionLabels
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        binding.spAction.adapter = adapter
        binding.spAction.setSelection(prevPos, false)
    }

    private fun applyCloneToggleStyle() {
        val ctx = context ?: return
        if (_binding == null) return
        if (cloneToggleEnabled) {
            binding.btnToggleClone.background = UiKit.pillDrawable(
                ctx,
                R.color.accent_soft_bg,
                R.color.accent_soft_stroke,
                radiusDp = 19f
            )
            binding.btnToggleClone.setTextColor(ContextCompat.getColor(ctx, R.color.accent_soft_text))
        } else {
            binding.btnToggleClone.background = UiKit.pillDrawable(
                ctx,
                R.color.bg_surface_secondary,
                R.color.border_subtle,
                radiusDp = 19f
            )
            binding.btnToggleClone.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        }
    }

    private fun setupControls() {
        updateActionSpinnerAdapter(keepSelection = false)

        // 保留原版长按防误触切换，单击温和提示用户操作方式
        binding.layoutModeTrigger.setOnClickListener {
            Toast.makeText(context, "长按此处可切换黑/白名单模式", Toast.LENGTH_SHORT).show()
        }
        binding.layoutModeTrigger.setOnLongClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            performStealthModeSwitch()
            true
        }

        binding.btnReset.setOnClickListener { showResetOptionsSheet() }
        binding.btnReset.setOnLongClickListener {
            updateBaselineFromDisk()
            true
        }

        binding.btnSave.setOnClickListener { savePackagesList() }

        binding.boxAppSelector.setOnClickListener { showAppPickerSheet() }
        binding.btnClearSelection.setOnClickListener { clearSelection() }

        binding.btnToggleClone.setOnClickListener {
            val baseKey = selectedTarget
            if (baseKey == null) {
                Toast.makeText(context, "请先选择应用或输入包名", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val nextUserId = if (baseKey.userId == MIUI_CLONE_USER_ID) null else MIUI_CLONE_USER_ID
            val nextKey = PackageKey(nextUserId, baseKey.packageName)
            applySelectedTarget(nextKey, resolvePackageLabel(nextKey.packageName, nextKey.userId))
        }

        binding.btnAddRule.setOnClickListener { addOrUpdateRule() }

        ruleAdapter = PackageRuleAdapter(
            onItemClick = { rule ->
                val key = rule.uniqueKey
                val label = resolvePackageLabel(key.packageName, key.userId)
                applySelectedTarget(key, displayText = label)
                binding.spAction.setSelection(if (rule.action == RuleAction.REJECT) 1 else 0)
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

    private fun showResetOptionsSheet() {
        val ctx = context ?: return
        val baseline = KV.getString(KV_PACKAGES_LIST_BASELINE, null)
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
                text = "应用分流基准管理"
                textSize = 18f
                setTypeface(null, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            }
        )
        root.addView(
            TextView(ctx).apply {
                text = "可选择恢复为历史基准，或将当前已保存的应用分流名单设为新基准"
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

        fun addOption(title: String, desc: String, danger: Boolean, enabled: Boolean, onClick: () -> Unit) {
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
                    text = desc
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

        addOption(
            title = "恢复为基准配置",
            desc = if (baseline == null) "暂无已保存基准，请先点击下方保存新基准" else "将恢复到已备份的基准名单并立即热生效",
            danger = true,
            enabled = baseline != null
        ) {
            if (baseline != null) resetToBaseline(baseline)
        }

        addOption(
            title = "将当前分流名单设为新基准",
            desc = "保存当前系统内已生效的应用规则以便后续恢复",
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

    private fun performStealthModeSwitch() {
        val ctx = context ?: return
        if (ClashStatus.isCmdRunning || isBusy) {
            Toast.makeText(ctx, "当前有命令正在执行，请稍后再试", Toast.LENGTH_SHORT).show()
            return
        }

        val nextWhitelist = !isWhitelistMode
        val newModeStr = if (nextWhitelist) "whitelist" else "blacklist"

        isBusy = true
        binding.btnSave.isEnabled = false
        binding.btnReset.isEnabled = false

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val cfgUpdated = updateClashConfigMode(newModeStr)
            if (!cfgUpdated) {
                withContext(Dispatchers.Main) {
                    isBusy = false
                    if (_binding == null || !isAdded) return@withContext
                    binding.btnSave.isEnabled = true
                    binding.btnReset.isEnabled = true
                    Toast.makeText(context, "模式切换失败，请检查 Root 权限", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            ClashConfig.invalidateCache()
            ClashConfig.mode

            val clashRunning = triggerReloadForModeSwitch()

            withContext(Dispatchers.Main) {
                isBusy = false
                if (_binding == null || !isAdded) return@withContext
                binding.btnSave.isEnabled = true
                binding.btnReset.isEnabled = true

                isWhitelistMode = nextWhitelist
                clearSelection()
                applyModeHeaderUI()
                refreshRuleList()
                val modeName = if (nextWhitelist) "白名单模式" else "黑名单模式"
                val msg = if (clashRunning) "已切换为$modeName，规则自动热生效" else "已切换为$modeName"
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * 使用原生圆角 BottomSheetDialog 替代自定义 AlertDialog 实现应用选择器（带 Grabber、双态语义色与状态标签）
     */
    private fun showAppPickerSheet() {
        val ctx = context ?: return
        activeSheetDialog?.dismiss()

        val dm = ctx.resources.displayMetrics
        val dp = dm.density
        fun dpInt(v: Float) = (v * dp).toInt()

        val sheetRoot = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            setPadding(dpInt(18f), dpInt(10f), dpInt(18f), dpInt(20f))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (dm.heightPixels * 0.75f).toInt()
            )
        }

        // Grabber 拖拽把手
        sheetRoot.addView(
            View(ctx).apply {
                setBackgroundResource(R.drawable.bg_sheet_grabber)
                layoutParams = LinearLayout.LayoutParams(dpInt(36f), dpInt(4f)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dpInt(12f)
                }
            }
        )

        // 顶栏：标题 + 「含系统应用」切换胶囊 + 关闭按钮 (44x44dp)
        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val tvDialogTitle = TextView(ctx).apply {
            text = "选择应用"
            textSize = 18f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnSystemPill = TextView(ctx).apply {
            text = "含系统应用"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            gravity = Gravity.CENTER
            setPadding(dpInt(12f), dpInt(6f), dpInt(12f), dpInt(6f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dpInt(36f)
            ).apply {
                marginEnd = dpInt(6f)
            }
        }

        fun syncSystemPillStyle() {
            if (includeSystemApps) {
                btnSystemPill.background = UiKit.pillDrawable(
                    ctx,
                    R.color.accent_soft_bg,
                    R.color.accent_soft_stroke,
                    18f
                )
                btnSystemPill.setTextColor(ContextCompat.getColor(ctx, R.color.accent_soft_text))
            } else {
                btnSystemPill.background = UiKit.pillDrawable(
                    ctx,
                    R.color.bg_surface_secondary,
                    R.color.border_subtle,
                    18f
                )
                btnSystemPill.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            }
        }
        syncSystemPillStyle()

        val btnCloseDialog = ImageButton(ctx).apply {
            setImageResource(R.drawable.ic_close)
            contentDescription = ctx.getString(R.string.cd_close)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dpInt(12f), dpInt(12f), dpInt(12f), dpInt(12f))
            val outVal = TypedValue()
            ctx.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outVal, true)
            setBackgroundResource(outVal.resourceId)
            layoutParams = LinearLayout.LayoutParams(dpInt(44f), dpInt(44f))
        }

        headerRow.addView(tvDialogTitle)
        headerRow.addView(btnSystemPill)
        headerRow.addView(btnCloseDialog)
        sheetRoot.addView(headerRow)

        // 搜索框
        val searchBoxRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_input_box)
            setPadding(dpInt(12f), 0, dpInt(4f), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dpInt(44f)
            ).apply {
                topMargin = dpInt(12f)
            }
        }

        searchBoxRow.addView(
            ImageView(ctx).apply {
                setImageResource(R.drawable.ic_search)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(dpInt(18f), dpInt(18f)).apply {
                    marginEnd = dpInt(8f)
                }
            }
        )

        val etSearch = EditText(ctx).apply {
            hint = "搜索应用名 / 包名 / 999>"
            textSize = 14f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            background = null
            setPadding(0, 0, 0, 0)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }

        val btnClearQuery = ImageButton(ctx).apply {
            setImageResource(R.drawable.ic_close)
            contentDescription = ctx.getString(R.string.cd_clear_input)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dpInt(11f), dpInt(11f), dpInt(11f), dpInt(11f))
            val outVal = TypedValue()
            ctx.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outVal, true)
            setBackgroundResource(outVal.resourceId)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dpInt(40f), dpInt(40f))
        }

        searchBoxRow.addView(etSearch)
        searchBoxRow.addView(btnClearQuery)
        sheetRoot.addView(searchBoxRow)

        val listFrame = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = dpInt(10f)
                bottomMargin = dpInt(10f)
            }
        }

        val rvCandidates = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val tvEmptyDialog = TextView(ctx).apply {
            text = if (allCandidates.isEmpty()) "正在读取已安装应用…" else "无匹配应用，可使用下方手动包名"
            textSize = 13.5f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        listFrame.addView(rvCandidates)
        listFrame.addView(tvEmptyDialog)
        sheetRoot.addView(listFrame)

        val btnUseManualPkg = MaterialButton(ctx).apply {
            text = "使用当前输入包名"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(ctx, R.color.text_on_accent))
            backgroundTintList = ContextCompat.getColorStateList(ctx, R.color.accent_button_bg)
            cornerRadius = dpInt(14f)
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dpInt(46f)
            )
        }
        sheetRoot.addView(btnUseManualPkg)

        lateinit var sheet: BottomSheetDialog

        fun hideIme(view: View?) {
            if (view == null) return
            val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }

        val adapter = PickerCandidateAdapter(
            onSelect = { candidate ->
                hideIme(etSearch)
                val key = PackageKey(candidate.userId, candidate.packageName)
                applySelectedTarget(key, candidate.displayTitle)
                sheet.dismiss()
            },
            onFilterUpdated = { count ->
                if (count == 0) {
                    tvEmptyDialog.text = if (allCandidates.isEmpty()) {
                        "正在读取已安装应用…"
                    } else {
                        "无匹配应用，可使用下方手动包名"
                    }
                    tvEmptyDialog.visibility = View.VISIBLE
                } else {
                    tvEmptyDialog.visibility = View.GONE
                }
            }
        )
        rvCandidates.adapter = adapter
        pickerDialogAdapter = adapter
        pickerSearchQuery = ""
        adapter.applyFilter("")

        btnSystemPill.setOnClickListener {
            includeSystemApps = !includeSystemApps
            syncSystemPillStyle()
            adapter.applyFilter(pickerSearchQuery)
        }

        btnClearQuery.setOnClickListener { etSearch.setText("") }

        etSearch.addTextChangedListener { editable ->
            val q = editable?.toString().orEmpty()
            pickerSearchQuery = q
            btnClearQuery.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
            adapter.applyFilter(q)
        }

        btnCloseDialog.setOnClickListener {
            hideIme(etSearch)
            sheet.dismiss()
        }

        btnUseManualPkg.setOnClickListener {
            val rawInput = etSearch.text?.toString()?.trim().orEmpty()
            var presetReject = false
            val normalized = when {
                rawInput.startsWith("direct:", ignoreCase = true) -> rawInput.substring(7).trim()
                rawInput.startsWith("proxy:", ignoreCase = true) -> rawInput.substring(6).trim()
                rawInput.startsWith("reject:", ignoreCase = true) -> {
                    presetReject = true
                    rawInput.substring(7).trim()
                }
                else -> rawInput
            }
            if (!VALID_MANUAL_TARGET_REGEX.matches(normalized)) {
                Toast.makeText(
                    ctx,
                    "包名格式无效（示例: com.example.app 或 999>com.example.app）",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            val parsedKey = parseInputTargetKey(normalized)
            if (parsedKey == null) {
                Toast.makeText(
                    ctx,
                    "包名格式无效（示例: com.example.app 或 999>com.example.app）",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            hideIme(etSearch)
            val label = resolvePackageLabel(parsedKey.packageName, parsedKey.userId)
            applySelectedTarget(parsedKey, label)
            if (presetReject && _binding != null) {
                binding.spAction.setSelection(1)
            }
            sheet.dismiss()
        }

        sheet = UiKit.createAppleSheet(ctx, sheetRoot)
        sheet.setOnDismissListener {
            if (activeSheetDialog === sheet) activeSheetDialog = null
            pickerDialogAdapter = null
            pickerSearchQuery = ""
        }
        activeSheetDialog = sheet
        sheet.show()
        sheetRoot.requestFocus()
        etSearch.clearFocus()
    }

    private fun clearSelection() {
        selectedTarget = null
        cloneToggleEnabled = false
        applyCloneToggleStyle()
        if (_binding != null) {
            binding.tvAppSelector.text = ""
            binding.btnClearSelection.visibility = View.GONE
            updateSelectedPreview()
        }
    }

    private fun applySelectedTarget(key: PackageKey, displayText: String) {
        selectedTarget = key
        cloneToggleEnabled = key.userId == MIUI_CLONE_USER_ID
        applyCloneToggleStyle()
        if (_binding != null) {
            binding.tvAppSelector.text = displayText
            binding.btnClearSelection.visibility = View.VISIBLE
            updateSelectedPreview()
        }
        pickerDialogAdapter?.notifyDataSetChanged()
    }

    private fun updateSelectedPreview() {
        val ctx = context ?: return
        val target = selectedTarget
        if (target == null) {
            binding.tvSelectedPreview.text = "未选择应用"
            binding.tvSelectedPreview.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        } else {
            binding.tvSelectedPreview.text = "已选: ${target.targetString}"
            binding.tvSelectedPreview.setTextColor(ContextCompat.getColor(ctx, R.color.accent_soft_text))
        }
    }

    private fun currentNormalAction(): RuleAction =
        if (isWhitelistMode) RuleAction.PROXY else RuleAction.DIRECT

    private fun isRuleVisibleInCurrentMode(rule: ConfLine.Rule): Boolean =
        when (rule.action) {
            RuleAction.REJECT -> true
            RuleAction.PROXY -> isWhitelistMode
            RuleAction.DIRECT -> !isWhitelistMode
        }

    private fun addOrUpdateRule() {
        val key = selectedTarget
        if (key == null) {
            Toast.makeText(context, "请先选择应用或输入合法包名", Toast.LENGTH_SHORT).show()
            return
        }
        val targetAction = if (binding.spAction.selectedItemPosition == 1) {
            RuleAction.REJECT
        } else {
            currentNormalAction()
        }

        if (targetAction == RuleAction.REJECT) {
            val matches = allLines.filterIsInstance<ConfLine.Rule>().filter { it.uniqueKey == key }
            if (matches.isNotEmpty()) {
                val first = matches.first()
                first.action = RuleAction.REJECT
                for (extra in matches.drop(1)) allLines.remove(extra)
                Toast.makeText(context, "已更新规则，点击「保存」即可生效", Toast.LENGTH_SHORT).show()
            } else {
                allLines.add(ConfLine.Rule(key.userId, key.packageName, RuleAction.REJECT))
                Toast.makeText(context, "已添加规则，点击「保存」即可生效", Toast.LENGTH_SHORT).show()
            }
        } else {
            val existing = allLines.filterIsInstance<ConfLine.Rule>()
                .firstOrNull { it.uniqueKey == key && (it.action == targetAction || it.action == RuleAction.REJECT) }
            if (existing != null) {
                existing.action = targetAction
                Toast.makeText(context, "已更新规则，点击「保存」即可生效", Toast.LENGTH_SHORT).show()
            } else {
                allLines.add(ConfLine.Rule(key.userId, key.packageName, targetAction))
                Toast.makeText(context, "已添加规则，点击「保存」即可生效", Toast.LENGTH_SHORT).show()
            }
        }

        clearSelection()
        refreshRuleList()
    }

    private fun refreshRuleList() {
        displayedRules.clear()
        displayedRules.addAll(
            allLines.filterIsInstance<ConfLine.Rule>().filter { isRuleVisibleInCurrentMode(it) }
        )
        binding.tvRuleCount.text = "已配置应用规则 (${displayedRules.size})"
        binding.tvEmptyRules.visibility = if (displayedRules.isEmpty()) View.VISIBLE else View.GONE
        ruleAdapter.notifyDataSetChanged()
    }

    private fun resolvePackageLabel(packageName: String, userId: String?): String {
        val base = appLabelCache[packageName] ?: packageName
        return when {
            userId == MIUI_CLONE_USER_ID -> "$base [分身]"
            userId != null -> "$base [分身$userId]"
            else -> base
        }
    }

    private fun ensureLabelCacheLoaded() {
        if (memLabelCache.isNotEmpty()) return
        val rawJson = KV.getString(KV_APP_LABEL_CACHE, null) ?: return
        runCatching {
            val obj = JSONObject(rawJson)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val pkg = keys.next()
                val label = obj.optString(pkg).trim()
                if (pkg.isNotEmpty() && label.isNotEmpty()) memLabelCache[pkg] = label
            }
        }
    }

    private fun persistLabelCache(map: Map<String, String>) {
        if (map.isEmpty()) return
        runCatching {
            val obj = JSONObject()
            for ((pkg, label) in map) {
                if (pkg.isNotEmpty() && label.isNotEmpty()) obj.put(pkg, label)
            }
            KV.putString(KV_APP_LABEL_CACHE, obj.toString())
        }
    }

    private fun loadInitialDataAsync() {
        val appCtx = context?.applicationContext
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            ensureLabelCacheLoaded()

            val whitelist = ClashConfig.mode.equals("whitelist", ignoreCase = true)
            val lines = Shell.cmd("cat \"$PACKAGES_LIST_PATH\" 2>/dev/null").exec().out
            val rawText = lines.joinToString("\n").trimEnd('\n')
            if (rawText.isNotBlank() && KV.getString(KV_PACKAGES_LIST_BASELINE, null) == null) {
                KV.putString(KV_PACKAGES_LIST_BASELINE, rawText)
            }
            val parsed = parseConfLines(lines)

            val pm = appCtx?.packageManager
            var cacheUpdated = false
            if (pm != null) {
                val missingPkgs = parsed.filterIsInstance<ConfLine.Rule>()
                    .map { it.packageName }
                    .distinct()
                    .filter { !memLabelCache.containsKey(it) }
                for (pkg in missingPkgs) {
                    val label = runCatching {
                        val info = pm.getApplicationInfo(pkg, 0)
                        pm.getApplicationLabel(info).toString().trim()
                    }.getOrNull()?.takeIf { it.isNotEmpty() }
                    if (label != null) {
                        memLabelCache[pkg] = label
                        cacheUpdated = true
                    }
                }
                if (cacheUpdated) persistLabelCache(memLabelCache)
            }
            val labelSnapshot = HashMap(memLabelCache)

            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                appLabelCache.putAll(labelSnapshot)
                isWhitelistMode = whitelist
                applyModeHeaderUI()
                allLines.clear()
                allLines.addAll(parsed)
                refreshRuleList()
            }
        }
    }

    private fun loadInstalledAppsAsync() {
        val appCtx = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val pm = appCtx.packageManager
            val installed = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
            val collator = Collator.getInstance(Locale.CHINA)

            val mainApps = mutableListOf<AppCandidate>()
            val mainInfoMap = HashMap<String, Pair<String, Boolean>>()

            for (info in installed) {
                val pkg = info.packageName ?: continue
                val label = runCatching { pm.getApplicationLabel(info).toString().trim() }
                    .getOrNull()?.takeIf { it.isNotEmpty() } ?: pkg
                val isSystem = (info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                mainInfoMap[pkg] = label to isSystem
                mainApps.add(AppCandidate(label, pkg, userId = null, isSystem = isSystem))
            }

            val cloneOut = Shell.cmd("pm list packages --user $MIUI_CLONE_USER_ID 2>/dev/null").exec().out
            val clonePkgs = LinkedHashSet<String>()
            for (line in cloneOut) {
                val trimmed = line.trim()
                if (!trimmed.startsWith("package:")) continue
                val pkg = trimmed.removePrefix("package:").trim()
                if (isValidParsedPackageName(pkg)) clonePkgs.add(pkg)
            }

            val combined = ArrayList<AppCandidate>(mainApps.size + clonePkgs.size)
            combined.addAll(mainApps)
            for (pkg in clonePkgs) {
                val meta = mainInfoMap[pkg]
                val label = meta?.first ?: pkg
                val isSystem = meta?.second ?: false
                combined.add(AppCandidate(label, pkg, userId = MIUI_CLONE_USER_ID, isSystem = isSystem))
            }

            combined.sortWith { a, b ->
                val byName = collator.compare(a.label, b.label)
                if (byName != 0) return@sortWith byName
                val byPkg = a.packageName.compareTo(b.packageName)
                if (byPkg != 0) return@sortWith byPkg
                val aClone = if (a.userId == null) 0 else 1
                val bClone = if (b.userId == null) 0 else 1
                aClone.compareTo(bClone)
            }

            val freshLabels = HashMap<String, String>(mainInfoMap.size)
            for ((pkg, pair) in mainInfoMap) freshLabels[pkg] = pair.first
            if (freshLabels.isNotEmpty()) {
                memLabelCache.putAll(freshLabels)
                memLabelCache.keys.retainAll(freshLabels.keys)
                persistLabelCache(freshLabels)
            }

            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                val displayedChanged = displayedRules.any { rule ->
                    appLabelCache[rule.packageName] != freshLabels[rule.packageName]
                }
                if (freshLabels.isNotEmpty()) {
                    appLabelCache.clear()
                    appLabelCache.putAll(freshLabels)
                }
                allCandidates.clear()
                allCandidates.addAll(combined)
                pickerDialogAdapter?.applyFilter(pickerSearchQuery)
                if (displayedChanged) ruleAdapter.notifyDataSetChanged()
                selectedTarget?.let { key ->
                    binding.tvAppSelector.text = resolvePackageLabel(key.packageName, key.userId)
                }
            }
        }
    }

    private fun resetToBaseline(baseline: String) {
        if (ClashStatus.isCmdRunning || isBusy) {
            Toast.makeText(context, "当前有命令正在执行，请稍后再试", Toast.LENGTH_SHORT).show()
            return
        }
        isBusy = true
        binding.btnReset.isEnabled = false
        binding.btnSave.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val result = writePackagesAndApply(baseline)
            val parsed = parseConfLines(baseline.lines())
            withContext(Dispatchers.Main) {
                isBusy = false
                if (_binding == null || !isAdded) return@withContext
                binding.btnReset.isEnabled = true
                binding.btnSave.isEnabled = true
                if (result.saved) {
                    allLines.clear()
                    allLines.addAll(parsed)
                    clearSelection()
                    refreshRuleList()
                    val msg = if (result.clashRunning) "已恢复基准配置并热生效" else "已恢复基准配置"
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "重置失败，请检查 Root 权限", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun updateBaselineFromDisk() {
        binding.btnReset.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val lines = Shell.cmd("cat \"$PACKAGES_LIST_PATH\" 2>/dev/null").exec().out
            val rawText = lines.joinToString("\n").trimEnd('\n')
            val fileExists = Shell.cmd("[ -e \"$PACKAGES_LIST_PATH\" ]").exec().isSuccess
            val parsed = parseConfLines(lines)
            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                binding.btnReset.isEnabled = true
                if (rawText.isNotBlank() || fileExists) {
                    KV.putString(KV_PACKAGES_LIST_BASELINE, rawText)
                    allLines.clear()
                    allLines.addAll(parsed)
                    refreshRuleList()
                    Toast.makeText(context, "已将当前规则设为最新重置基准", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "分流配置文件不存在或读取失败", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun savePackagesList() {
        if (ClashStatus.isCmdRunning || isBusy) {
            Toast.makeText(context, "当前有命令正在执行，请稍后再试", Toast.LENGTH_SHORT).show()
            return
        }
        val content = serializeLines(allLines)
        isBusy = true
        binding.btnSave.isEnabled = false
        binding.btnReset.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val result = writePackagesAndApply(content)
            withContext(Dispatchers.Main) {
                isBusy = false
                if (_binding == null || !isAdded) return@withContext
                binding.btnSave.isEnabled = true
                binding.btnReset.isEnabled = true
                if (result.saved) {
                    val msg = if (result.clashRunning) "已保存，自动热生效" else "已保存（将在 Clash 启动时生效）"
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "保存失败，请检查 Root 权限", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun serializeLines(lines: List<ConfLine>): String = lines.joinToString("\n") { line ->
        when (line) {
            is ConfLine.Raw -> line.text
            is ConfLine.Rule -> line.toConfString()
        }
    }

    private fun updateClashConfigMode(newMode: String): Boolean {
        val cfgPath = ClashConfig.clashConfigFilePath
        val lines = Shell.cmd("cat \"$cfgPath\" 2>/dev/null").exec().out
        if (lines.isEmpty() && !Shell.cmd("[ -f \"$cfgPath\" ]").exec().isSuccess) return false

        val modeRegex = Regex("^(\\s*(?:export\\s+)?)mode\\s*=.*$")
        val updated = ArrayList<String>(lines.size + 1)
        var replaced = false
        for (raw in lines) {
            val clean = raw.removePrefix("\uFEFF").trimEnd('\r')
            val trimmed = clean.trimStart()
            if (!replaced && !trimmed.startsWith("#")) {
                val m = modeRegex.matchEntire(clean)
                if (m != null) {
                    updated.add("${m.groupValues[1]}mode=\"$newMode\"")
                    replaced = true
                    continue
                }
            }
            updated.add(clean)
        }
        if (!replaced) updated.add("mode=\"$newMode\"")

        val normalized = updated.joinToString("\n").trimEnd('\n') + "\n"
        val b64 = Base64.encodeToString(normalized.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val tmpPath = "$cfgPath.tmp"
        val cmd = """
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
                if mv -f "$tmpPath" "$cfgPath" 2>/dev/null && [ -s "$cfgPath" ]; then
                    echo OK_CFG_UPDATED
                fi
            fi
        """.trimIndent()
        val res = Shell.cmd(cmd).exec()
        return res.isSuccess && res.out.any { it.trim() == "OK_CFG_UPDATED" }
    }

    private data class SaveResult(val saved: Boolean, val clashRunning: Boolean)

    private fun triggerReloadForModeSwitch(): Boolean {
        val pidPath = ClashConfig.pidPath
        val scriptsPath = ClashConfig.scriptsPath
        val runDir = pidPath.substringBeforeLast('/', "/data/clash/run")
        val canTriggerReload = !ClashStatus.isCmdRunning
        val cmd = """
            rm -f "$runDir/packages.snap" 2>/dev/null
            cpid=$(cat "$pidPath" 2>/dev/null | tr -cd '0-9')
            if [ -n "${'$'}cpid" ] && kill -0 "${'$'}cpid" 2>/dev/null; then
                echo CLASH_RUNNING
                if [ "$canTriggerReload" = "true" ] && [ ! -f "$runDir/cmdRunning" ] && [ ! -d "$runDir/reload_exec.lock" ]; then
                    QUIET_RELOAD_LOG=1 nohup sh "$scriptsPath/clash.tool" -r --quiet >/dev/null 2>&1 &
                fi
            fi
        """.trimIndent()
        val res = Shell.cmd(cmd).exec()
        return res.out.any { it.trim() == "CLASH_RUNNING" }
    }

    private fun writePackagesAndApply(content: String): SaveResult {
        val normalized = if (content.isEmpty()) "" else content.trimEnd('\n') + "\n"
        val b64 = Base64.encodeToString(normalized.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val tmpPath = "$PACKAGES_LIST_PATH.tmp"
        val pidPath = ClashConfig.pidPath
        val scriptsPath = ClashConfig.scriptsPath
        val runDir = pidPath.substringBeforeLast('/', "/data/clash/run")
        val canTriggerReload = !ClashStatus.isCmdRunning

        val cmd = """
            mkdir -p /data/clash 2>/dev/null
            rm -f "$tmpPath" 2>/dev/null
            if [ -z "$b64" ]; then
                : > "$tmpPath"
            else
                bb=""
                for p in /data/adb/magisk/busybox /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /system/bin/busybox; do
                    if [ -x "${'$'}p" ]; then bb="${'$'}p"; break; fi
                done
                if command -v base64 >/dev/null 2>&1; then
                    printf '%s\n' '$b64' | base64 -d > "$tmpPath" 2>/dev/null
                fi
                if [ ! -e "$tmpPath" ] && [ -n "${'$'}bb" ]; then
                    printf '%s\n' '$b64' | "${'$'}bb" base64 -d > "$tmpPath" 2>/dev/null
                elif [ ! -e "$tmpPath" ] && command -v busybox >/dev/null 2>&1; then
                    printf '%s\n' '$b64' | busybox base64 -d > "$tmpPath" 2>/dev/null
                fi
            fi
            if [ -e "$tmpPath" ]; then
                chown 0:3005 "$tmpPath" 2>/dev/null
                chmod 0644 "$tmpPath" 2>/dev/null
                if mv -f "$tmpPath" "$PACKAGES_LIST_PATH" 2>/dev/null && [ -e "$PACKAGES_LIST_PATH" ]; then
                    echo OK_WRITTEN
                    cpid=$(cat "$pidPath" 2>/dev/null | tr -cd '0-9')
                    if [ -n "${'$'}cpid" ] && kill -0 "${'$'}cpid" 2>/dev/null; then
                        echo CLASH_RUNNING
                        inotify_ok="0"
                        ip_pid=$(cat "$runDir/clash_inotify.pid" 2>/dev/null | tr -cd '0-9')
                        if [ -n "${'$'}ip_pid" ] && kill -0 "${'$'}ip_pid" 2>/dev/null; then
                            inotify_ok="1"
                        elif command -v pgrep >/dev/null 2>&1 && pgrep -f 'clash\.inotify.*/data/clash(:|[[:space:]]|$)' >/dev/null 2>&1; then
                            inotify_ok="1"
                        fi
                        if [ "${'$'}inotify_ok" = "0" ] && [ "$canTriggerReload" = "true" ] && [ ! -f "$runDir/cmdRunning" ] && [ ! -d "$runDir/reload_exec.lock" ]; then
                            QUIET_RELOAD_LOG=1 nohup sh "$scriptsPath/clash.tool" -r --quiet >/dev/null 2>&1 &
                        fi
                    fi
                fi
            fi
        """.trimIndent()

        val res = Shell.cmd(cmd).exec()
        val ok = res.isSuccess && res.out.any { it.trim() == "OK_WRITTEN" }
        val running = res.out.any { it.trim() == "CLASH_RUNNING" }
        return SaveResult(ok, running)
    }

    private fun parseConfLines(confLines: List<String>): MutableList<ConfLine> {
        val parsed = mutableListOf<ConfLine>()
        val seenKeys = HashMap<Pair<PackageKey, RuleAction>, ConfLine.Rule>()
        val rejectKeys = HashSet<PackageKey>()

        for (rawLine in confLines) {
            val clean = rawLine.removePrefix("\uFEFF").trimEnd('\r')
            val trimmed = clean.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                parsed.add(ConfLine.Raw(clean))
                continue
            }

            val hashIdx = clean.indexOf('#')
            val bodyPart = if (hashIdx >= 0) clean.substring(0, hashIdx).trim() else trimmed
            val trailingComment = if (hashIdx >= 0) clean.substring(hashIdx).trim() else ""

            val rule = parseRuleBody(bodyPart, trailingComment)
            if (rule == null) {
                parsed.add(ConfLine.Raw(clean))
                continue
            }

            if (rule.action == RuleAction.REJECT) {
                if (rejectKeys.contains(rule.uniqueKey)) {
                    val existingReject = seenKeys[rule.uniqueKey to RuleAction.REJECT]
                    if (existingReject != null && rule.trailingComment.isNotEmpty()) {
                        existingReject.trailingComment = rule.trailingComment
                    }
                    continue
                }
                seenKeys.remove(rule.uniqueKey to RuleAction.DIRECT)?.let { parsed.remove(it) }
                seenKeys.remove(rule.uniqueKey to RuleAction.PROXY)?.let { parsed.remove(it) }
                rejectKeys.add(rule.uniqueKey)
                seenKeys[rule.uniqueKey to RuleAction.REJECT] = rule
                parsed.add(rule)
                continue
            }

            if (rejectKeys.contains(rule.uniqueKey)) continue

            val dedupKey = rule.uniqueKey to rule.action
            val existing = seenKeys[dedupKey]
            if (existing != null) {
                if (rule.trailingComment.isNotEmpty()) existing.trailingComment = rule.trailingComment
            } else {
                seenKeys[dedupKey] = rule
                parsed.add(rule)
            }
        }
        return parsed
    }

    private fun parseRuleBody(bodyPart: String, trailingComment: String): ConfLine.Rule? {
        if (bodyPart.isEmpty()) return null
        val action: RuleAction
        val remain: String
        when {
            bodyPart.startsWith("direct:", ignoreCase = true) -> {
                action = RuleAction.DIRECT
                remain = bodyPart.substring(7).trim()
            }
            bodyPart.startsWith("proxy:", ignoreCase = true) -> {
                action = RuleAction.PROXY
                remain = bodyPart.substring(6).trim()
            }
            bodyPart.startsWith("reject:", ignoreCase = true) -> {
                action = RuleAction.REJECT
                remain = bodyPart.substring(7).trim()
            }
            bodyPart.contains(':') -> return null
            else -> {
                action = RuleAction.DIRECT
                remain = bodyPart
            }
        }
        if (remain.isEmpty()) return null

        val arrowIdx = remain.indexOf('>')
        return if (arrowIdx >= 0) {
            val userId = remain.substring(0, arrowIdx).trim()
            val pkg = remain.substring(arrowIdx + 1).trim()
            if (!USER_ID_REGEX.matches(userId) || !isValidParsedPackageName(pkg)) {
                null
            } else {
                ConfLine.Rule(userId = userId, packageName = pkg, action = action, trailingComment = trailingComment)
            }
        } else {
            if (!isValidParsedPackageName(remain)) {
                null
            } else {
                ConfLine.Rule(userId = null, packageName = remain, action = action, trailingComment = trailingComment)
            }
        }
    }

    private fun parseInputTargetKey(input: String): PackageKey? {
        if (!VALID_MANUAL_TARGET_REGEX.matches(input)) return null
        val arrowIdx = input.indexOf('>')
        return if (arrowIdx >= 0) {
            PackageKey(input.substring(0, arrowIdx), input.substring(arrowIdx + 1))
        } else {
            PackageKey(null, input)
        }
    }

    private fun isValidParsedPackageName(pkg: String): Boolean =
        pkg.isNotEmpty() && !pkg.any { it.isWhitespace() } && PARSED_PACKAGE_NAME_REGEX.matches(pkg)

    private inner class PickerCandidateAdapter(
        private val onSelect: (AppCandidate) -> Unit,
        private val onFilterUpdated: (Int) -> Unit
    ) : RecyclerView.Adapter<PickerCandidateAdapter.VH>() {

        private val filtered = mutableListOf<AppCandidate>()

        inner class VH(
            val root: ViewGroup,
            val box: LinearLayout,
            val tvTitle: TextView,
            val tvCloneTag: TextView,
            val tvRulePill: TextView,
            val ivCheck: ImageView,
            val tvPkg: TextView
        ) : RecyclerView.ViewHolder(root)

        fun applyFilter(query: String) {
            val q = query.trim().lowercase(Locale.ROOT)
            filtered.clear()
            for (item in allCandidates) {
                if (!includeSystemApps && item.isSystem) continue
                if (q.isEmpty() ||
                    item.label.lowercase(Locale.ROOT).contains(q) ||
                    item.displayTitle.lowercase(Locale.ROOT).contains(q) ||
                    item.packageName.lowercase(Locale.ROOT).contains(q) ||
                    item.targetKey.lowercase(Locale.ROOT).contains(q) ||
                    (item.userId != null && "双开".contains(q))
                ) {
                    filtered.add(item)
                }
            }
            notifyDataSetChanged()
            onFilterUpdated(filtered.size)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density
            fun dpInt(v: Float) = (v * dp).toInt()

            val wrapper = FrameLayout(ctx).apply {
                setPadding(dpInt(2f), dpInt(3f), dpInt(2f), dpInt(3f))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                minimumHeight = dpInt(54f)
                setPadding(dpInt(12f), dpInt(10f), dpInt(12f), dpInt(10f))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val tvTitle = TextView(ctx).apply {
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val tvCloneTag = TextView(ctx).apply {
                textSize = 11f
                setTextColor(ContextCompat.getColor(ctx, R.color.accent_soft_text))
                setPadding(dpInt(7f), dpInt(2f), dpInt(7f), dpInt(2f))
                background = UiKit.pillDrawable(ctx, R.color.accent_soft_bg, radiusDp = 999f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dpInt(6f)
                }
            }

            // 状态标签胶囊（图标/文字明确区分已配置动作，不再只依赖文字颜色）
            val tvRulePill = TextView(ctx).apply {
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setPadding(dpInt(8f), dpInt(2.5f), dpInt(8f), dpInt(2.5f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dpInt(6f)
                }
            }

            val ivCheck = ImageView(ctx).apply {
                setImageResource(R.drawable.ic_check_circle)
                layoutParams = LinearLayout.LayoutParams(dpInt(18f), dpInt(18f)).apply {
                    marginStart = dpInt(8f)
                }
            }

            val tvPkg = TextView(ctx).apply {
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dpInt(2f)
                }
            }

            topRow.addView(tvTitle)
            topRow.addView(tvCloneTag)
            topRow.addView(tvRulePill)
            topRow.addView(ivCheck)
            box.addView(topRow)
            box.addView(tvPkg)
            wrapper.addView(box)
            return VH(wrapper, box, tvTitle, tvCloneTag, tvRulePill, ivCheck, tvPkg)
        }

        override fun getItemCount(): Int = filtered.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ctx = holder.root.context
            val item = filtered[position]
            val isSelected = selectedTarget != null &&
                selectedTarget?.userId == item.userId &&
                selectedTarget?.packageName == item.packageName

            val existingRule = allLines.filterIsInstance<ConfLine.Rule>().firstOrNull { line ->
                isRuleVisibleInCurrentMode(line) &&
                    line.packageName == item.packageName &&
                    line.userId == item.userId
            }

            if (isSelected) {
                holder.box.background = UiKit.pillDrawable(
                    ctx,
                    R.color.accent_soft_bg,
                    R.color.accent_soft_stroke,
                    radiusDp = 12f
                )
                holder.tvTitle.setTextColor(ContextCompat.getColor(ctx, R.color.accent_soft_text))
                holder.tvPkg.setTextColor(ContextCompat.getColor(ctx, R.color.accent_soft_text))
                holder.ivCheck.visibility = View.VISIBLE
            } else {
                holder.box.background = UiKit.pillDrawable(ctx, R.color.bg_surface_secondary, null, 12f)
                holder.tvTitle.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                holder.tvPkg.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                holder.ivCheck.visibility = View.GONE
            }

            when (existingRule?.action) {
                RuleAction.DIRECT -> {
                    holder.tvRulePill.visibility = View.VISIBLE
                    holder.tvRulePill.text = "已设直连"
                    holder.tvRulePill.setTextColor(ContextCompat.getColor(ctx, R.color.signal_active_text))
                    holder.tvRulePill.background = UiKit.pillDrawable(ctx, R.color.signal_active_bg, radiusDp = 999f)
                }
                RuleAction.PROXY -> {
                    holder.tvRulePill.visibility = View.VISIBLE
                    holder.tvRulePill.text = "已设代理"
                    holder.tvRulePill.setTextColor(ContextCompat.getColor(ctx, R.color.accent_soft_text))
                    holder.tvRulePill.background = UiKit.pillDrawable(ctx, R.color.accent_soft_bg, radiusDp = 999f)
                }
                RuleAction.REJECT -> {
                    holder.tvRulePill.visibility = View.VISIBLE
                    holder.tvRulePill.text = "禁止联网"
                    holder.tvRulePill.setTextColor(ContextCompat.getColor(ctx, R.color.signal_danger_text))
                    holder.tvRulePill.background = UiKit.pillDrawable(ctx, R.color.signal_danger_bg, radiusDp = 999f)
                }
                null -> {
                    holder.tvRulePill.visibility = View.GONE
                }
            }

            holder.tvTitle.text = item.displayTitle
            holder.tvPkg.text = item.targetKey
            if (item.userId != null) {
                holder.tvCloneTag.visibility = View.VISIBLE
                holder.tvCloneTag.text = if (item.userId == MIUI_CLONE_USER_ID) "分身" else "分身${item.userId}"
            } else {
                holder.tvCloneTag.visibility = View.GONE
            }

            holder.root.setOnClickListener { onSelect(item) }
        }
    }

    private inner class PackageRuleAdapter(
        private val onItemClick: (ConfLine.Rule) -> Unit,
        private val onDeleteClick: (ConfLine.Rule) -> Unit
    ) : RecyclerView.Adapter<PackageRuleAdapter.VH>() {

        inner class VH(
            val root: ViewGroup,
            val tvTitle: TextView,
            val tvTarget: TextView,
            val badgeContainer: LinearLayout,
            val ivBadgeIcon: ImageView,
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

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dpInt(58f)
                setPadding(dpInt(14f), dpInt(8f), dpInt(6f), dpInt(8f))
                val outValue = TypedValue()
                ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                setBackgroundResource(outValue.resourceId)
            }

            val leftCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val tvTitle = TextView(ctx).apply {
                setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

            val tvTarget = TextView(ctx).apply {
                setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dpInt(2f)
                }
            }

            leftCol.addView(tvTitle)
            leftCol.addView(tvTarget)

            val badgeContainer = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dpInt(9f), dpInt(4f), dpInt(10f), dpInt(4f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dpInt(8f)
                }
            }

            val ivBadgeIcon = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dpInt(13f), dpInt(13f)).apply {
                    marginEnd = dpInt(4f)
                }
            }

            val tvBadge = TextView(ctx).apply {
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
            }

            badgeContainer.addView(ivBadgeIcon)
            badgeContainer.addView(tvBadge)

            // 48x48dp 无障碍安全删除按钮
            val btnDelete = ImageButton(ctx).apply {
                setImageResource(R.drawable.ic_delete)
                contentDescription = ctx.getString(R.string.cd_delete_rule)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dpInt(13f), dpInt(13f), dpInt(13f), dpInt(13f))
                val outVal = TypedValue()
                ctx.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outVal, true)
                setBackgroundResource(outVal.resourceId)
                layoutParams = LinearLayout.LayoutParams(dpInt(48f), dpInt(48f)).apply {
                    marginStart = dpInt(2f)
                }
            }

            val divider = View(ctx).apply {
                setBackgroundColor(ContextCompat.getColor(ctx, R.color.divider_hairline))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dpInt(0.8f).coerceAtLeast(1)
                ).apply {
                    marginStart = dpInt(14f)
                    marginEnd = dpInt(14f)
                }
            }

            row.addView(leftCol)
            row.addView(badgeContainer)
            row.addView(btnDelete)
            container.addView(row)
            container.addView(divider)
            return VH(container, tvTitle, tvTarget, badgeContainer, ivBadgeIcon, tvBadge, btnDelete, divider)
        }

        override fun getItemCount(): Int = displayedRules.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ctx = holder.root.context
            val rule = displayedRules[position]

            holder.tvTitle.text = resolvePackageLabel(rule.packageName, rule.userId)
            holder.tvTarget.text = rule.targetString

            when (rule.action) {
                RuleAction.REJECT -> {
                    holder.ivBadgeIcon.visibility = View.VISIBLE
                    holder.ivBadgeIcon.setImageResource(R.drawable.ic_block)
                    holder.tvBadge.text = "禁止联网"
                    holder.tvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.signal_danger_text))
                    holder.badgeContainer.background = UiKit.pillDrawable(
                        ctx,
                        R.color.signal_danger_bg,
                        radiusDp = 999f
                    )
                }
                RuleAction.PROXY -> {
                    holder.ivBadgeIcon.visibility = View.GONE
                    holder.tvBadge.text = "走代理"
                    holder.tvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.accent_soft_text))
                    holder.badgeContainer.background = UiKit.pillDrawable(
                        ctx,
                        R.color.accent_soft_bg,
                        radiusDp = 999f
                    )
                }
                RuleAction.DIRECT -> {
                    holder.ivBadgeIcon.visibility = View.GONE
                    holder.tvBadge.text = "不走代理"
                    holder.tvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.signal_active_text))
                    holder.badgeContainer.background = UiKit.pillDrawable(
                        ctx,
                        R.color.signal_active_bg,
                        radiusDp = 999f
                    )
                }
            }

            holder.divider.visibility = if (position == displayedRules.lastIndex) View.GONE else View.VISIBLE
            holder.root.getChildAt(0).setOnClickListener { onItemClick(rule) }
            holder.btnDelete.setOnClickListener { onDeleteClick(rule) }
        }
    }

    companion object {
        private const val PACKAGES_LIST_PATH = "/data/clash/packages.list"
        private const val KV_PACKAGES_LIST_BASELINE = "PACKAGES_LIST_BASELINE"
        private const val KV_APP_LABEL_CACHE = "APP_LABEL_CACHE_JSON"
        private const val MIUI_CLONE_USER_ID = "999"
        private val memLabelCache = ConcurrentHashMap<String, String>()
        private val USER_ID_REGEX = Regex("^\\d+$")
        private val PARSED_PACKAGE_NAME_REGEX = Regex("^[A-Za-z0-9._-]+$")
        private val VALID_MANUAL_TARGET_REGEX = Regex("^(\\d+>)?[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
    }
}
