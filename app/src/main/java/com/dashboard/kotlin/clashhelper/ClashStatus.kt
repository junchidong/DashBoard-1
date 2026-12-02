package com.dashboard.kotlin.clashhelper

import android.util.Log
import com.dashboard.kotlin.MApplication.Companion.KV
import com.dashboard.kotlin.clashhelper.ClashStatus.Status.*
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.HttpURLConnection
import java.net.URL

@DelicateCoroutinesApi
object ClashStatus {

    const val WEBUI_DIR = "/data/clash/clash-dashboard/dist"
    const val KEY_WEBUI_CACHE_DIRTY = "WEBUI_CACHE_DIRTY"
    const val KEY_WEBUI_SETUP_FP = "WEBUI_SETUP_FP"

    private var getStatusScope: Job? = null
    private var statusConn: HttpURLConnection? = null

    // 独立控制面 Shell，避免与状态读取、日志轮询互相阻塞 Root 管道
    private val opsShellMutex = Mutex()
    @Volatile
    private var opsShell: Shell? = null

    private fun getOrCreateOpsShell(): Shell {
        val current = opsShell
        if (current != null && current.isAlive && current.isRoot) {
            return current
        }
        runCatching { current?.close() }
        return RootShellHelper.buildDedicatedShell()
            .also { opsShell = it }
    }

    fun resetOpsShellIfInvalid() {
        val current = opsShell ?: return
        if (!current.isAlive || !current.isRoot) {
            runCatching { current.close() }
            if (opsShell === current) {
                opsShell = null
            }
        }
    }

    fun onRootRestored() {
        resetOpsShellIfInvalid()
        ClashConfig.invalidateCache()
        notifyStatusChanged()
    }

    private suspend fun execOnOpsShell(vararg cmds: String): Shell.Result =
        opsShellMutex.withLock {
            withContext(Dispatchers.IO) {
                var shell = getOrCreateOpsShell()
                var res = shell.newJob().add(*cmds).to(ArrayList<String>(), ArrayList<String>()).exec()
                if (!shell.isAlive || !shell.isRoot) {
                    runCatching { shell.close() }
                    if (opsShell === shell) {
                        opsShell = null
                    }
                    shell = getOrCreateOpsShell()
                    res = shell.newJob().add(*cmds).to(ArrayList<String>(), ArrayList<String>()).exec()
                }
                res
            }
        }

    private data class ProcMetrics(
        val cpuTotal: Long,
        val clashCpuTotal: Long,
        val res: String
    )

    enum class Status {
        CmdRunning, Running, Stop
    }

    suspend fun getRunStatus(): Status {
        if (isCmdRunning) return CmdRunning
        return withContext(Dispatchers.IO) {
            when {
                isCmdRunning || isSignalCmdRunning() -> CmdRunning
                isClashRunning -> Running
                else -> Stop
            }
        }
    }

    private fun isSignalCmdRunning(): Boolean {
        val runDir = File(ClashConfig.pidPath).parent ?: "/data/clash/run"
        // 同步检测模块 cmdRunning 信号文件及 clash.tool -u/-s 后台更新锁（update_exec.lock/update_sub.lock/update_bg.pid/update.lock）
        val cmd = """
            [ -f "$runDir/cmdRunning" ] || \
            [ -d "$runDir/update_exec.lock" ] || \
            [ -d "$runDir/update_sub.lock" ] || \
            [ -e "$runDir/update.lock" ] || \
            ( [ -s "$runDir/update_bg.pid" ] && kill -0 "${'$'}(cat "$runDir/update_bg.pid" 2>/dev/null)" 2>/dev/null )
        """.trimIndent()
        return Shell.cmd(cmd).exec().isSuccess
    }

