package com.pi.app.data.model

import com.google.gson.JsonObject

/**
 * pi 的条目标签（`pi.setLabel()`，TUI 的 `/tree` 里 Shift+L），对齐 pi-web 0.25.0 的
 * `lib/entry-labels.ts`（`EntryLabels` / `labelsByMessage()`）。
 *
 * pi-web 0.25.0 起 `GET /api/sessions/{id}` 在根级带回 `labels: { entryId: label }`
 * （最新一条 label 条目生效，空标签即清除，由 pi 的 `SessionManager` 读文件时定稿），
 * 页面把标签显示在所标记消息的上方。
 */
object EntryLabels {

    /** 解析根级 `labels` 对象；非字符串/空白条目一律跳过（旧网关没有这个字段 → 空 map）。 */
    fun parse(json: JsonObject?): Map<String, String> {
        if (json == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (entryId in json.keySet()) {
            if (entryId.isNullOrBlank()) continue
            val elem = json.get(entryId)
            if (elem == null || elem.isJsonNull || !elem.isJsonPrimitive) continue
            val label = runCatching { elem.asString }.getOrNull()?.trim().orEmpty()
            if (label.isNotEmpty()) out[entryId] = label
        }
        return out
    }

    /**
     * 每条消息（下标）该挂的标签。
     *
     * 规则对齐 `labelsByMessage()`：
     * - 工具卡/工具结果（同一条 assistant entry 被拆成「正文 + 工具卡」多条）的标签只挂在
     *   该 entry 的第一条上，正文气泡不会和工具卡各顶一遍；
     * - 独立的 toolResult 条目的标签归给发起它的那张工具卡（按 `toolCallId` 回找）。
     */
    fun byMessage(items: List<ChatItem>, labels: Map<String, String>): Map<Int, List<String>> {
        if (labels.isEmpty() || items.isEmpty()) return emptyMap()
        val out = LinkedHashMap<Int, MutableList<String>>()
        // 同一个 entryId 可能拆成多条（正文气泡 + 每张工具卡），同一条 label 只算一次。
        val handledEntryIds = HashSet<String>()
        items.forEachIndexed { index, item ->
            val entryId = item.entryId?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
            val label = labels[entryId] ?: return@forEachIndexed
            if (!handledEntryIds.add(entryId)) return@forEachIndexed
            val target = targetIndex(items, index)
            out.getOrPut(target) { mutableListOf() }.add(label)
        }
        return out
    }

    private fun targetIndex(items: List<ChatItem>, index: Int): Int {
        val item = items[index]
        // 工具卡/工具结果的标签归给发起它的那张工具卡所属 entry 的第一条。
        if (item.role == MessageRole.TOOL) {
            val toolCallId = item.toolCall?.toolCallId?.takeIf { it.isNotBlank() }
            if (toolCallId != null) {
                val ownerCard = items.indexOfFirst { it.toolCall?.toolCallId == toolCallId }
                if (ownerCard >= 0) {
                    val ownerEntry = items[ownerCard].entryId?.takeIf { it.isNotBlank() }
                    if (ownerEntry != null) {
                        val first = items.indexOfFirst { it.entryId == ownerEntry }
                        if (first >= 0) return first
                    }
                    return ownerCard
                }
            }
        }
        // 同一 entry 拆出的多条消息，标签只挂第一条。
        val entryId = item.entryId?.takeIf { it.isNotBlank() } ?: return index
        val first = items.indexOfFirst { it.entryId == entryId }
        return if (first >= 0) first else index
    }
}
