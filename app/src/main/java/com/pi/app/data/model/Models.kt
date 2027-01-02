package com.pi.app.data.model

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.google.gson.annotations.SerializedName
import java.text.NumberFormat
import java.util.Locale

/**
 * 工作区模型（按项目根目录划分，对标 pi-web SessionTree GroupHeader + ActivitySummary）
 */
data class WorkspaceInfo(
    val path: String,
    val name: String,
    val sessionCount: Int = 0,
    val runningCount: Int = 0,
    val awaitingCount: Int = 0,
    val unreadCount: Int = 0,
    val latestModified: String = "",
    val isCurrent: Boolean = false
) {
    val displayName: String
        get() = name.ifBlank { WorkspacePaths.displayPath(path).substringAfterLast('/') }
}

data class ProjectInfo(
    val name: String,
    val path: String,
    val isCurrent: Boolean = false
)

/**
 * Pi 历史任务会话模型（对标 pi-web 的 `SessionInfo` & Runtime 状态）。
 *
 * ⚠️ **加字段前先确认它有真实来源**。实测 `GET /api/sessions`（484 条会话）单个对象的 key 只有：
 * ```
 * id, path, cwd, projectRoot, projectKey, branch, firstMessage, messageCount,
 * created, modified, transient
 * ```
 * 下列字段另外有出处，但**不是列表契约**：家族的 `relation`（列表按家族下发）、
 * `name` / `title`（会话详情与重命名）、`isRunning` / `awaitingInput`（由 `/api/agent/running` 合并）。
 *
 * token 数 / 费用 / 活跃时长**不在列表里**：它们在 `GET /api/sessions/{id}` 的 `stats`
 * （会话信息面板）与 `POST /api/sessions/stats`（会话家族汇总）里。
 * 历史上这里曾摆过 `tokenUsage` / `cost` / `totalActiveMs` 三个 `@SerializedName`，
 * 但从未被任何列表响应赋值过（永远 0），只为卡片上那行自创的「耗时 · token · 费用」服务 ——
 * 那行随 2.0.17 下线后它们已是死负载，2.0.23 删除。不要再往这里加列表不发的字段。
 */
data class Session(
    @SerializedName("id") val id: String,
    @SerializedName("name") val name: String? = null,
    @SerializedName("title") val title: String? = null,
    @SerializedName("firstMessage") val firstMessage: String? = null,
    @SerializedName("cwd") val cwd: String? = null,
    @SerializedName("project") val project: String? = null,
    @SerializedName("projectRoot") val projectRoot: String? = null,
    @SerializedName("projectKey") val projectKey: String? = null,
    @SerializedName("branch") val branch: String? = null,
    @SerializedName("created") val created: String? = null,
    @SerializedName("modified") val modified: String? = null,
    @SerializedName("messageCount") val messageCount: Int = 0,
    @SerializedName("active") val active: Boolean = false,
    @SerializedName("isWorktree") val isWorktree: Boolean = false,
    val isRunning: Boolean = false,
    val awaitingInput: Boolean = false,
    /** pi-web 的 `SessionInfo.relation`：侧聊 / 子代理 / fork 的来源关系。 */
    @SerializedName("relation") val relation: SessionRelation? = null
) {
    /**
     * 是否属于“不应当出现在会话列表里”的家庭成员。
     *
     * 对齐 pi-web 的 `isHiddenRelation()`：`subagent` 与 `side` 都是在另一个会话里
     * 打开的继生对话，pi-web 自己的侧栏不会为它们画行；fork 则仍是顶层会话。
     * 旧版网关不下发 `relation` 时它为 null，判定为 false（不隐藏）。
     */
    fun isHiddenFamilyMember(): Boolean = relation?.isHiddenFromList == true
    val displayTitle: String
        get() = name?.takeIf { it.isNotBlank() }
            ?: title?.takeIf { it.isNotBlank() }
            ?: firstMessage?.replace('\n', ' ')?.trim()?.take(42)
            ?: "任务: ${id.take(8)}"

    val workspacePath: String
        get() = WorkspacePaths.displayPath(rawWorkspacePath).ifBlank { "默认工作区" }

    /**
     * 工作区分组 / 比较用的身份键（pi-web `projectKey` 口径）。
     *
     * 与 [workspacePath]（展示写法）分开：`D:\myscript\x` 与 `D:/myscript/x` 是同一个项目，
     * 但展示时仍保留各自来源的写法，避免把已有路径数据改掉。
     */
    val workspaceKey: String
        get() = WorkspacePaths.identityKey(rawWorkspacePath).ifBlank { "默认工作区" }

    /**
     * 工作区**原始写法**（未归一化）。
     *
     * 取值顺序：`projectRoot` → `cwd` → `projectKey`。三者同源时保留 `projectRoot` 的真实大小写，
     * 因为展示层要的是用户认识的盘符写法（`D:/myscript/pi-app`）。
     *
     * ❗️ 1.8.90 曾把 [workspaceKey] 改成「优先取裸 `projectKey`」，结果 `projectKey`（`d:\myscript\x`）
     * 与 [workspacePath]（`D:/myscript/x`）不再是同一个字符串，分组键与自定义目录键分道扬镳，
     * 同一个项目在 `groupWorkspaces` 里裂成两组、产出**重复的展示路径**，而抽屉列表用
     * `items(key = { it.path })` 渲染 → `IllegalArgumentException: Key ... was already used` → 冷启动闪退。
     * 因此 [workspaceKey] 必须始终由**同一个** [rawWorkspacePath] 归一化得来，不得另起一套优先级。
     */
    private val rawWorkspacePath: String
        get() = projectRoot?.takeIf { it.isNotBlank() }
            ?: cwd?.takeIf { it.isNotBlank() }
            ?: projectKey?.takeIf { it.isNotBlank() }
            ?: "默认工作区"

    val workspaceName: String
        get() {
            val p = workspacePath
            return p.substringAfterLast('\\').substringAfterLast('/').ifBlank { p }
        }

    /**
     * 真实运行态（列表徽章、筛选、计数、删除保护一律以此为准）。
     *
     * pi-web 已把「谁在跑」从会话条目里的 `active` 字段搬到 `GET /api/sessions` 顶层的
     * `runningSessionIds`，条目本身不再带 `active`——所以 `PiApiClient.getSessions()` 解析后
     * 只能把它落到 [isRunning]。而本地新建会话（MainActivity 里 `active = true`）与旧缓存
     * 只有 `active` 有值。因此运行态必须两者取或：只读 `active` 会让「运行中」永远为 0、
     * 全部任务都被判成「已完成」。
     */
    val isLive: Boolean
        get() = isRunning || active
}

/**
 * 会话之间的来源关系（pi-web `SessionInfo.relation`，0.14 起新增 `side`）。
 *
 * 只建模判断可见性所需的 `kind`；其余字段（profile/description/status 等）
 * 目前 App 没有对应 UI，不读就不会因上游改字段而崩。
 */
data class SessionRelation(
    @SerializedName("kind") val kind: String? = null,
    @SerializedName("parentSessionId") val parentSessionId: String? = null
) {
    /** pi-web 的 `isHiddenRelation()`：这两种关系不从侧栏独立成行。 */
    val isHiddenFromList: Boolean
        get() = kind.equals(KIND_SUBAGENT, ignoreCase = true) || kind.equals(KIND_SIDE, ignoreCase = true)

    companion object {
        const val KIND_SUBAGENT = "subagent"
        const val KIND_SIDE = "side"
        const val KIND_FORK = "fork"
    }
}

/**
 * GET /api/agent/running 的轻量运行态快照（实测约 230 字节）。
 *
 * 列表页/会话页的实时对账都用它，不再每几秒拉 200KB+ 的 /api/sessions：
 * 只有 `sessionListVersion` 真的变了，才需要重新拉一次完整会话列表。
 */
data class RunningSessionsSnapshot(
    val sessionListVersion: Long = 0L,
    val runningIds: Set<String> = emptySet(),
    val awaitingInputIds: Set<String> = emptySet(),
    /**
     * 子代理还能在这条会话里开新回合的会话（pi-web 的 `subagentsActiveSessionIds`，#1437）：
     * 主代理本轮已结束，但「一整组代理」还没干完，不能当完成处理（不标未读/不推送）。
     */
    val subagentsActiveIds: Set<String> = emptySet(),
    /** pi-web 标记「不推送完成」的会话（如靠扩展命令驱动的状态按钮，#1361）。 */
    val completionSuppressedIds: Set<String> = emptySet()
) {
    /** 真正“还在干活”的会话：运行中 或 子代理仍在跑（与 pi-web 侧边栏的 active 集合同口径）。 */
    val activeIds: Set<String>
        get() = runningIds + subagentsActiveIds
}

/**
 * pi 凭据库中某个 Provider 的真实配置状态（GET /api/auth/providers → apiKeyProviders）。
 *
 * @param configured 是否已配置可用凭据
 * @param source pi 侧的凭据来源：stored(auth.json) / env(环境变量) / models_json_key 等
 */
data class ProviderAuthState(
    val providerId: String,
    val displayName: String = "",
    val configured: Boolean = false,
    val source: String? = null,
    val modelCount: Int = 0,
    val supportsOAuth: Boolean = false
) {
    /** 给 UI 看的中文来源说明 */
    val sourceLabel: String
        get() = when (source?.lowercase()) {
            "stored" -> "已保存"
            "env" -> "环境变量"
            "models_json_key" -> "models.json"
            "models_json_command" -> "models.json 命令"
            "oauth" -> "OAuth"
            null, "" -> ""
            else -> source ?: ""
        }
}

/**
 * agent 运行时的权威状态（POST /api/agent/{id} {"type":"get_state"} → data）。
 *
 * `percent/contextWindow/contextTokens` 来自 pi 的 `getContextUsage()`，是上下文占用的唯一
 * 可信来源：contextWindow 为**模型真实窗口**（例如 deepseek-flash 是 1,000,000），
 * 而 App 早前用 200,000 硬默认值做分母，导致占用率永远顶格 100%。
 */
