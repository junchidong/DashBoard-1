package com.dashboard.kotlin.clashhelper

import android.os.SystemClock
import android.util.Base64
import com.dashboard.kotlin.MApplication
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

object ClashConfig {

    const val dataPath = "/data/clash"
    val logPath get() = "$dataPath/run/run.logs"
    val pidPath get() = "$dataPath/run/clash.pid"
    val configPath get() = "$dataPath/config.yaml"
    val clashConfigFilePath get() = "$dataPath/clash.config"

    private const val MODULE_CORE_PATH = "/data/adb/modules/Clash_For_Magisk/system/bin/clash"
    private const val FALLBACK_CORE_PATH = "/data/clash/bin/clash"
    private const val DEFAULT_SCRIPTS_PATH = "$dataPath/scripts"
    private const val DEFAULT_EXT_CONTROLLER = "127.0.0.1:9090"
    private const val REFRESH_THROTTLE_MS = 1500L

    private data class Snapshot(
        val corePath: String = MODULE_CORE_PATH,
        val scriptsPath: String = DEFAULT_SCRIPTS_PATH,
        val subscribeUrl: String = "",
        val mode: String = "blacklist",
        val extController: String = DEFAULT_EXT_CONTROLLER,
        val logLevel: String = "info",
        val dashBoard: String = "",
        val secret: String = "",
        val port: String = "",
        val mixedPort: String = "",
        val tunEnabled: Boolean = false
    )

    private val lock = Any()
    private val configWriteMutex = Mutex()

    @Volatile
    private var snapshot = Snapshot()

    @Volatile
    private var lastClashConfigSig = ""

    @Volatile
    private var lastYamlSig = ""

    @Volatile
    private var lastCheckElapsedMs = -REFRESH_THROTTLE_MS

    val corePath: String
        get() = getLatestSnapshot().corePath

    val scriptsPath: String
        get() = getLatestSnapshot().scriptsPath

    val subscribeUrl: String
        get() = getLatestSnapshot().subscribeUrl

    /** 读取 clash.config 中的分流模式（whitelist / blacklist），默认 blacklist */
    val mode: String
        get() = getLatestSnapshot().mode

    val extController: String
        get() = getLatestSnapshot().extController

    val baseURL: String
        get() = "http://${extController}"

    val logLevel: String
        get() = getLatestSnapshot().logLevel

    val dashBoard: String
        get() = getLatestSnapshot().dashBoard

    val secret: String
        get() = getLatestSnapshot().secret

    val httpPort: String
        get() = getLatestSnapshot().port

    val mixedPort: String
        get() = getLatestSnapshot().mixedPort

    /** 读取 config.yaml 顶层 tun.enable 状态，缺省为 false */
    val tunEnabled: Boolean
        get() = getLatestSnapshot().tunEnabled

    private fun getLatestSnapshot(): Snapshot {
        val now = SystemClock.elapsedRealtime()
        if (lastCheckElapsedMs >= 0L && now - lastCheckElapsedMs < REFRESH_THROTTLE_MS) {
            return snapshot
        }
        synchronized(lock) {
            val innerNow = SystemClock.elapsedRealtime()
            if (lastCheckElapsedMs >= 0L && innerNow - lastCheckElapsedMs < REFRESH_THROTTLE_MS) {
                return snapshot
            }
            refreshInternal()
            lastCheckElapsedMs = SystemClock.elapsedRealtime()
            return snapshot
        }
    }

    /**
     * 清除配置缓存与签名快照，供外部修改 clash.config 后即时读取最新配置
     */
    fun invalidateCache() {
        synchronized(lock) {
            lastClashConfigSig = ""
            lastYamlSig = ""
            lastCheckElapsedMs = -REFRESH_THROTTLE_MS
        }
    }

