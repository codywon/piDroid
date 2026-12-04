package com.pi.app.updater

import java.util.Locale

data class ReleaseAssetEntry(
    val name: String,
    val downloadUrl: String,
    val size: Long = 0L,
    val digest: String? = null
)

data class SelectedReleaseAssets(
    val downloadUrl: String,
    val fileSize: Long,
    val checksumsUrl: String?,
    val expectedSha256: String?
)

/**
 * Release 版本比较、资产筛选与 checksums.txt 解析（纯 JVM，无 android.* 依赖）。
 */
object AppUpdateParsing {

    private val CHECKSUM_WHITESPACE = Regex("\\s+")

    /**
     * 语义化版本号比对：判断 [remote] 是否大于 [current]。
     * 正确处理 `v2.1.0-beta.5` 这类预发布后缀（同主版本下正式版 > 预发布版）。
     */
    fun isNewerVersion(current: String, remote: String): Boolean {
        val curClean = current.trim().removePrefix("v").removePrefix("V")
        val remClean = remote.trim().removePrefix("v").removePrefix("V")

        val curCore = curClean.substringBefore('-').substringBefore('+')
        val remCore = remClean.substringBefore('-').substringBefore('+')

        val curParts = curCore.split('.').mapNotNull { it.toIntOrNull() }
        val remParts = remCore.split('.').mapNotNull { it.toIntOrNull() }

        val maxLen = maxOf(curParts.size, remParts.size)
        for (i in 0 until maxLen) {
            val curVal = curParts.getOrElse(i) { 0 }
            val remVal = remParts.getOrElse(i) { 0 }
            if (remVal > curVal) return true
            if (remVal < curVal) return false
        }

        val curPre = curClean.substringBefore('+').substringAfter('-', "")
        val remPre = remClean.substringBefore('+').substringAfter('-', "")
        if (curPre.isNotEmpty() && remPre.isEmpty()) return true
        if (curPre.isEmpty() && remPre.isNotEmpty()) return false
        return comparePreRelease(curPre, remPre) < 0
    }

    private fun comparePreRelease(curPre: String, remPre: String): Int {
        if (curPre == remPre) return 0
        val curIds = curPre.split('.')
        val remIds = remPre.split('.')
        val common = minOf(curIds.size, remIds.size)
        for (i in 0 until common) {
            val a = curIds[i]
            val b = remIds[i]
            if (a == b) continue
            val aNum = a.toIntOrNull()
            val bNum = b.toIntOrNull()
            return when {
                aNum != null && bNum != null -> aNum.compareTo(bNum)
                aNum != null -> -1
                bNum != null -> 1
                else -> a.compareTo(b)
            }
        }
        return curIds.size.compareTo(remIds.size)
    }

    /**
     * 从 GitHub Release assets 中挑出 APK 与 checksums.txt。
     * 即使 `*release*.apk` 排在 `checksums.txt` 前面，也会继续扫完整个列表以防漏掉校验清单。
     */
    fun selectReleaseAssets(assets: List<ReleaseAssetEntry>): SelectedReleaseAssets? {
        var targetDownloadUrl = ""
        var targetFileSize = 0L
        var checksumsUrl: String? = null
        var expectedSha256: String? = null
        var foundReleaseApk = false

        for (asset in assets) {
            val assetName = asset.name
            if (assetName.equals("checksums.txt", ignoreCase = true)) {
                checksumsUrl = asset.downloadUrl.takeIf { it.isNotBlank() }
                continue
            }
            if (!assetName.endsWith(".apk", ignoreCase = true)) continue
            if (foundReleaseApk) continue

            val isReleaseApk = assetName.contains("release", ignoreCase = true)
            if (isReleaseApk || targetDownloadUrl.isEmpty()) {
                targetDownloadUrl = asset.downloadUrl
                targetFileSize = asset.size
                expectedSha256 = asset.digest
                    ?.takeIf { it.startsWith("sha256:", ignoreCase = true) }
                    ?.substringAfter(':')
                    ?.trim()
                    ?.lowercase(Locale.US)
                    ?.takeIf { it.length == 64 && it.all { c -> c in "0123456789abcdef" } }
                if (isReleaseApk) {
                    foundReleaseApk = true
                }
            }
        }

        if (targetDownloadUrl.isBlank()) return null
        return SelectedReleaseAssets(
            downloadUrl = targetDownloadUrl,
            fileSize = targetFileSize,
            checksumsUrl = checksumsUrl,
            expectedSha256 = expectedSha256
        )
    }

    /** 解析 `sha256sum` 输出（`<64hex>  <filename>`），只认文件名完全匹配的条目。 */
    fun parseChecksums(text: String?, targetFileName: String): String? {
        if (text.isNullOrBlank() || targetFileName.isBlank()) return null
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val parts = trimmed.split(CHECKSUM_WHITESPACE, limit = 2)
            if (parts.size < 2) continue
            val hash = parts[0].lowercase(Locale.US)
            if (hash.length != 64 || !hash.all { it in "0123456789abcdef" }) continue
            val fileName = parts[1].trim().removePrefix("*").substringAfterLast('/')
            if (fileName == targetFileName) return hash
        }
        return null
    }

    fun cleanChangelogMarkdown(raw: String): String {
        if (raw.isBlank()) return "- 优化智能体连接稳定性与界面交互体验"
        val lines = raw.lines()
        val filtered = mutableListOf<String>()
        var skipSection = false
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("#") && (trimmed.contains("下载") || trimmed.contains("安装") || trimmed.contains("首发版本"))) {
                skipSection = true
                continue
            }
            if (skipSection) {
                if (trimmed.startsWith("#")) {
                    skipSection = false
                } else {
                    continue
                }
            }
            if (trimmed.contains("直接下载下方附件") ||
                trimmed.startsWith("Full Changelog", ignoreCase = true) ||
                trimmed.startsWith("**Full Changelog**", ignoreCase = true) ||
                trimmed.contains("compare/v")
            ) {
                continue
            }
            filtered.add(line)
        }
        val result = filtered.joinToString("\n").trim()
        return result.ifBlank { raw.trim() }
    }
}