data class AgentRuntimeState(
    val percent: Double = 0.0,
    val contextWindow: Long = 0L,
    val contextTokens: Long = 0L,
    val hasContextUsage: Boolean = false,
    val provider: String? = null,
    val modelId: String? = null,
    val thinkingLevel: String? = null,
    val isStreaming: Boolean = false,
    val isCompacting: Boolean = false,
    val isBashRunning: Boolean = false,
    val pendingMessageCount: Int = 0,
    /**
     * 该会话在 pi-web 里是否**正在执行**（唯一可信的任务运行态）。
     *
     * 口径与 pi-web 前端完全一致：`running && (isStreaming || isPromptRunning)`。
     * 注意 `GET /api/sessions/{id}/state` 顶层的 `running` **不是**运行态，它只表示
     * 「pi-web 内存里有没有一个活着的 agent 进程」（会话被 PC 打开过就会是 true）。
     * 早前把它当成运行态，导致所有打开过的会话在手机上永远显示「正在等待模型…」。
     */
    val running: Boolean = false,
    /** 顶层 running：pi-web 侧是否存在活跃 agent 运行时（不代表正在生成） */
    val runtimeAlive: Boolean = false,
    /** pi 的自动上下文压缩开关（agent get_state.autoCompactionEnabled） */
    val autoCompactionEnabled: Boolean = false,
    /**
     * pi 的自动重试开关（agent get_state.autoRetryEnabled）。
     * 只解析不展示：pi-web 同样不在界面上暴露它（连 slash 命令都没接），
     * 保留字段是为了与 agent 状态协议对齐。
     */
    val autoRetryEnabled: Boolean = false,
    /** 正在排队等待下发的引导消息（pi 的 queuedMessages.steering） */
    val steering: List<String> = emptyList(),
    /** 正在排队的后续消息（pi 的 queuedMessages.followUp） */
    val followUp: List<String> = emptyList()
)

/**
 * 发给 pi 的图片附件（严格遵循 pi-web 的请求校验规则）：
 * `images: [{type:"image", data:<纯 base64，不带 data: 前缀>, mimeType:"image/png"}]`
 * - 单条消息最多 10 张；
 * - 每张解码后 ≤ 10 MB；
 * - data 必须是合法 base64（不能带 `data:image/png;base64,` 前缀）。
 */
data class ChatImageInput(
    val mimeType: String,
    val base64Data: String,
    val name: String = ""
)

/**
 * pi-web 的会话 UI 状态（GET /api/sessions/ui-state）：置顶 / 归档。
 *
 * pi-web 把这两项存在自己的状态文件里（`pi-web-session-state.json`，带 revision），
 * App 之前只在本地 SharedPreferences 里自建一份，所以两边永远不同步。
 */
data class SessionUiFlags(
    val pinned: Boolean = false,
    val archived: Boolean = false
)

/**
 * pi-web 的会话 UI 状态快照（GET /api/sessions/ui-state）：
 * 会话置顶/归档 + 项目（工作区）置顶与排序，全部与 PC 端共用同一份状态。
 */
data class SessionUiSnapshot(
    val revision: Int = 0,
    val sessionFlags: Map<String, SessionUiFlags> = emptyMap(),
    /** 已置顶的项目 key（pi-web 的 projectKey，通常是工作区绝对路径小写） */
    val pinnedProjectKeys: Set<String> = emptySet(),
    /** 项目排序（同样是小写绝对路径） */
    val projectOrder: List<String> = emptyList()
)

/**
 * 会话搜索片段里的连续空白（含换行）。
 *
 * 提成顶层常量：`snippet` 是 **getter**，会话列表每滑过一个 item 都会读它一次，
 * 而内联的 `Regex("\\s+")` 每次都要重新走一遍 `Pattern.compile`。
 */
private val SNIPPET_WHITESPACE_RUN = Regex("\\s+")

/**
 * 服务端全文搜索的一条命中（GET /api/sessions/search?q=）。
 *
 * pi-web 的返回是**按命中条目**展开的：`{results:[{session, entryId, blockIndex, match, before, after}], truncated}`，
 * 每条都带会话本身 + 命中片段前后各 80 字符，所以手机端能直接展示「命中了什么」。
 */
data class SessionSearchHit(
    val session: Session,
    val entryId: String? = null,
    val match: String = "",
    val before: String = "",
    val after: String = ""
) {
    /** 拼成一行可读片段 */
    val snippet: String
        get() = ("…" + before + match + after + "…")
            .replace("\n", " ")
            .replace(SNIPPET_WHITESPACE_RUN, " ")
            .trim()
}

/**
 * 可以当主会话打开的命中（pi-web 0.17.0 起服务端也搜侧聊）。
 *
 * 0.17.0 的 `GET /api/sessions/search` 不再过滤 `relation.kind = "side"`：侧聊只贡献
 * 「边界消息之后」的正文，所以父会话的历史不会被重复命中一遍，但命中的 `session` 本身
 * 仍是那个侧聊。而上游 ADR 0007 规定侧聊只在父会话的右栏打开，手机端没有右栏——
 * 把命中直接当主会话点开就是「同一段对话两份入口」，与列表页过滤 side/subagent 的
 * 规则（[Session.isHiddenFamilyMember]）自相矛盾。
 *
 * 旧版 pi-web 不下发 `relation` 时为 null，此时等于不过滤，向后兼容。
 */
fun List<SessionSearchHit>.openableAsSession(): List<SessionSearchHit> =
    filter { !it.session.isHiddenFamilyMember() }

/** pi 的斜杠命令（agent get_commands）：扩展命令 / prompt 模板 / 技能 */
data class SlashCommand(
    val name: String,
    val description: String = "",
    /** extension | prompt | skill | builtin */
    val source: String = ""
) {
    val sourceLabel: String
        get() = when (source) {
            "extension" -> "扩展"
            "prompt" -> "模板"
            "skill" -> "技能"
            "builtin" -> "内置"
            else -> source
        }
}

/** 扩展斜杠命令的参数补全建议（pi-web 0.20.0 `get_argument_completions`） */
data class SlashArgumentCompletion(
    val value: String,
    val label: String,
    val description: String = ""
)

/** 文件目录项（GET /api/files/<path>?type=list） */
data class FileEntry(
    val name: String,
    val isDir: Boolean = false,
    val size: Long = 0L,
    val modified: String = "",
    val outsideLinkTarget: String? = null,
    val outsideLinkEncloses: Boolean = false,
    val hidden: String? = null
) {
    val isOutsideLink: Boolean get() = !outsideLinkTarget.isNullOrBlank()
}

/** 目录列表结果 */
data class FileDirectoryListing(
    val path: String = "",
    val entries: List<FileEntry> = emptyList()
)

/** 文件索引匹配项（GET /api/file-index?cwd=&q=） */
data class FileIndexMatch(
    val path: String,
    val isDir: Boolean = false
)

/**
 * `GET /api/file-index/browse?cwd=&path=` 的回答（pi-web 0.22.0）：
 * 把用户点名的*目录*列出来，而`不是过滤项目索引。`path` 已经是带输入前缀的显示路径。
 *
 * `truncated` 为真表示服务端截到上限（200 条），界面上的匹配数只能当「至少」来读。
 */
data class PathListing(
    val entries: List<FileIndexMatch> = emptyList(),
    val truncated: Boolean = false
)

/** 文件元信息（GET /api/files/<path>?type=meta） */
data class FileMeta(
    val size: Long = 0L,
    val language: String = "",
    val mime: String = "",
    val mtime: String? = null,
    val previewKind: String? = null
) {
    val isImage: Boolean get() = mime.startsWith("image/")
    val sizeLabel: String
        get() = formatBytes(size)
    val version: String?
        get() = mtime?.let { "$size:$it" }
}

/**
 * 文本预览分块（GET /api/files/<path>?type=read&offset=）。
 *
 * pi-web 的 `readTextPreviewChunk` 一次最多返回 256KB（`TEXT_PREVIEW_MAX_BYTES`），
 * 并把「下一块起点」与「是否还有剩余」一并告给前端；前端底部那个
 * `nextOffset / size` + 「Load more」按钮就靠这两个字段续读。
 * 解析 JSON 时不能只取 content，否则长报告会在 256KB 处静默截断。
 */
data class FileTextChunk(
    val content: String = "",
    val nextOffset: Long = 0L,
    val truncated: Boolean = false,
    val size: Long = 0L,
    /**
     * 服务端识别为纯二进制文件（.zip/.exe 等，pi-web #1401）：
     * 此时 content 恒为空，前端应提示「这是二进制文件，请用其他应用打开或下载」，
     * 而不能把空串当成「空文本文件」展示。
     */
    val binary: Boolean = false,
    val mtime: String? = null,
    /**
     * 能不能就地编辑（pi-web 0.21.0 / ADR 0009）。只有首块（offset = 0）、
     * 且整文件能安全过一遍 textarea 时才带；旧网关没有这个字段时为 null。
     */
    val edit: FileTextEdit? = null
)

/**
 * 就地编辑许可。
 *
 * 上游 `lib/text-edit.ts` 的 `TextEditInfo`：
 * - `{ editable: true, sha256 }` —— 保存时要原样回传这个哈希，服务端比一次才肯写；
 * - `{ editable: false, reason }` —— `size`（文件太大）/ `encoding`（非 UTF-8）/ 
 *   `lineEndings`（LF 与 CRLF 混用或孤 CR）/ `access`（能看不能写）。
 */
data class FileTextEdit(
    val editable: Boolean = false,
    val sha256: String = "",
    val reason: String = ""
)

