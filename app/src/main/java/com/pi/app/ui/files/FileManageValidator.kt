package com.pi.app.ui.files

/**
 * 文件树写操作（新建文件夹 / 重命名 / 移动 / 删除）的客户端前置校验（纯 JVM，可单测）。
 *
 * 与上游 @agegr/pi-web 0.20.0 `lib/file-manage.ts` 与 `lib/file-upload.ts` 的规则保持一致：
 * - 拒绝空名称、`.`、`..`、路径分隔符与 NUL；
 * - 拒绝 `.git` 及其大小写/尾点变体（`.GIT`、`.git.`）；
 * - 禁止将文件夹移动到自身或其子目录中。
 * 最终权限边界（允许根、worktree 根、同名冲突、跨磁盘）仍由服务端兜底判定。
 */
object FileManageValidator {

    /**
     * 对齐上游 `isGitName()`：Windows/macOS 大小写不敏感且 Windows 会裁剪尾随点与空格。
     */
    fun isGitName(name: String): Boolean =
        name.trimEnd('.', ' ').equals(".git", ignoreCase = true)

    /**
     * 校验单个文件或文件夹名称是否合法。
     * @return 合法返回 null，不合法返回中文提示。
     */
    fun validateEntryName(raw: String): String? {
        val name = raw.trim()
        if (name.isEmpty()) return "名称不能为空"
        if (name == "." || name == "..") return "名称不能为 . 或 .."
        if (name.contains('/') || name.contains('\\') || name.contains('\u0000')) {
            return "名称不能包含路径分隔符或非法字符"
        }
        if (isGitName(name)) return "不能使用 .git 作为名称"
        return null
    }

    /**
     * 校验移动/重命名参数：
     * - 目标目录与新名称均需合法；
     * - 文件夹不得移动到自身或其子目录下。
     */
    fun validateMove(
        sourcePath: String,
        sourceIsDir: Boolean,
        destinationDir: String,
        newName: String
    ): String? {
        validateEntryName(newName)?.let { return it }
        val cleanDest = destinationDir.trim().replace('\\', '/').trimEnd('/')
        if (cleanDest.isEmpty()) return "目标文件夹不能为空"
        val cleanSrc = sourcePath.trim().replace('\\', '/').trimEnd('/')
        if (sourceIsDir && cleanSrc.isNotEmpty()) {
            val caseInsensitive = isWindowsStylePath(cleanSrc) || isWindowsStylePath(cleanDest)
            val same = cleanDest.equals(cleanSrc, ignoreCase = caseInsensitive)
            val insideSelf = if (caseInsensitive) {
                cleanDest.lowercase().startsWith("${cleanSrc.lowercase()}/")
            } else {
                cleanDest.startsWith("$cleanSrc/")
            }
            if (same || insideSelf) {
                return "不能将文件夹移动到自身或其子目录中"
            }
        }
        return null
    }

    private fun isWindowsStylePath(path: String): Boolean =
        (path.length >= 2 && path[0].isLetter() && path[1] == ':') || path.startsWith("//")
}