    private fun refreshInternal() {
        val sigLines = Shell.cmd(
            "stat -c '%Y:%s' \"$clashConfigFilePath\" 2>/dev/null || echo 'missing'; " +
                "stat -c '%Y:%s' \"$configPath\" 2>/dev/null || echo 'missing'"
        ).exec().out
        val newClashSig = sigLines.getOrNull(0)?.trim().orEmpty()
        val newYamlSig = sigLines.getOrNull(1)?.trim().orEmpty()

        val needReadClash = newClashSig.isNotEmpty() && newClashSig != lastClashConfigSig
        val needReadYaml = newYamlSig.isNotEmpty() && newYamlSig != lastYamlSig
        if (!needReadClash && !needReadYaml) {
            return
        }

        var next = snapshot
        if (needReadClash) {
            val clashLines = readViaRootOrCache("clash.config", clashConfigFilePath, newClashSig)
            if (clashLines != null) {
                val vars = parseShellConfigVars(clashLines)
                val resolvedDataDir = vars["Clash_data_dir"]?.takeIf { it.isNotBlank() } ?: dataPath
                val resolvedScripts = vars["Clash_scripts_dir"]?.takeIf { it.isNotBlank() }
                    ?: "$resolvedDataDir/scripts"
                val resolvedCore = vars["Clash_bin_path"]
                    ?.takeIf { it.isNotBlank() && !it.contains('$') }
                    ?: resolveDefaultCorePath()
                val resolvedSub = vars["Subscript_url"]?.takeIf { it.isNotBlank() }
                    ?: vars["Subcript_url"].orEmpty()
                val resolvedMode = if (vars["mode"]?.trim()?.equals("whitelist", ignoreCase = true) == true) {
                    "whitelist"
                } else {
                    "blacklist"
                }
                next = next.copy(
                    corePath = resolvedCore,
                    scriptsPath = resolvedScripts,
                    subscribeUrl = resolvedSub,
                    mode = resolvedMode
                )
            } else {
                next = next.copy(
                    corePath = resolveDefaultCorePath(),
                    scriptsPath = DEFAULT_SCRIPTS_PATH,
                    mode = "blacklist"
                )
            }
            lastClashConfigSig = newClashSig
        }

        if (needReadYaml) {
            val yamlLines = readViaRootOrCache("config.yaml", configPath, newYamlSig)
            if (yamlLines != null) {
                val scalars = parseYamlTopLevelScalars(yamlLines)
                val ctrl = normalizeExternalController(scalars["external-controller"].orEmpty())
                val level = scalars["log-level"]?.takeIf { it.isNotBlank() } ?: "info"
                next = next.copy(
                    extController = ctrl,
                    logLevel = level,
                    dashBoard = scalars["external-ui"].orEmpty(),
                    secret = scalars["secret"].orEmpty(),
                    port = scalars["port"].orEmpty(),
                    mixedPort = scalars["mixed-port"].orEmpty(),
                    tunEnabled = parseYamlTunEnabled(yamlLines)
                )
            } else {
                next = next.copy(tunEnabled = false)
            }
            lastYamlSig = newYamlSig
        }

        snapshot = next
    }

    private fun resolveDefaultCorePath(): String {
        val hasModuleCore = Shell.cmd("[ -x \"$MODULE_CORE_PATH\" ]").exec().isSuccess
        if (hasModuleCore) return MODULE_CORE_PATH
        val hasFallbackCore = Shell.cmd("[ -x \"$FALLBACK_CORE_PATH\" ]").exec().isSuccess
        return if (hasFallbackCore) FALLBACK_CORE_PATH else MODULE_CORE_PATH
    }

    /**
     * 通过 Root 读取配置文件并同步缓存至应用内部私有缓存目录，避免明文暴露到外部存储
     */
    private fun readViaRootOrCache(cacheName: String, remotePath: String, sig: String): List<String>? {
        val cacheFile = runCatching { File(MApplication.internalCacheDir, cacheName) }.getOrNull()
        if (sig == "missing") {
            runCatching { cacheFile?.delete() }
            return null
        }
        val res = Shell.cmd("cat \"$remotePath\" 2>/dev/null").exec()
        if (res.isSuccess) {
            val lines = res.out
            runCatching {
                cacheFile?.writeText(lines.joinToString("\n"), Charsets.UTF_8)
            }
            return lines
        }
        return runCatching {
            cacheFile?.takeIf { it.isFile }?.readLines(Charsets.UTF_8)
        }.getOrNull()
    }