/** 人类可读体积（B / KB / MB） */
fun formatBytes(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

/**
 * 媒体播放源：URL + 鉴权头。
 *
 * `MediaPlayer` / `VideoView` 自己发 HTTP 请求，走不了 [com.pi.app.network.PiApiClient] 的
 * OkHttp 客户端（也就没有了 AuthInterceptor）；而伴侣网关除了 `/events` 之外只认
 * `Authorization: Bearer`（不接受 `?token=`），所以播放器必须显式带上这个头。
 */
data class FilePlaybackSource(
    val url: String,
    val headers: Map<String, String> = emptyMap()
)

/**
 * PC 上工作目录的 git 变更（GET /api/git/status?cwd=）。
 * 实测返回：{isGitRepository, repositoryRoot, files:[{filePath,status,code,indexStatus,worktreeStatus}], additions, deletions}
 */
data class GitStatusResult(
    val isGitRepository: Boolean = false,
    val repositoryRoot: String = "",
    val files: List<GitFileChange> = emptyList(),
    val additions: Int = 0,
    val deletions: Int = 0
)

data class GitFileChange(
    val filePath: String,
    /** modified / added / deleted / untracked / renamed … */
    val status: String = "",
    /** porcelain 的单字母状态，如 M / A / D / ?? */
    val code: String = ""
)

/** 单个文件的 diff（GET /api/git/diff?cwd=&path=）：{supported, status, patch} */
data class GitDiffResult(
    val supported: Boolean = false,
    val status: String = "",
    /** 统一 diff 文本（unified patch） */
    val patch: String = ""
)

/** 待上传到 PC 工作目录的文件（用于 /api/files?type=upload 的 multipart 上传） */
data class UploadFileInput(
    val name: String,
    val bytes: ByteArray
) {
    override fun equals(other: Any?): Boolean =
        other is UploadFileInput && other.name == name && other.bytes.contentEquals(bytes)

    override fun hashCode(): Int = name.hashCode() * 31 + bytes.contentHashCode()
}

/** 上传结果：成功/因重名跳过/失败明细 */
data class UploadFilesResult(
    val uploaded: List<String> = emptyList(),
    val skipped: List<String> = emptyList(),
    val errors: List<String> = emptyList()
)

/**
 * 详细 Token 与上下文用量、缓存率监控
 */
data class TokenStats(
    val contextTokens: Long = 0L,
    val maxContextWindow: Long = ModelDefaults.DEFAULT_CONTEXT_WINDOW,
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val cacheReadTokens: Long = 0L,
    val cacheWriteTokens: Long = 0L,
    val cost: Double = 0.0
) {
    val contextUsagePercent: Float
        get() = if (maxContextWindow > 0) (contextTokens.toFloat() / maxContextWindow).coerceIn(0f, 1f) else 0f

    /**
     * 上下文已超出模型窗口。
     *
     * 进度条本身要夹到 0~1（否则画出界），但百分比文案不能跟着变成 100% ——
     * 那会把「已超窗」说成「刚好装满」。
     */
    val isContextOverflow: Boolean
        get() = isContextOverflow(contextTokens, maxContextWindow)

    /**
     * 平均缓存命中率，与上游 pi-web 的 `session.cacheHitRate` 同一式子：
     *
     * ```ts
     * cacheRead / (cacheRead + cacheWrite + input) * 100
     * ```
     *
     * 两个约束都不能少：
     *  - 分母必须包含 cacheWrite（写缓存也是「本该命中却没命中」的输入类 token，
     *    漏掉它会让 Anthropic 这类同时报 cacheWrite 的供应商命中率虚高）；
     *  - 三个数必须同口径（都取会话累计）。旧实现分母用最后一轮的 `input`、
     *    分子用累计 `cacheRead`，等于拿「累计命中」除以「单轮输入」，任何有前缀
     *    缓存的会话都算成 99.99% → 显示顶格 100.0%，这个数就不携带任何信息了。
     */
    val cacheHitRate: Float
        get() {
            val totalPrompt = inputTokens + cacheReadTokens + cacheWriteTokens
            return if (totalPrompt > 0L) (cacheReadTokens.toFloat() / totalPrompt) * 100f else 0f
        }

        /**
         * 本会话到底该不该展示“平均缓存命中率”这一行。
         *
         * 上游 pi-web 的会话信息面板（`components/AppShell.tsx`）把它包在一个条件里：
         * ```ts
         * cacheRead + cacheWrite > 0 && cacheRead + cacheWrite + input > 0
         * ```
         * 也就是说，从未走过前缀缓存的会话**不出现这一行**，而不是显示一个毫无意义的 `0.0%`。
         */
    val cacheHitRateAvailable: Boolean
        get() = cacheReadTokens + cacheWriteTokens > 0L &&
            cacheReadTokens + cacheWriteTokens + inputTokens > 0L

    companion object {
        /**
         * 命中率文案：与上游 `${(cacheRead / (cacheRead + cacheWrite + input) * 100).toFixed(1)}%` 一致。
         *
         * 刻意固定 `Locale.US`：`toFixed()` 永远输出点号小数，而 `String.format` 默认
         * 跟随系统 Locale——德语等地区会变成 `99,8%`，与 pi-web 的读数看起来不是同一个数。
         */
        fun formatCacheHitRate(rate: Float): String = String.format(Locale.US, "%.1f%%", rate)

        /**
         * 上下文占用应当展示的真实 token 数。
         *
         * [authoritativeContextTokens] 来自**最后一条 assistant 消息**的 usage（`input + cacheRead`），
         * 那才是「此刻上下文有多大」；[fallbackInputTokens] 是会话**累计**输入
         * （`stats.tokens.input`），两者语义不同，只有前者缺失时才退而用它。
         *
         * 旧实现在 fallback 超过窗口上限时还有第三跳：返回 `inTokens % 80000`
         * （下限 24000）。那是为了「看起来不爆表」而编造的数值 —— 真实 340K 会被显示成 20K，
         * 用户既看不到超窗，也看不到真实消耗，属于对运行态造假设。超窗就应当显示超窗。
         */
        fun resolveContextTokens(
            authoritativeContextTokens: Long,
            fallbackInputTokens: Long
        ): Long = if (authoritativeContextTokens > 0L) {
            authoritativeContextTokens
        } else {
            fallbackInputTokens.coerceAtLeast(0L)
        }

        fun isContextOverflow(contextTokens: Long, maxContextWindow: Long): Boolean =
            maxContextWindow > 0L && contextTokens > maxContextWindow

        /**
         * 汇总口径的 `input` / `output`（喂给 [cacheHitRate] 与 HUD 用量行）。
         *
         * 必须与 `cacheRead` / `cacheWrite` **同源**（都是会话累计），所以回退只能整体做：
         * 只有网关**根本没下发** `stats.tokens` 时，才两个字段一起退回最后一条 assistant
         * 消息的 usage。逐字段判 `> 0` 回退是错的 —— 整段 prompt 全命中缓存时
         * `stats.tokens.input` 合法地为 0，那时分母就会拼进单轮 input，命中率重新钉到 100%。
         */
        fun resolveSummaryTokens(
            hasCumulativeTokens: Boolean,
            cumulativeInput: Long,
            cumulativeOutput: Long,
            lastAssistantInput: Long,
            lastAssistantOutput: Long
        ): Pair<Long, Long> = if (hasCumulativeTokens) {
            cumulativeInput.coerceAtLeast(0L) to cumulativeOutput.coerceAtLeast(0L)
        } else {
            lastAssistantInput.coerceAtLeast(0L) to lastAssistantOutput.coerceAtLeast(0L)
        }

        /**
         * 上下文用量文案：`128 K / 200 K (64.0%)`；超窗时写「已超窗」而不伪造百分比。
         */
        fun formatContextUsage(contextTokens: Long, maxContextWindow: Long): String {
            val head = "${formatTokenStandard(contextTokens)} / ${formatTokenStandard(maxContextWindow)}"
            if (isContextOverflow(contextTokens, maxContextWindow)) return "$head (已超窗)"
            val percent = if (maxContextWindow > 0L) {
                contextTokens.toDouble() / maxContextWindow * 100.0
            } else {
                0.0
            }
            return "$head (${String.format(Locale.US, "%.1f%%", percent)})"
        }

        fun formatTurnUsage(
            input: Long,
            output: Long,
            cacheRead: Long = 0L,
            cacheWrite: Long = 0L,
            cost: Double = 0.0
        ): String? {
            val nf = NumberFormat.getIntegerInstance(Locale.US)
            val parts = mutableListOf<String>()
            if (input > 0) parts.add("${nf.format(input)} in")
            if (output > 0) parts.add("${nf.format(output)} out")
            if (cacheRead > 0) parts.add("${nf.format(cacheRead)} cache R")
            if (cacheWrite > 0) parts.add("${nf.format(cacheWrite)} cache W")
            if (cost >= 0.0001) parts.add(String.format(Locale.US, "$%.4f", cost))
            return if (parts.isEmpty()) null else parts.joinToString(" · ")
        }

        fun formatTokenStandard(tokens: Long): String {
            if (tokens <= 0L) return "0"
            return when {
                tokens >= 1_000_000_000_000_000L -> String.format(Locale.US, "%.1f PB", tokens / 1_000_000_000_000_000.0).replace(".0 PB", " PB")
                tokens >= 1_000_000_000_000L -> String.format(Locale.US, "%.1f TB", tokens / 1_000_000_000_000.0).replace(".0 TB", " TB")
                tokens >= 1_000_000_000L -> String.format(Locale.US, "%.1f B", tokens / 1_000_000_000.0).replace(".0 B", " B")
                tokens >= 1_000_000L -> String.format(Locale.US, "%.1f M", tokens / 1_000_000.0).replace(".0 M", " M")
                tokens >= 1_000L -> String.format(Locale.US, "%.1f K", tokens / 1000.0).replace(".0 K", " K")
                else -> tokens.toString()
            }
        }

        fun formatCacheCompact(cacheRead: Long): String {
            if (cacheRead <= 0L) return "0 cache R"
            return "${formatTokenCompact(cacheRead)} cache R"
        }

        fun formatTokenCompact(tokens: Long): String {
            if (tokens <= 0L) return "0"
            return when {
                tokens >= 1_000_000_000_000_000L -> String.format(Locale.US, "%.1fP", tokens / 1_000_000_000_000_000.0).replace(".0P", "P")
                tokens >= 1_000_000_000_000L -> String.format(Locale.US, "%.1fT", tokens / 1_000_000_000_000.0).replace(".0T", "T")
                tokens >= 1_000_000_000L -> String.format(Locale.US, "%.1fB", tokens / 1_000_000_000.0).replace(".0B", "B")
                tokens >= 1_000_000L -> String.format(Locale.US, "%.1fM", tokens / 1_000_000.0).replace(".0M", "M")
                tokens >= 10_000L -> "${tokens / 1000}K"
                tokens >= 1_000L -> String.format(Locale.US, "%.1fK", tokens / 1000.0).replace(".0K", "K")
                else -> tokens.toString()
            }
        }
    }
}

/**
 * 真实 pi-web 动态模型信息
 */
data class ModelInfo(
    @SerializedName("id") val id: String,
    @SerializedName("name") val name: String,
    @SerializedName("provider") val provider: String,
    @SerializedName("contextWindow") val contextWindow: Long = ModelDefaults.DEFAULT_CONTEXT_WINDOW,
    @SerializedName("maxTokens") val maxTokens: Long = 8192L,
    @SerializedName("supportsThinking") val supportsThinking: Boolean = true,
    @SerializedName("supportsVision") val supportsVision: Boolean = false,
    @SerializedName("input") val input: List<String> = emptyList(),
    @SerializedName("isActive") val isActive: Boolean = false,
    @SerializedName("baseUrl") val baseUrl: String? = null,
    @SerializedName("apiType") val apiType: String? = null
) {
    val displayName: String
        get() = name.ifBlank { id }

    val hasVision: Boolean
        get() = supportsVision || input.contains("image")
}

/**
 * 思考深度级别（7档官方规格）
 */
enum class ThinkingLevel(val value: String, val label: String, val budgetTokens: Int) {
    OFF("off", "关闭思考", 0),
    MINIMAL("minimal", "微弱 (512)", 512),
    LOW("low", "轻度 (1k)", 1024),
    MEDIUM("medium", "适度 (4k)", 4096),
    HIGH("high", "深度 (16k)", 16384),
    XHIGH("xhigh", "超深 (32k)", 32768),
    MAX("max", "极限 (64k)", 65536);

    /**
     * 纯净中文名称（不带类似 "(16k)" 这种 token 括号数值）
     */
    val cleanLabel: String
        get() = when (this) {
            OFF -> "关闭思考"
            MINIMAL -> "微弱"
            LOW -> "轻度"
            MEDIUM -> "适度"
            HIGH -> "深度"
            XHIGH -> "超深"
            MAX -> "极限"
        }

    /**
     * 是否为高消耗思考档位（用于警示色醒目提醒，避免遗忘导致 token 浪费）
     */
    val isHighBudget: Boolean
        get() = this == HIGH || this == XHIGH || this == MAX

    companion object {
        fun fromValue(v: String?): ThinkingLevel {
            return entries.firstOrNull { it.value.equals(v, ignoreCase = true) } ?: HIGH
        }
    }
}

/**
 * 排队中的消息
 */
data class QueuedMessage(
    val kind: String, // "steer" or "followUp"
    val text: String,
    val images: List<String> = emptyList()
)

/**
 * 技能 (Skills)
 */
data class SkillInstallInfo(
    @SerializedName("package") val `package`: String? = null,
    @SerializedName("scope") val scope: String? = null,
    @SerializedName("source") val source: String? = null,
    @SerializedName("sourceType") val sourceType: String? = null,
    @SerializedName("skillsShUrl") val skillsShUrl: String? = null,
    @SerializedName("skillPath") val skillPath: String? = null,
    @SerializedName("ref") val ref: String? = null,
    @SerializedName("versionHash") val versionHash: String? = null,
    @SerializedName("canCheckForUpdates") val canCheckForUpdates: Boolean = false
)

data class SkillSourceInfo(
    @SerializedName("path") val path: String? = null,
    @SerializedName("source") val source: String? = null,
    @SerializedName("scope") val scope: String? = null,
    @SerializedName("origin") val origin: String? = null,
    @SerializedName("baseDir") val baseDir: String? = null
)

data class SkillSearchResult(
    @SerializedName("package") val `package`: String,
    @SerializedName("installs") val installs: String = "",
    @SerializedName("url") val url: String = ""
) {
    val skillName: String
        get() {
            val atIdx = `package`.lastIndexOf('@')
            return if (atIdx >= 0) `package`.substring(atIdx + 1) else `package`
        }
    val repoName: String
        get() {
            val atIdx = `package`.lastIndexOf('@')
            return if (atIdx >= 0) `package`.substring(0, atIdx) else ""
        }
}

data class SkillUpdateInfo(
    @SerializedName("package") val `package`: String,
    @SerializedName("scope") val scope: String = "global",
    @SerializedName("state") val state: String = "up-to-date", // "up-to-date", "update-available", "error", "unsupported"
    @SerializedName("currentVersion") val currentVersion: String? = null,
    @SerializedName("latestVersion") val latestVersion: String? = null,
    @SerializedName("message") val message: String? = null
)

data class SkillInfo(
    @SerializedName("name") val name: String,
    @SerializedName("description") val description: String? = null,
    @SerializedName("alias") var alias: String? = null, // 用户自定义别名
    @SerializedName("filePath") val filePath: String? = null,
    @SerializedName("baseDir") val baseDir: String? = null,
    @SerializedName("enabled") var enabled: Boolean = true,
    @SerializedName("category") val category: String? = "全局技能",
    @SerializedName("disableModelInvocation") var disableModelInvocation: Boolean = false,
    @SerializedName("content") val content: String? = null,
    @SerializedName("scope") val scope: String? = "global",
    @SerializedName("install") val install: SkillInstallInfo? = null,
    @SerializedName("sourceInfo") val sourceInfo: SkillSourceInfo? = null
) {
    val displayTitle: String
        get() = alias?.takeIf { it.isNotBlank() } ?: name

    val isProjectScope: Boolean
        get() {
            val normalizedScope = scope?.trim()?.lowercase()
            return when (normalizedScope) {
                "project", "workspace", "local" -> true
                "global", "user" -> false
                null, "" -> category?.contains("项目") == true || category?.contains("工作区") == true
                else -> category?.contains("项目") == true || category?.contains("工作区") == true
            }
        }

    val isGlobalScope: Boolean
        get() = !isProjectScope

    val isVisibleToModel: Boolean
        get() = !disableModelInvocation && enabled

    val skillsShUrl: String?
        get() = install?.skillsShUrl

    val versionShort: String?
        get() = install?.versionHash?.take(8)

    val canCheckForUpdates: Boolean
        get() = install?.canCheckForUpdates == true
}

/**
 * 插件扩展 (Plugins)
 */
data class PluginPackage(
    @SerializedName("packageName") val packageName: String,
    @SerializedName("version") val version: String,
    @SerializedName("description") val description: String? = null,
    @SerializedName("source") val source: String? = null,
    @SerializedName("scope") val scope: String? = "global",
    @SerializedName("status") val status: String? = "loaded",
    @SerializedName("disabled") val disabled: Boolean = false,
    @SerializedName("counts") val counts: PluginCounts? = null
)

data class PluginCounts(
    @SerializedName("extensions") val extensions: Int = 0,
    @SerializedName("skills") val skills: Int = 0,
    @SerializedName("prompts") val prompts: Int = 0,
    @SerializedName("themes") val themes: Int = 0
)

/**
 * MCP 协议
 */
data class McpServerInfo(
    @SerializedName("name") val name: String,
    @SerializedName("description") val description: String? = null,
    @SerializedName("transport") val transport: String? = "http",
    @SerializedName("url") val url: String? = null,
    @SerializedName("enabled") val enabled: Boolean = true,
    @SerializedName("toolExposureCount") val toolExposureCount: Int = 0,
    @SerializedName("status") val statusObj: McpServerStatus? = null,
    @SerializedName("command") val command: String? = null,
    @SerializedName("args") val args: List<String>? = null,
    @SerializedName("env") val env: Map<String, String>? = null,
    @SerializedName("scope") val scope: String? = "global"
) {
    val isConnected: Boolean
        get() = if (statusObj != null) statusObj.state == "connected" else enabled
}

data class McpTestToolResult(
    val success: Boolean,
    val message: String,
    val toolCount: Int = 0,
    val tools: List<String> = emptyList()
)

data class McpServerStatus(
    @SerializedName("state") val state: String? = "connected"
)

data class McpCodeModeConfig(
    val mode: String = "automatic", // automatic, always（pi-web 没有 never）
    val scriptMode: Boolean = false, // true = 内置工具只在脚本里可用（pi-web codemodeMode "only"）
    val tokenBudget: Int = ToolSettings.DEFAULT_INLINE_BUDGET
)

/**
 * pi 自己的排队送达模式（pi-web `GET/PUT /api/queue-modes`，pi 1.6.1 的 #1771）。
 *
 * 控制一轮对话吃掉几条排队中的消息：`one-at-a-time` 是 pi 的默认值（逐条送达），
 * `all` 表示本轮就把排队的全部送进去。手机端的 STEER / FOLLOW_UP 两种发送方式都受它影响，
 * 但真正执行的是服务端，这里只负责读写这项设置。
 */
data class QueueModes(
    val steeringMode: String = MODE_ONE_AT_A_TIME,
    val followUpMode: String = MODE_ONE_AT_A_TIME
) {
    companion object {
        const val MODE_ONE_AT_A_TIME = "one-at-a-time"
        const val MODE_ALL = "all"

        fun isAll(mode: String?): Boolean = mode == MODE_ALL
    }
}

/**
 * pi-web `GET /api/tools/settings` 的响应：工具层面真正的全局开关（代码模式 + PowerShell）。
 * 代码模式以前是到 `/api/mcp` 里找的，那里从来没有这组字段。
 */
data class ToolSettings(
    val isWindows: Boolean = false,
    val powerShellEnabled: Boolean = false,
    /** "automatic" | "always" */
    val codemode: String = "automatic",
    /** "on"（直接调用）| "only"（只在脚本里可用） */
    val codemodeMode: String = "on",
    /** `null` = 跟随 pi 默认值（3000），不是「还没读到」 */
    val codemodeInlineBudget: Int? = null
) {
    val inlineBudgetOrDefault: Int get() = codemodeInlineBudget ?: DEFAULT_INLINE_BUDGET
    val scriptMode: Boolean get() = codemodeMode == "only"

    fun toCodeModeConfig(): McpCodeModeConfig = McpCodeModeConfig(
        mode = codemode,
        scriptMode = scriptMode,
        tokenBudget = inlineBudgetOrDefault
    )

    companion object {
        const val DEFAULT_INLINE_BUDGET = 3000
        const val CODEMODE_AUTOMATIC = "automatic"
        const val CODEMODE_ALWAYS = "always"
        const val MODE_ON = "on"
        const val MODE_ONLY = "only"

        /**
         * 解析 pi-web 的 `ToolSettingsResponse`。
         *
         * 注意两侧形状并不一样：写入是裸值（`"codemodeMode":"only"`、`"codemodeInlineBudget":8000`），
         * 读回来却是包装对象（`{"codemodeMode":{"value":"only"}}`、`{"codemodeInlineBudget":{"value":8000}}`，
         * 未设置时是 `{}`）。把读回来的对象当数字读会直接抛异常，所以这里单独处理。
         */
        fun fromJson(json: JsonObject): ToolSettings {
            val modeRaw = json.get("codemodeMode")
            val budgetRaw = json.get("codemodeInlineBudget")
            val mode = when {
                modeRaw != null && modeRaw.isJsonObject ->
                    modeRaw.asJsonObject.get("value")?.takeIf { !it.isJsonNull }?.asString
                // 兼容直接给字符串的老网关
                modeRaw != null && modeRaw.isJsonPrimitive -> modeRaw.asString
                else -> null
            }
            val budget = when {
                budgetRaw != null && budgetRaw.isJsonObject ->
                    budgetRaw.asJsonObject.get("value")?.takeIf { !it.isJsonNull }?.asInt
                // 兼容直接给数字的老网关
                budgetRaw != null && budgetRaw.isJsonPrimitive -> budgetRaw.asInt
                else -> null
            }
            return ToolSettings(
                isWindows = json.get("isWindows")?.takeIf { !it.isJsonNull }?.asBoolean ?: false,
                powerShellEnabled = json.get("powerShellEnabled")?.takeIf { !it.isJsonNull }?.asBoolean
                    ?: false,
                codemode = json.get("codemode")?.takeIf { !it.isJsonNull }?.asString
                    ?: CODEMODE_AUTOMATIC,
                codemodeMode = mode ?: MODE_ON,
                codemodeInlineBudget = budget
            )
        }
    }
}

/**
 * pi-web `PUT /api/tools/settings` 一次只接受一个字段，所以每次改动单独提交一项，
 * 不能像以前那样把三个旋钮打包成一个不存在的 `action` 一次扔给 `/api/mcp`。
 */
sealed interface ToolSettingsChange {
    data class Codemode(val preference: String) : ToolSettingsChange
    data class Mode(val mode: String) : ToolSettingsChange
    data class InlineBudget(val budget: Int) : ToolSettingsChange

    /** 报文只带这一个字段。 */
    fun toPayload(): Map<String, Any> = when (this) {
        is Codemode -> mapOf("codemode" to preference)
        is Mode -> mapOf("codemodeMode" to mode)
        is InlineBudget -> mapOf("codemodeInlineBudget" to budget)
    }
}

data class RemoteDirEntry(
    val name: String,
    val path: String
)

data class RemoteBrowseData(
    val currentPath: String,
    val parentPath: String?,
    val directories: List<RemoteDirEntry>
)

/**
 * 富媒体附件模型（对标 pi-web ImageContent / SVG / PDF / 脑图预览与大图查看器）
 */
enum class MediaKind {
    IMAGE,
    SVG,
    PDF,
    DIAGRAM
}

data class MediaAttachment(
    val id: String = java.util.UUID.randomUUID().toString(),
    val kind: MediaKind = MediaKind.IMAGE,
    val mimeType: String = "image/png",
    val dataBase64: String? = null,
    val url: String? = null,
    val filePath: String? = null,
    val title: String = "",
    val svgOrCode: String? = null,
    val rawContent: String? = svgOrCode
)

fun ChatImageInput.toMediaAttachment(): MediaAttachment {
    return MediaAttachment(
        kind = MediaKind.IMAGE,
        mimeType = mimeType.ifBlank { "image/png" },
        dataBase64 = base64Data,
        title = name.ifBlank { "图片附件" }
    )
}

fun List<ChatImageInput>.toMediaAttachments(): List<MediaAttachment> = map { it.toMediaAttachment() }

/**
 * 反向转换：把本地媒体附件还原成输入框能携带的图片。
 *
 * 只有带 base64 的图片能回到输入框（发送时就是用 base64 建的气泡）；服务端下发的延迟图 URL /
 * 文件路径附件没有字节，重发时需要重新选图，所以这里返回 null 由调用方跳过。
 */
fun MediaAttachment.toChatImageInputOrNull(): ChatImageInput? {
    if (kind != MediaKind.IMAGE) return null
    val raw = dataBase64?.substringAfter("base64,", dataBase64)?.trim()
    if (raw.isNullOrBlank()) return null
    return ChatImageInput(
        mimeType = mimeType.ifBlank { "image/png" },
        base64Data = raw,
        name = title
    )
}

/**
 * 聊天消息项（对标 pi-web MessageView）
 */
data class ChatItem(
    val id: String = java.util.UUID.randomUUID().toString(),
    /** pi 会话文件里该条目（entry）的真实 ID：用于「从此处编辑」的树导航（navigate_tree） */
    val entryId: String? = null,
    val role: MessageRole,
    val content: String,
    val thinking: String? = null,
    val thinkingDurationSec: Int? = null,
    val toolCall: ToolCallInfo? = null,
    val mediaList: List<MediaAttachment> = emptyList(),
    val modelName: String? = null,
    val usageSummary: String? = null,
    /**
     * pi 的会话提示行（缓存未命中 / 预热计费 / 摘要计费 / 推理被丢弃）。
     *
     * 来自服务端消息上的 `transcriptNotices`，由 pi 自己的 `notices.*` 设置控制（默认全关），
     * 所以绝大多数会话这里是空的。文案已在 `TranscriptNoticeParsing` 里定稿。
     */
    val notices: List<String> = emptyList(),
    /**
     * pi 的条目标签（`pi.setLabel()`）：pi-web 0.25.0 起 `GET /api/sessions/{id}` 根级带回
     * `labels: { entryId: label }`，对齐 pi-web 的 `EntryLabelMark` 显示在消息上方。
     */
    val labels: List<String> = emptyList(),
    val timestamp: Long = System.currentTimeMillis(),
    val isStreaming: Boolean = false,
    /**
     * 这条 AGENT 气泡属于哪一条 pi assistant message（身份 = message.timestamp / id）。
     * 对齐 pi-web 的 streamingMessage：`message_start` 补发的整条快照要覆盖**同一条消息**，
     * 而不是在工具卡后面再追加一份正文。详见 [StreamingMessageMerge]。
     */
    val streamMessageId: String? = null
)

/**
 * 把被 Stop / 撤回（或压缩期间被 park）的排队消息还给输入框的一次请求。
 *
 * 为什么不用回调：`stopAgent` / `clearQueue` 的结果落在 MainActivity 的协程里，
 * 而输入框状态属于 ChatScreen；一个“请求状态 + 消费即清”的单向数据流比回调注册表
 * 更不会漏、也不会在会话切换后把内容塞进错会话的输入框。
 */
data class RecallToComposerRequest(
    val text: String = "",
    val images: List<ChatImageInput> = emptyList(),
    val id: String = java.util.UUID.randomUUID().toString()
)

enum class MessageRole {
    USER,
    AGENT,
    TOOL,
    SYSTEM
}

/**
 * 工具调用与审批卡片数据（对标 pi-web ToolCallBlock）
 */
data class ToolCallInfo(
    val toolCallId: String? = null,
    val toolName: String,
    val preview: String? = null,
    val command: String? = null,
    val fields: List<Pair<String, String>> = emptyList(),
    val output: String? = null,
    val mediaList: List<MediaAttachment> = emptyList(),
    val durationMs: Long = 0L,
    val isError: Boolean = false,
    val isRunning: Boolean = false,
    /** 长输出的临时文件路径（pi 的 fullOutputPath），可用它取完整输出 */
    val fullOutputPath: String? = null,
    /**
     * 长输出没能落盘的**原因**（pi 1.6.1 的 `fullOutputError`）。
     *
     * 有它且没有 `fullOutputPath` 时，截断的输出就是真拿不回来了；
     * 以前这种情况界面上只会默默少一段，看不出是「没截取」还是「取不到」。
     */
    val fullOutputError: String? = null
) {
    /**
     * 从工具入参里认出「这次操作的文件绝对路径」，用于手机端一键预览。
     * 只认 read/edit/write 这类明确带路径的工具，且必须以 / 或盘符开头，避免误判。
     */
    val filePath: String?
        get() {
            if (toolName !in PATH_TOOLS) return null
            val candidate = fields.firstOrNull { (k, _) ->
                k.equals("path", true) || k.equals("filePath", true) ||
                    k.equals("file_path", true) || k.equals("target", true)
            }?.second?.trim()?.trim('"') ?: return null
            val isAbs = candidate.startsWith("/") || WINDOWS_DRIVE_PATTERN.containsMatchIn(candidate)
            return candidate.takeIf { isAbs && it.isNotBlank() }
        }

    companion object {
        private val PATH_TOOLS = setOf("read", "edit", "write", "ls", "find", "grep")
        private val WINDOWS_DRIVE_PATTERN = Regex("^[A-Za-z]:[\\\\/]")
    }

    val formattedDuration: String?
        get() {
            if (durationMs < 100L) return null
            val seconds = durationMs / 1000.0
            if (seconds < 60.0) return String.format(Locale.US, "%.1fs", seconds)
            val totalSeconds = seconds.toLong()
            val minutes = totalSeconds / 60L
            val rem = totalSeconds % 60L
            if (minutes < 60L) return "${minutes}m ${rem}s"
            return "${minutes / 60L}h ${minutes % 60L}m ${rem}s"
        }
}

/**
 * SSE 实时流连接状态
 */
enum class SseConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING
}

