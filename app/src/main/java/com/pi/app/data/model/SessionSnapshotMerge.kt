package com.pi.app.data.model

/**
 * 会话快照与本地消息列表的对账规则（纯 JVM，可单测）。
 *
 * 抽出来的唯一目的：把「服务端权威快照 vs 本地内存列表」的合并语义从 Compose/Activity
 * 里剥离成可验证的纯函数，避免树分支回退（navigate_tree / Edit from here）这类
 * 一旦算错就会把「已作废的执行过程输出」重新拼回界面的逻辑只能靠肉眼 review。
 *
 * 与 pi-web 的对应关系：
 * - `isSameChatContent` ≈ pi-web `isSameChatItem`（忽略 id / 时间戳的实质内容比较）
 * - `mergeItem` ≈ pi-web `reconcileMessages` 的单条合并（保留本地稳定 key，补齐 entryId）
 */
object SessionSnapshotMerge {

    /**
     * 最后一道 key 不变式：列表里不允许出现两条相同 id。
     *
     * 为什么必须有这一层：
     * - `LazyColumn(key = { it.id })` 对重复 key 抛的是**主线程致命异常**（整个进程被杀 = 闪退），
     *   不是 React 那种 console warning；
     * - id 有多个生成入口（快照解析、翻页页、磁盘缓存回放、乐观消息），再加一次对账混合，
     *   靠「每一处都正确」不如在写回列表前兜一次；
     * - 这里**不裁剪内容**：重复只改 id（确定性的 `dup<n>_` 前缀），宁可多显示一条，
     *   也不静默吞掉用户看得见的东西。
     *
     * 幂等：已经唯一时原样返回（同一个 List 实例），不制造无意义的重组。
     */
    fun ensureUniqueIds(items: List<ChatItem>): List<ChatItem> {
        if (items.size < 2) return items
        val seen = HashMap<String, Int>(items.size * 2)
        var changed = false
        val out = ArrayList<ChatItem>(items.size)
        for (item in items) {
            val count = seen[item.id] ?: 0
            seen[item.id] = count + 1
            if (count == 0) {
                out.add(item)
                continue
            }
            changed = true
            var suffix = count + 1
            var candidate = "dup${suffix}_${item.id}"
            while (seen.containsKey(candidate)) {
                suffix++
                candidate = "dup${suffix}_${item.id}"
            }
            seen[candidate] = 1
            out.add(item.copy(id = candidate))
        }
        return if (changed) out else items
    }

    private fun isSameBase64(a: String?, b: String?): Boolean {
        if (a == b) return true
        if (a.isNullOrBlank() && b.isNullOrBlank()) return true
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        val rawA = a.substringAfter("base64,", a)
        val rawB = b.substringAfter("base64,", b)
        var i = 0
        var j = 0
        val lenA = rawA.length
        val lenB = rawB.length
        while (i < lenA || j < lenB) {
            while (i < lenA && (rawA[i] == '\r' || rawA[i] == '\n' || rawA[i] == ' ' || rawA[i] == '\t')) i++
            while (j < lenB && (rawB[j] == '\r' || rawB[j] == '\n' || rawB[j] == ' ' || rawB[j] == '\t')) j++
            val hasA = i < lenA
            val hasB = j < lenB
            if (hasA != hasB) return false
            if (hasA && rawA[i] != rawB[j]) return false
            if (hasA) i++
            if (hasB) j++
        }
        return true
    }

    private fun isSameMediaAttachment(a: MediaAttachment, b: MediaAttachment): Boolean {
        if (a.kind != b.kind) return false
        if (!a.mimeType.equals(b.mimeType, ignoreCase = true)) return false
        if (a.filePath?.replace('\\', '/') != b.filePath?.replace('\\', '/')) return false
        if (a.url != b.url) return false
        if (a.rawContent != b.rawContent) return false
        if (!isSameBase64(a.dataBase64, b.dataBase64)) return false
        return true
    }