    private val isClashRunningDelegate = LazyWithTimeOut(500) {
        runCatching {
            val conn = (URL(ClashConfig.baseURL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 500
                readTimeout = 500
                setRequestProperty("Authorization", "Bearer ${ClashConfig.secret}")
            }
            try {
                val response = conn.inputStream.bufferedReader().use { it.readText() }
                response.contains("{\"hello\":\"mihomo") || response.contains("{\"hello\":\"clash")
            } finally {
                conn.disconnect()
            }
        }.getOrElse {
            Shell.cmd(
                "PID=\$(cat \"${ClashConfig.pidPath}\" 2>/dev/null); [ -n \"\$PID\" ] && kill -0 \"\$PID\" 2>/dev/null"
            ).exec().isSuccess
        }
    }

    private val isClashRunning by isClashRunningDelegate

    private val isGetStatusRunning
        get() = getStatusScope?.isActive ?: false

    private fun readProcMetrics(pidPath: String): ProcMetrics? {
        val out = Shell.cmd(
            "PID=\$(cat \"$pidPath\" 2>/dev/null); " +
                "if [ -n \"\$PID\" ]; then " +
                "grep '^cpu ' /proc/stat 2>/dev/null; " +
                "echo '___SPLIT___'; " +
                "cat \"/proc/\$PID/stat\" 2>/dev/null; " +
                "echo '___SPLIT___'; " +
                "grep '^VmRSS:' \"/proc/\$PID/status\" 2>/dev/null; " +
                "fi"
        ).exec().out

        val firstSplit = out.indexOf("___SPLIT___")
        val secondSplit = out.lastIndexOf("___SPLIT___")
        if (firstSplit < 0 || secondSplit <= firstSplit) return null

        val cpuLine = out.subList(0, firstSplit).firstOrNull() ?: return null
        val statLine = out.subList(firstSplit + 1, secondSplit).firstOrNull() ?: return null
        val rssLine = out.subList(secondSplit + 1, out.size).firstOrNull() ?: ""

        var cpuTotal = 0L
        cpuLine.removePrefix("cpu").trim().split(Regex(" +")).forEach { str ->
            runCatching { cpuTotal += str.toLong() }
        }

        var clashCpuTotal = 0L
        statLine.trim().split(Regex(" +"))
            .filterIndexed { index, _ -> index in 13..16 }
            .forEach { str ->
                runCatching { clashCpuTotal += str.toLong() }
            }

        val res = rssLine.trim().split(Regex("\\s+")).getOrNull(1) ?: "0"
        return ProcMetrics(cpuTotal, clashCpuTotal, res)
    }

    private fun calcCpuAvg(
        clashCpuTotal: Long,
        lastClashCpuTotal: Long,
        cpuTotal: Long,
        lastCpuTotal: Long
    ): BigDecimal {
        val totalDelta = cpuTotal - lastCpuTotal
        val ratio = if (totalDelta > 0L) {
            ((clashCpuTotal - lastClashCpuTotal).coerceAtLeast(0L) / totalDelta.toDouble()) * 100.0
        } else {
            0.0
        }
        return BigDecimal.valueOf(ratio).setScale(2, RoundingMode.HALF_UP)
    }

    fun startGetStatus(cb: (String) -> Unit) {
        if (isGetStatusRunning) return
        getStatusScope = GlobalScope.launch(Dispatchers.IO) {
            val secret = ClashConfig.secret
            val baseURL = ClashConfig.baseURL
            val pidPath = ClashConfig.pidPath

            var lastCpuTotal = 0L
            var lastClashCpuTotal = 0L

            readProcMetrics(pidPath)?.let { m ->
                lastClashCpuTotal = m.clashCpuTotal
                lastCpuTotal = m.cpuTotal
                val initCpu = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP)
                val initResult = "{\"up\":0,\"down\":0,\"RES\":\"${m.res}\",\"CPU\":\"$initCpu%\"}"
                withContext(Dispatchers.Main) {
                    if (isActive) cb(initResult)
                }
            }

            var conn: HttpURLConnection? = null
            runCatching {
                conn = (URL("${baseURL}/traffic").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 3000
                    readTimeout = 3000
                    setRequestProperty("Authorization", "Bearer $secret")
                }
                statusConn = conn

                conn!!.inputStream.bufferedReader().use { reader ->
                    while (isActive) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        // 命令执行或切换模式期间暂停读取 /proc 指标，避免与控制通道抢占资源
                        if (isCmdRunning) continue

                        var res = "0"
                        var cpuAVG = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP)
                        readProcMetrics(pidPath)?.let { m ->
                            cpuAVG = calcCpuAvg(m.clashCpuTotal, lastClashCpuTotal, m.cpuTotal, lastCpuTotal)
                            lastClashCpuTotal = m.clashCpuTotal
                            lastCpuTotal = m.cpuTotal
                            res = m.res
                        }

                        val result = line.trim().replace("}", ",\"RES\":\"$res\",\"CPU\":\"$cpuAVG%\"}")
                        withContext(Dispatchers.Main) {
                            if (isActive) cb(result)
                        }
                    }
                }
            }.onFailure {
                Log.d("TRAFFIC-W", it.toString())
            }
            if (statusConn === conn) {
                statusConn = null
            }
            runCatching { conn?.disconnect() }
        }
    }

    fun stopGetStatus() {
        getStatusScope?.cancel()
        getStatusScope = null
        val conn = statusConn
        statusConn = null
        if (conn != null) {
            GlobalScope.launch(Dispatchers.IO) {
                runCatching { conn.disconnect() }
            }
        }
    }

    @Volatile
    var isCmdRunning = false
        private set

    @Volatile
    private var isTunWriting = false

    @Volatile
    var statusEpoch: Long = 0L
        private set

    private val _statusSignal = MutableSharedFlow<Long>(extraBufferCapacity = 8)
    val statusSignal: SharedFlow<Long> = _statusSignal.asSharedFlow()

    data class TunSwitchResult(
        val success: Boolean,
        val rolledBack: Boolean = false,
        val errorMessage: String = ""
    )

    private fun notifyStatusChanged() {
        isClashRunningDelegate.invalidate()
        val next = statusEpoch + 1L
        statusEpoch = next
        _statusSignal.tryEmit(next)
    }

    private fun setCmdRunning(running: Boolean) {
        isCmdRunning = running
        notifyStatusChanged()
    }

    fun start() {
        if (isCmdRunning) return
        setCmdRunning(true)
        GlobalScope.launch(Dispatchers.IO) {
            try {
                val scripts = ClashConfig.scriptsPath
                execOnOpsShell(
                    "sh \"$scripts/clash.service\" -s && sh \"$scripts/clash.iptables\" -s"
                )
            } finally {
                setCmdRunning(false)
            }
        }
    }

    fun stop() {
        if (isCmdRunning) return
        setCmdRunning(true)
        GlobalScope.launch(Dispatchers.IO) {
            try {
                val scripts = ClashConfig.scriptsPath
                val pidFile = ClashConfig.pidPath
                val runDir = File(pidFile).parent ?: "/data/clash/run"
                val cmd = """
                    rm -f "$runDir/boot_ready.flag" "$runDir/inotify.seq" "$runDir/net_evt.seq" "$runDir/wifi_evt.seq" "$runDir/cfg_evt.seq" 2>/dev/null || true
                    pid=${'$'}(cat "$pidFile" 2>/dev/null)
                    [ -n "${'$'}pid" ] && kill -15 "${'$'}pid" 2>/dev/null || true
                    sh "$scripts/clash.iptables" -k
                    sh "$scripts/clash.service" -k
                """.trimIndent()
                execOnOpsShell(cmd)
            } finally {
                setCmdRunning(false)
            }
        }
    }

    /**
     * 单 Shell 快速重启：异步停核与精准清表并发、跳过多余 sleep 与冗余私有 DNS 恢复
     */
    fun restart() {
        if (isCmdRunning) return
        setCmdRunning(true)
        GlobalScope.launch(Dispatchers.IO) {
            try {
                val scripts = ClashConfig.scriptsPath
                val pidFile = ClashConfig.pidPath
                val runDir = File(pidFile).parent ?: "/data/clash/run"
                val cmd = """
                    rm -f "$runDir/boot_ready.flag" "$runDir/inotify.seq" "$runDir/net_evt.seq" "$runDir/wifi_evt.seq" "$runDir/cfg_evt.seq" 2>/dev/null || true
                    pid=${'$'}(cat "$pidFile" 2>/dev/null)
                    [ -n "${'$'}pid" ] && kill -15 "${'$'}pid" 2>/dev/null || true
                    sh "$scripts/clash.iptables" -k
                    CLASH_INTERNAL_RESTART=1 sh "$scripts/clash.service" -k
                    sh "$scripts/clash.service" -s && sh "$scripts/clash.iptables" -s
                """.trimIndent()
                execOnOpsShell(cmd)
            } finally {
                setCmdRunning(false)
            }
        }
    }

    /**
     * 严格按「先停旧链旧核 → 再改 tun.enable → 再启新核新链」切换模式；失败时精准清理并自动回滚
     */
    suspend fun switchTunAndRestart(
        targetTunEnabled: Boolean,
        wasRunning: Boolean
    ): TunSwitchResult = withContext(Dispatchers.IO + NonCancellable) {
        if (isCmdRunning || isTunWriting) {
            return@withContext TunSwitchResult(false, errorMessage = "已有命令在执行")
        }
        if (wasRunning) {
            setCmdRunning(true)
        } else {
            isTunWriting = true
        }
        try {
            val scripts = ClashConfig.scriptsPath
            val pidFile = ClashConfig.pidPath
            val runDir = File(pidFile).parent ?: "/data/clash/run"

            if (wasRunning) {
                val stopCmd = """
                    rm -f "$runDir/boot_ready.flag" "$runDir/inotify.seq" "$runDir/net_evt.seq" "$runDir/wifi_evt.seq" "$runDir/cfg_evt.seq" 2>/dev/null || true
                    pid=${'$'}(cat "$pidFile" 2>/dev/null)
                    [ -n "${'$'}pid" ] && kill -15 "${'$'}pid" 2>/dev/null || true
                    sh "$scripts/clash.iptables" -k
                    CLASH_INTERNAL_RESTART=1 sh "$scripts/clash.service" -k
                """.trimIndent()
                val stopRes = execOnOpsShell(stopCmd)
                if (!stopRes.isSuccess) {
                    execOnOpsShell(
                        "sh \"$scripts/clash.iptables\" -k 2>/dev/null; sh \"$scripts/clash.service\" -k 2>/dev/null"
                    )
                    return@withContext TunSwitchResult(false, errorMessage = "停止旧服务失败")
                }
            }

            val writeOk = ClashConfig.setTunEnabled(targetTunEnabled)
            if (!writeOk) {
                var rolled = false
                if (wasRunning) {
                    val recSvcRes = execOnOpsShell("sh \"$scripts/clash.service\" -s")
                    if (recSvcRes.isSuccess) {
                        val recIptRes = execOnOpsShell("sh \"$scripts/clash.iptables\" -s")
                        if (recIptRes.isSuccess) {
                            rolled = true
                        } else {
                            execOnOpsShell(
                                "sh \"$scripts/clash.iptables\" -k 2>/dev/null; CLASH_INTERNAL_RESTART=1 sh \"$scripts/clash.service\" -k 2>/dev/null"
                            )
                        }
                    } else {
                        execOnOpsShell("CLASH_INTERNAL_RESTART=1 sh \"$scripts/clash.service\" -k 2>/dev/null")
                    }
                }
                ClashConfig.invalidateCache()
                notifyStatusChanged()
                return@withContext TunSwitchResult(false, rolledBack = rolled, errorMessage = "写入 config.yaml 失败")
            }

            ClashConfig.invalidateCache()
            if (!wasRunning) {
                notifyStatusChanged()
                return@withContext TunSwitchResult(true)
            }

            // 拆分启动内核与下发规则，内核早退时不执行冗余的 clash.iptables -k
            val serviceStartRes = execOnOpsShell("sh \"$scripts/clash.service\" -s")
            if (serviceStartRes.isSuccess) {
                val iptStartRes = execOnOpsShell("sh \"$scripts/clash.iptables\" -s")
                if (iptStartRes.isSuccess) {
                    notifyStatusChanged()
                    return@withContext TunSwitchResult(true)
                }
                execOnOpsShell(
                    "sh \"$scripts/clash.iptables\" -k 2>/dev/null; CLASH_INTERNAL_RESTART=1 sh \"$scripts/clash.service\" -k 2>/dev/null"
                )
            } else {
                execOnOpsShell("CLASH_INTERNAL_RESTART=1 sh \"$scripts/clash.service\" -k 2>/dev/null")
            }

            // 启动新模式失败：立刻回写旧配置、清缓存并通知撤下 TUN 微标，再尝试恢复原模式
            val revertWriteOk = ClashConfig.setTunEnabled(!targetTunEnabled)
            ClashConfig.invalidateCache()
            notifyStatusChanged()

            var rolledBack = false
            if (revertWriteOk) {
                val oldSvcRes = execOnOpsShell("sh \"$scripts/clash.service\" -s")
                if (oldSvcRes.isSuccess) {
                    val oldIptRes = execOnOpsShell("sh \"$scripts/clash.iptables\" -s")
                    if (oldIptRes.isSuccess) {
                        rolledBack = true
                    } else {
                        execOnOpsShell(
                            "sh \"$scripts/clash.iptables\" -k 2>/dev/null; sh \"$scripts/clash.service\" -k 2>/dev/null"
                        )
                    }
                } else {
                    execOnOpsShell("sh \"$scripts/clash.service\" -k 2>/dev/null")
                }
            }
            if (!rolledBack) {
                execOnOpsShell("sh \"$scripts/clash.service\" -k 2>/dev/null")
            }
            TunSwitchResult(
                success = false,
                rolledBack = rolledBack,
                errorMessage = "新模式启动失败"
            )
        } finally {
            if (wasRunning) {
                setCmdRunning(false)
            } else {
                isTunWriting = false
            }
        }
    }

    fun switch() =
        GlobalScope.launch(Dispatchers.IO) {
            when (getRunStatus()) {
                CmdRunning -> Unit
                Running -> stop()
                Stop -> start()
            }
        }

    fun reloadConfig() {
        if (isCmdRunning) return
        setCmdRunning(true)
        GlobalScope.launch(Dispatchers.IO) {
            try {
                val res = execOnOpsShell("sh \"${ClashConfig.scriptsPath}/clash.tool\" -r")
                Log.w("TAG", "reloadConfig: ${res.out.joinToString("\n")}")
            } finally {
                setCmdRunning(false)
            }
        }
    }

    fun updateGeox() {
        if (isCmdRunning) return
        setCmdRunning(true)
        GlobalScope.launch(Dispatchers.IO) {
            try {
                val res = execOnOpsShell("sh \"${ClashConfig.scriptsPath}/clash.tool\" -u")
                Log.w("TAG", "updateGeox: ${res.out.joinToString("\n")}")
            } finally {
                setCmdRunning(false)
            }
        }
    }

    suspend fun detectInstalledWebUI(): String = withContext(Dispatchers.IO) {
        val cmd = """
            target='$WEBUI_DIR'
            if [ ! -f "${'$'}target/index.html" ]; then
                echo "EMPTY"
            elif [ -s "${'$'}target/.panel_name" ] && [ -n "$(tr -d '[:space:]' < "${'$'}target/.panel_name" 2>/dev/null)" ]; then
                cat "${'$'}target/.panel_name"
            elif grep -qi "zashboard" "${'$'}target/index.html" 2>/dev/null; then
                echo "Zashboard"
            elif grep -qi "metacubexd" "${'$'}target/index.html" 2>/dev/null; then
                echo "MetaCubeXD"
            elif grep -qi "yacd" "${'$'}target/index.html" 2>/dev/null; then
                echo "Meta-Yacd"
            else
                echo "UNKNOWN"
            fi
        """.trimIndent()
        val out = Shell.cmd(cmd).exec().out
        out.firstOrNull { it.isNotBlank() }?.trim() ?: "UNKNOWN"
    }

    fun downloadWebUI(webUI: WebUI, onResult: ((Boolean, String) -> Unit)? = null) {
        val downloadUrl = webUI.downloadUrl
        if (downloadUrl.isNullOrBlank()) {
            onResult?.invoke(false, "当前选项无下载源")
            return
        }
        if (isCmdRunning) {
            onResult?.invoke(false, "正在执行其他命令，请稍后再试")
            return
        }
        setCmdRunning(true)
        GlobalScope.launch(Dispatchers.IO) {
            var ok = false
            var autoRestarted = false
            try {
                val logPath = ClashConfig.logPath
                val pidPath = ClashConfig.pidPath
                val configPath = ClashConfig.configPath
                val scriptsPath = ClashConfig.scriptsPath
                val runDir = File(pidPath).parent ?: "/data/clash/run"
                val cmd = """
                    (
                    set -e
                    url='$downloadUrl'
                    target='$WEBUI_DIR'
                    tmp='/data/local/tmp/webui_pkg'
                    log_file='$logPath'
                    log_webui() {
                        log_dir=$(dirname "${'$'}log_file")
                        if [ -d "${'$'}log_dir" ]; then
                            printf '[%s]%s\n' "$(TZ=Asia/Shanghai date '+%H:%M:%S' 2>/dev/null || date '+%H:%M:%S')" "${'$'}1" >> "${'$'}log_file" 2>/dev/null || true
                        fi
                    }
                    log_webui "info: 开始下载 ${webUI.name} 面板..."
                    rm -rf "${'$'}tmp" && mkdir -p "${'$'}tmp" "${'$'}target"
                    case "${'$'}url" in
                        *.tgz|*.tar.gz) pkg="${'$'}tmp/pkg.tgz" ;;
                        *) pkg="${'$'}tmp/pkg.zip" ;;
                    esac
                    dl_curl=""
                    if [ -x "/data/adb/modules/Clash_For_Magisk/system/bin/curl" ]; then
                        dl_curl="/data/adb/modules/Clash_For_Magisk/system/bin/curl"
                    elif [ -x "/data/clash/bin/curl" ]; then
                        dl_curl="/data/clash/bin/curl"
                    elif command -v curl >/dev/null 2>&1; then
                        dl_curl="curl"
                    fi
                    if [ -n "${'$'}dl_curl" ]; then
                        if ! "${'$'}dl_curl" -fsSL -L --connect-timeout 15 --max-time 120 -o "${'$'}pkg" "${'$'}url"; then
                            log_webui "err: ${webUI.name} 下载失败或超时"
                            rm -rf "${'$'}tmp" 2>/dev/null || true
                            exit 1
                        fi
                    elif command -v wget >/dev/null 2>&1; then
                        if ! wget -q -T 30 -O "${'$'}pkg" "${'$'}url"; then
                            log_webui "err: ${webUI.name} 下载失败或超时"
                            rm -rf "${'$'}tmp" 2>/dev/null || true
                            exit 1
                        fi
                    else
                        log_webui "err: 未找到可用的 curl 或 wget"
                        echo "NO_DOWNLOADER" >&2
                        rm -rf "${'$'}tmp" 2>/dev/null || true
                        exit 1
                    fi
                    mkdir -p "${'$'}tmp/out"
                    case "${'$'}pkg" in
                        *.tgz)
                            if ! tar -xzf "${'$'}pkg" -C "${'$'}tmp/out"; then
                                log_webui "err: ${webUI.name} 压缩包解压失败"
                                rm -rf "${'$'}tmp" 2>/dev/null || true
                                exit 1
                            fi
                            ;;
                        *)
                            if ! unzip -qo "${'$'}pkg" -d "${'$'}tmp/out"; then
                                log_webui "err: ${webUI.name} 压缩包解压失败"
                                rm -rf "${'$'}tmp" 2>/dev/null || true
                                exit 1
                            fi
                            ;;
                    esac
                    entries=$(ls -A "${'$'}tmp/out")
                    if [ -z "${'$'}entries" ]; then
                        log_webui "err: ${webUI.name} 压缩包内容为空"
                        echo "EMPTY_ARCHIVE" >&2
                        rm -rf "${'$'}tmp" 2>/dev/null || true
                        exit 1
                    fi
                    count=$(printf '%s\n' "${'$'}entries" | wc -l | tr -d ' ')
                    if [ "${'$'}count" -eq 1 ] && [ -d "${'$'}tmp/out/${'$'}entries" ]; then
                        src_dir="${'$'}tmp/out/${'$'}entries"
                    else
                        src_dir="${'$'}tmp/out"
                    fi
                    if [ ! -f "${'$'}src_dir/index.html" ]; then
                        log_webui "err: 解压结果缺少 index.html"
                        echo "MISSING_INDEX_HTML" >&2
                        rm -rf "${'$'}tmp" 2>/dev/null || true
                        exit 1
                    fi
                    rm -rf "${'$'}target"/* "${'$'}target"/.[!.]* "${'$'}target"/..?* 2>/dev/null || true
                    cp -rf "${'$'}src_dir/." "${'$'}target/"
                    printf '%s\n' '${webUI.name}' > "${'$'}target/.panel_name"
                    # 确保目录与静态资源对内核运行用户/组可读且可穿越，避免受 root umask 或归档权限影响
                    chmod 0755 /data/clash /data/clash/clash-dashboard "${'$'}target" 2>/dev/null || true
                    chown 0:3005 /data/clash/clash-dashboard "${'$'}target" 2>/dev/null || true
                    chown -R 0:3005 "${'$'}target" 2>/dev/null || true
                    if ! chmod -R a+rX "${'$'}target" 2>/dev/null; then
                        find "${'$'}target" -type d -exec chmod 0755 {} + 2>/dev/null || true
                        find "${'$'}target" -type f -exec chmod 0644 {} + 2>/dev/null || true
                    fi
                    rm -rf "${'$'}tmp" 2>/dev/null || true
                    log_webui "info: ${webUI.name} 已部署到 ${'$'}target"
                    run_cfg="$runDir/config.yaml"
                    src_cfg="$configPath"
                    cpid=$(cat "$pidPath" 2>/dev/null | tr -cd '0-9' || true)
                    if [ -n "${'$'}cpid" ] && kill -0 "${'$'}cpid" 2>/dev/null && [ -f "${'$'}run_cfg" ]; then
                        if grep -Eq '^[[:space:]]*external-ui[[:space:]]*:' "${'$'}src_cfg" 2>/dev/null && ! grep -Eq '^[[:space:]]*external-ui[[:space:]]*:' "${'$'}run_cfg" 2>/dev/null; then
                            rm -f "$runDir/boot_ready.flag" "$runDir/inotify.seq" "$runDir/net_evt.seq" "$runDir/wifi_evt.seq" "$runDir/cfg_evt.seq" 2>/dev/null || true
                            kill -15 "${'$'}cpid" 2>/dev/null || true
                            sh "$scriptsPath/clash.iptables" -k >/dev/null 2>&1 || true
                            CLASH_INTERNAL_RESTART=1 sh "$scriptsPath/clash.service" -k >/dev/null 2>&1 || true
                            if sh "$scriptsPath/clash.service" -s >/dev/null 2>&1 && sh "$scriptsPath/clash.iptables" -s >/dev/null 2>&1; then
                                echo "WEBUI_AUTO_RESTARTED"
                            fi
                        fi
                    fi
                    echo "WEBUI_DOWNLOAD_OK"
                    )
                """.trimIndent()

                val result = execOnOpsShell(cmd)
                ok = result.isSuccess && result.out.any { it.contains("WEBUI_DOWNLOAD_OK") }
                autoRestarted = result.out.any { it.contains("WEBUI_AUTO_RESTARTED") }
                if (ok) {
                    // 标记下次打开 WebViewPage 时在进程内安全清理缓存与旧 Service Worker，并重置已配置指纹以触发新面板免密自动配置
                    KV.putBoolean(KEY_WEBUI_CACHE_DIRTY, true)
                    KV.putString(KEY_WEBUI_SETUP_FP, "")
                }
            } finally {
                setCmdRunning(false)
            }
            val msg = when {
                ok && autoRestarted -> "${webUI.name} 已下载并自动重启挂载"
                ok -> "${webUI.name} 已下载并覆盖到 $WEBUI_DIR"
                else -> "下载或解压失败"
            }
            onResult?.invoke(ok, msg)
        }
    }
}