/**
 * 扩展的 `extension_ui_request`（pi-web `lib/types.ts` 的 `ExtensionUiRequest`）。
 *
 * 分两类，判据是上游 `isBlockingExtensionUiRequest()`：
 *  - **阻塞式**（select / confirm / input / editor，以及未关闭、且不在桌面侧边栏的 custom）：
 *    扩展在等用户操作，会话就停在原地，包括 `session_start` 阶段。
 *  - **非阻塞式**（如 notify、setWidget、桌面侧边栏的 custom）：不需要回答。
 *
 * pi-web 只在事件流里发这些请求（`/api/agent/new` 可能先回包、对话框随后到），
 * 重连时会把仍然挂着的请求重放一遍，所以调用侧必须按 [id] 去重。
 */
data class ExtensionUiDialog(
    val id: String,
    /** select | confirm | input | editor | custom | notify | setStatus | setWidget | setTitle | set_editor_text */
    val method: String,
    val title: String = "",
    val message: String = "",
    val options: List<String> = emptyList(),
    val placeholder: String = "",
    val prefill: String = "",
    /** notify 的级别：info | warning | error */
    val notifyType: String = "",
    /**
     * 上游给的自动关闭时刻（epoch ms）；null = 一直等人回答。
     *
     * 到点后服务端会自己把请求按默认值结掉并推 `extension_ui_closed`（pi-web
     * `requestExtensionUi()` 的 `cleanup()`），手机端只负责把倒计时显示出来。
     */
    val expiresAt: Long? = null,
    /** custom 面板已被扩展自己关掉（不再阻塞会话） */
    val closed: Boolean = false,
    /** pi-web 的 `webCard.placement == "panel"` 表示不阻塞会话的桌面侧边栏卡片。 */
    val webCardPlacement: String = ""
) {
    /** 扩展在等用户回答（对齐上游 `isBlockingExtensionUiRequest`）。 */
    val isBlocking: Boolean
        get() = when (method) {
            METHOD_SELECT, METHOD_CONFIRM, METHOD_INPUT, METHOD_EDITOR -> true
            METHOD_CUSTOM -> !closed && webCardPlacement != "panel"
            else -> false
        }

    companion object {
        const val METHOD_SELECT = "select"
        const val METHOD_CONFIRM = "confirm"
        const val METHOD_INPUT = "input"
        const val METHOD_EDITOR = "editor"
        const val METHOD_CUSTOM = "custom"
        const val METHOD_NOTIFY = "notify"
    }
}

