package com.pi.app.network

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * `pidroid://connect?url=…` 目标网关地址校验（纯 JVM，可单测）。
 *
 * 防止恶意网页构造 `https://my-pc.local@evil.com` 借 userinfo 仿冒域名，
 * 同时向确认弹窗提供剥离路径/查询串后的 `scheme://host:port` 权威标识。
 */
data class ValidatedConnectUrl(
    val normalizedUrl: String,
    val displayAuthority: String
)

object ConnectLinkValidator {
    fun validate(rawUrl: String?): ValidatedConnectUrl? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lower = trimmed.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null

        // 兜底拒绝 authority 段里出现任何 `@` 或 `\`（userinfo 仿冒或反斜杠混淆变体）
        val afterScheme = trimmed.substringAfter("://")
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val rawAuthority = if (authorityEnd >= 0) afterScheme.substring(0, authorityEnd) else afterScheme
        if (rawAuthority.contains('@') || rawAuthority.contains('\\')) return null

        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (parsed.host.isBlank()) return null

        val hostDisplay = if (parsed.host.contains(':') && !parsed.host.startsWith('[')) {
            "[${parsed.host}]"
        } else {
            parsed.host
        }
        val defaultPort = if (parsed.scheme == "https") 443 else 80
        val portSuffix = if (parsed.port != defaultPort) ":${parsed.port}" else ""
        val displayAuthority = "${parsed.scheme}://$hostDisplay$portSuffix"

        return ValidatedConnectUrl(
            normalizedUrl = trimmed.trimEnd('/'),
            displayAuthority = displayAuthority
        )
    }
}