    fun isSameMediaList(a: List<MediaAttachment>, b: List<MediaAttachment>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (!isSameMediaAttachment(a[i], b[i])) return false
        }
        return true
    }

    /** 两条消息的实质内容是否一致（忽略 id 与 timestamp，用于消除轮询闪屏）。 */
    fun isSameChatContent(a: ChatItem, b: ChatItem): Boolean {
        return a.role == b.role &&
            a.content == b.content &&
            a.thinking == b.thinking &&
            a.thinkingDurationSec == b.thinkingDurationSec &&
            a.modelName == b.modelName &&
            a.isStreaming == b.isStreaming &&
            a.toolCall == b.toolCall &&
            a.usageSummary == b.usageSummary &&
            isSameMediaList(a.mediaList, b.mediaList)
    }

    /**
     * 合并单条消息：
     * 1) 内容不一致 → 以服务端为准，但角色相同时保留本地 id / timestamp（LazyColumn key 稳定）；
     * 2) 内容一致但本地缺 entryId → 静默补齐（本地乐观气泡落盘后「从此处编辑」才能用）；
     * 3) 其余情况原样返回本地对象，避免无意义重建。
     */
    fun mergeItem(localItem: ChatItem, diskItem: ChatItem): ChatItem {
        return if (!isSameChatContent(localItem, diskItem)) {
            val keepId = if (localItem.role == diskItem.role) localItem.id else diskItem.id
            val keepTs = if (localItem.role == diskItem.role) localItem.timestamp else diskItem.timestamp
            // streamMessageId 由 SSE 与历史共用的 message.timestamp 提取；旧快照缺少身份时也要保留，
            // 否则流式过程中一次对账就会把身份抹掉，下一次重连补发又会新开一条重复气泡。
            val keepStreamId = if (localItem.role == diskItem.role && diskItem.streamMessageId == null) {
                localItem.streamMessageId
            } else {
                diskItem.streamMessageId
            }
            // 媒体附件合并策略：
            // - 若服务端快照包含媒体附件，以服务端为准，但对匹配的附件保留本地 id 与文件名，杜绝闪烁重解
            // - 若服务端快照暂无媒体附件（例如刚写入但字段尚未序列化完），但本地角色匹配且有媒体，保留本地媒体
            val resolvedMedia = when {
                diskItem.mediaList.isNotEmpty() -> {
                    if (localItem.role == diskItem.role && localItem.mediaList.size == diskItem.mediaList.size) {
                        diskItem.mediaList.mapIndexed { idx, diskMedia ->
                            val localMedia = localItem.mediaList.getOrNull(idx)
                            if (localMedia != null && isSameMediaAttachment(localMedia, diskMedia)) {
                                diskMedia.copy(
                                    id = localMedia.id,
                                    title = if (diskMedia.title.isBlank() || diskMedia.title == "图片附件") {
                                        localMedia.title.ifBlank { diskMedia.title }
                                    } else {
                                        diskMedia.title
                                    }
                                )
                            } else {
                                diskMedia
                            }
                        }
                    } else {
                        diskItem.mediaList
                    }
                }
                localItem.role == diskItem.role && localItem.mediaList.isNotEmpty() -> localItem.mediaList
                else -> emptyList()
            }
            val keepDuration = diskItem.thinkingDurationSec ?: localItem.thinkingDurationSec
            val keepModelName = diskItem.modelName ?: localItem.modelName
            diskItem.copy(
                id = keepId,
                timestamp = keepTs,
                streamMessageId = keepStreamId,
                mediaList = resolvedMedia,
                thinkingDurationSec = keepDuration,
                modelName = keepModelName
            )
        } else {
            var merged = localItem
            if (merged.entryId.isNullOrBlank() && !diskItem.entryId.isNullOrBlank()) {
                merged = merged.copy(entryId = diskItem.entryId)
            }
            if (merged.labels != diskItem.labels) {
                // 条目标签只存在服务端快照里（pi-web 0.25.0 的 `labels`），正文没变的本地项也得把快照上的
                // 标签带上；快照没带标签（旧网关/摘要树）时保留本地已有的，不清空。
                merged = merged.copy(labels = diskItem.labels.ifEmpty { merged.labels })
            }
            merged
        }
    }

    /**
     * 将本地消息列表 [local] 与服务端权威快照 [synced] 进行对账合并（纯 JVM，可单测）。
     *
     * 核心契约与不变式：
     * 1) 以服务端提交历史为权威基准，匹配到的本地项保留本地稳定的 UI 标识与时间戳（避免 Compose 重组闪烁）；
     * 2) 本地正在在途的乐观用户消息（尚未包含在服务端快照中）、正在流式接收的助手消息、或正在执行的工具卡片，
     *    **绝不可被截断抹除**，无论此时网络轮询判定运行态与否；
     * 3) 仅在会话真正空闲且已无未提交内容时，才剔除已被远端抛弃的过时分支历史；
     * 4) 未落盘候选的内容匹配从**最新一条往前**找，避免陈旧的同文本气泡抢走服务端刚落盘的提问；
     *    这些气泡的最终去留由 [PendingPromptSettlement] 判定（超时未确认即撤回）。
     */
    fun reconcileList(
        local: List<ChatItem>,
        synced: List<ChatItem>,
        effectiveRunning: Boolean
    ): List<ChatItem> {
        if (local.isEmpty()) return synced
        if (synced.isEmpty()) {
            // 如果服务端快照暂时为空（例如网络瞬断或首屏尚未就绪），但本地有乐观消息，必须保留
            return if (effectiveRunning || local.any { it.role == MessageRole.USER && it.entryId.isNullOrBlank() }) {
                local
            } else {
                emptyList()
            }
        }

        // 1. 服务端权威历史对账
        //
        // 「未落盘候选」的内容匹配一律**从列表尾部往前找**（最新的优先）。
        // 从头部找会把服务端刚落盘的那条提问，配给更早遗留的同文本气泡（例如压缩开头 abort 掉的
        // 一次提问、或回执丢过一次的提问）：旧气泡被「认领」，新气泡反而没有归属，于是被当作
        // in-flight 追加到末尾 —— 界面上就是同一条指令显示两遍（「继续」这类高频短句最容易踩中）。
        val matchedLocalIndices = mutableSetOf<Int>()
        val reconciledCommitted = ArrayList<ChatItem>(synced.size)
        val newestFirst = local.indices.reversed()
        val turnStart = StreamingMessageMerge.currentTurnStart(local)
        val singleUncommittedAgentInTurn = (turnStart until local.size).count { i ->
            local[i].role == MessageRole.AGENT && local[i].entryId.isNullOrBlank()
        } == 1

        for (diskItem in synced) {
            // 优先按 entryId 精确匹配（同时校验角色一致，杜绝不同角色意外共用 entryId 导致错位覆写）
            var localMatchIdx = -1
            if (!diskItem.entryId.isNullOrBlank()) {
                for (i in local.indices) {
                    if (!matchedLocalIndices.contains(i) && local[i].entryId == diskItem.entryId && local[i].role == diskItem.role) {
                        localMatchIdx = i
                        break
                    }
                }
            }

            // 若 entryId 未匹配，针对乐观用户消息尝试按角色与正文内容匹配
            //
            // 正文比较**必须**走 [UserPromptText.samePrompt] 而不是简单的 trim+equals：
            // 带图片的提问落盘时，pi 会往正文末尾追加一行给模型看的尺寸提示
            // （`[Image: original 1220x2656, displayed at 919x2000. …]`），手机截图几乎必然被缩放，
            // 于是「本机原话」与「服务端原话 + 提示行」永远对不上 —— 乐观气泡认领不了服务端那条，
            // 被当作 in-flight 追加到列表末尾，界面上就是「模型已经答完，下面又冒出一条我发的提问」。
            if (localMatchIdx < 0 && diskItem.role == MessageRole.USER) {
                for (i in newestFirst) {
                    if (matchedLocalIndices.contains(i)) continue
                    val item = local[i]
                    if (item.role != MessageRole.USER) continue
                    if (!item.entryId.isNullOrBlank()) continue
                    if (UserPromptText.samePrompt(item.content, diskItem.content)) {
                        localMatchIdx = i
                        break
                    }
                }
            }

            // 若 entryId 未匹配，针对本地在途工具卡片按 toolCallId 或工具名/命令精确匹配
            if (localMatchIdx < 0 && diskItem.role == MessageRole.TOOL) {
                val diskTcId = diskItem.toolCall?.toolCallId
                for (i in newestFirst) {
                    if (matchedLocalIndices.contains(i)) continue
                    val item = local[i]
                    if (item.role != MessageRole.TOOL) continue
                    if (!item.entryId.isNullOrBlank()) continue
                    if (!diskTcId.isNullOrBlank() && item.toolCall?.toolCallId == diskTcId) {
                        localMatchIdx = i
                        break
                    }
                }
                if (localMatchIdx < 0) {
                    val diskToolName = diskItem.toolCall?.toolName
                    val diskCmd = diskItem.toolCall?.command
                    if (!diskToolName.isNullOrBlank()) {
                        for (i in newestFirst) {
                            if (matchedLocalIndices.contains(i)) continue
                            val item = local[i]
                            if (item.role != MessageRole.TOOL) continue
                            if (!item.entryId.isNullOrBlank()) continue
                            if (item.toolCall?.toolName == diskToolName &&
                                (diskCmd.isNullOrBlank() || item.toolCall?.command == diskCmd)
                            ) {
                                localMatchIdx = i
                                break
                            }
                        }
                    }
                }
            }

            // 若 entryId 未匹配，针对在途或流式生成的助手消息按正序匹配：
            // ① 若双方 streamMessageId 均非空，优先精确匹配；
            // ② 否则按正序（绝不倒序抓走末尾流式新块）查找内容兼容的未落盘 AGENT 气泡。
            if (localMatchIdx < 0 && diskItem.role == MessageRole.AGENT) {
                val diskStreamId = diskItem.streamMessageId
                if (!diskStreamId.isNullOrBlank()) {
                    for (i in local.indices) {
                        if (matchedLocalIndices.contains(i)) continue
                        val item = local[i]
                        if (item.role != MessageRole.AGENT || !item.entryId.isNullOrBlank()) continue
                        if (!item.streamMessageId.isNullOrBlank() && item.streamMessageId == diskStreamId) {
                            localMatchIdx = i
                            break
                        }
                    }
                }
                if (localMatchIdx < 0) {
                    val diskText = diskItem.content.trim()
                    for (i in local.indices) {
                        if (matchedLocalIndices.contains(i)) continue
                        val item = local[i]
                        if (item.role != MessageRole.AGENT || !item.entryId.isNullOrBlank()) continue
                        // 身份明确不同时，即使正文为空或完全相同，也不能串到另一轮思考。
                        if (diskStreamId != null && item.streamMessageId != null && diskStreamId != item.streamMessageId) continue
                        val localText = item.content.trim()
                        val compatible = localText.isEmpty() ||
                            diskText.isEmpty() ||
                            diskText.startsWith(localText) ||
                            localText.startsWith(diskText) ||
                            (singleUncommittedAgentInTurn && i >= turnStart)
                        if (compatible) {
                            localMatchIdx = i
                            break
                        }
                    }
                }
            }

            // 若 entryId 未匹配，针对系统消息（如压缩卡片）按内容匹配，杜绝因 entryId 缺失导致的重复卡片
            if (localMatchIdx < 0 && diskItem.role == MessageRole.SYSTEM) {
                for (i in newestFirst) {
                    if (matchedLocalIndices.contains(i)) continue
                    val item = local[i]
                    if (item.role != MessageRole.SYSTEM) continue
                    if (item.content == diskItem.content) {
                        localMatchIdx = i
                        break
                    }
                }
            }

            if (localMatchIdx >= 0) {
                matchedLocalIndices.add(localMatchIdx)
                val localItem = local[localMatchIdx]
                // 如果最后一条正在流式接收，且本地累积的正文比快照更新，保留本地流式正文
                if (localItem.isStreaming && localItem.role == MessageRole.AGENT && diskItem.role == MessageRole.AGENT) {
                    val mergedContent = if (localItem.content.length >= diskItem.content.length) localItem.content else diskItem.content
                    val mergedThinking = if ((localItem.thinking?.length ?: 0) >= (diskItem.thinking?.length ?: 0)) localItem.thinking else diskItem.thinking
                    val keepStreamId = localItem.streamMessageId ?: diskItem.streamMessageId
                    val resolvedMedia = if (diskItem.mediaList.isNotEmpty()) diskItem.mediaList else localItem.mediaList
                    val keepDuration = diskItem.thinkingDurationSec ?: localItem.thinkingDurationSec
                    val keepModelName = diskItem.modelName ?: localItem.modelName
                    reconciledCommitted.add(
                        diskItem.copy(
                            id = localItem.id,
                            timestamp = localItem.timestamp,
                            content = mergedContent,
                            thinking = mergedThinking,
                            isStreaming = effectiveRunning,
                            streamMessageId = keepStreamId,
                            mediaList = resolvedMedia,
                            thinkingDurationSec = keepDuration,
                            modelName = keepModelName
                        )
                    )
                } else {
                    reconciledCommitted.add(mergeItem(localItem, diskItem))
                }
            } else {
                reconciledCommitted.add(diskItem)
            }
        }

        // 2. 提取本地尚未包含在服务端快照中的有效在途消息 (In-Flight Items)
        // 包含：
        // a) 用户刚发送但服务端尚未记录的乐观消息 (role == USER, entryId == null)
        // b) 运行中时，任何尚未落盘的本地消息（提问、助手流式/分段、工具卡片）都是当前在途内容，绝不丢弃
        // c) 正在通过 SSE 实时流式接收的助手消息 (isStreaming == true)
        // d) 正在执行的工具卡片 (toolCall?.isRunning == true)
        val inFlightItems = local.filterIndexed { idx, item ->
            if (matchedLocalIndices.contains(idx)) return@filterIndexed false
            when {
                // 尚未落盘的乐观用户消息：无论是否 running 都绝不能丢
                item.role == MessageRole.USER && item.entryId.isNullOrBlank() -> true
                // 运行中时，尚未落盘的本地消息（提问、助手、工具）都是当前活跃回合在途产物，绝不丢弃（系统消息绝非在途产物）
                effectiveRunning && item.entryId.isNullOrBlank() && item.role != MessageRole.SYSTEM -> true
                // 正在实时生成的助手消息：保留
                item.role == MessageRole.AGENT && item.isStreaming -> true
                // 正在执行的工具：保留
                item.role == MessageRole.TOOL && item.toolCall?.isRunning == true -> true
                else -> false
            }
        }

        val candidates = if (inFlightItems.isNotEmpty()) {
            reconciledCommitted + inFlightItems
        } else {
            reconciledCommitted
        }
        return dedupCompactionCards(candidates)
    }

    /**
     * 消除连续或重复的压缩卡片：同一轮压缩在 UI 上永远只应该有一张卡片。
     */
    fun dedupCompactionCards(items: List<ChatItem>): List<ChatItem> {
        if (items.size < 2) return items
        val result = ArrayList<ChatItem>(items.size)
        val seenCompactionContents = HashSet<String>()
        val seenCompactionEntryIds = HashSet<String>()
        var prevCompactionHeader: String? = null

        for (item in items) {
            if (item.role == MessageRole.SYSTEM && item.content.trimStart().startsWith("📦")) {
                val header = item.content.lineSequence().firstOrNull()?.trim() ?: item.content
                val hasEntryId = !item.entryId.isNullOrBlank()
                // 1) 相同 entryId 的压缩卡片直接去重（O(1) HashSet）
                // 2) 紧邻的两张压缩卡片且头部相同（含 tokensBefore 说明），直接去重
                // 3) 无 entryId 时按完全相同的压缩内容进行兜底去重
                val isDuplicate = (hasEntryId && !seenCompactionEntryIds.add(item.entryId!!)) ||
                    (header == prevCompactionHeader) ||
                    (!hasEntryId && !seenCompactionContents.add(item.content))
                if (isDuplicate) {
                    continue
                }
                prevCompactionHeader = header
                seenCompactionContents.add(item.content)
            } else {
                prevCompactionHeader = null
            }
            result.add(item)
        }
        return result
    }
}