/**
 * SSE 推送事件结构（兼容 pi-web 全量事件流）
 */
data class AgentSseEvent(
    val type: String,
    val delta: String? = null,
    val text: String? = null,
    val content: String? = null,
    val thinking: String? = null,
    val tool: String? = null,
    val toolName: String? = null,
    val toolCallId: String? = null,
    val command: String? = null,
    val input: String? = null,
    val preview: String? = null,
    val output: String? = null,
    val mediaList: List<MediaAttachment> = emptyList(),
    val durationMs: Long? = null,
    val isError: Boolean = false,
    val error: String? = null,
    val done: Boolean = false,
    val aborted: Boolean = false,
    /**
     * 本轮以错误结束（pi-web 0.25.0 给 `agent_settled` / `prompt_done` 打的 `failed`）。
     * 完成通知据此写成「任务失败」，而不是「任务已完成」。
     */
    val failed: Boolean = false,
    /**
     * pi-web 0.27.0：`agent_settled` / `prompt_done` 成功结束时带回回复开头，
     * 完成通知据此展示摘要（对齐 pi-web / 推送的通知文案）。
     */
    val reply: String? = null,
    /** SSE `session_replaced`（扩展 `ctx.newSession()`）：本会话已被 `newSessionId` 取代 */
    val newSessionId: String? = null,
    val isStreaming: Boolean? = null,
    val phaseLabel: String? = null,
    val modelName: String? = null,
    val usageSummary: String? = null,
    val tokenStats: TokenStats? = null,
    val connectionState: String? = null,
    /** pi assistant message 的身份（message.timestamp / id），用于把正文写回同一条气泡。 */
    val messageId: String? = null,
    /**
     * 主代理本轮结束了，但还有子代理在跑（pi-web 给 `agent_settled` / `prompt_done` 打的标记，#1437）。
     * 此时只能收尾正文，不能震动/推送/标未读：“一整组代理干完”才算完成。
     */
    val subagentsActive: Boolean = false,
    /** SSE `queue_update`：服务端当前真实的排队消息（含压缩期间被 park 的） */
    val steering: List<String> = emptyList(),
    val followUp: List<String> = emptyList(),
    /** `extension_ui_request` 的载荷；其它事件为 null */
    val extensionUi: ExtensionUiDialog? = null,
    /** `extension_ui_closed` 要关掉的那个对话框 id */
    val extensionUiId: String? = null,
    /** SSE `connected` 握手时仍待处理的扩展请求。null 表示上游未提供清单。 */
    val pendingExtensionUiIds: Set<String>? = null
) {
    val effectiveText: String
        get() = delta ?: text ?: content ?: ""

    val effectiveToolName: String
        get() = tool ?: toolName ?: "bash"

    val effectiveCommand: String?
        get() = command ?: input
}

