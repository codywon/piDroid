package com.pi.app.ui.chat

import com.pi.app.data.model.SlashCommand

/**
 * 扩展斜杠命令的参数补全目标区间（纯 JVM，对齐 pi-web 0.20.0 `components/ChatInput.tsx`）。
 *
 * 例：输入 `"/deploy prod"`（光标在末尾）→
 * `commandName = "deploy"`, `prefix = "prod"`, `start = 8`, `end = 12`。
 */
data class ArgumentCompletionTarget(
    val commandName: String,
    val prefix: String,
    val start: Int,
    val end: Int
)

/**
 * 扩展斜杠命令参数补全的纯逻辑工具（纯 JVM，可单测）。
 *
 * 与上游 pi-web `#1829` 规则一致：
 * - 单行输入，前导空白后以 `/` 开头，且命令名后已有至少一个空格；
 * - 仅针对 `source == "extension"` 的已注册扩展命令请求 `get_argument_completions`；
 * - 替换 `[start, end)` 为建议项 `value`，保留光标后文本。
 */
object SlashArgumentCompletionHelper {

    fun detectTarget(text: String, caret: Int = text.length): ArgumentCompletionTarget? {
        val safeCaret = caret.coerceIn(0, text.length)
        val beforeCaret = text.substring(0, safeCaret)
        if (beforeCaret.contains('\n') || beforeCaret.contains('\r')) return null
        val trimmedStart = beforeCaret.trimStart()
        val leadingTrim = beforeCaret.length - trimmedStart.length
        if (!trimmedStart.startsWith("/")) return null
        val separator = trimmedStart.indexOf(' ')
        if (separator <= 1) return null
        val commandName = trimmedStart.substring(1, separator)
        if (commandName.isEmpty()) return null
        val prefix = trimmedStart.substring(separator + 1)
        return ArgumentCompletionTarget(
            commandName = commandName,
            prefix = prefix,
            start = leadingTrim + separator + 1,
            end = safeCaret
        )
    }

    fun isExtensionCommand(commandName: String, commands: List<SlashCommand>): Boolean =
        commands.any { it.source == "extension" && it.name == commandName }

    fun applyCompletion(
        text: String,
        target: ArgumentCompletionTarget,
        completionValue: String
    ): Pair<String, Int> {
        val safeStart = target.start.coerceIn(0, text.length)
        val safeEnd = target.end.coerceIn(safeStart, text.length)
        val nextText = text.substring(0, safeStart) + completionValue + text.substring(safeEnd)
        val nextCaret = safeStart + completionValue.length
        return nextText to nextCaret
    }
}