    /**
     * 纯文本按行解析 clash.config 中的 KEY=VALUE 变量，禁止执行其中的 Shell 命令
     */
    private fun parseShellConfigVars(lines: List<String>): Map<String, String> {
        val vars = LinkedHashMap<String, String>()
        val assignRegex = Regex("^\\s*(?:export\\s+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)$")
        for (rawLine in lines) {
            val line = rawLine.removePrefix("\uFEFF").trimEnd('\r')
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val match = assignRegex.matchEntire(line) ?: continue
            val key = match.groupValues[1]
            val rhs = match.groupValues[2].trim()
            val parsed = parseShellScalar(rhs, vars)
            vars[key] = parsed
        }
        return vars
    }

    private fun parseShellScalar(rhs: String, vars: Map<String, String>): String {
        if (rhs.isEmpty()) return ""
        val value = when (rhs[0]) {
            '\'' -> {
                val end = rhs.indexOf('\'', startIndex = 1)
                if (end > 0) rhs.substring(1, end) else rhs.substring(1)
            }
            '"' -> {
                val rawInner = extractDoubleQuoted(rhs)
                expandShellVars(rawInner, vars)
            }
            else -> {
                val noComment = rhs.replace(Regex("(?:^|\\s+)#.*$"), "").trim()
                expandShellVars(noComment, vars)
            }
        }
        return value
    }