/**
 * 思考等级映射状态 (7 档：off, minimal, low, medium, high, xhigh, max)
 */
enum class ThinkingLevelMode {
    DEFAULT,   // 默认 (不在 map 中，跟随系统默认)
    DISABLED,  // 禁用 (map 中存 false)
    CUSTOM     // 自定义 (map 中存自定义字符串，如 "none", "xhigh", "max")
}

data class ThinkingLevelItem(
    val levelKey: String, // "off", "minimal", "low", "medium", "high", "xhigh", "max"
    val mode: ThinkingLevelMode = ThinkingLevelMode.DEFAULT,
    val customValue: String = ""
)

/**
 * 自定义 Header 键值对
 */
data class HeaderEntry(
    val id: String = java.util.UUID.randomUUID().toString(),
    val key: String = "",
    val value: String = ""
)

private val STANDARD_LEVELS = listOf("off", "minimal", "low", "medium", "high", "xhigh", "max")

private fun JsonElement?.asSafeString(fallback: String = ""): String {
    if (this == null || isJsonNull || !isJsonPrimitive) return fallback
    return runCatching { asString }.getOrDefault(fallback)
}

private fun JsonElement?.asSafeBoolean(fallback: Boolean = false): Boolean {
    if (this == null || isJsonNull || !isJsonPrimitive) return fallback
    return runCatching { asBoolean }.getOrDefault(fallback)
}

private fun JsonElement?.asSafeLong(fallback: Long = 0L): Long {
    if (this == null || isJsonNull || !isJsonPrimitive) return fallback
    return runCatching { asLong }.getOrDefault(fallback)
}

private fun JsonElement?.asSafeInt(fallback: Int = 0): Int {
    if (this == null || isJsonNull || !isJsonPrimitive) return fallback
    return runCatching { asInt }.getOrDefault(fallback)
}

private fun JsonElement?.asSafeDouble(fallback: Double = 0.0): Double {
    if (this == null || isJsonNull || !isJsonPrimitive) return fallback
    return runCatching { asDouble }.getOrDefault(fallback)
}

private fun JsonObject.setOrRemove(key: String, value: String?) {
    val trimmed = value?.trim().orEmpty()
    if (trimmed.isEmpty()) remove(key) else addProperty(key, trimmed)
}

/**
 * 1:1 对标 pi-web 的单个模型配置实体
 */
data class ModelConfigItem(
    val id: String,
    val name: String = "",
    val reasoning: Boolean = false,
    val hasVision: Boolean = false,
    val contextWindow: Long = ModelDefaults.DEFAULT_CONTEXT_WINDOW,
    val maxTokens: Long = 8192L,
    val costInput: Double = 0.0,
    val costOutput: Double = 0.0,
    val costCacheRead: Double = 0.0,
    val costCacheWrite: Double = 0.0,
    val apiOverride: String = "", // 空代表默认/跟随 Provider
    val headers: List<HeaderEntry> = emptyList(),
    val deepSeekThinkingCompat: Boolean = false,
    val developerRole: Boolean = false,
    val thinkingLevel: String = "",
    val thinkingLevelMap: List<ThinkingLevelItem> = defaultThinkingLevelMap(),
    /**
     * `samplingParams` 的 JSON 文本（pi-web 0.22.0）。空 = 未设置。
     * 保存前由 [SamplingParamsFields.validateAll] 拦住非法输入，所以这里可能装着用户正在敲的
     * 半截 JSON —— 它在保存之前不会影响 models.json。
     */
    val samplingParamsText: String = "",
    /** `samplingParamsByThinkingLevel` 的 JSON 文本，同样是用户正在编辑的草稿。 */
    val samplingParamsByLevelText: String = ""
) {
    companion object {
        fun defaultThinkingLevelMap(): List<ThinkingLevelItem> = listOf(
            ThinkingLevelItem("off"),
            ThinkingLevelItem("minimal"),
            ThinkingLevelItem("low"),
            ThinkingLevelItem("medium"),
            ThinkingLevelItem("high"),
            ThinkingLevelItem("xhigh"),
            ThinkingLevelItem("max")
        )
    }
}

/**
 * 1:1 对标 pi-web 的 Provider 配置实体
 */
data class ProviderConfigItem(
    val name: String,
    val displayName: String = "",
    val baseUrl: String = "",
    val apiKey: String = "",
    val api: String = "openai-completions",
    val headers: List<HeaderEntry> = emptyList(),
    val models: List<ModelConfigItem> = emptyList(),
    val isBuiltIn: Boolean = false
)

/**
 * models-config 与 JSON 双向解析转换器 (纯正对标 pi-web models.json 规范)
 */
object ModelConfigConverter {

    private val STANDARD_LEVELS = listOf("off", "minimal", "low", "medium", "high", "xhigh", "max")

