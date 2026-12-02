package com.dashboard.kotlin.clashhelper

import java.net.URLEncoder

data class ControllerEndpoint(
    val originHost: String,
    val queryHost: String,
    val port: String
)

data class WebUiUrlPlan(
    val targetUrl: String,
    val setupFingerprint: String?
)

/**
 * 统一构造主流 Clash/Mihomo Web 面板免密自动配置链接与配置指纹，
 * 避免未登录触发 401 拒绝的同时防止已保存配置时每次重复进入设置页。
 */
object WebUiUrlHelper {

    fun parseController(extController: String): ControllerEndpoint {
        val raw = extController.trim()
        if (raw.isEmpty()) {
            return ControllerEndpoint("127.0.0.1", "127.0.0.1", "9090")
        }

        if (raw.startsWith("[")) {
            val closeIdx = raw.indexOf(']')
            if (closeIdx > 0) {
                val inner = raw.substring(1, closeIdx).trim()
                val rest = raw.substring(closeIdx + 1).trim()
                val portPart = if (rest.startsWith(":")) {
                    rest.removePrefix(":").takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: "9090"
                } else {
                    "9090"
                }
                if (inner.isEmpty() || inner == "::") {
                    return ControllerEndpoint("127.0.0.1", "127.0.0.1", portPart)
                }
                return ControllerEndpoint("[$inner]", inner, portPart)
            }
        }

        val firstColon = raw.indexOf(':')
        val lastColon = raw.lastIndexOf(':')
        if (firstColon >= 0 && firstColon != lastColon) {
            if (raw == "::") {
                return ControllerEndpoint("127.0.0.1", "127.0.0.1", "9090")
            }
            return ControllerEndpoint("[$raw]", raw, "9090")
        }

        if (lastColon >= 0) {
            val hostRaw = raw.substring(0, lastColon).trim()
            val portRaw = raw.substring(lastColon + 1).trim()
            val port = portRaw.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: "9090"
            val queryHost = normalizeWildcardHost(hostRaw)
            return ControllerEndpoint(queryHost, queryHost, port)
        }

        val queryHost = normalizeWildcardHost(raw)
        return ControllerEndpoint(queryHost, queryHost, "9090")
    }

    private fun normalizeWildcardHost(rawHost: String): String {
        return when (rawHost) {
            "", "0.0.0.0", "*", "::" -> "127.0.0.1"
            else -> rawHost
        }
    }

    fun encodeRfc3986(value: String): String {
        return URLEncoder.encode(value, "UTF-8")
            .replace("+", "%20")
            .replace("%7E", "~")
    }

    fun buildFingerprint(panelName: String, endpoint: ControllerEndpoint, secret: String): String {
        return "$panelName|${endpoint.queryHost}|${endpoint.port}|$secret"
    }

    fun buildUrlPlan(
        panelName: String,
        customOtherUrl: String,
        extController: String,
        secret: String,
        theme: String,
        lastSetupFingerprint: String?,
        cacheDirty: Boolean
    ): WebUiUrlPlan {
        if (panelName == "Other") {
            return WebUiUrlPlan(
                targetUrl = appendThemeIfNeeded(customOtherUrl.trim(), theme),
                setupFingerprint = null
            )
        }

        val endpoint = parseController(extController)
        val baseUi = "http://${endpoint.originHost}:${endpoint.port}/ui/"
        val fp = buildFingerprint(panelName, endpoint, secret)
        val needAutoSetup = cacheDirty || (fp != lastSetupFingerprint)

        val qHost = encodeRfc3986(endpoint.queryHost)
        val qPort = encodeRfc3986(endpoint.port)
        val secretParam = if (secret.isNotEmpty()) "&secret=${encodeRfc3986(secret)}" else ""

        if (!needAutoSetup) {
            val reuseUrl = when (panelName) {
                "Meta-Yacd" -> "${baseUi}?hostname=$qHost&port=$qPort$secretParam&theme=$theme"
                else -> baseUi
            }
            return WebUiUrlPlan(targetUrl = reuseUrl, setupFingerprint = null)
        }

        return when (panelName) {
            "Zashboard" -> WebUiUrlPlan(
                targetUrl = "${baseUi}#/setup?protocol=http&hostname=$qHost&port=$qPort$secretParam",
                setupFingerprint = fp
            )
            "MetaCubeXD" -> WebUiUrlPlan(
                targetUrl = "${baseUi}#/setup?http=true&hostname=$qHost&port=$qPort$secretParam",
                setupFingerprint = fp
            )
            "Meta-Yacd" -> WebUiUrlPlan(
                targetUrl = "${baseUi}?hostname=$qHost&port=$qPort$secretParam&theme=$theme",
                setupFingerprint = fp
            )
            else -> WebUiUrlPlan(
                targetUrl = appendThemeIfNeeded(baseUi, theme),
                setupFingerprint = null
            )
        }
    }

    private fun appendThemeIfNeeded(rawUrl: String, theme: String): String {
        if (rawUrl.isBlank()) return rawUrl
        if (rawUrl.contains("theme=", ignoreCase = true) || rawUrl.contains("#")) {
            return rawUrl
        }
        return if (rawUrl.contains("?")) "$rawUrl&theme=$theme" else "$rawUrl?theme=$theme"
    }
}