    private fun extractDoubleQuoted(rhs: String): String {
        val sb = StringBuilder()
        var i = 1
        while (i < rhs.length) {
            val ch = rhs[i]
            if (ch == '\\' && i + 1 < rhs.length) {
                val next = rhs[i + 1]
                if (next == '"' || next == '\\') {
                    sb.append(next)
                    i += 2
                    continue
                }
            }
            if (ch == '"') break
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun expandShellVars(input: String, vars: Map<String, String>): String {
        val braced = Regex("\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}").replace(input) { m ->
            vars[m.groupValues[1]] ?: m.value
        }
        return Regex("\\$([A-Za-z_][A-Za-z0-9_]*)").replace(braced) { m ->
            vars[m.groupValues[1]] ?: m.value
        }
    }

    /**
     * 仅解析 config.yaml 顶层无缩进标量字段，避免被子块内的同名字段误覆盖
     */
    private fun parseYamlTopLevelScalars(lines: List<String>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        val topKeyRegex = Regex("^([A-Za-z0-9_-]+)\\s*:(.*)$")
        for (rawLine in lines) {
            val line = rawLine.removePrefix("\uFEFF").trimEnd('\r')
            if (line.isBlank() || line.startsWith("#") || line.startsWith("---")) continue
            if (line[0].isWhitespace() || line[0] == '-') continue
            val match = topKeyRegex.matchEntire(line) ?: continue
            val key = match.groupValues[1]
            val rhs = match.groupValues[2].trim()
            result[key] = parseYamlScalarValue(rhs)
        }
        return result
    }

    private fun parseYamlScalarValue(rhs: String): String {
        if (rhs.isEmpty() || rhs.startsWith("#")) return ""
        val parsed = when (rhs[0]) {
            '"' -> extractDoubleQuoted(rhs)
            '\'' -> {
                val sb = StringBuilder()
                var i = 1
                while (i < rhs.length) {
                    if (rhs[i] == '\'') {
                        if (i + 1 < rhs.length && rhs[i + 1] == '\'') {
                            sb.append('\'')
                            i += 2
                            continue
                        }
                        break
                    }
                    sb.append(rhs[i])
                    i++
                }
                sb.toString()
            }
            else -> rhs.replace(Regex("\\s+#.*$"), "").trim()
        }
        return if (parsed == "null" || parsed == "~") "" else parsed
    }

    private fun normalizeExternalController(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return DEFAULT_EXT_CONTROLLER
        val normalized = when {
            trimmed == "[::]" || trimmed == "::" || trimmed == "0.0.0.0" || trimmed == "*" -> DEFAULT_EXT_CONTROLLER
            trimmed.startsWith("[::]:") -> "127.0.0.1:${trimmed.removePrefix("[::]:").ifBlank { "9090" }}"
            trimmed.startsWith(":::") -> "127.0.0.1:${trimmed.removePrefix(":::").ifBlank { "9090" }}"
            trimmed.startsWith("0.0.0.0:") -> "127.0.0.1:${trimmed.removePrefix("0.0.0.0:").ifBlank { "9090" }}"
            trimmed.startsWith("*:") -> "127.0.0.1:${trimmed.removePrefix("*:").ifBlank { "9090" }}"
            trimmed.startsWith(":") -> "127.0.0.1:${trimmed.removePrefix(":").ifBlank { "9090" }}"
            !trimmed.contains(":") -> "$trimmed:9090"
            else -> trimmed
        }
        return normalized
    }

    private data class TunBlockLocation(
        val tunLineIndex: Int,
        val enableLineIndex: Int,
        val childIndent: String
    )

    private fun countLeadingIndent(line: String): Int {
        var i = 0
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) {
            i++
        }
        return i
    }

    private fun normalizeYamlLines(lines: List<String>): MutableList<String> {
        val cleaned = ArrayList<String>(lines.size)
        for (i in lines.indices) {
            val raw = if (i == 0) lines[i].removePrefix("\uFEFF") else lines[i]
            cleaned.add(raw.trimEnd('\r'))
        }
        return cleaned
    }

    /**
     * 定位顶层 tun: 段落及其直接子键 enable: 的行号，严格忽略其他段落或更深缩进的同名字段
     */
    private fun locateTunBlock(lines: List<String>): TunBlockLocation {
        val topTunRegex = Regex("^tun:[ \\t]*(?:\\{\\}[ \\t]*|null[ \\t]*|~[ \\t]*)?(?:#.*)?$")
        val enableKeyRegex = Regex("^[ \\t]+enable[ \\t]*:.*$")
        var tunIdx = -1
        var enableIdx = -1
        var childIndent = ""
        var childIndentLen = -1

        for (i in lines.indices) {
            val line = lines[i]
            if (tunIdx < 0) {
                if (topTunRegex.matches(line)) {
                    tunIdx = i
                }
                continue
            }
            val trimmed = line.trim()
            if (trimmed.isEmpty() || line.trimStart().startsWith("#")) {
                continue
            }
            val indentLen = countLeadingIndent(line)
            if (indentLen == 0) {
                break
            }
            if (childIndentLen < 0) {
                if (line[indentLen] == '-') {
                    break
                }
                childIndentLen = indentLen
                childIndent = line.substring(0, indentLen)
            }
            if (indentLen == childIndentLen && enableKeyRegex.matches(line)) {
                enableIdx = i
                break
            }
        }
        return TunBlockLocation(tunIdx, enableIdx, childIndent)
    }

    /**
     * 读取顶层 tun.enable 布尔值（兼容注释、引号与大小写，缺省为 false）
     */
    internal fun parseYamlTunEnabled(yamlLines: List<String>): Boolean {
        val clean = normalizeYamlLines(yamlLines)
        val loc = locateTunBlock(clean)
        if (loc.enableLineIndex < 0) return false
        val line = clean[loc.enableLineIndex]
        val colonIdx = line.indexOf(':')
        if (colonIdx < 0) return false
        val rhs = line.substring(colonIdx + 1).trim()
        return parseYamlScalarValue(rhs).equals("true", ignoreCase = true)
    }

    /**
     * 将 enable 行的值原地替换为 true/false，完整保留原缩进与行尾注释
     */
    private fun replaceEnableLineValue(line: String, enable: Boolean): String {
        val target = if (enable) "true" else "false"
        val m = Regex("^([ \\t]*enable[ \\t]*:)([ \\t]*)(.*)$").matchEntire(line)
            ?: return "  enable: $target"
        val prefix = m.groupValues[1]
        val afterColonWs = m.groupValues[2].ifEmpty { " " }
        val rhs = m.groupValues[3]

        var inSingle = false
        var inDouble = false
        var commentIdx = -1
        var i = 0
        while (i < rhs.length) {
            val ch = rhs[i]
            if (ch == '\'' && !inDouble) {
                if (inSingle && i + 1 < rhs.length && rhs[i + 1] == '\'') {
                    i += 2
                    continue
                }
                inSingle = !inSingle
            } else if (ch == '"' && !inSingle) {
                inDouble = !inDouble
            } else if (ch == '\\' && inDouble) {
                i += 2
                continue
            } else if (ch == '#' && !inSingle && !inDouble) {
                if (i == 0 || rhs[i - 1] == ' ' || rhs[i - 1] == '\t') {
                    commentIdx = i
                    break
                }
            }
            i++
        }

        val tail = if (commentIdx >= 0) {
            var wsStart = commentIdx
            while (wsStart > 0 && (rhs[wsStart - 1] == ' ' || rhs[wsStart - 1] == '\t')) {
                wsStart--
            }
            if (wsStart == 0) {
                " " + rhs.substring(commentIdx)
            } else {
                rhs.substring(wsStart)
            }
        } else {
            ""
        }
        return "$prefix$afterColonWs$target$tail"
    }

    /**
     * 纯文本原地修改 tun.enable，保持其余字段、注释、UTF-8 无 BOM、LF 与末尾换行不变
     */
    internal fun buildUpdatedTunYaml(yamlLines: List<String>, enable: Boolean): String {
        val clean = normalizeYamlLines(yamlLines)
        while (clean.isNotEmpty() && clean.last().isEmpty()) {
            clean.removeAt(clean.lastIndex)
        }
        val loc = locateTunBlock(clean)
        val target = if (enable) "true" else "false"

        when {
            loc.enableLineIndex >= 0 -> {
                clean[loc.enableLineIndex] = replaceEnableLineValue(clean[loc.enableLineIndex], enable)
            }
            loc.tunLineIndex >= 0 -> {
                val tunLine = clean[loc.tunLineIndex]
                val commentMatch = Regex("^tun:[ \\t]*(?:\\{\\}|null|~)?[ \\t]*(#.*)?$").matchEntire(tunLine)
                val comment = commentMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }
                clean[loc.tunLineIndex] = if (comment != null) "tun: $comment" else "tun:"
                val indent = loc.childIndent.ifEmpty { "  " }
                clean.add(loc.tunLineIndex + 1, "${indent}enable: $target")
            }
            enable -> {
                clean.add("tun:")
                clean.add("  enable: true")
            }
        }

        return if (clean.isEmpty()) "\n" else clean.joinToString("\n") + "\n"
    }