    fun parseProvidersConfig(rootObj: JsonObject): List<ProviderConfigItem> {
        val providersObj = if (rootObj.has("providers") && rootObj.get("providers").isJsonObject) {
            rootObj.getAsJsonObject("providers")
        } else {
            rootObj
        }

        val resultList = mutableListOf<ProviderConfigItem>()
        for (providerKey in providersObj.keySet()) {
            val pElement = providersObj.get(providerKey)
            if (!pElement.isJsonObject) continue
            val pObj = pElement.asJsonObject

            val baseUrl = pObj.get("baseUrl").asSafeString()
            val apiKey = pObj.get("apiKey").asSafeString()
            val api = pObj.get("api").asSafeString("openai-completions")

            // 解析 Provider 级别的 headers
            val pHeaders = mutableListOf<HeaderEntry>()
            if (pObj.has("headers") && pObj.get("headers").isJsonObject) {
                val hObj = pObj.getAsJsonObject("headers")
                for (hKey in hObj.keySet()) {
                    pHeaders.add(HeaderEntry(key = hKey, value = hObj.get(hKey).asSafeString()))
                }
            }

            // 解析 Provider 下属的 models
            val modelsList = mutableListOf<ModelConfigItem>()
            if (pObj.has("models") && pObj.get("models").isJsonArray) {
                val modelsArr = pObj.getAsJsonArray("models")
                for (mElement in modelsArr) {
                    if (!mElement.isJsonObject) continue
                    val mObj = mElement.asJsonObject
                    val mId = mObj.get("id").asSafeString().trim()
                    if (mId.isEmpty()) continue

                    val mName = mObj.get("name").asSafeString()
                    val reasoning = mObj.get("reasoning").asSafeBoolean()

                    val hasVision = if (mObj.has("input") && mObj.get("input").isJsonArray) {
                        mObj.getAsJsonArray("input").any { it.isJsonPrimitive && it.asString == "image" }
                    } else false

                    val contextWindow = mObj.get("contextWindow").asSafeLong(ModelDefaults.DEFAULT_CONTEXT_WINDOW)
                        .takeIf { it > 0 } ?: ModelDefaults.DEFAULT_CONTEXT_WINDOW
                    val maxTokens = mObj.get("maxTokens").asSafeLong(8192L).takeIf { it > 0 } ?: 8192L

                    // 价格
                    var costInput = 0.0
                    var costOutput = 0.0
                    var costCacheRead = 0.0
                    var costCacheWrite = 0.0
                    if (mObj.has("cost") && mObj.get("cost").isJsonObject) {
                        val costObj = mObj.getAsJsonObject("cost")
                        costInput = costObj.get("input").asSafeDouble()
                        costOutput = costObj.get("output").asSafeDouble()
                        costCacheRead = costObj.get("cacheRead").asSafeDouble()
                        costCacheWrite = costObj.get("cacheWrite").asSafeDouble()
                    }

                    // api override
                    val apiOverride = mObj.get("api").asSafeString()

                    // headers
                    val mHeaders = mutableListOf<HeaderEntry>()
                    if (mObj.has("headers") && mObj.get("headers").isJsonObject) {
                        val hObj = mObj.getAsJsonObject("headers")
                        for (hKey in hObj.keySet()) {
                            mHeaders.add(HeaderEntry(key = hKey, value = hObj.get(hKey).asSafeString()))
                        }
                    }

                    // 兼容性
                    var deepSeekThinking = false
                    var developerRole = false
                    if (mObj.has("compat") && mObj.get("compat").isJsonObject) {
                        val compatObj = mObj.getAsJsonObject("compat")
                        deepSeekThinking = compatObj.get("supportsThinking").asSafeBoolean()
                        developerRole = compatObj.get("developerRole").asSafeBoolean()
                    }

                    val thinkingLevel = mObj.get("thinkingLevel").asSafeString()
                    // pi-web 0.22.0：采样参数的原文（对象缩进展示、字符串原样保留）
                    val samplingParamsText = SamplingParamsFields.format(mObj.get(SamplingParamsFields.KEY))
                    val samplingParamsByLevelText = SamplingParamsFields.format(mObj.get(SamplingParamsFields.BY_LEVEL_KEY))

                    // 思考等级映射
                    val levelMapItems = mutableListOf<ThinkingLevelItem>()
                    val rawLevelMap = if (mObj.has("thinkingLevelMap") && mObj.get("thinkingLevelMap").isJsonObject) {
                        mObj.getAsJsonObject("thinkingLevelMap")
                    } else null

                    for (lvl in STANDARD_LEVELS) {
                        if (rawLevelMap != null && rawLevelMap.has(lvl)) {
                            val elem = rawLevelMap.get(lvl)
                            if (elem.isJsonPrimitive) {
                                val prim = elem.asJsonPrimitive
                                if (prim.isBoolean && !prim.asBoolean) {
                                    levelMapItems.add(ThinkingLevelItem(lvl, ThinkingLevelMode.DISABLED, ""))
                                } else if (prim.isString) {
                                    levelMapItems.add(ThinkingLevelItem(lvl, ThinkingLevelMode.CUSTOM, prim.asString))
                                } else {
                                    levelMapItems.add(ThinkingLevelItem(lvl, ThinkingLevelMode.DEFAULT, ""))
                                }
                            } else {
                                levelMapItems.add(ThinkingLevelItem(lvl, ThinkingLevelMode.DEFAULT, ""))
                            }
                        } else {
                            levelMapItems.add(ThinkingLevelItem(lvl, ThinkingLevelMode.DEFAULT, ""))
                        }
                    }

                    modelsList.add(
                        ModelConfigItem(
                            id = mId,
                            name = mName,
                            reasoning = reasoning,
                            hasVision = hasVision,
                            contextWindow = contextWindow,
                            maxTokens = maxTokens,
                            costInput = costInput,
                            costOutput = costOutput,
                            costCacheRead = costCacheRead,
                            costCacheWrite = costCacheWrite,
                            apiOverride = apiOverride,
                            headers = mHeaders,
                            deepSeekThinkingCompat = deepSeekThinking,
                            developerRole = developerRole,
                            thinkingLevel = thinkingLevel,
                            thinkingLevelMap = levelMapItems,
                            samplingParamsText = samplingParamsText,
                            samplingParamsByLevelText = samplingParamsByLevelText
                        )
                    )
                }
            }

            resultList.add(
                ProviderConfigItem(
                    name = providerKey,
                    displayName = providerKey,
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    api = api,
                    headers = pHeaders,
                    models = modelsList,
                    isBuiltIn = false
                )
            )
        }
        return resultList
    }

    /**
     * 把界面上的 Provider 列表写回 models.json。
     *
     * 关键约束：**没建模的字段也必须原样留着**。pi 的 models.json 还有本 App 不画的字段——
     * 单模型 `baseUrl`、`compat.forceAdaptiveThinking`、`inputLimits.images.resize.maxBytes`、
     * provider 级 `compat`/`oauth`/`authHeader`、`modelOverrides` 里的其他键……以前的实现
     * 对自定义 provider 是「整段重建」，用户用手机改一个上下文窗口并保存，就把 PC 上配的
     * 这些字段全部抹掉了。
     *
     * 删除与改名不需要特殊处理：输出里的 providers/models 完全由本次列表重建，
     * 列表里不再存在的 provider 或 model 自然消失；新建的同名条目会从既有条目继承字段。
     */
    fun serializeProvidersConfig(providers: List<ProviderConfigItem>, existingRoot: JsonObject? = null): JsonObject {
        val root = existingRoot?.deepCopy() ?: JsonObject()
        val existingProviders = root.get("providers")?.takeIf { it.isJsonObject }?.asJsonObject
        val providersObj = JsonObject()

        for (provider in providers) {
            val pKey = provider.name.trim()
            if (pKey.isEmpty()) continue

            // 以磁盘上同 id 的既有条目为底，而不是从空对象开始重建
            val existingP = existingProviders?.get(pKey)?.takeIf { it.isJsonObject }?.asJsonObject?.deepCopy()
                ?: JsonObject()

            if (provider.isBuiltIn) {
                // 内置提供商（如 deepseek、openai 等）：
                // 严禁将 models 数组或空 baseUrl 写入 models.json，防止破坏 pi 核心对官方模型的内置解析；
                // 若用户对某个模型做了参数微调（如 contextWindow/maxTokens），无损记录在 modelOverrides 中。
                val overridesObj = existingP.get("modelOverrides")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?: JsonObject()

                for (m in provider.models) {
                    val mId = m.id.trim()
                    if (mId.isEmpty()) continue
                    val mOverride = overridesObj.get(mId)?.takeIf { it.isJsonObject }?.asJsonObject
                        ?: JsonObject()
                    if (m.contextWindow > 0) mOverride.addProperty("contextWindow", m.contextWindow)
                    if (m.maxTokens > 0) mOverride.addProperty("maxTokens", m.maxTokens)
                    if (mOverride.size() > 0) {
                        overridesObj.add(mId, mOverride)
                    }
                }

                // 防御：绝不因为「内置」就把 models.json 里声明的 models 数组删掉。
                // 有 baseUrl + models 数组就是 models.json 里的自定义声明（即使 auth.json 里也有同名 key，
                // 例如 codywon）；删了 pi 就解析不到这些模型，模型管理里整家供应商看起来被清空。
                // pi 只在「没有 baseUrl 却有 models 数组」时才需要清理，那一步由 sanitizeAndHealModelsConfig 负责。
                if (existingP.get("baseUrl").asSafeString().isBlank()) {
                    existingP.remove("models")
                }
                if (overridesObj.size() > 0) {
                    existingP.add("modelOverrides", overridesObj)
                }
                // 既有条目里的 baseUrl / headers / compat 等（代理配置）必须原样保留：
                // 以前只在 overrides 非空时才写回，改一个模型参数前会顺手删掉用户的代理地址。
                if (existingP.size() > 0) {
                    providersObj.add(pKey, existingP)
                }
                continue
            }

            val pObj = existingP
            pObj.setOrRemove("baseUrl", provider.baseUrl)
            pObj.setOrRemove("apiKey", provider.apiKey)
            pObj.setOrRemove("api", provider.api)

            // Provider 级别 headers
            val validPHeaders = provider.headers.filter { it.key.isNotBlank() }
            if (validPHeaders.isNotEmpty()) {
                val hObj = JsonObject()
                for (h in validPHeaders) {
                    hObj.addProperty(h.key.trim(), h.value)
                }
                pObj.add("headers", hObj)
            } else {
                pObj.remove("headers")
            }

            // models：按 id 与既有条目合并（保留未建模字段），列表里没有的模型即删除
            val existingModelsById = existingP.get("models")?.takeIf { it.isJsonArray }?.asJsonArray
                ?.mapNotNull { el ->
                    val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                        ?.lowercase(Locale.ROOT) ?: return@mapNotNull null
                    id to obj
                }?.toMap().orEmpty()

            val modelsArr = JsonArray()
            for (m in provider.models) {
                val mId = m.id.trim()
                if (mId.isEmpty()) continue

                val mObj = existingModelsById[mId.lowercase(Locale.ROOT)]?.deepCopy() ?: JsonObject()
                mObj.addProperty("id", mId)
                mObj.setOrRemove("name", m.name)
                if (m.reasoning) mObj.addProperty("reasoning", true) else mObj.remove("reasoning")

                // input
                val inputArr = JsonArray()
                inputArr.add("text")
                if (m.hasVision) {
                    inputArr.add("image")
                }
                mObj.add("input", inputArr)

                // contextWindow & maxTokens 真实写入！
                mObj.addProperty("contextWindow", m.contextWindow)
                mObj.addProperty("maxTokens", m.maxTokens)

                // 价格 (cost)：沿用既有 cost 对象，保留上游可能写入的其他键
                val costObj = mObj.get("cost")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
                costObj.addProperty("input", m.costInput)
                costObj.addProperty("output", m.costOutput)
                costObj.addProperty("cacheRead", m.costCacheRead)
                costObj.addProperty("cacheWrite", m.costCacheWrite)
                mObj.add("cost", costObj)

                // api override
                val apiOverride = m.apiOverride.trim()
                if (apiOverride.isNotBlank() && apiOverride != "none" && apiOverride != "— 默认 / none —") {
                    mObj.addProperty("api", apiOverride)
                } else {
                    mObj.remove("api")
                }

                // headers
                val validMHeaders = m.headers.filter { it.key.isNotBlank() }
                if (validMHeaders.isNotEmpty()) {
                    val hObj = JsonObject()
                    for (h in validMHeaders) {
                        hObj.addProperty(h.key.trim(), h.value)
                    }
                    mObj.add("headers", hObj)
                } else {
                    mObj.remove("headers")
                }

                // compat：只改界面能表达的两个开关，其余键（如 forceAdaptiveThinking）原样保留
                val compatObj = mObj.get("compat")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
                if (m.deepSeekThinkingCompat) compatObj.addProperty("supportsThinking", true)
                else compatObj.remove("supportsThinking")
                if (m.developerRole) compatObj.addProperty("developerRole", true)
                else compatObj.remove("developerRole")
                if (compatObj.size() > 0) {
                    mObj.add("compat", compatObj)
                } else {
                    mObj.remove("compat")
                }

                mObj.setOrRemove("thinkingLevel", m.thinkingLevel)

                // thinkingLevelMap：标准档位由界面决定，非标准键原样保留
                val levelMapObj = mObj.get("thinkingLevelMap")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?: JsonObject()
                for (lvl in STANDARD_LEVELS) {
                    levelMapObj.remove(lvl)
                }
                for (item in m.thinkingLevelMap) {
                    when (item.mode) {
                        ThinkingLevelMode.DISABLED -> levelMapObj.addProperty(item.levelKey, false)
                        ThinkingLevelMode.CUSTOM -> {
                            if (item.customValue.isNotBlank()) {
                                levelMapObj.addProperty(item.levelKey, item.customValue.trim())
                            }
                        }
                        ThinkingLevelMode.DEFAULT -> {} // 不写入
                    }
                }
                if (levelMapObj.size() > 0) {
                    mObj.add("thinkingLevelMap", levelMapObj)
                } else {
                    mObj.remove("thinkingLevelMap")
                }

                // 采样参数：空输入 = 删掉这个键；否则写入用户给的对象（非法文本在保存前就被拦下）
                SamplingParamsFields.apply(mObj, SamplingParamsFields.KEY, m.samplingParamsText)
                SamplingParamsFields.apply(mObj, SamplingParamsFields.BY_LEVEL_KEY, m.samplingParamsByLevelText)

                modelsArr.add(mObj)
            }

            pObj.add("models", modelsArr)
            providersObj.add(pKey, pObj)
        }

        root.add("providers", providersObj)
        // 移除可能造成破坏的顶层残留
        root.remove("config")
        return root
    }

