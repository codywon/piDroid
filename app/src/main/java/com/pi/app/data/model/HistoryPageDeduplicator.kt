package com.pi.app.data.model

/**
 * 向上翻页加载早期历史时的去重与 ID 消歧（纯 JVM，可单测）。
 *
 * 为什么必须单独抽出来：
 * 1. 同轮并行调用多个工具时，各 TOOL 卡片的 `content == ""` 且 `timestamp` 相同；
 *    旧指纹仅用 `role|timestamp|content.hashCode()`，会把第 2..N 条并行工具卡静默吞掉。
 * 2. 跨列表去重必须同时保证 `olderMessages + messages` 的 key 在 `LazyColumn` 内全局唯一。
 */
object HistoryPageDeduplicator {

    internal fun fingerprint(item: ChatItem): String {
        val entry = item.entryId?.takeIf { it.isNotBlank() }.orEmpty()
        val toolId = item.toolCall?.toolCallId?.takeIf { it.isNotBlank() }.orEmpty()
        val extra = if (item.role == MessageRole.TOOL && entry.isEmpty() && toolId.isEmpty()) {
            "|${item.toolCall?.toolName.orEmpty()}|${item.toolCall?.preview.orEmpty().hashCode()}|${item.id}"
        } else {
            ""
        }
        return "${item.role}|${item.timestamp}|$entry|$toolId|${item.content.hashCode()}$extra"
    }

    fun mergeOlderPage(
        pageMessages: List<ChatItem>,
        existingOlder: List<ChatItem>,
        existingCurrent: List<ChatItem>
    ): List<ChatItem> {
        if (pageMessages.isEmpty()) return existingOlder
        val seen = HashSet<String>((existingOlder.size + existingCurrent.size + pageMessages.size) * 2)
        for (item in existingOlder) seen.add(fingerprint(item))
        for (item in existingCurrent) seen.add(fingerprint(item))

        val fresh = pageMessages.filter { seen.add(fingerprint(it)) }
        if (fresh.isEmpty()) return existingOlder

        val merged = SessionSnapshotMerge.ensureUniqueIds(fresh + existingOlder)
        if (existingCurrent.isEmpty()) return merged

        val currentIds = existingCurrent.mapTo(HashSet(existingCurrent.size * 2)) { it.id }
        val used = HashSet<String>((merged.size + currentIds.size) * 2)
        used.addAll(currentIds)

        var changed = false
        val out = ArrayList<ChatItem>(merged.size)
        for (item in merged) {
            if (used.add(item.id)) {
                out.add(item)
            } else {
                changed = true
                var suffix = 2
                var candidate = "older${suffix}_${item.id}"
                while (!used.add(candidate)) {
                    suffix++
                    candidate = "older${suffix}_${item.id}"
                }
                out.add(item.copy(id = candidate))
            }
        }
        return if (changed) out else merged
    }
}