    /**
     * 原子切换 /data/clash/config.yaml 中 tun.enable 并立即刷新缓存
     */
    suspend fun setTunEnabled(enable: Boolean): Boolean = withContext(Dispatchers.IO) {
        configWriteMutex.withLock {
            val readRes = Shell.cmd(
                "if [ -f \"$configPath\" ]; then cat \"$configPath\"; else echo \"__MISSING_YAML__\"; fi"
            ).exec()
            if (!readRes.isSuccess) return@withLock false

            val rawLines = if (readRes.out.size == 1 && readRes.out[0] == "__MISSING_YAML__") {
                emptyList()
            } else {
                readRes.out
            }

            if (rawLines.isNotEmpty() && !enable && locateTunBlock(normalizeYamlLines(rawLines)).tunLineIndex < 0) {
                invalidateCache()
                return@withLock true
            }

            val updatedText = buildUpdatedTunYaml(rawLines, enable)
            val b64 = Base64.encodeToString(updatedText.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val tmpPath = "${configPath}.tmp"
            val writeCmd = """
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
                    if mv -f "$tmpPath" "$configPath" 2>/dev/null && [ -s "$configPath" ]; then
                        echo OK_CFG_UPDATED
                    else
                        rm -f "$tmpPath" 2>/dev/null
                    fi
                else
                    rm -f "$tmpPath" 2>/dev/null
                fi
            """.trimIndent()

            val writeRes = Shell.cmd(writeCmd).exec()
            val ok = writeRes.isSuccess && writeRes.out.any { it.trim() == "OK_CFG_UPDATED" }
            if (ok) {
                runCatching {
                    File(MApplication.internalCacheDir, "config.yaml").writeText(updatedText, Charsets.UTF_8)
                }
                invalidateCache()
            }
            ok
        }
    }
}