    /**
     * 将 models.json (rootObj)、凭据库状态 (authStates) 以及动态目录模型 (catalogModels)
     * 规范化合并为完整的 Provider 配置列表 (ProviderConfigItem 列表)。
     *
     * @param catalogModels 网关 `/api/models` 的模型列表；`null` 表示目录未知（例如离线冷启动
     *   且从未成功同步过），此时内置 Provider 的模型列表为空，绝不凭空伪造模型。
     */
    fun combineProviders(
        rootObj: JsonObject?,
        authStates: Map<String, ProviderAuthState>,
        catalogModels: List<ModelInfo>?
    ): List<ProviderConfigItem> {
        val rootProviders = if (rootObj != null && rootObj.has("providers") && rootObj.get("providers").isJsonObject) {
            rootObj.getAsJsonObject("providers")
        } else {
            rootObj
        }
        val customProviders = rootObj?.let { parseProvidersConfig(it) } ?: emptyList()

        /**
         * models.json 里自己声明了 `models` 数组的 provider = **自定义 provider**。
         *
         * 关键：`apiKeyProviders` 把「在 auth.json 里存了 key 的 provider」也算进 configured，
         * 于是 codywon 这类自定义端点（models.json 里声明了 baseUrl + models，同时 auth.json 也有 key）
         * 以前会被判成内置 provider；内置保存路径会把 `models` 数组删掉，pi 就再也解析不到它的模型。
         * 2026-11-01 的 P0（改 deepseek 参数后 codywon 全系模型消失）就是这么发生的。
         */
        fun declaresModelsArray(name: String): Boolean {
            val entry = rootProviders?.entrySet()
                ?.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
                ?.takeIf { it.isJsonObject }?.asJsonObject ?: return false
            val arr = entry.get("models")?.takeIf { it.isJsonArray }?.asJsonArray ?: return false
            return arr.size() > 0
        }

        val builtInProviders = mutableListOf<ProviderConfigItem>()
        for ((_, state) in authStates) {
            if (!state.configured) continue
            // 自己声明了 models 数组的 provider 一律按自定义处理（见 declaresModelsArray）
            if (declaresModelsArray(state.providerId)) continue

            // 检查 models.json 里是否已存在该内置提供商的配置（例如配置了自定义 baseUrl、headers 或 modelOverrides）
            val existingCustom = customProviders.firstOrNull { it.name.equals(state.providerId, ignoreCase = true) }
            val pObj = rootProviders?.get(state.providerId)?.takeIf { it.isJsonObject }?.asJsonObject
                ?: rootProviders?.entrySet()?.firstOrNull { it.key.equals(state.providerId, ignoreCase = true) }?.value?.takeIf { it.isJsonObject }?.asJsonObject
            val overridesObj = pObj?.get("modelOverrides")?.takeIf { it.isJsonObject }?.asJsonObject

            val provModels = catalogModels
                ?.filter { it.provider.equals(state.providerId, ignoreCase = true) }
                ?.map { mi ->
                    val mOverride = overridesObj?.get(mi.id)?.takeIf { it.isJsonObject }?.asJsonObject
                    val cw = mOverride?.get("contextWindow").asSafeLong().takeIf { it > 0 }
                        ?: mi.contextWindow.takeIf { it > 0 }
                        ?: 128000L
                    val mt = mOverride?.get("maxTokens").asSafeLong().takeIf { it > 0 }
                        ?: mi.maxTokens.takeIf { it > 0 }
                        ?: 8192L
                    val reasoning = mOverride?.get("reasoning")?.let { it.asSafeBoolean(mi.supportsThinking) }
                        ?: mi.supportsThinking
                    val name = mOverride?.get("name").asSafeString().takeIf { it.isNotBlank() }
                        ?: mi.displayName.ifBlank { mi.id }

                    ModelConfigItem(
                        id = mi.id,
                        name = name,
                        reasoning = reasoning,
                        hasVision = mi.hasVision,
                        contextWindow = cw,
                        maxTokens = mt
                    )
                } ?: emptyList()

            // 如果用户在 models.json 里配置了该内置提供商的 baseUrl 或 headers（例如代理）：
            // 保留其自定义的 baseUrl/headers，但标记为 isBuiltIn = true，并挂载官方目录模型
            val baseUrl = existingCustom?.baseUrl ?: pObj?.get("baseUrl").asSafeString()
            val headers = existingCustom?.headers ?: emptyList()
            val api = existingCustom?.api?.ifBlank { "openai-completions" } ?: "openai-completions"

            builtInProviders.add(
                ProviderConfigItem(
                    name = state.providerId,
                    displayName = state.displayName.ifBlank { state.providerId },
                    baseUrl = baseUrl,
                    apiKey = existingCustom?.apiKey ?: "",
                    api = api,
                    headers = headers,
                    models = provModels,
                    isBuiltIn = true
                )
            )
        }

        // 过滤掉已被内置提供商合并项替换的自定义条目（只删真正合并成内置的那些，不能按 auth 状态一刀切）
        val pureCustom = customProviders.filter { cp ->
            builtInProviders.none { it.name.equals(cp.name, ignoreCase = true) }
        }

        return pureCustom + builtInProviders
    }
}

/**
 * 凭据库状态 (GET /api/auth/providers) 的编解码。
 *
 * 读取接口与本地磁盘缓存共用同一套字段定义，避免两处解析各写一份而悄悄走样。
 */
object ProviderAuthStateSerializer {
    fun serialize(states: Map<String, ProviderAuthState>): String {
        val arr = JsonArray()
        for (state in states.values) {
            val obj = JsonObject().apply {
                addProperty("id", state.providerId)
                addProperty("displayName", state.displayName)
                addProperty("configured", state.configured)
                state.source?.let { addProperty("source", it) }
                addProperty("modelCount", state.modelCount)
                addProperty("supportsOAuth", state.supportsOAuth)
            }
            arr.add(obj)
        }
        return JsonObject().apply { add("apiKeyProviders", arr) }.toString()
    }

    fun parse(jsonString: String): Map<String, ProviderAuthState>? {
        val json = runCatching { JsonParser.parseString(jsonString).asJsonObject }.getOrNull() ?: return null
        val arr = json.get("apiKeyProviders")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyMap()
        val result = mutableMapOf<String, ProviderAuthState>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val id = o.get("id").asSafeString().trim()
            if (id.isBlank()) continue
            val displayName = o.get("displayName").asSafeString().trim().ifBlank { id }
            val supportsOAuth = o.get("supportsOAuth").asSafeBoolean()
            result[id.lowercase()] = ProviderAuthState(
                providerId = id,
                displayName = displayName,
                configured = o.get("configured").asSafeBoolean(),
                source = o.get("source")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString,
                modelCount = o.get("modelCount").asSafeInt(),
                supportsOAuth = supportsOAuth
            )
        }
        return result
    }
}
