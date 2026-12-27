package com.pi.app.data.model

/**
 * 引用到输入框的路径文本，对齐 pi-web 0.25.0 `lib/file-fuzzy.ts` 的 `pathText()` /
 * `buildAtMentionText()`。
 *
 * pi 1.11.0 起 `@` 只用来打开补全菜单、**不再留在正文里**：文件工具直接拿路径当参数，
 * 模型若把 `@src/app.ts` 原样抄进 `read`，它会去找一个叫 `@src` 的目录。
 * 另外两个细节跟上游一致：带空白（或强制）加引号；以 `!` 开头的路径前面补 `./`，
 * 否则它会被当成一条 `!` 命令发送；只含一个根段的绝对路径（`/export`）也加引号，
 * 免得被当成斜杠命令。
 */
object MentionText {

    private val WHITESPACE = Regex("\\s")
    private val SINGLE_ROOT_SEGMENT = Regex("^/[^/]+$")

    /** 一条路径文本（不含尾随空格）：`pathText()` 的 Kotlin 版。 */
    fun pathText(path: String, forceQuotes: Boolean = false): String {
        val text = if (path.startsWith("!")) "./$path" else path
        return if (forceQuotes || WHITESPACE.containsMatchIn(text) || SINGLE_ROOT_SEGMENT.matches(text)) {
            "\"$text\""
        } else {
            text
        }
    }

    /** 一次性引用（文件树 / 文件查看器的「@ 引用到对话」）：目录带尾斜杠，末尾一个空格。 */
    fun mention(entryPath: String, isDir: Boolean = false): String {
        val trimmed = if (isDir) entryPath.trimEnd('/') + "/" else entryPath
        return pathText(trimmed) + " "
    }
}
