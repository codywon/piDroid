package com.pi.app.ui.chat

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.MediaController
import android.widget.VideoView
import java.io.ByteArrayInputStream
import com.pi.app.data.storage.FileDownloader
import com.pi.app.network.AuthScope
import com.pi.app.ui.files.FilePreviewDataSource
import com.pi.app.ui.files.OfficePreview
import com.pi.app.ui.files.RemoteFilePreviewLoader
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import com.pi.app.data.storage.AppPreferences
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.pi.app.data.model.*
import com.pi.app.ui.components.FileLinks
import com.pi.app.ui.components.LocalMediaGatewayConfig
import com.pi.app.ui.components.LocalMediaViewport
import com.pi.app.ui.components.MediaViewportState
import com.pi.app.ui.components.MarkdownRenderer
import com.pi.app.ui.components.MessageSegment
import com.pi.app.ui.components.QuotedSession
import com.pi.app.ui.components.SessionReferenceBlocks
import com.pi.app.ui.components.MediaAttachmentGallery
import com.pi.app.ui.components.MediaGatewayConfig
import com.pi.app.ui.components.SvgWebViewCanvas
import com.pi.app.data.model.ToolPreset
import com.pi.app.prompt.PromptEnhancementCapability
import com.pi.app.prompt.PromptEnhancementContextMessage
import com.pi.app.prompt.PromptEnhancementEnvironment
import com.pi.app.prompt.PromptEnhancementException
import com.pi.app.prompt.PromptEnhancementRequest
import com.pi.app.prompt.PromptEnhancementResult
import com.pi.app.prompt.PromptEnhancementRules
import com.pi.app.prompt.PromptEnhancementTarget
import com.pi.app.prompt.PromptEnhancementTicket
import com.pi.app.prompt.PromptEnhancementUndoState
import com.pi.app.ui.git.GitChangesFullScreen
import com.pi.app.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

/**
 * 系统状态卡片标题的 Markdown 前缀（`#`、`>`、`*`、`-`、空白）。
 *
 * 顶层常量：流式输出时 `remember(item.content, …)` 每来一个 token 就重算一次，
 * 内联写法的 `Regex(...)` 相当于每个 token 都 `Pattern.compile` 一遭。
 */
private val SYSTEM_CARD_TITLE_PREFIX_CHARS = Regex("^[#>*\\-\\s]+")

/** 思考折叠行预览里抹掉的 Markdown 装饰字符。同样是流式热路径，见上。 */
private val THINKING_PREVIEW_NOISE_CHARS = Regex("[#*_>`~]")

data class ChatAttachment(
    val name: String,
    /** 本地选中的 Uri；从历史消息回填的内联图片为 null */
    val uri: Uri? = null,
    val isImage: Boolean,
    /**
     * 历史消息里内联的图片（pi 的 base64 image content block）。
     * 对标 pi-web 的 `replaceMessage` → `getUserMessageDraftImages(message)`：
     * 点「从此处编辑」时把那条提问当时附带的图片一并回填进输入框。
     */
    val inlineMimeType: String? = null,
    val inlineBase64: String? = null
)

data class PromptTimelineEntry(
    val orderNumber: Int,
    val messageIndex: Int,
    val id: String,
    val content: String,
    val timestamp: Long
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    sessionId: String = "",
    sessionTitle: String = "",
    /** 会话工作目录（绝对路径）：Markdown 里的相对链接按它换算成本机文件路径 */
    sessionCwd: String = "",
    currentProject: String,
    projects: List<ProjectInfo> = emptyList(),
    selectedModel: ModelInfo,
    /**
     * 当前模型的 provider：**仅当同一个模型 id 同时还挂在其他供应商下时**才传。
     *
     * 例：`deepseek-flash` 在 codywon 和 deepseek 各有一份，胶囊只写模型名根本分不出
     * 用的是哪一家，用户只能认为「切了没生效 / 又串回去了」。歧义时才拼上 provider。
     */
    modelProviderLabel: String? = null,
    thinkingLevel: ThinkingLevel,
    tokenStats: TokenStats,
    messages: List<ChatItem>,
    /** PC 端游标翻页拉回来的更早记录（严格早于 [messages]，由外层 prepend） */
    olderMessages: List<ChatItem> = emptyList(),
    /** 服务端是否还有更早的记录可以继续翻页 */
    hasEarlierOnServer: Boolean = false,
    /** 服务端统计的「更早但未加载的回合数」（pi 的 context.turnsBefore） */
    earlierTurnCount: Int = 0,
    isLoadingOlder: Boolean = false,
    onLoadOlder: () -> Unit = {},
    isAgentBusy: Boolean,
    agentPhaseLabel: String? = null,
    /** 首屏历史正在从 PC 拉取（只用于画骨架，不向用户展示具体状态文案） */
    isLoadingSessionHistory: Boolean = false,
    sseState: SseConnectionState = SseConnectionState.CONNECTED,
    /**
     * 事件流最后一条事件的时间戳（0 = 从未收到），**以 lambda 形式传入**。
     *
     * 为什么不能直接传 `Long`：`lastSseActivityAt` 在流式期间**每个 token 都会变**，
     * 而它只在用户点开 Token 监控弹窗时才被读一次。传值的话，MainAppNav 会因这个
     * 状态变化而重组 → 参数变更 → 连带 4200 行的 `ChatScreen` 全屏大重组，每来一个
     * SSE 事件就发生一次。传成 lambda 后，读取被推到 `SyncHealthRow` 内部
     * （它本来就有 1s ticker 负责让“事件 Ns 前”跟着走）。
     */
    streamLastEventAtMs: () -> Long = { 0L },
    /** 最后一次成功会话快照的时间戳（0 = 从未成功） */
    lastSnapshotAtMs: Long = 0L,
    queuedMessages: List<QueuedMessage> = emptyList(),
    compactionRecords: List<com.pi.app.data.model.CompactionRecord> = emptyList(),
    branchTreeNodes: List<com.pi.app.data.model.BranchTreeNode> = emptyList(),
    activeLeafId: String? = null,
    onNavigateToEntry: (String) -> Unit = {},
    isCompacting: Boolean = false,
    isPinned: Boolean = false,
    onBack: () -> Unit,
    onRefreshSession: () -> Unit = {},
    onProjectSwitch: (ProjectInfo) -> Unit = {},
    onOpenModelSheet: () -> Unit,
    onOpenThinkingSheet: () -> Unit = {},
    onCompactContext: () -> Unit,
    /**
     * 停止正在进行的压缩（pi 的 `{"type":"abort_compaction"}`）。
     *
     * 对齐 pi-web：压缩中压缩按钮就地变成「停止压缩」，而不是给请求加超时。
     */
    onAbortCompaction: () -> Unit = {},
    onStopAgent: () -> Unit,
    onTogglePin: () -> Unit = {},
    onAutoGenerateTitle: () -> Unit = {},
    onExportSession: () -> Unit = {},
    onRenameSession: (String) -> Unit = {},
    /**
     * 提示词增强：当前网关能力 + 目标连接/模型。
     *
     * `target` 为 null（旧网关或直连 pi-web）时入口整体隐藏 —— 不给一个点下去
     * 必然失败的按钮。
     */
    promptEnhancementTarget: PromptEnhancementTarget? = null,
    promptEnhancementCapability: PromptEnhancementCapability? = null,
    /** 发起一次增强；网络调用在 Activity 侧，协程取消会真正断掉连接 */
    onEnhancePrompt: suspend (PromptEnhancementRequest) -> Result<PromptEnhancementResult> = {
        Result.failure(PromptEnhancementException("ENHANCEMENT_UNAVAILABLE", "未接入提示词增强"))
    },
    /** 读取一次 bash 的完整输出（GET /api/agent/{id}/bash-output?path=） */
    onLoadBashOutput: suspend (String) -> Result<String> = { Result.success("") },
    /** 文件元信息 + 文本内容 + 原始字节（图片预览） */
    onLoadFileMeta: suspend (String) -> Result<FileMeta> = { Result.failure(Exception("未接入")) },
    onLoadFileText: suspend (String) -> Result<String> = { Result.success("") },
    /** 分块续读：GET /api/files/<path>?type=read&offset=（pi-web 一次最多 256KB） */
    onLoadFileTextChunk: suspend (String, Long) -> Result<FileTextChunk> =
        { _, _ -> Result.failure(Exception("未接入")) },
    /** Word 预览 HTML：GET /api/files/<path>?type=preview（服务端 mammoth 转换） */
    onLoadFilePreviewHtml: suspend (String) -> Result<String> =
        { Result.failure(Exception("未接入")) },
    /** 把文件落到手机缓存（交给 WPS / 系统阅读器打开） */
    onDownloadFileToCache: suspend (String) -> Result<java.io.File> =
        { Result.failure(Exception("未接入")) },
    /** 媒体播放源：URL + 鉴权头（MediaPlayer / VideoView 自己发请求） */
    onResolveFileSource: (String) -> FilePlaybackSource? = { null },
    onLoadFileBytes: suspend (String) -> Result<ByteArray> = { Result.failure(Exception("未接入")) },
    onWatchFileChanges: ((String) -> kotlinx.coroutines.flow.Flow<Unit>)? = null,
    /** 读取工作目录的 git 变更（GET /api/git/status?cwd=） */
    onLoadGitStatus: suspend () -> Result<GitStatusResult> = { Result.success(GitStatusResult()) },
    /** 读取单个文件的 diff（GET /api/git/diff?cwd=&path=） */
    onLoadGitDiff: suspend (String) -> Result<GitDiffResult> = { Result.success(GitDiffResult()) },
    /** 读取斜杠命令列表（pi 的 agent get_commands：扩展命令 / prompt 模板 / 技能） */
    onLoadCommands: suspend () -> Result<List<SlashCommand>> = { Result.success(emptyList()) },
    /** 读取扩展斜杠命令的参数补全（pi-web 0.20.0 get_argument_completions） */
    onGetArgumentCompletions: (suspend (commandName: String, prefix: String) -> Result<List<SlashArgumentCompletion>>)? = null,
    /**
     * 扩展的阻塞式对话框（pi-web `extension_ui_request`）。
     *
     * 扩展可能在任意时刻发问，`session_start` 阶段也一样 —— 那时会话还没有任何消息，
     * 界面除了这个对话框什么都没有，所以必须由聊天页兜住。
     */
    extensionUiDialog: ExtensionUiDialog? = null,
    isWaitingForDesktopExtension: Boolean = false,
    /**
     * 回答对话框：`value`（select / input / editor）、`confirmed`（confirm）、
     * `cancelled`（用户关掉不答）。三者互斥，按方法取用。
     */
    onExtensionUiRespond: (ExtensionUiDialog, String?, Boolean?, Boolean) -> Unit =
        { _, _, _, _ -> },
    /** 把文件真上传到 PC 的工作目录（pi 的 /api/files?type=upload），返回成功上传的文件名 */
    onUploadFiles: suspend (List<UploadFileInput>) -> Result<UploadFilesResult> = { Result.success(UploadFilesResult()) },
    /**
     * 发送消息。
     * @param editEntryId 非空时表示「从此处编辑」待回退的条目 ID（对标 pi-web 的 editEntryId）：
     *        发送前会先 navigate_tree 切换会话树分支，再发 prompt。
     * @param onSubmissionRejected 服务端明确拒收、或对账确认没送达时回调：
     *        把这次提交的正文、附件与编辑态原样还给输入框（对标 pi-web 的 restoreSubmission）。
     */
    onSendMessage: (String, List<ChatImageInput>, String?, (() -> Unit)?) -> Unit,
    onSendSteer: (String, List<ChatImageInput>) -> Unit,
    onSendFollowUp: (String, List<ChatImageInput>) -> Unit,
    onClearQueue: () -> Unit,
    /**
     * 被 Stop / 撤回退回的排队消息：ChatScreen 消费一次后调 [onRecallConsumed] 清空。
     * 消费即清的单向数据流，避开回调注册那套时序坑。
     */
    recallRequest: RecallToComposerRequest? = null,
    onRecallConsumed: () -> Unit = {},
    /**
     * 新会话的默认权限档。与 [com.pi.app.data.storage.AppPreferences.defaultToolPreset] 一致取 `full`：
     * 上游 pi-web 的缺省是 `configured`（见该字段的注释），这里是有意的本机默认，
     * 前提是 PC 端 `settings.json` 的 `defaultTools` 已显式列出同样 7 个内置工具。
     */
    currentToolPreset: ToolPreset = ToolPreset.FULL,
    onToolPresetChange: (ToolPreset) -> Unit = {},
    /**
     * 每次切权限/会话被服务端重建都 +1：斜杠命令清单是从旧会话拉来的，
     * 重建后（尤其是跨过「仅聊天」边界）必须作废重拉（pi-web 同样 clearSlashCommands）。
     */
    commandsRevision: Int = 0,
    /**
     * 读取本会话的工具定义（agent `get_tools`）。传 null 表示没有会话可问，
     * 此时权限面板里不会出现「查看工具定义」入口。
     */
    onLoadToolDefinitions: (suspend () -> Result<List<ToolDefinition>>)? = null,
    onForkFromMessage: ((ChatItem) -> Unit)? = null,
    /** 非空时弹「目录没了，换个目录 Fork 继续」对话框（pi-web 0.18.0 的 fork `{cwd}`） */
    forkIntoCwdOffer: ForkIntoCwdOffer? = null,
    onForkIntoCwd: ((ForkIntoCwdOffer, String) -> Unit)? = null,
    onDismissForkIntoCwd: () -> Unit = {},
    mediaGatewayConfig: MediaGatewayConfig = MediaGatewayConfig()
) {
    CompositionLocalProvider(LocalMediaGatewayConfig provides mediaGatewayConfig) {
    // 监听系统物理/手势返回：向左滑动时退回会话列表，而非直接退出应用
    BackHandler { onBack() }

    val theme = LocalAppTheme.current
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    // 未发送的内容按会话持久化：切换深色模式、改系统字号、被系统回收进程后，
    // 输入框里的文字不会消失（这些场景都会重建 Activity，remember 里的状态会清零）。
    val draftPrefs = remember(context) { AppPreferences(context) }
    var inputText by remember(sessionId) {
        mutableStateOf(if (sessionId.isBlank()) "" else draftPrefs.getSessionDraft(sessionId))
    }

    // ── 提示词增强状态 ───────────────────────────────────────────────
    // 目标/能力任一缺失就不展示入口（旧网关、直连 pi-web、服务端关闭）。
    val enhancementEnabled = promptEnhancementTarget != null &&
        promptEnhancementCapability?.available == true
    /**
     * 增强目标（连接 + 模型）必须**粘住最后一次的有效值**。
     *
     * 它同时是下面所有 remember 的 key 和「换目标就取消在飞请求」的触发条件。
     * 若直接取 `promptEnhancementTarget`，一次能力探测失败（ping 超时 / 网络抖动）
     * 就会让它变成 null，于是：
     * 1) LaunchedEffect 重跑 → 正在飞的增强被 cancel；
     * 2) 服务端看到连接断开 → 回 499（客户端表现为「增强失败 (HTTP 499)」）；
     * 3) 即使请求侥幸成功，modelKey 变成空串也会让 canApply 拒绝回填。
     * 用户点了魔棒什么都没改却「莫名其妙报错」，根因就在这里。
     */
    var stickyTarget by remember(sessionId) {
        mutableStateOf(promptEnhancementTarget)
    }
    LaunchedEffect(promptEnhancementTarget) {
        // 只有拿到新的有效目标才覆盖；能力探测抖动（target 变 null）不清空，
        // 否则回填会因 modelKey 变成空串而被 canApply 拒绝。
        promptEnhancementTarget?.let { stickyTarget = it }
    }
    val enhancementConnectionKey = stickyTarget?.connectionKey
    val enhancementModelKey = stickyTarget?.modelKey ?: ""
    // 修订号只用于「请求是否过期」判定，不是业务数据。
    var draftRevision by remember(sessionId, enhancementConnectionKey) { mutableStateOf(0L) }
    var branchRevision by remember(sessionId, enhancementConnectionKey) { mutableStateOf(0L) }
    var isEnhancing by remember(sessionId, enhancementConnectionKey) { mutableStateOf(false) }
    var activeEnhanceRequestId by remember(sessionId, enhancementConnectionKey) { mutableStateOf<String?>(null) }
    var enhancementUndo by remember(sessionId, enhancementConnectionKey) {
        mutableStateOf(
            draftPrefs.getSessionDraftUndo(sessionId)
                ?.takeIf { it.connectionKey == enhancementConnectionKey }
        )
    }
    // Job 故意**不**按会话重建：切会话时要能取消上一个会话遗留的在飞请求，
    // 否则旧请求会继续占用服务端生成名额（回填本身已被修订号拦住）。
    val enhanceJobHolder = remember { mutableStateOf<Job?>(null) }
    /** 当前待从此处编辑并切分支的消息条目 ID（对标 pi-web 的 editEntryId）：发送时切分支 */
    var editingEntryId by remember(sessionId) { mutableStateOf<String?>(null) }
    // 只有「换会话 / 换连接」才该取消在飞请求；能力探测的抖动不算换连接。
    LaunchedEffect(sessionId, enhancementConnectionKey) {
        enhanceJobHolder.value?.cancel()
        enhanceJobHolder.value = null
    }
    LaunchedEffect(sessionId, inputText, enhancementUndo) {
        if (sessionId.isBlank()) return@LaunchedEffect
        // 防抖：连续打字时不要每个字符都写一次 SharedPreferences
        delay(400)
        // 草稿与撤销快照写进同一次提交，避免两条写互相覆盖
        draftPrefs.saveSessionDraftWithUndo(sessionId, inputText, enhancementUndo)
    }
    // 滚动位置也必须按会话隔离：否则切到新会话时会沿用上一个会话的滚动偏移，
    // 看起来像“打开了一个不从头也不到底的会话”。
    val listState = remember(sessionId) { LazyListState() }

    // ── 「是否跟随到底部」的真相（1:1 对齐 pi-web 的 isNearBottomRef）────────────
    // 判定用**首条可见项的位移方向**，不是“离底多远”：内容在下方自然增长（新消息、
    // 图片解码、卡片变高）也会拉开离底距离，那不该被当成用户想离开底部（否则流式输出
    // 刚跑起来跟随就自己关掉）。见 [ScrollFollowPolicy]。
    var followTail by remember(sessionId) { mutableStateOf(true) }
    val distanceToBottom by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            when {
                info.totalItemsCount == 0 || last == null -> ScrollFollowPolicy.FAR_FROM_BOTTOM_PX
                last.index >= info.totalItemsCount - 1 ->
                    (last.offset + last.size - info.viewportEndOffset).toFloat().coerceAtLeast(0f)
                // 最后一条还没渲染进视口：至少还有一整行没看到
                else -> ScrollFollowPolicy.FAR_FROM_BOTTOM_PX
            }
        }
    }
    LaunchedEffect(listState) {
        var prevIndex = -1
        var prevOffset = 0
        // 方向必须由**行的实际位置**推：`visibleItemsInfo.first().offset` 是该项相对视口起点的
        // 位移（往下滚越来越负，整行被推出去时索引才 +1）。换算规则与它为什么不能只看索引
        // 见 [ScrollFollowPolicy.scrollDirections]。
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.firstOrNull()?.let { it.index to it.offset }
        }
            .filterNotNull()
            .collect { (index, offset) ->
                val direction = ScrollFollowPolicy.scrollDirections(prevIndex, prevOffset, index, offset)
                prevIndex = index
                prevOffset = offset
                if (!direction.changed) return@collect
                val attached = ScrollFollowPolicy.resolveAttached(
                    wasAttached = followTail,
                    scrolledUp = direction.scrolledUp,
                    scrolledDown = direction.scrolledDown,
                    distanceToBottom = distanceToBottom
                )
                if (attached != followTail) followTail = attached
            }
    }
    // 列表区域的可见视口：图片/PDF 卡片只有在落进这块矩形之后才会真去取字节，
    // 否则一个回合的过程组展开时（组内所有卡片同时组合）会把整回合的图一次性拉下来。
    val mediaViewport = remember { MediaViewportState() }
    val coroutineScope = rememberCoroutineScope()
    var showHudDialog by remember { mutableStateOf(false) }
    var showBranchTreeSheet by remember { mutableStateOf(false) }
    var showTopMenu by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameInputText by remember { mutableStateOf("") }
    var showToolPresetSheet by remember { mutableStateOf(false) }
    var showToolDefinitionsSheet by remember { mutableStateOf(false) }
    // 通用查看器（bash 完整输出 / 文件内容 / 图片）：一个面板复用，避免各处各弹一种 UI
    var artifactTitle by remember { mutableStateOf<String?>(null) }
    /** 生成式 UI 微组件（`show_widget`）：非空时弹出全屏查看页 */
    var widgetOverlay by remember { mutableStateOf<WidgetPayload?>(null) }
    var artifactText by remember { mutableStateOf<String?>(null) }
    var artifactImage by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var artifactPdfFile by remember { mutableStateOf<java.io.File?>(null) }
    var artifactMeta by remember { mutableStateOf<String?>(null) }
    var isLoadingArtifact by remember { mutableStateOf(false) }
    var artifactRequestSeq by remember { mutableIntStateOf(0) }
    /** 当前预览的文件绝对路径（Markdown 文档里的相对链接以它所在目录为基准） */
    var artifactPath by remember { mutableStateOf<String?>(null) }
    /** 当前预览的文件类型（对标 pi-web FileViewer 的按类型分派：图片 / 文档 / PDF / 媒体 / 文本） */
    var artifactKind by remember { mutableStateOf(ArtifactKind.TEXT) }
    var artifactMime by remember { mutableStateOf("") }
    /** Word 预览：服务端转好的整页 HTML，直接给 WebView */
    var artifactDocxHtml by remember { mutableStateOf<String?>(null) }
    /** Excel / PPT 端内 OOXML 预览数据 */
    var artifactOffice by remember { mutableStateOf<OfficePreview?>(null) }
    /** 非文本类型（Word / PDF / 媒体）的提示与错误文案 */
    var artifactMessage by remember { mutableStateOf<String?>(null) }
    /** 正在把文件下载到缓存交给外部应用 */
    var isOpeningExternally by remember { mutableStateOf(false) }
    var artifactRawMode by remember { mutableStateOf(false) }
    /** 文本预览的分块续读状态（对标 pi-web FileViewer 的 nextOffset / size / Load more） */
    var artifactNextOffset by remember { mutableStateOf(0L) }
    var artifactSizeBytes by remember { mutableStateOf(0L) }
    var artifactTruncated by remember { mutableStateOf(false) }
    var isLoadingMoreArtifact by remember { mutableStateOf(false) }

    // Git 变更全屏阅读面板
    var showGitChangesScreen by remember { mutableStateOf(false) }

    // 切换会话时立即清理覆盖层与递增请求序号，防止上一个会话的文件/微组件/Git 面板跨会话残留或异步回写
    LaunchedEffect(sessionId) {
        artifactRequestSeq += 1
        artifactTitle = null
        artifactText = null
        artifactImage = null
        artifactPdfFile = null
        artifactDocxHtml = null
        artifactOffice = null
        artifactPath = null
        artifactMessage = null
        widgetOverlay = null
        showGitChangesScreen = false
        isOpeningExternally = false
        isLoadingArtifact = false
        isLoadingMoreArtifact = false
    }

    // 斜杠命令面板（扩展命令 / prompt 模板 / 技能）：跟随输入框里的 "/" 自动展开，按会话隔离避免跨项目残留
    var commands by remember(sessionId) { mutableStateOf<List<SlashCommand>>(emptyList()) }
    var isLoadingCommands by remember(sessionId) { mutableStateOf(false) }
    var hasLoadedCommands by remember(sessionId) { mutableStateOf(false) }
    var argCompletions by remember(sessionId) { mutableStateOf<List<SlashArgumentCompletion>>(emptyList()) }
    var suppressedArgCompletionText by remember(sessionId) { mutableStateOf<String?>(null) }
    // 会话被重建（set_tools 跨越仅聊天边界）后，旧会话的命令清单不再属于当前会话
    LaunchedEffect(sessionId, commandsRevision) {
        commands = emptyList()
        isLoadingCommands = false
        hasLoadedCommands = false
        argCompletions = emptyList()
        suppressedArgCompletionText = null
    }

    // 图片与文件附件选择器（按会话隔离：切会话后不会把上个会话的附件带过去）
    val attachments = remember(sessionId) { mutableStateListOf<ChatAttachment>() }
    val attachmentPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        uris.forEach { uri ->
            val cr = context.contentResolver
            val mimeType = cr.getType(uri) ?: ""
            var fileName = "attachment"
            cr.query(uri, null, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIdx >= 0) {
                    fileName = cursor.getString(nameIdx) ?: "attachment"
                }
            }
            val lowerName = fileName.lowercase(Locale.ROOT)
            val isImg = mimeType.startsWith("image/") ||
                lowerName.endsWith(".png") || lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") ||
                lowerName.endsWith(".webp") || lowerName.endsWith(".gif") || lowerName.endsWith(".bmp")
            attachments.add(ChatAttachment(name = fileName, uri = uri, isImage = isImg))
        }
    }

    /**
     * 唯一改动草稿正文的入口：同步推进修订号，让在飞的增强请求自动过期。
     * 用户在增强期间继续输入、或编辑后改回原文，都不会被旧结果覆盖。
     */
    fun updateDraft(newText: String) {
        if (newText != inputText) {
            inputText = newText
            draftRevision += 1
        }
    }

    /** 取消在飞的增强：同时断掉 HTTP 请求，避免服务端一直占着生成名额。 */
    fun cancelEnhancement() {
        enhanceJobHolder.value?.cancel()
        enhanceJobHolder.value = null
        activeEnhanceRequestId = null
        isEnhancing = false
    }

    /**
     * 只有「请求身份 + 草稿修订 + 分支修订 + 连接 + 模型」全部仍匹配才回填。
     * 任何一项变了都当作过期响应丢弃，绝不碰用户当前草稿。
     */
    fun applyPromptEnhancementResult(ticket: PromptEnhancementTicket, result: PromptEnhancementResult) {
        val environment = PromptEnhancementEnvironment(
            connectionKey = enhancementConnectionKey ?: "",
            sessionId = sessionId,
            draftRevision = draftRevision,
            branchRevision = branchRevision,
            modelKey = enhancementModelKey
        )
        if (!PromptEnhancementRules.canApply(ticket, result, environment)) return
        if (result.enhancedText == inputText) {
            enhancementUndo = null
            android.widget.Toast.makeText(context, "提示词已足够清晰，无需优化", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        enhancementUndo = PromptEnhancementUndoState(
            connectionKey = enhancementConnectionKey ?: "",
            original = inputText,
            enhanced = result.enhancedText
        )
        updateDraft(result.enhancedText)
        android.widget.Toast.makeText(context, "提示词已增强", android.widget.Toast.LENGTH_SHORT).show()
    }

    fun startPromptEnhancement() {
        val target = promptEnhancementTarget ?: return
        val blocked = PromptEnhancementRules.blockedReason(
            inputText,
            promptEnhancementCapability?.maxDraftChars ?: PromptEnhancementRules.MAX_DRAFT_CHARS
        )
        if (blocked != null) {
            android.widget.Toast.makeText(context, blocked, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val draftSnapshot = inputText
        val requestId = UUID.randomUUID().toString()
        val ticket = PromptEnhancementTicket(
            requestId = requestId,
            connectionKey = target.connectionKey,
            sessionId = sessionId,
            draftRevision = draftRevision,
            branchRevision = branchRevision,
            modelKey = target.modelKey
        )
        activeEnhanceRequestId = requestId
        isEnhancing = true
        enhanceJobHolder.value?.cancel()
        // 用局部引用做身份判断：旧请求取消后它的 finally 晚于新请求执行时，
        // 不能把新请求的 Job 清成 null（否则「取消」按钮会失效）。
        var startedJob: Job? = null
        startedJob = coroutineScope.launch {
            try {
                // 这里直接拼一次而不是引用下面的 conversation：那个 val 声明在渲染段之后，
                // Kotlin 局部变量不能前向引用。拼接本身只是 List 相加，点击时算一次即可。
                val contextMessages = buildPromptEnhancementContext(olderMessages + messages)
                val result = onEnhancePrompt(
                    PromptEnhancementRequest(
                        requestId = requestId,
                        sessionId = sessionId,
                        draftRevision = ticket.draftRevision,
                        branchRevision = ticket.branchRevision,
                        target = target,
                        draft = draftSnapshot,
                        context = contextMessages
                    )
                )
                result.onSuccess { applyPromptEnhancementResult(ticket, it) }
                    .onFailure { error ->
                        if (error is kotlinx.coroutines.CancellationException) return@launch
                        // 优先用服务端给的精准原因（例如「models.json 缺少 baseUrl」），
                        // 否则用户只会看到一句无用的「不支持」，没法自己修配置。
                        val serverMessage = (error as? PromptEnhancementException)?.message?.takeIf { it.isNotBlank() }
                        val message = when ((error as? PromptEnhancementException)?.code) {
                            "RATE_LIMITED" -> "增强请求过于频繁，请稍后再试"
                            "TIMEOUT" -> "增强超时，已保留原稿"
                            "MODEL_AUTH_FAILED" -> "当前模型凭据不可用，请检查 PC 端配置"
                            "UNSUPPORTED_MODEL" -> serverMessage ?: "该模型暂不支持增强"
                            "ENHANCEMENT_UNAVAILABLE" -> serverMessage ?: "当前网关不支持提示词增强"
                            // 服务端会说明具体是哪一种（输出被截断 / 改动了受保护片段 /
                            // 为空 / 套了代码围栏）。压成一句笼统的话就再也查不出原因。
                            "INVALID_OUTPUT" -> serverMessage ?: "增强结果不可用，已保留原稿"
                            // 客户端自己取消（切会话 / 点取消 / 连接被本机超时关掉）不该弹「失败」
                            "CANCELLED" -> null
                            else -> serverMessage ?: when (error) {
                                is java.net.SocketTimeoutException -> "增强超时，已保留原稿"
                                is java.io.InterruptedIOException -> "增强超时，已保留原稿"
                                else -> "增强失败，已保留原稿"
                            }
                        }
                        if (message != null) {
                            android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
            } finally {
                // 新请求已接管时（requestId 已换）不要重置它的状态
                if (activeEnhanceRequestId == requestId) {
                    activeEnhanceRequestId = null
                    isEnhancing = false
                }
                if (enhanceJobHolder.value === startedJob) {
                    enhanceJobHolder.value = null
                }
            }
        }
        enhanceJobHolder.value = startedJob
    }

    /** 把 base64 图片落成缓存文件，供输入框重新预览/重发（失败则不挂）。 */
    fun attachmentFromBase64(ctx: android.content.Context, image: ChatImageInput): ChatAttachment? = runCatching {
        val ext = image.mimeType.substringAfter('/', "png").substringBefore('+').ifBlank { "png" }
        val file = java.io.File(ctx.cacheDir, "recalled_${System.currentTimeMillis()}_${image.base64Data.hashCode()}.$ext")
        file.writeBytes(android.util.Base64.decode(image.base64Data, android.util.Base64.DEFAULT))
        ChatAttachment(
            name = image.name.ifBlank { file.name },
            uri = android.net.Uri.fromFile(file),
            isImage = true
        )
    }.getOrNull()

    /**
     * 一次提交被拒（服务端明确拒绝、分支切换失败、或对账确认未送达）时把内容还回输入框。
     *
     * 三条硬约束：
     * 1. **不丢**：正文与本次提交的附件都要回来；
     * 2. **不覆盖**：输入框已有新内容时把它接在后面，用户后来打的字永不被他自己的旧草稿冲掉；
     * 3. **恢复编辑态**：从“从此处编辑”发起的那次提交，还回后仍停在同一处。
     */
    fun restoreSubmission(text: String, images: List<ChatImageInput>, editId: String?) {
        if (editId != null) editingEntryId = editId
        val current = inputText
        when {
            current.isBlank() -> updateDraft(text)
            text.isBlank() || current.trim() == text.trim() -> Unit
            else -> updateDraft(text + "\n\n" + current)
        }
        if (images.isNotEmpty()) {
            // 队列里退回的图片只有 base64：拷进临时文件后按普通附件挂回去
            coroutineScope.launch {
                val restored = withContext(Dispatchers.IO) {
                    images.mapNotNull { img -> attachmentFromBase64(context, img) }
                }
                if (restored.isNotEmpty()) {
                    attachments.addAll(restored.filter { candidate -> attachments.none { it.name == candidate.name } })
                }
            }
        }
    }

    // Stop / 撤回退回的排队消息：消费一次后把请求清掉，避免重组时重复回填
    LaunchedEffect(recallRequest?.id) {
        val request = recallRequest ?: return@LaunchedEffect
        restoreSubmission(request.text, request.images, null)
        onRecallConsumed()
    }

    // 统一发送入口：图片真的读成 base64 走 pi 的 images 字段；非图片文件目前只能按名字引用
    // （pi 的图片通道只收 image/*，文件要走 /api/files?type=upload 的 multipart 上传，后续补）
    fun dispatchSend(
        text: String,
        images: List<ChatImageInput>,
        kind: SendKind,
        editEntryId: String? = null,
        onEditRejected: (() -> Unit)? = null
    ) {
        when (kind) {
            SendKind.SEND -> onSendMessage(text, images, editEntryId, onEditRejected)
            SendKind.STEER -> onSendSteer(text, images)
            SendKind.FOLLOW_UP -> onSendFollowUp(text, images)
        }
    }

    fun submitMessage(rawText: String, kind: SendKind) {
        val currentEditId = editingEntryId
        // 运行中不能发「裸 prompt」（「从此处编辑」例外，它有自己更准确的提示）：pi 内核会直接拒掉
        // （"Agent is already processing. Specify streamingBehavior ('steer' or 'followUp')"），
        // 那种提交只会白播一次乐观气泡再把正文退回来。pi-web 在运行中同样只给
        // 「引导 / 排队」两条路（发送键就是停止键），所以这里直接拦住并指向正确按钮。
        // 注：忙碌时发送箭头本来就不渲染（见输入行右侧），这条只是兵底，防运行态瞬移。
        //
        // 但**压缩中**不能一起拦：pi-web 的 wrapper 会把压缩期间到达的普通 prompt park 住，
        // 压缩结束按 FIFO 下发（回 {queued:true}）。以前这里把「压缩中」也当成「任务运行中」，
        // 用户只能改用引导/排队，与 pi-web 的行为不一致。
        if (kind == SendKind.SEND && isAgentBusy && !isCompacting && currentEditId.isNullOrBlank()) {
            android.widget.Toast.makeText(
                context,
                "任务执行中：请用上方的引导 / 排队按钮，或先停止本轮",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        editingEntryId = null
        // 发送就把「本次增强」的撤销点作废：后面用户改的是新内容，不能被旧撤销覆盖。
        enhancementUndo = null
        branchRevision += 1
        cancelEnhancement()
        val picked = attachments.toList()
        // 对标 pi-web 的 restoreSubmission(text, images)：服务端拒收或对账确认没送达时，
        // 把正文、附件与编辑态原样还回去，绝不让用户丢掉刚改好的内容。
        // 普通发送也要能还（以前只给“从此处编辑”装了恢复，于是发送失败只能靠一条报错气泡收场）。
        val restore: () -> Unit = {
            if (!currentEditId.isNullOrBlank()) editingEntryId = currentEditId
            restoreSubmission(rawText, emptyList(), currentEditId)
            if (picked.isNotEmpty()) {
                attachments.addAll(picked.filter { candidate -> attachments.none { it.name == candidate.name } })
            }
        }
        attachments.clear()
        if (picked.isEmpty()) {
            dispatchSend(rawText, emptyList(), kind, currentEditId, restore)
            return
        }
        coroutineScope.launch {
            // 图片：读成 base64 走 prompt 的 images 字段
            val (images, skipped) = withContext(Dispatchers.IO) { encodePickedImages(context, picked) }
            if (skipped > 0) {
                android.widget.Toast.makeText(context, "$skipped 张图片超过 10MB 或读取失败，已跳过", android.widget.Toast.LENGTH_SHORT).show()
            }

            // 非图片文件：真上传到 PC 的工作目录（multipart），再把文件名写进正文，
            // 让 agent 能在 cwd 里直接看到它们
            var uploadedNote = ""
            val fileAtts = picked.filter { !it.isImage }
            if (fileAtts.isNotEmpty()) {
                val payloads = withContext(Dispatchers.IO) { readPickedFiles(context, fileAtts) }
                val skippedFiles = fileAtts.size - payloads.size
                if (skippedFiles > 0) {
                    val capMb = MAX_UPLOAD_FILE_BYTES / (1024 * 1024)
                    android.widget.Toast.makeText(context, "$skippedFiles 个文件读取失败或超过 ${capMb}MB，已跳过", android.widget.Toast.LENGTH_SHORT).show()
                }
                if (payloads.isNotEmpty()) {
                    val res = onUploadFiles(payloads)
                    res.onSuccess { r ->
                        val names = r.uploaded
                        if (names.isNotEmpty()) {
                            uploadedNote = names.joinToString("\n") { "已上传文件到工作目录: $it" }
                        }
                        if (r.errors.isNotEmpty()) {
                            android.widget.Toast.makeText(
                                context,
                                "部分文件上传失败：${r.errors.joinToString("; ").take(120)}",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                    }.onFailure { err ->
                        android.widget.Toast.makeText(
                            context,
                            "文件上传失败：${err.message}",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }

            val text = listOf(rawText, uploadedNote).filter { it.isNotBlank() }.joinToString("\n\n")
            // 纯图片消息也必须给 pi 一句可见文本，避免空 message 被拒
            val finalText = if (text.isBlank() && images.isNotEmpty()) "（图片）" else text
            dispatchSend(finalText, images, kind, currentEditId, restore)
        }
    }


    /** 打开「bash 完整输出」查看器 */
    fun openBashOutput(outputPath: String, titleLabel: String) {
        val reqSeq = ++artifactRequestSeq
        artifactTitle = titleLabel
        artifactText = null
        artifactImage = null
        artifactPdfFile = null
        artifactMeta = null
        artifactPath = null
        artifactKind = ArtifactKind.TEXT
        artifactMime = ""
        artifactDocxHtml = null
        artifactOffice = null
        artifactMessage = null
        isOpeningExternally = false
        artifactRawMode = false
        artifactNextOffset = 0L
        artifactSizeBytes = 0L
        artifactTruncated = false
        isLoadingMoreArtifact = false
        isLoadingArtifact = true
        coroutineScope.launch {
            val res = onLoadBashOutput(outputPath)
            if (reqSeq != artifactRequestSeq) return@launch
            res
                .onSuccess { artifactText = it.ifBlank { "（输出为空）" } }
                .onFailure { err ->
                    artifactText = "读取完整输出失败：${err.message}"
                }
            isLoadingArtifact = false
        }
    }

    /**
     * 续读下一块：pi-web FileViewer 底部「Load more」按钮的同款语义
     * —— 用上一块的 `nextOffset` 作为下一请求的 offset，把新块拼到已有文本后面。
     */
    fun loadMoreArtifact() {
        val path = artifactPath ?: return
        if (isLoadingMoreArtifact || !artifactTruncated) return
        val reqSeq = artifactRequestSeq
        isLoadingMoreArtifact = true
        coroutineScope.launch {
            val res = onLoadFileTextChunk(path, artifactNextOffset)
            if (reqSeq != artifactRequestSeq || artifactPath != path) return@launch
            res
                .onSuccess { chunk ->
                    artifactText = (artifactText ?: "") + chunk.content
                    artifactNextOffset = chunk.nextOffset
                    artifactTruncated = chunk.truncated
                    if (chunk.size > 0L) artifactSizeBytes = chunk.size
                }
                .onFailure { err ->
                    android.widget.Toast.makeText(
                        context,
                        "加载更多失败：${err.message}",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            isLoadingMoreArtifact = false
        }
    }

    /**
     * 打开「文件预览」查看器：按类型分派（对标 pi-web FileViewer 的
     * ImageViewer / AudioViewer / VideoViewer / DocumentViewer / TextFileViewer）。
     *
     * 入参可能是工具卡片里原样给出的路径，pi 在 Windows 上经常写成 Git Bash 形态
     * （`/d/myscript/proj/docs/a.md`），先换回盘符路径再请求，否则 `/api/files`
     * 会把它当成不存在于任何会话工作目录内，返回 403 Access denied。
     */
    fun openFilePreview(rawAbsPath: String) {
        val reqSeq = ++artifactRequestSeq
        val absPath = FileLinks.normalizeMsysDrivePath(rawAbsPath, sessionCwd)
        val name = absPath.replace('\\', '/').substringAfterLast('/')
        artifactTitle = name
        artifactText = null
        artifactImage = null
        artifactPdfFile = null
        artifactMeta = null
        artifactPath = absPath
        artifactKind = ArtifactKind.TEXT
        artifactMime = ""
        artifactDocxHtml = null
        artifactOffice = null
        artifactMessage = null
        isOpeningExternally = false
        artifactRawMode = false
        artifactNextOffset = 0L
        artifactSizeBytes = 0L
        artifactTruncated = false
        isLoadingMoreArtifact = false
        isLoadingArtifact = true
        coroutineScope.launch {
            val dataSource = object : FilePreviewDataSource {
                override suspend fun getFileMeta(path: String) = onLoadFileMeta(path)
                override suspend fun getFileTextChunk(path: String, offset: Long) = onLoadFileTextChunk(path, offset)
                override suspend fun getFilePreviewHtml(path: String) = onLoadFilePreviewHtml(path)
                override suspend fun getFileBytes(path: String) = onLoadFileBytes(path)
                override suspend fun downloadFileToCache(path: String) = onDownloadFileToCache(path)
            }
            val preview = RemoteFilePreviewLoader.load(absPath, dataSource)
            if (reqSeq != artifactRequestSeq) return@launch
            artifactTitle = preview.title
            artifactKind = preview.kind
            artifactMime = preview.mime
            artifactMeta = preview.metaLabel
            artifactDocxHtml = preview.docxHtml
            artifactOffice = preview.officePreview
            artifactMessage = preview.message
            artifactNextOffset = preview.nextOffset
            artifactTruncated = preview.truncated
            artifactSizeBytes = preview.sizeBytes
            artifactPdfFile = preview.pdfFile
            artifactText = preview.text
            if (preview.imageBytes != null) {
                val (decodedImg, dims) = com.pi.app.ui.components.decodeFullImagePreview(preview.imageBytes)
                if (reqSeq != artifactRequestSeq) return@launch
                artifactImage = decodedImg
                if (decodedImg != null && dims.isNotBlank()) {
                    artifactMeta = if (artifactMeta.isNullOrBlank()) dims else "$artifactMeta · $dims"
                }
                if (artifactImage == null && artifactMessage == null) {
                    artifactMessage = "图片解码失败（可能过大或格式不支持）"
                }
            }
            isLoadingArtifact = false
        }
    }

    /** 交给系统/第三方应用打开（PDF → WPS/系统阅读器；Word → WPS；音视频 → 本地播放器） */
    fun openArtifactExternally() {
        val path = artifactPath ?: return
        if (isOpeningExternally) return
        isOpeningExternally = true
        coroutineScope.launch {
            onDownloadFileToCache(path)
                .onSuccess { file ->
                    val mime = artifactMime.ifBlank {
                        MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                            FileLinks.displayName(path).substringAfterLast('.', "").lowercase(Locale.ROOT)
                        ).orEmpty()
                    }
                    val opened = openFileWithOtherApp(context, file, mime)
                    if (!opened) {
                        android.widget.Toast.makeText(
                            context,
                            "没有可打开该文件的应用（可安装 WPS）",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
                .onFailure { err ->
                    android.widget.Toast.makeText(
                        context,
                        "下载失败：${err.message}",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            isOpeningExternally = false
        }
    }

    /**
     * 复刻 pi-web MarkdownBody 的链接语义（`onOpenFile`）：
     * 本地文件不跳转、直接在预览面板打开；http(s) 交给系统浏览器；其余忽略。
     *
     * 为什么不能只改样式：pi-web 的 `<a href>` 被 `resolveLocalFileHref` 命中后
     * `preventDefault()` 再 `onOpenFile(path)` —— 手机上没有任何“浏览器能打开的 file://”，
     * 所以必须自己算出绝对路径再走 `/api/files?type=read`。
     */
    fun openLinkTarget(href: String, baseDir: String) {
        val trimmed = href.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return
        val resolved = FileLinks.resolveLocalFileHref(trimmed, baseDir)
        if (resolved != null) {
            openFilePreview(resolved)
            return
        }
        if (FileLinks.isWebUrl(trimmed)) {
            val opened = runCatching {
                context.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(trimmed))
                )
            }.isSuccess
            if (!opened) {
                android.widget.Toast.makeText(context, "没有可打开该链接的应用", android.widget.Toast.LENGTH_SHORT).show()
            }
            return
        }
        android.widget.Toast.makeText(
            context,
            "打不开这个链接：${trimmed.take(80)}",
            android.widget.Toast.LENGTH_SHORT
        ).show()
    }

    // 会话正文 = PC 上游标翻页拉来的更早记录 + 主窗口快照。
    // 两者互不重叠（更早记录只 prepend、主快照只按下标对账更新），这里直接拼接渲染；
    // 回合大纲也必须建立在拼接后的完整列表上，否则翻页拉回来的历史不进时间轴。
    //
    // 绝对不要把它包进 remember(...)：messages 是 SnapshotStateList，它没有实现结构化 equals
    // （不是 AbstractList 子类，用的是引用相等），所以 remember(olderMessages, messages) 的 key
    // 永远“没变”。首屏在 messages 还是空的时候就把它缓存成了空列表，之后快照填满 messages
    // 也不会重算 —— 于是正文一直空着，直到 olderMessages（普通 List，翻页时换新实例）变化
    // 才突然全部出现。这就是「打开历史会话必须点一下上滑加载才出正文」的根因。
    //
    // 没翻过页时直接复用 `messages`，不做拷贝：这里是**每个重组**都会走的一段，
    // 而绝大多数会话从来没加载过更早记录（olderMessages 为空）。`+` 每次都会新建
    // 一个 ArrayList 并把全部引用抄一遍，流式期间就是每个 token 一次完全无谓的分配。
    val conversation = if (olderMessages.isEmpty()) messages else olderMessages + messages

    /**
     * pi-web 的 reducer 里 `streamingMessage` 是**单数**（一个 store 只持一条正在流式的消息），
     * 渲染时也只有那一条会被传 `isStreaming: true`（`jsx(sv,{message:d,isStreaming:!0})`），
     * 所以界面上永远最多只有一个「↓ token + t/s」徽标。
     *
     * 本地的 `ChatItem.isStreaming` 是逐条粘住的：一回合里插了工具卡 / 多段正文，
     * 就会有好几个 AGENT 气泡同时为 true → 同时挂出多个徽标。前面那些早已不再增长，
     * 显示的是它们停下来时的旧值（看起来“很快”），最新的那个才刚起算（看起来“慢/0”）。
     * 这里显式只认「会话最后一条且正在流式」，把徽标收敛到一条，与 pi-web 一致。
     */
    val liveStreamingItemId = remember(messages.size, messages.lastOrNull()?.id, messages.lastOrNull()?.isStreaming) {
        val tail = messages.lastOrNull()
        if (tail != null && tail.role == MessageRole.AGENT && tail.isStreaming) tail.id else null
    }

    // 首屏还没有任何正文时，不投射「正在等待模型…」式的状态噪音，只给静默骨架。
    // （会话在 PC 侧确实在跑时，isAgentBusy 也为真，但正文还在路上，报「等待模型」纯属噪声）
    val isFirstScreenLoading = conversation.isEmpty() && (isLoadingSessionHistory || isAgentBusy)

    // 1:1 对标 pi-web：将整场会话的消息按用户提问构建回合大纲列表 (TurnOutline)
    //
    // 这里**不能**再用 remember(...) 缓存（旧实现用 size / 首尾 id / 尾部 content 与
    // thinking 长度 / isAgentBusy 当 key）。工具结果回来走的是 messages[idx] = copy(...)：
    // 长度不变、首尾 id 不变，而 TOOL 项的 content 恒为 "" —— 六个 key 一个都不动，
    // 大纲于是继续返回旧快照，表现为「工具跑完卡片还在转圈」；模型把正文回填给
    // 非尾部的 AGENT 气泡时同理，正文被缓存吃掉。直接重算的代价与流式期间相同
    // （那时尾部每个 token 都在变，旧 key 本来就每次失效），规则详见 [buildTurnOutlines]。
    val allTurns by remember(olderMessages, messages, isAgentBusy) {
        derivedStateOf {
            val currentConversation = if (olderMessages.isEmpty()) messages else olderMessages + messages
            buildTurnOutlines(currentConversation, isAgentBusy)
        }
    }

    // 记录用户是否正在通过时间轴或手动上翻回看历史，避免后台轮询或流式输出强制拉回底部打断阅读
    //
    // rememberSaveable：滚动位置已在 listState 里按 sessionId 隔离（见上），
    // 这里额外记住「是否已经完成首屏定位」与「用户是否在上翻读历史」。
    var userJumpedToHistory by rememberSaveable(sessionId) { mutableStateOf(false) }
    var hasInitialScrolled by rememberSaveable(sessionId) { mutableStateOf(false) }

    // 顶部哨兵行：有更早历史时是加载提示行，否则是「起点」分隔线（都只占一行）。
    //
    // 两个条件必须分两层写：`showHistoryTopLoader` 决定**真的渲染哪一行**，
    // `showTopSentinel` 只比它多一种「起点分隔线」的情形。二者若各写一套，
    // turnStartRowIndex() 的行号就会和实际渲染错开一行，时轴跳转/视口锚定会偏。
    val showHistoryTopLoader = hasEarlierOnServer || isLoadingOlder || earlierTurnCount > 0
    val showTopSentinel = showHistoryTopLoader || conversation.size > 6
    val leadingRowCount = allTurns.firstOrNull()?.userIndex ?: conversation.size

    // 一个回合不是一行：还可能有「过程折叠组」、「生成式 UI 微组件」与「最终答复」
    fun turnRowCount(turn: TurnOutline): Int =
        1 + (if (turn.processItems.isNotEmpty()) 1 else 0) + turn.widgetItems.size +
            (if (turn.finalAnswerItem != null) 1 else 0)

    fun turnStartRowIndex(turnIdx: Int): Int {
        var rows = (if (showTopSentinel) 1 else 0) + leadingRowCount
        for (i in 0 until turnIdx.coerceIn(0, allTurns.size)) rows += turnRowCount(allTurns[i])
        return rows
    }

    // ── 翻页前后的视口锚点 ──
    // 往前插一整页后，回合编号会整体后移、行 key 全变，LazyColumn 的「按首个可见 key 维持索引」
    // 机制失效，视口会跳到最顶端。这里记下「首个可见回合的提问消息 id + 像素偏移」，
    // 翻页回来后按这个 id 找回它在新列表里的行号，把视口钉回原处。
    var pendingAnchorMessageId by remember { mutableStateOf<String?>(null) }
    var pendingAnchorOffsetPx by remember { mutableStateOf(0) }

    fun captureViewportAnchor() {
        val info = listState.layoutInfo.visibleItemsInfo
            .firstOrNull { turnNumberFromRowKey(it.key) != null } ?: return
        val turnNum = turnNumberFromRowKey(info.key) ?: return
        val userMsgId = allTurns.getOrNull(turnNum - 1)?.userMessage?.id ?: return
        pendingAnchorMessageId = userMsgId
        pendingAnchorOffsetPx = info.offset
    }

    LaunchedEffect(olderMessages.size) {
        val anchorId = pendingAnchorMessageId ?: return@LaunchedEffect
        pendingAnchorMessageId = null
        if (olderMessages.isEmpty()) return@LaunchedEffect
        val newIdx = allTurns.indexOfFirst { it.userMessage.id == anchorId }
        if (newIdx >= 0) {
            listState.scrollToItem(turnStartRowIndex(newIdx), pendingAnchorOffsetPx.coerceAtLeast(0))
        }
        pendingAnchorOffsetPx = 0
    }

    // 回到底部 / 跟随新消息：按像素一直滚到真正尽头。
    // 之前用「算出来的行号」scrollToItem，行数估算偏一点、或者动画期间又来了新消息，
    // 就会停在半路 —— 这正是「点了一键到底却没到底」的原因。
    //
    // 这是**唯一**的贴底方式（1:1 对齐 pi-web 的 scrollToBottom("auto")）：每一跳都会被
    // 当前已测得的可用距离 clamp（不会越界），而列表是按需组合的，量到尽头后上限才会变大，
    // 所以这里循环几次直到 canScrollForward 为假 —— 也就是真的到底了。
    //
    // [abortIfUserScrolling]：跟随路径必须传 true。`scroll {}` 是 Default 优先级的滚动会话，
    // 用户一上手拖动（UserInput）就会抢占它；不主动让位的话，拖动一结束我们仍会把视口
    // 拽回底部。显式的「回到底部」/「从此处编辑」是一次性意图，保持 false（必须滚到）。
    suspend fun scrollToVeryBottom(abortIfUserScrolling: Boolean = false) {
        var guard = 0
        while (listState.canScrollForward && guard < 400) {
            if (abortIfUserScrolling && listState.isScrollInProgress) return
            guard++
            listState.scroll { scrollBy(6_000f) }
        }
    }

    /**
     * 「从此处编辑」统一入口（1:1 对标 pi-web 的 handleEditContent）：
     * 1) 把该条正文填回输入框（本地行为，立即生效）；
     * 2) 记录待回退条目 ID（editingEntryId）—— 绝不提前切分支，等用户真正点击「发送」时
     *    才执行 navigate_tree 回退分支并截断活跃历史，彻底避免中途取消或未发送造成历史丢失。
     */
    val editFromMessage: (ChatItem) -> Unit = { msg ->
        if (isAgentBusy) {
            android.widget.Toast.makeText(
                context,
                "任务执行中不能回退分支（同 pi-web），请先等本轮结束或点停止",
                android.widget.Toast.LENGTH_LONG
            ).show()
        } else {
            // 优先使用当前消息的 entryId；若当前对象缺失，尝试从已同步列表中按内容匹配
            val resolvedEntryId = msg.entryId?.takeIf { it.isNotBlank() }
                ?: conversation.lastOrNull { it.role == MessageRole.USER && it.content == msg.content && !it.entryId.isNullOrBlank() }?.entryId
            // 对标 pi-web 的 replaceMessage：只有输入框「干净」（无正文且无附件）时才回填，
            // 避免把用户正在写的草稿冲掉；但编辑态无论如何都会武装。
            val composerIsEmpty = inputText.isBlank() && attachments.isEmpty()
            if (composerIsEmpty) {
                // 进入编辑态等于换了一条历史起点：在飞增强结果必须作废
                branchRevision += 1
                cancelEnhancement()
                updateDraft(msg.content)
                // 同 pi-web 的 getUserMessageDraftImages：把该条提问当时附带的图片一并回填
                val msgImages = msg.mediaList
                    .filter { it.kind == MediaKind.IMAGE && !it.dataBase64.isNullOrBlank() }
                    .map {
                        ChatAttachment(
                            name = it.title.ifBlank { "image" },
                            uri = null,
                            isImage = true,
                            inlineMimeType = it.mimeType,
                            inlineBase64 = it.dataBase64
                        )
                    }
                if (msgImages.isNotEmpty()) attachments.addAll(msgImages)
            }
            editingEntryId = resolvedEntryId
            coroutineScope.launch { scrollToVeryBottom() }
            // 无 entryId（本地实时气泡未落盘）时不能许诺「开新分支」，否则发送会退化成普通追加，
            // 与 pi-web 的 canEdit = !!entryId 一致：这里明确告知用户而非静默降级。
            val tip = when {
                resolvedEntryId.isNullOrBlank() -> "已填入输入框；该条尚未写入会话文件，发送将作为新消息追加"
                !composerIsEmpty -> "已进入编辑态；输入框已有内容，未覆盖你的草稿"
                else -> "已填入输入框，修改后发送将从此处开启新分支"
            }
            android.widget.Toast.makeText(
                context,
                tip,
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    // 监听软键盘 (IME) 弹出高度：当软键盘弹起时，自动将底部输入框与最新对话内容整体往上推，防止遮挡
    val density = LocalDensity.current
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val isImeVisible = imeBottomPx > 0

    // ── 跟随底部：常驻协程 + 合并增量 + 瞬时贴底（1:1 对齐 pi-web）────────────────
    // pi-web 的跟随**不是动画**：每个 delta 只在 rAF 闸门里登记一次
    // （hooks/useAgentSession.ts:1660 的 liveFollowFrameRef，同一帧 N 个增量合并成一次），
    // 然后在 rAF 里调 scrollToBottom("auto") → scrollTo({top: scrollHeight, behavior:"auto"})。
    //
    // 旧实现把跟随写在 `LaunchedEffect(正文长度, …)` 里，用 animateScrollBy 逐屏动画追：
    // 每个 token 都换 key → 上一轮跟随协程被 cancel → 动画刚起步就被下一轮掰断重开，
    // 速度归零、永远收敛不了；正文于是每帧“长高一点 + 被拉回一点”，
    // 快输出的模型下底部那几行就是在抖（用户报的「快速输出时底部闪烁」）。
    //
    // 现在：触发源只认**内容**（滚动位置一律不进 key，否则跟随会自己触发自己、还会抢走
    // 用户的惯性滚动），用 conflate 把同一帧的多次变化合并成一次，延后一帧等新内容的
    // 布局落地（等价 pi-web 的 requestAnimationFrame），再一次性瞬时贴底。
    //
    // ⚠ 三个括号坑，改动前先看：
    // 1) `isAgentBusy` / `agentPhaseLabel` / `isImeVisible` 是**参数与组合期算好的普通值**，
    //    直接进 snapshotFlow 只会变成“启动那一瞬的死值”，后面再也不更新；包一层
    //    rememberUpdatedState 才是可追踪的 State。
    // 2) 必须直接读 `messages`（SnapshotStateList），不能读外面拼好的 `conversation`：
    //    翻过页后它是 `olderMessages + messages` 生成的普通 List，读它不会被快照追踪，
    //    流式增量就永远触发不到这里。历史是 prepend 的，尾部仍是 `messages` 的尾部。
    // 3) withFrameNanos 不能省：组合/收集比 measure 早，此刻 canScrollForward 还是上一帧
    //    的旧值（旧值恰好是“已经贴底”），scrollToVeryBottom() 会立刻空转退出，一帧都不滚。
    //    （首屏定位是唯一例外，见下面的注释：那条路径靠本帧 measure 的 clamp。）
    val busyState = rememberUpdatedState(isAgentBusy)
    val phaseState = rememberUpdatedState(agentPhaseLabel)
    val imeVisibleState = rememberUpdatedState(isImeVisible)
    val compactingState = rememberUpdatedState(isCompacting)
    LaunchedEffect(listState, sessionId) {
        snapshotFlow {
            val tail = messages.lastOrNull()
            val tool = tail?.toolCall
            FollowSignal(
                rows = messages.size,
                contentLength = tail?.content?.length ?: 0,
                thinkingLength = tail?.thinking?.length ?: 0,
                toolLength = (tool?.preview?.length ?: 0) + (tool?.command?.length ?: 0) +
                    (tool?.output?.length ?: 0),
                mediaCount = tail?.mediaList?.size ?: 0,
                busy = busyState.value,
                compacting = compactingState.value,
                phase = phaseState.value,
                attached = followTail || imeVisibleState.value,
                initialScrolled = hasInitialScrolled
            )
        }
            .conflate()
            .collect { signal ->
                if (signal.rows == 0 || !signal.attached) return@collect
                // 贴底是一次 scroll 会话（Default 优先级），用户拖动（UserInput）会抢占并
                // 取消它。这个 CancellationException 若逃出去，会把这个**常驻**收集器一起
                // 终结 —— 此后本会话再也不跟随，且没有任何报错。只有自己真的被销毁（切
                // 会话/离屏）才向上抛，其余（被用户抢占）属正常让位。
                try {
                    // 首屏定位先按老路径瞬时贴一次：那一刻 layoutInfo 可能还是空列表的旧值，
                    // 但滚动位置会在**本帧的 measure 里被 clamp 到真正的底部**，所以第一帧就是
                    // 底部，不会先画一遍顶部再跳（等帧反而会新造一次“闪”）。
                    if (!signal.initialScrolled) {
                        scrollToVeryBottom(abortIfUserScrolling = true)
                        // 只有「已经量过一遍」才敢认账：totalItemsCount 为 0 说明本帧还没 layout，
                        // 此时的 canScrollForward=false 是空列表的默认值，并不是“已经到底”。
                        if (listState.layoutInfo.totalItemsCount > 0 && !listState.canScrollForward) {
                            hasInitialScrolled = true
                            followTail = true
                            return@collect
                        }
                    }
                    // 流式跟随必须等一帧：这时要读的是「新内容量完之后」的 canScrollForward，
                    // 而组合/收集比 measure 早 —— 此刻它还是上一帧的旧值（旧值恰好是“已经贴底”），
                    // scrollToVeryBottom() 会立刻空转退出，一帧都不滚。
                    withFrameNanos { }
                    if (!(followTail || imeVisibleState.value)) return@collect
                    scrollToVeryBottom(abortIfUserScrolling = true)
                    if (!hasInitialScrolled && !listState.canScrollForward) {
                        // 内容还没量好时首屏定位可能落空，这里补最后一步：只有真的到底了才认账，
                        // 否则一帧后新快照又下来一截，界面就停在半路再也回不去（以前就是这样）。
                        hasInitialScrolled = true
                        followTail = true
                    }
                } catch (preempted: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw preempted
                }
            }
    }

    // 用户自己滑回底部时恢复「跟随新消息」（pi-web 同款）：
    // 否则只要点过一次时间轴/往上阅览，后续流式输出就再也不会自动跟到底部。
    LaunchedEffect(listState) {
        snapshotFlow { listState.canScrollForward }
            .collect { canForward ->
                if (!canForward && userJumpedToHistory) userJumpedToHistory = false
            }
    }

    // 滑到最顶端就自动向 PC 续批更早的记录（IntersectionObserver 的 Compose 等价写法：
    // 观察首个可见行索引）。必须等首屏「瞬间定位到底部」完成（hasInitialScrolled），
    // 否则刚进会话时索引本来就是 0，会立刻狂拉页并把视口钉在顶部而不是最新对话上。
    //
    // 「还有更早」有两个来源：服务端 hasMore 标志与它统计的未加载回合数（turnsBefore）。
    // 只看前者时，只要某一次快照把 hasMore 报成 false（旧版服务端缺字段 / 游标刚好落页尾），
    // 自动续批就永久停手，表现就是“往上翻不动、后半段历史没了”。
    val hasUnloadedHistory = hasEarlierOnServer || earlierTurnCount > 0
    val firstVisibleIndex by remember(listState) { derivedStateOf { listState.firstVisibleItemIndex } }
    LaunchedEffect(firstVisibleIndex, hasInitialScrolled, hasUnloadedHistory, isLoadingOlder) {
        if (hasInitialScrolled && !isLoadingOlder && hasUnloadedHistory && firstVisibleIndex <= 0) {
            captureViewportAnchor()
            onLoadOlder()
        }
    }

    // 重连状态点加迟滞：一次 1–2 秒的抖包也会把 sseState 打成 RECONNECTING，
    // 立刻亮一个小黄点等于把“手机挪了一下”也报成故障。超过 3 秒仍未恢复才亮。
    var showReconnectingDot by remember { mutableStateOf(false) }
    LaunchedEffect(sseState) {
        if (sseState == SseConnectionState.RECONNECTING) {
            showReconnectingDot = false
            delay(3_000L)
            showReconnectingDot = true
        } else {
            showReconnectingDot = false
        }
    }

    Scaffold(
        containerColor = theme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = theme.background,
                    titleContentColor = theme.textPrimary
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = theme.textSecondary)
                    }
                },
                title = {
                    Column {
                        // 第一行：项目目录（图标变窄后可用宽度变大）
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(13.dp), tint = theme.primary)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = currentProject.ifBlank { "默认工作区" },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = theme.textPrimary,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            // 唯一的例外状态：事件流重连中。正文里看不到这个信号，
                            // 所以退化成一个琥珀小点（不再占一整行文字）；抖动 3 秒内的重连不亮。
                            if (showReconnectingDot) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Surface(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .semantics { contentDescription = "事件流自动重连并同步中" },
                                    shape = CircleShape,
                                    color = theme.warning
                                ) {}
                            }
                        }

                        // 第二行：纯会话标题（100% 独占整行，极简对称）
                        Text(
                            text = sessionTitle.ifBlank { "未命名会话" },
                            style = MaterialTheme.typography.bodySmall,
                            color = theme.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                actions = {
                    // 1. 高频操作 1：AI 自动重写标题（1 步直达）
                    IconButton(onClick = onAutoGenerateTitle, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = Icons.Default.AutoFixHigh,
                            contentDescription = "用模型重写会话标题",
                            tint = theme.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    // 2. 高频操作 2：重新加载会话状态并对账
                    IconButton(onClick = onRefreshSession, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = Icons.Default.Sync,
                            contentDescription = "重新加载会话（同步最新任务状态）",
                            tint = theme.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    // 3. 统揽操作 3：更多操作三点菜单 (⋮)
                    Box {
                        IconButton(onClick = { showTopMenu = true }, modifier = Modifier.size(34.dp)) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = "更多操作",
                                tint = theme.textSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }

                        DropdownMenu(
                            expanded = showTopMenu,
                            onDismissRequest = { showTopMenu = false }
                        ) {
                            if (branchTreeNodes.isNotEmpty()) {
                                DropdownMenuItem(
                                    text = { Text("分支拓扑", style = MaterialTheme.typography.bodyMedium) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Default.AltRoute,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = theme.primary
                                        )
                                    },
                                    onClick = {
                                        showTopMenu = false
                                        showBranchTreeSheet = true
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Git 变更", style = MaterialTheme.typography.bodyMedium) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.AccountTree,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = theme.textSecondary
                                    )
                                },
                                onClick = {
                                    showTopMenu = false
                                    showGitChangesScreen = true
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("导出 HTML", style = MaterialTheme.typography.bodyMedium) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.FileDownload,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = theme.textSecondary
                                    )
                                },
                                onClick = {
                                    showTopMenu = false
                                    onExportSession()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("重命名", style = MaterialTheme.typography.bodyMedium) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Edit,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = theme.textSecondary
                                    )
                                },
                                onClick = {
                                    showTopMenu = false
                                    renameInputText = sessionTitle
                                    showRenameDialog = true
                                }
                            )
                        }
                    }
                }
            )
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(theme.background)
                    .navigationBarsPadding()
                    .imePadding()
            ) {
                if (isWaitingForDesktopExtension) {
                    Text(
                        text = "扩展正在等待操作，请在电脑端继续",
                        style = MaterialTheme.typography.bodySmall,
                        color = theme.textSecondary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
                // 1. 排队消息：对齐 pi-web 的紧凑面板（左侧 kind 标签 + 单行文本 + 右上角「放回输入框」）
                if (queuedMessages.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 2.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(theme.surfaceContainerLow)
                            .border(1.dp, theme.outline, RoundedCornerShape(6.dp))
                            .padding(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(1.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 10.dp, end = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "QUEUED (${queuedMessages.size})",
                                fontSize = 9.5.sp,
                                fontFamily = FontFamily.Monospace,
                                letterSpacing = 0.4.sp,
                                color = theme.textMuted
                            )
                            // pi-web 的 recall：把排队内容全部放回输入框（仅通过服务端 clearQueue 成功后的 recallRequest 单一通道回填，杜绝双重粘贴与断网假清空）
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        onClearQueue()
                                    }
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.KeyboardReturn,
                                    contentDescription = "放回输入框",
                                    modifier = Modifier.size(12.dp),
                                    tint = theme.textSecondary
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "放回输入框",
                                    fontSize = 10.5.sp,
                                    color = theme.textSecondary
                                )
                            }
                        }
                        // 只铺前 4 条，避免排队把输入区顶到屏幕外（pi-web 桌面端不受此限）
                        queuedMessages.take(4).forEach { q ->
                            val isSteer = q.kind == "steer"
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = Color.Transparent,
                                    border = BorderStroke(
                                        1.dp,
                                        if (isSteer) theme.primary.copy(alpha = 0.45f) else theme.outline
                                    )
                                ) {
                                    Text(
                                        text = if (isSteer) "steer" else "follow-up",
                                        fontSize = 9.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = if (isSteer) theme.primary else theme.textMuted,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = q.text.replace('\n', ' ').trim(),
                                    fontSize = 11.5.sp,
                                    color = theme.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                        if (queuedMessages.size > 4) {
                            Text(
                                text = "还有 ${queuedMessages.size - 4} 条排队中…",
                                fontSize = 10.sp,
                                color = theme.textMuted,
                                modifier = Modifier.padding(start = 10.dp, top = 1.dp)
                            )
                        }
                    }
                }

                val canSend = inputText.isNotBlank() || attachments.isNotEmpty()

                // 2. 附着在输入框上边沿上方的控制栏（弹性两端布局，模型自适应截断，工具权限与圆圈图标和谐统一，永不变形）
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // 左侧：模型+思考档位胶囊芯片 + 权限预设胶囊芯片 (弹性自适应排布)
                    Row(
                        modifier = Modifier.weight(1f, fill = false),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        // 一体化分段双胶囊芯片 (Split-Pill：左侧选模型，右侧选思考等级，各自独立呼出专属底板)
                        Surface(
                            shape = CircleShape,
                            color = theme.surfaceContainer,
                            border = BorderStroke(1.dp, theme.outline),
                            modifier = Modifier.weight(1f, fill = false)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // 1. 左侧：模型选择热区 (自适应截断，点击弹模型选择面板)
                                Row(
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .clickable { onOpenModelSheet() }
                                        .padding(start = 8.dp, top = 5.dp, end = 6.dp, bottom = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Default.Memory,
                                        contentDescription = "模型选择",
                                        modifier = Modifier.size(13.dp),
                                        tint = theme.primary
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = selectedModel.displayName,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        color = theme.textPrimary,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Spacer(modifier = Modifier.width(2.dp))
                                    Icon(
                                        Icons.Default.KeyboardArrowDown,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                        tint = theme.textSecondary
                                    )
                                }

                                // 细垂直分割线
                                Box(
                                    modifier = Modifier
                                        .width(1.dp)
                                        .height(13.dp)
                                        .background(theme.outline.copy(alpha = 0.8f))
                                )

                                // 2. 右侧：思考等级独立热区 (无 token 括号，三级色彩阶梯直观预警)
                                val isHighThinking = thinkingLevel.isHighBudget
                                val thinkingTint = when {
                                    !selectedModel.supportsThinking -> theme.textMuted
                                    thinkingLevel == ThinkingLevel.OFF -> theme.textSecondary
                                    thinkingLevel == ThinkingLevel.HIGH -> theme.thinkingHigh
                                    thinkingLevel == ThinkingLevel.XHIGH -> theme.thinkingXHigh
                                    thinkingLevel == ThinkingLevel.MAX -> theme.thinkingMax
                                    else -> theme.primary
                                }

                                Row(
                                    modifier = Modifier
                                        .clickable {
                                            if (!selectedModel.supportsThinking) {
                                                android.widget.Toast.makeText(context, "当前模型不支持深度思考", android.widget.Toast.LENGTH_SHORT).show()
                                            } else {
                                                onOpenThinkingSheet()
                                            }
                                        }
                                        .padding(start = 6.dp, top = 5.dp, end = 8.dp, bottom = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Default.Psychology,
                                        contentDescription = "思考等级",
                                        modifier = Modifier.size(13.dp),
                                        tint = thinkingTint
                                    )
                                    Spacer(modifier = Modifier.width(3.dp))
                                    Text(
                                        text = thinkingLevel.value,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        fontWeight = if (isHighThinking) FontWeight.Bold else FontWeight.SemiBold,
                                        color = thinkingTint
                                    )
                                    Spacer(modifier = Modifier.width(1.dp))
                                    Icon(
                                        Icons.Default.KeyboardArrowDown,
                                        contentDescription = null,
                                        modifier = Modifier.size(13.dp),
                                        tint = thinkingTint.copy(alpha = 0.85f)
                                    )
                                }
                            }
                        }

                        // 权限切换胶囊芯片 (1:1 对标 pi-web 的 [wrench] full)
                        Surface(
                            shape = CircleShape,
                            color = theme.surfaceContainer,
                            border = BorderStroke(1.dp, theme.outline),
                            modifier = Modifier.clickable { showToolPresetSheet = true }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.Build,
                                    contentDescription = "权限模式",
                                    modifier = Modifier.size(11.dp),
                                    tint = theme.pinActive
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = currentToolPreset.displayName,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = theme.textPrimary
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.width(6.dp))

                    // 右侧：统一带圈图标按键区 (压缩、引导、后续，统一28dp圆圈，紧凑精致，永不畸变换行)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        // 0. 撤销增强：只在「当前文本仍是本次增强结果」时出现，
                        //    用户后续改动后自动消失，绝不覆盖新写的内容。
                        val canUndoEnhancement = PromptEnhancementRules.canUndo(
                            enhancementUndo,
                            inputText,
                            enhancementConnectionKey ?: ""
                        )
                        if (canUndoEnhancement) {
                            Surface(
                                shape = CircleShape,
                                color = theme.primary.copy(alpha = 0.12f),
                                border = BorderStroke(1.dp, theme.primary.copy(alpha = 0.35f)),
                                modifier = Modifier
                                    .height(28.dp)
                                    .clickable {
                                        val undo = enhancementUndo ?: return@clickable
                                        if (PromptEnhancementRules.canUndo(undo, inputText, enhancementConnectionKey ?: "")) {
                                            enhancementUndo = null
                                            updateDraft(undo.original)
                                            android.widget.Toast.makeText(context, "已恢复原始输入", android.widget.Toast.LENGTH_SHORT).show()
                                        }
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.Undo,
                                        contentDescription = null,
                                        modifier = Modifier.size(12.dp),
                                        tint = theme.primary
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "撤销增强",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = theme.primary
                                    )
                                }
                            }
                        }
                        // 1. 圆圈 + 压缩 / 停止压缩按钮
                        // 对齐 pi-web：同一位置在压缩中变成「停止压缩」（`{type:"abort_compaction"}`），
                        // 而不是把按钮置灰 —— 压缩请求本身没有客户端超时（pi-web 就是裸 fetch），
                        // 卡住时的逃生口就是这个按钮，所以压缩中它必须仍然可点。
                        //
                        // 形态：压缩图标 + 一道斜杠（「不可用 / 取消」的通用语义）。
                        // 不再用 pi-web 那个「红底白方块」：输入框右侧的「停止本轮」就是红底白方块，
                        // 压缩时两个按钮必然同时出现，同形会被读成「重复渲染」的 bug。
                        Surface(
                            shape = CircleShape,
                            color = theme.surfaceContainer,
                            border = BorderStroke(
                                1.dp,
                                if (isCompacting) MaterialTheme.colorScheme.error else theme.outline
                            ),
                            modifier = Modifier
                                .size(28.dp)
                                .clickable {
                                    if (isCompacting) onAbortCompaction() else onCompactContext()
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Default.Compress,
                                    contentDescription = if (isCompacting) "停止压缩" else "压缩上下文",
                                    modifier = Modifier.size(14.dp),
                                    tint = if (isCompacting) MaterialTheme.colorScheme.error else theme.textSecondary
                                )
                                if (isCompacting) {
                                    // 斜杠压在图标上（左下 → 右上），与输入框的实心停止键区分开
                                    Box(
                                        modifier = Modifier
                                            .size(width = 17.dp, height = 1.6.dp)
                                            .rotate(-45f)
                                            .background(
                                                MaterialTheme.colorScheme.error,
                                                RoundedCornerShape(1.dp)
                                            )
                                    )
                                }
                            }
                        }

                        // 2. 任务执行中的带圈动作按键（仅在 isAgentBusy 时呈现）
                        if (isAgentBusy) {
                            // 引导 (Steer) 圆圈图标按键
                            Surface(
                                shape = CircleShape,
                                color = if (canSend) theme.primary else theme.surfaceContainer,
                                border = BorderStroke(
                                    1.dp,
                                    if (canSend) theme.primary else theme.outline
                                ),
                                modifier = Modifier
                                    .size(28.dp)
                                    .clickable(enabled = canSend) {
                                        userJumpedToHistory = false
                                        submitMessage(inputText.trim(), SendKind.STEER)
                                        updateDraft("")
                                    }
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Default.NearMe,
                                        contentDescription = "实时引导 (Steer)",
                                        modifier = Modifier.size(14.dp),
                                        tint = if (canSend) Color.White else theme.textMuted
                                    )
                                }
                            }

                            // 后续 (Follow-up) 圆圈图标按键
                            Surface(
                                shape = CircleShape,
                                color = if (canSend) theme.surfaceContainerHigh else theme.surfaceContainer,
                                border = BorderStroke(
                                    1.dp,
                                    if (canSend) theme.primary.copy(alpha = 0.8f) else theme.outline
                                ),
                                modifier = Modifier
                                    .size(28.dp)
                                    .clickable(enabled = canSend) {
                                        userJumpedToHistory = false
                                        submitMessage(inputText.trim(), SendKind.FOLLOW_UP)
                                        updateDraft("")
                                    }
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.PlaylistAdd,
                                        contentDescription = "后续排队 (Follow-up)",
                                        modifier = Modifier.size(15.dp),
                                        tint = if (canSend) theme.primary else theme.textMuted
                                    )
                                }
                            }
                        }
                    }
                }

                // 3. 核心大圆角舒适输入框容器 (22.dp 圆角 + 充足输入高度 + 零挤压单行占位提示)
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = theme.surfaceContainerLow,
                    border = BorderStroke(
                        1.dp,
                        if (isAgentBusy) theme.primary.copy(alpha = 0.35f) else theme.outline
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    ) {
                        // 1:1 对标 pi-web 的 Edit Mode 提示横条（正在从某条历史消息编辑分支）
                        if (!editingEntryId.isNullOrBlank()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = theme.primary.copy(alpha = 0.12f),
                                border = BorderStroke(1.dp, theme.primary.copy(alpha = 0.25f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        modifier = Modifier.weight(1f),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Edit,
                                            contentDescription = null,
                                            modifier = Modifier.size(12.dp),
                                            tint = theme.primary
                                        )
                                        Text(
                                            text = "从历史提问编辑分支（发送时将清除后续过程）",
                                            fontSize = 11.sp,
                                            color = theme.primary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .clickable { editingEntryId = null }
                                            .padding(horizontal = 4.dp, vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Close,
                                            contentDescription = "取消编辑",
                                            modifier = Modifier.size(11.dp),
                                            tint = theme.primary
                                        )
                                        Text(
                                            text = "取消",
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = theme.primary
                                        )
                                    }
                                }
                            }
                        }

                        // 附件预览列表 (支持图片预览与普通文件标签)
                        if (attachments.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(bottom = 6.dp, start = 2.dp, end = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                attachments.forEachIndexed { idx, att ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = theme.surfaceContainer,
                                        border = BorderStroke(1.dp, theme.outline)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = if (att.isImage) Icons.Default.Image else Icons.Default.AttachFile,
                                                contentDescription = null,
                                                modifier = Modifier.size(13.dp),
                                                tint = theme.primary
                                            )
                                            Text(
                                                text = att.name.take(16),
                                                fontSize = 11.sp,
                                                color = theme.textPrimary,
                                                maxLines = 1
                                            )
                                            Icon(
                                                imageVector = Icons.Default.Close,
                                                contentDescription = "移除附件",
                                                modifier = Modifier
                                                    .size(13.dp)
                                                    .clickable { attachments.removeAt(idx) },
                                                tint = theme.textMuted
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // ── 斜杠命令：在输入框里敲 "/" 就地展开命令列表 ──
                        // （不再于输入框左侧常驻一个命令按钮：日常输入用不上，还挤占一行）
                        val slashQuery = inputText
                            .takeIf { it.startsWith("/") && !it.contains('\n') }
                            ?.drop(1)
                        val showSlashMenu = slashQuery != null && !slashQuery.contains(' ')
                        // 内置命令永远排在服务端命令前面：它们不依赖网关，离线也能看见
                        val paletteCommands = remember(commands) {
                            (BUILTIN_SLASH_COMMANDS + commands)
                                .filter { it.name.isNotBlank() }
                                .distinctBy { "${it.source}:${it.name}" }
                        }
                        val matchedCommands = remember(paletteCommands, slashQuery) {
                            val q = slashQuery?.trim().orEmpty()
                            if (q.isEmpty()) {
                                paletteCommands.take(8)
                            } else {
                                paletteCommands.filter {
                                    it.name.contains(q, ignoreCase = true) ||
                                        it.description.contains(q, ignoreCase = true)
                                }.take(8)
                            }
                        }
                        LaunchedEffect(showSlashMenu, sessionId, commandsRevision) {
                            if (showSlashMenu && !hasLoadedCommands && !isLoadingCommands) {
                                isLoadingCommands = true
                                try {
                                    onLoadCommands().onSuccess {
                                        commands = it
                                        hasLoadedCommands = true
                                    }
                                } finally {
                                    isLoadingCommands = false
                                }
                            }
                        }
                        // ── 扩展斜杠命令参数补全（pi-web 0.20.0 `#1829`） ──
                        val argTarget = remember(inputText, showSlashMenu, extensionUiDialog) {
                            if (showSlashMenu || extensionUiDialog != null) null
                            else SlashArgumentCompletionHelper.detectTarget(inputText)
                        }
                        LaunchedEffect(argTarget, sessionId, commandsRevision, commands, hasLoadedCommands, suppressedArgCompletionText) {
                            val target = argTarget
                            if (target == null || onGetArgumentCompletions == null || inputText == suppressedArgCompletionText) {
                                argCompletions = emptyList()
                                return@LaunchedEffect
                            }
                            var resolvedCommands = commands
                            if (!hasLoadedCommands && !isLoadingCommands) {
                                isLoadingCommands = true
                                try {
                                    onLoadCommands().onSuccess {
                                        commands = it
                                        resolvedCommands = it
                                        hasLoadedCommands = true
                                    }
                                } finally {
                                    isLoadingCommands = false
                                }
                            }
                            if (!SlashArgumentCompletionHelper.isExtensionCommand(target.commandName, resolvedCommands)) {
                                argCompletions = emptyList()
                                return@LaunchedEffect
                            }
                            // 对齐上游 100ms 防抖；若期间文本或会话变化，LaunchedEffect 会自动取消旧协程
                            delay(100)
                            val res = onGetArgumentCompletions(target.commandName, target.prefix)
                            argCompletions = res.getOrElse { emptyList() }
                        }
                        if (!showSlashMenu && argTarget != null && argCompletions.isNotEmpty() && inputText != suppressedArgCompletionText) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = theme.surfaceContainerLow,
                                border = BorderStroke(1.dp, theme.outline),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 2.dp)
                            ) {
                                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "/${argTarget.commandName} 参数建议",
                                            fontSize = 10.5.sp,
                                            color = theme.textMuted,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Text(
                                            text = "${argCompletions.size} 项",
                                            fontSize = 10.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = theme.textMuted
                                        )
                                    }
                                    LazyColumn(modifier = Modifier.heightIn(max = 180.dp)) {
                                        itemsIndexed(
                                            items = argCompletions,
                                            key = { idx, item -> "$idx:${item.value}" }
                                        ) { _, item ->
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clickable {
                                                        val (nextText, _) = SlashArgumentCompletionHelper.applyCompletion(
                                                            inputText,
                                                            argTarget,
                                                            item.value
                                                        )
                                                        suppressedArgCompletionText = nextText
                                                        argCompletions = emptyList()
                                                        updateDraft(nextText)
                                                    }
                                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = item.label,
                                                    fontSize = 12.5.sp,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = theme.primary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                if (item.description.isNotBlank()) {
                                                    Spacer(modifier = Modifier.width(8.dp))
                                                    Text(
                                                        text = item.description,
                                                        fontSize = 10.5.sp,
                                                        color = theme.textMuted,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (showSlashMenu) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = theme.surfaceContainerLow,
                                border = BorderStroke(1.dp, theme.outline),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 2.dp)
                            ) {
                                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                    if (isLoadingCommands && matchedCommands.isEmpty()) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(12.dp),
                                                strokeWidth = 1.6.dp,
                                                color = theme.primary
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text("正在读取命令列表…", fontSize = 11.sp, color = theme.textMuted)
                                        }
                                    } else if (matchedCommands.isEmpty()) {
                                        Text(
                                            text = "没有匹配的命令",
                                            fontSize = 11.5.sp,
                                            color = theme.textMuted,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                        )
                                    } else {
                                        LazyColumn(modifier = Modifier.heightIn(max = 216.dp)) {
                                            items(matchedCommands, key = { it.source + ":" + it.name }) { cmd ->
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .clickable {
                                                            // 选中即填入输入框；尾部空格会让菜单自然收起，光标在命令后
                                                            updateDraft("/${cmd.name} ")
                                                        }
                                                        .padding(horizontal = 12.dp, vertical = 7.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        text = "/${cmd.name}",
                                                        fontSize = 12.5.sp,
                                                        fontFamily = FontFamily.Monospace,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = theme.primary
                                                    )
                                                    if (cmd.description.isNotBlank()) {
                                                        Spacer(modifier = Modifier.width(8.dp))
                                                        Text(
                                                            text = cmd.description,
                                                            fontSize = 10.5.sp,
                                                            color = theme.textMuted,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                            modifier = Modifier.weight(1f)
                                                        )
                                                    } else if (cmd.sourceLabel.isNotBlank()) {
                                                        Spacer(modifier = Modifier.weight(1f))
                                                    }
                                                    if (cmd.sourceLabel.isNotBlank()) {
                                                        Spacer(modifier = Modifier.width(6.dp))
                                                        Text(
                                                            text = cmd.sourceLabel,
                                                            fontSize = 9.5.sp,
                                                            color = theme.textMuted
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 38.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // 左侧：圆形附件按钮
                            Surface(
                                shape = CircleShape,
                                color = if (attachments.isNotEmpty()) theme.primary.copy(alpha = 0.15f) else theme.surfaceContainer,
                                modifier = Modifier
                                    .size(34.dp)
                                    .clickable { attachmentPicker.launch("*/*") }
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Default.AttachFile,
                                        contentDescription = "添加图片或文件",
                                        tint = if (attachments.isNotEmpty()) theme.primary else theme.textSecondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }

                            // 中间：真正宽敞、无默认内边距裁剪的输入区域
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 38.dp)
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                if (inputText.isEmpty()) {
                                    Text(
                                        text = when {
                                            // 对齐 pi-web 的占位文案：压缩期间的普通消息会被 pi-web park，
                                            // 压缩结束后按 FIFO 下发，不会丢。
                                            isCompacting -> "正在压缩…消息会排队，压缩结束后发送"
                                            isAgentBusy -> "输入指令后点击上方引导/排队图标..."
                                            else -> "向 Agent 发送指令..."
                                        },
                                        color = theme.textMuted,
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                BasicTextField(
                                    value = inputText,
                                    onValueChange = { updateDraft(it) },
                                    modifier = Modifier.fillMaxWidth(),
                                    maxLines = 5,
                                    textStyle = TextStyle(
                                        color = theme.textPrimary,
                                        fontSize = 14.5.sp,
                                        lineHeight = 20.sp
                                    ),
                                    cursorBrush = SolidColor(theme.primary)
                                )
                            }

                            // 提示词增强：把草稿交给当前模型改写成更清晰的指令。
                            // 只回填输入框，绝不自动发送（用户必须自己确认后才会发出）。
                            if (enhancementEnabled) {
                                val enhanceBlocked = PromptEnhancementRules.blockedReason(
                                    inputText,
                                    promptEnhancementCapability?.maxDraftChars
                                        ?: PromptEnhancementRules.MAX_DRAFT_CHARS
                                )
                                val canEnhance = !isEnhancing &&
                                    enhanceBlocked == null &&
                                    editingEntryId.isNullOrBlank()
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .semantics {
                                            contentDescription = when {
                                                isEnhancing -> "取消提示词增强"
                                                enhanceBlocked != null -> "提示词增强不可用：$enhanceBlocked"
                                                else -> "增强提示词"
                                            }
                                        }
                                        .clickable(enabled = isEnhancing || canEnhance) {
                                            if (isEnhancing) cancelEnhancement() else startPromptEnhancement()
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Surface(
                                        shape = CircleShape,
                                        color = when {
                                            isEnhancing -> theme.primary.copy(alpha = 0.15f)
                                            canEnhance -> theme.surfaceContainerHigh
                                            else -> theme.surfaceContainer
                                        },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            if (isEnhancing) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(15.dp),
                                                    strokeWidth = 1.6.dp,
                                                    color = theme.primary
                                                )
                                            } else {
                                                Icon(
                                                    imageVector = Icons.Default.AutoFixHigh,
                                                    contentDescription = null,
                                                    tint = if (canEnhance) theme.primary else theme.textMuted,
                                                    modifier = Modifier.size(17.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // 右侧：行业标准主动作按钮
                            // 空闲时为圆形上箭头发送按钮；运行中为红色填充圆圈 + 中央白色正方形块（停止按钮）
                            if (!isAgentBusy) {
                                Surface(
                                    shape = CircleShape,
                                    color = if (canSend) theme.primary else theme.surfaceContainerHigh,
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clickable(enabled = canSend) {
                                            userJumpedToHistory = false
                                            submitMessage(inputText.trim(), SendKind.SEND)
                                            updateDraft("")
                                        }
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            Icons.Default.ArrowUpward,
                                            contentDescription = "发送",
                                            tint = if (canSend) Color.White else theme.textMuted,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            } else {
                                // 行业标准停止按钮：红色填充圆圈 + 内部纯白正方形块，无多余文字
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clickable { onStopAgent() }
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Box(
                                            modifier = Modifier
                                                .size(11.dp)
                                                .background(Color.White, RoundedCornerShape(2.dp))
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 4. 底部极简指标栏（4 个核心参数合理分布，左右安全边距避免圆角屏遮挡，点击呼出 HUD）
                val percent = (tokenStats.contextUsagePercent * 100).toInt().coerceIn(0, 100)
                // 进度条百分比必须夹在 0~100，但超窗时不能再写「100%」了事 ——
                // 那和「刚好装满」长得一模一样，用户看不出真实上下文已经爆了。
                val ctxPercentLabel = if (tokenStats.isContextOverflow) "$percent%+" else "$percent%"
                val inTokens = TokenStats.formatTokenCompact(tokenStats.inputTokens)
                val outTokens = TokenStats.formatTokenCompact(tokenStats.outputTokens)
                val cacheTokensStr = TokenStats.formatCacheCompact(tokenStats.cacheReadTokens)
                val ctxColor = when {
                    percent >= 90 -> MaterialTheme.colorScheme.error
                    percent >= 70 -> theme.warning
                    else -> theme.textSecondary
                }

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showHudDialog = true },
                    color = Color.Transparent
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        // 1) 上下文占用 (图标 + 百分比)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.DataUsage,
                                contentDescription = "上下文占用",
                                modifier = Modifier.size(12.dp),
                                tint = ctxColor
                            )
                            Text(
                                text = ctxPercentLabel,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = ctxColor
                            )
                        }

                        // 2) 输入 Token (↑ in)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "↑",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = theme.textMuted
                            )
                            Text(
                                text = "$inTokens in",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = theme.textSecondary
                            )
                        }

                        // 3) 输出 Token (↓ out)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "↓",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = theme.textMuted
                            )
                            Text(
                                text = "$outTokens out",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = theme.textSecondary
                            )
                        }

                        // 4) 缓存读取 Token (闪电图标 + 自动换算，如 58.9k cache R)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Bolt,
                                contentDescription = "缓存读取",
                                modifier = Modifier.size(12.dp),
                                tint = if (tokenStats.cacheReadTokens > 0) theme.primary else theme.textMuted
                            )
                            Text(
                                text = cacheTokensStr,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                fontWeight = if (tokenStats.cacheReadTokens > 0) FontWeight.Medium else FontWeight.Normal,
                                color = if (tokenStats.cacheReadTokens > 0) theme.textPrimary else theme.textMuted
                            )
                        }
                    }
                }
            }
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            // 首屏正文还在路上：屏幕正中一枚加载圈（对上“白屏里什么都没有”的观感）
            if (isFirstScreenLoading) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 2.dp,
                        color = theme.primary.copy(alpha = 0.85f)
                    )
                }
            }
            // 正文区整体套一层 Density：用户把「聊天正文字号」调大时，Markdown 正文 / 代码 / 标题
            // 全部按同一比例放大，而输入栏、标题栏、间距（dp）不受影响。
            val chatContentDensity = rememberChatContentDensity()
            // 提问大纲安全避让宽度：平滑过渡右侧边距，避免数据到达后会话窗口突然缩窄 20dp 的突兀感
            val contentEndPadding by animateDpAsState(
                targetValue = if (allTurns.isNotEmpty()) 32.dp else 12.dp,
                animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
                label = "chatContentEndPadding"
            )
            val scrollToBottomEndPadding by animateDpAsState(
                targetValue = if (allTurns.isNotEmpty()) 36.dp else 16.dp,
                animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
                label = "scrollToBottomEndPadding"
            )
            CompositionLocalProvider(
                LocalMediaViewport provides mediaViewport,
                LocalDensity provides chatContentDensity
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .onGloballyPositioned { mediaViewport.rect = it.boundsInWindow() }
                        .padding(start = 12.dp, end = contentEndPadding),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // 顶部加载哨兵：只占一行。触顶即自动向 PC 续批，加载中显示一枚细圆圈
                    // （此前这里是一张占满一屏的「已折叠 N 条早期记录」大卡片，已按大厂 App 惯例移除）
                    if (showHistoryTopLoader) {
                        item(key = "history_top_loader") {
                            HistoryTopLoader(
                                isLoading = isLoadingOlder,
                                hiddenCount = earlierTurnCount,
                                onClick = {
                                    captureViewportAnchor()
                                    onLoadOlder()
                                }
                            )
                        }
                    } else if (conversation.size > 6) {
                        item(key = "history_origin_banner") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                HorizontalDivider(
                                    modifier = Modifier.weight(1f),
                                    color = theme.outline.copy(alpha = 0.35f),
                                    thickness = 0.6.dp
                                )
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = theme.surfaceContainerLow,
                                    border = BorderStroke(0.7.dp, theme.outline.copy(alpha = 0.55f)),
                                    modifier = Modifier.padding(horizontal = 10.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Flag,
                                            contentDescription = null,
                                            tint = theme.primary.copy(alpha = 0.85f),
                                            modifier = Modifier.size(11.dp)
                                        )
                                        Text(
                                            text = "本次已加载的起点 · 共 ${conversation.size} 条记录",
                                            fontSize = 10.5.sp,
                                            color = theme.textMuted
                                        )
                                    }
                                }
                                HorizontalDivider(
                                    modifier = Modifier.weight(1f),
                                    color = theme.outline.copy(alpha = 0.35f),
                                    thickness = 0.6.dp
                                )
                            }
                        }
                    }

                    // 若首个提问前有系统前置消息 (例如欢饮语)
                    val firstUserIdx = allTurns.firstOrNull()?.userIndex ?: conversation.size
                    if (firstUserIdx > 0) {
                        val leadingSlice = conversation.subList(0, firstUserIdx.coerceAtMost(conversation.size))
                        items(leadingSlice, key = { it.id }) { item ->
                            ChatMessageItem(
                                item = item,
                                showModelHeader = false,
                                defaultModelName = selectedModel.displayName,
                                onEditFromHere = editFromMessage,
                                onForkFromHere = onForkFromMessage,
                                onOpenBashOutput = { p, t -> openBashOutput(p, t) },
                                onOpenFilePreview = { p -> openFilePreview(p) },
                                onOpenWidget = { w -> widgetOverlay = w },
                                onOpenLink = { href -> openLinkTarget(href, sessionCwd) },
                                isEditing = !editingEntryId.isNullOrBlank() && item.entryId == editingEntryId,
                                onCancelEdit = { editingEntryId = null },
                                isLiveStreamingTail = item.id == liveStreamingItemId
                            )
                        }
                    }

                    // 遍历渲染每个回合（对标 pi-web ProcessDetailsGroup 与最终回答）。
                    // 全量渲染：LazyColumn 本身只组合可见项，无需再自己维护窗口 —— 之前那套
                    // 「按条数切窗口 / 行数补偿锚定」正是各种空白与停半路的来源。
                    allTurns.forEach { turn ->
                        // 1. 用户提问
                        item(
                            key = "turn_${turn.turnNumber}_user_${turn.userMessage.id}",
                            contentType = "chat_user"
                        ) {
                            ChatMessageItem(
                                item = turn.userMessage,
                                showModelHeader = false,
                                defaultModelName = selectedModel.displayName,
                                onEditFromHere = editFromMessage,
                                // 对标 pi-web：编辑目标条目高亮，工具条换成「取消」
                                isEditing = !editingEntryId.isNullOrBlank() && turn.userMessage.entryId == editingEntryId,
                                onCancelEdit = { editingEntryId = null },
                                onForkFromHere = { userItem ->
                                    onForkFromMessage?.invoke(userItem)
                                },
                                onOpenBashOutput = { p, t -> openBashOutput(p, t) },
                                onOpenFilePreview = { p -> openFilePreview(p) },
                                onOpenWidget = { w -> widgetOverlay = w },
                                onOpenLink = { href -> openLinkTarget(href, sessionCwd) }
                            )
                        }

                        // 2. 过程折叠组 (ProcessDetailsGroup: > 4 条消息 · 4 次工具调用 · 耗时 2m 13s)
                        if (turn.processItems.isNotEmpty()) {
                            item(
                                key = "turn_${turn.turnNumber}_process_${turn.userMessage.id}",
                                contentType = "chat_process"
                            ) {
                                ProcessDetailsGroup(
                                    messageCount = turn.processItems.size,
                                    toolCallCount = turn.toolCount,
                                    durationMs = turn.durationMs,
                                    defaultExpanded = turn.isRunning || turn.finalAnswerItem == null
                                ) {
                                    // 长回合只渲染最近 N 条（ProcessWindowPolicy）：组内是普通 Column，
                                    // 展开时全部同时组合，上百次工具调用的回合会一次性铺满几十张卡片。
                                    //
                                    // 记住的是「用户多展开了几步」，不是窗口绝对值：回合是活的，
                                    // 每次重组都按**当前**过程项总数重算窗口。以前 remember 的是
                                    // initialLimit(total)，它冻在首次组合（那时往往只有 1~2 条）上，
                                    // 界面就变成「12 条消息 · 只显示最新 1 条 + 显示更早的 11 条」。
                                    val processTotal = turn.processItems.size
                                    var extraProcessSteps by remember(turn.userMessage.id) { mutableIntStateOf(0) }
                                    val processLimit =
                                        ProcessWindowPolicy.limitFor(processTotal, extraProcessSteps)
                                    val hiddenProcessCount =
                                        ProcessWindowPolicy.hiddenCount(processTotal, processLimit)
                                    if (hiddenProcessCount > 0) {
                                        ProcessWindowExpandRow(hiddenCount = hiddenProcessCount) {
                                            extraProcessSteps++
                                        }
                                    }
                                    turn.processItems.takeLast(processLimit).forEach { procItem ->
                                        key(procItem.id) {
                                            ChatMessageItem(
                                                item = procItem,
                                                showModelHeader = false,
                                                defaultModelName = selectedModel.displayName,
                                                onEditFromHere = editFromMessage,
                                                onForkFromHere = onForkFromMessage,
                                                onOpenBashOutput = { p, t -> openBashOutput(p, t) },
                                                onOpenFilePreview = { p -> openFilePreview(p) },
                                                onOpenWidget = { w -> widgetOverlay = w },
                                                onOpenLink = { href -> openLinkTarget(href, sessionCwd) },
                                                isLiveStreamingTail = procItem.id == liveStreamingItemId
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 3. 生成式 UI 微组件（`show_widget`）
                        //
                        // 刻意放在过程组**之外**、最终答复之前：它是本回合的内容产出，
                        // 跟着过程组收起就变成「要先展开才看得到」。
                        turn.widgetItems.forEach { widgetItem ->
                            item(
                                key = "turn_${turn.turnNumber}_widget_${widgetItem.id}",
                                contentType = "chat_widget"
                            ) {
                                ChatMessageItem(
                                    item = widgetItem,
                                    showModelHeader = false,
                                    defaultModelName = selectedModel.displayName,
                                    onEditFromHere = editFromMessage,
                                    onForkFromHere = onForkFromMessage,
                                    onOpenBashOutput = { p, t -> openBashOutput(p, t) },
                                    onOpenFilePreview = { p -> openFilePreview(p) },
                                    onOpenWidget = { w -> widgetOverlay = w },
                                    onOpenLink = { href -> openLinkTarget(href, sessionCwd) },
                                    isLiveStreamingTail = widgetItem.id == liveStreamingItemId
                                )
                            }
                        }

                        // 4. 助手最终答复 (Final Answer)
                        if (turn.finalAnswerItem != null) {
                            val ans = turn.finalAnswerItem
                            val showModelHeader = !ans.modelName.isNullOrBlank()
                            item(
                                key = "turn_${turn.turnNumber}_ans_${ans.id}",
                                contentType = "chat_answer"
                            ) {
                                ChatMessageItem(
                                    item = ans,
                                    showModelHeader = showModelHeader,
                                    defaultModelName = selectedModel.displayName,
                                    onEditFromHere = editFromMessage,
                                    onForkFromHere = onForkFromMessage,
                                    onOpenBashOutput = { p, t -> openBashOutput(p, t) },
                                    onOpenFilePreview = { p -> openFilePreview(p) },
                                    onOpenWidget = { w -> widgetOverlay = w },
                                    onOpenLink = { href -> openLinkTarget(href, sessionCwd) },
                                    isLiveStreamingTail = ans.id == liveStreamingItemId
                                )
                            }
                        }
                    }

                    // 历史尚未到达时只画一条静默骨架（对齐 pi-web：不显示「正在同步历史…」类文案）
                    if (conversation.isEmpty()) {
                        item(key = "chat_empty_hint") {
                            // 加载中不再放任何文案（居中加载圈在上一层 Box 里），
                            // 只有「确实没有对话」时才提示开始。
                            if (!isFirstScreenLoading) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 48.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "还没有对话，发送指令开始",
                                        fontSize = 12.sp,
                                        color = theme.textMuted
                                    )
                                }
                            }
                        }
                    }

                    // 1:1 对标 pi-web ChatWindow.tsx:1337：
                    // {agentRunning && !hasStreamingContent && (agentPhase || isCompacting) && (...)}
                    // 1) 仅在有明确阶段（!agentPhaseLabel.isNullOrBlank()）或压缩中时呈现，严禁无脑 fallback "正在等待模型..."；
                    // 2) 若当前尾部正在流式吐字（hasStreamingContent），绝不呈现等待状态条；
                    // 3) 会话有正文时才展示（避免首屏空白刷噪音）。
                    val hasStreamingContent = messages.lastOrNull()?.let {
                        it.isStreaming && (it.content.isNotEmpty() || !it.thinking.isNullOrEmpty())
                    } == true
                    val effectivePhaseText = when {
                        // 对齐 pi-web 的 `chat.compactingQueued`：「正在压缩… · N 条排队中」
                        isCompacting && queuedMessages.isNotEmpty() ->
                            "正在压缩上下文… · ${queuedMessages.size} 条排队中"
                        isCompacting -> "正在压缩上下文..."
                        !agentPhaseLabel.isNullOrBlank() -> agentPhaseLabel
                        else -> null
                    }
                    if ((isAgentBusy || isCompacting) && conversation.isNotEmpty() && !hasStreamingContent && effectivePhaseText != null) {
                        item(key = "pi_web_agent_phase_indicator") {
                            PiWebPhaseIndicator(text = effectivePhaseText)
                        }
                    }
                }
            }

            // ── 1:1 对标 pi-web 右侧时间轴导轨与历次提问大纲抽屉 (ChatMinimap) ──
            AnimatedVisibility(
                visible = allTurns.isNotEmpty(),
                enter = fadeIn(animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing)),
                exit = fadeOut(animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)),
                modifier = Modifier.matchParentSize()
            ) {
                // 时间轴当前高亮档位：直接读「首个可见行」的 key（turn_<n>_…）解析回合号。
                // 旧实现用 firstVisibleItemIndex 减去顶部横幅再当回合下标猜，一旦回合被折叠成
                // 「过程组 / 最终答复」多行（或上滑续批插入新行），索引与回合号就对不上，高亮乱跳。
                var activeTurnNumber by remember(sessionId) { mutableStateOf(allTurns.firstOrNull()?.turnNumber ?: 1) }
                // 点击后 1.6s 内锁定高亮（对标 pi-web 的 M.current 锁）。
                // 没这个锁时，跳转那一帧布局还没稳，按“可见行”重算一次就会把高亮回退到上一行，
                // 表现就是「点 N ，深蓝色却亮在 N-1」。
                var activeTurnLockUntil by remember(sessionId) { mutableStateOf(0L) }

                LaunchedEffect(listState) {
                    snapshotFlow {
                        val info = listState.layoutInfo
                        val viewport = (info.viewportEndOffset - info.viewportStartOffset).coerceAtLeast(1)
                        // pi-web 的取点口径：锚点 = 视口顶端往下 30%，
                        // 在所有「回合起始行」（turn_N_user_*）里选离锚点最近的那个，
                        // 距离相同取靠前的（对应它 reduce 里的严格小于）。
                        val anchor = info.viewportStartOffset + viewport * 0.3f
                        info.visibleItemsInfo
                            .asSequence()
                            .mapNotNull { row ->
                                turnStartFromRowKey(row.key)?.let { num -> num to row.offset }
                            }
                            .minWithOrNull(
                                compareBy(
                                    { kotlin.math.abs(it.second - anchor) },
                                    { it.second }
                                )
                            )
                            ?.first
                    }.collect { num ->
                        if (num == null) return@collect
                        if (System.currentTimeMillis() < activeTurnLockUntil) return@collect
                        activeTurnNumber = num
                    }
                }

                PiWebChatMinimap(
                    turns = allTurns,
                    activeTurnNumber = activeTurnNumber,
                    hasEarlierOnServer = hasEarlierOnServer,
                    earlierTurnCount = earlierTurnCount,
                    isLoadingEarlier = isLoadingOlder,
                    onLoadEarlier = onLoadOlder,
                    onJumpToUserMessage = { turn ->
                        userJumpedToHistory = true
                        // 时间轴跳转＝主动离开底部，流式期间不得再抢视口
                        followTail = false
                        val turnIdx = allTurns.indexOfFirst { it.turnNumber == turn.turnNumber }
                        if (turnIdx >= 0) {
                            // pi-web 的 H()：先把目标节点直接设为高亮并锁 1.6s，
                            // 再滚到「该回合顶部落在视口 30%」的位置，这样高亮与内容对得上。
                            activeTurnNumber = turn.turnNumber
                            activeTurnLockUntil = System.currentTimeMillis() + 1_600L
                            coroutineScope.launch {
                                val vp = listState.layoutInfo.let { it.viewportEndOffset - it.viewportStartOffset }
                                val anchorPx = (vp * 0.3f).toInt()
                                listState.scrollToItem(turnStartRowIndex(turnIdx), -anchorPx)
                            }
                        }
                    },
                    onJumpToAssistant = { turn ->
                        userJumpedToHistory = true
                        val turnIdx = allTurns.indexOfFirst { it.turnNumber == turn.turnNumber }
                        if (turnIdx >= 0) {
                            val t = allTurns[turnIdx]
                            // 落到真实存在的那一行：没最终答复就停在回合起点，
                            // 否则会多跑一格、直接跳到下一个回合。
                            var row = turnStartRowIndex(turnIdx)
                            if (t.processItems.isNotEmpty()) row += 1
                            row += t.widgetItems.size
                            if (t.finalAnswerItem != null) row += 1
                            val maxRow = listState.layoutInfo.totalItemsCount - 1
                            if (maxRow >= 0) row = row.coerceIn(0, maxRow)
                            activeTurnNumber = turn.turnNumber
                            activeTurnLockUntil = System.currentTimeMillis() + 1_600L
                            coroutineScope.launch {
                                val vp = listState.layoutInfo.let { it.viewportEndOffset - it.viewportStartOffset }
                                val anchorPx = (vp * 0.3f).toInt()
                                listState.scrollToItem(row, -anchorPx)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }

            // ── 回到底部悬浮按钮：下箭头加圆圈图标在正文框右下角 (对标行业标准与用户要求) ──
            // 显示条件对齐 pi-web 的 shouldShowScrollToLatest：用**距底距离 + 8px 容差**，
            // 而且只在「已经不再跟随」时才出现。裸绑 listState.canScrollForward 会让它在
            // 流式期间每一帧翻一次（内容一长高就 true、跟随一跳回就又 false），
            // AnimatedVisibility 的 fadeIn/scaleIn 反复重开 → 右下角那颗按钮一直在闪。
            val showScrollToBottom by remember(listState) {
                derivedStateOf {
                    userJumpedToHistory ||
                        (!followTail && ScrollFollowPolicy.shouldShowScrollToLatest(distanceToBottom))
                }
            }
            AnimatedVisibility(
                visible = showScrollToBottom,
                enter = fadeIn() + scaleIn(),
                exit = fadeOut() + scaleOut(),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = scrollToBottomEndPadding, bottom = 12.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = theme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, theme.outline.copy(alpha = 0.85f)),
                    shadowElevation = 5.dp,
                    modifier = Modifier
                        .size(38.dp)
                        .clickable {
                            userJumpedToHistory = false
                            followTail = true
                            coroutineScope.launch {
                                if (conversation.isNotEmpty()) scrollToVeryBottom()
                            }
                        }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.KeyboardArrowDown,
                            contentDescription = "回到底部",
                            tint = theme.primary,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
        }
    }

    // 权限模式与工具预设选择面板 (对标 pi-web)
    if (showToolPresetSheet) {
        ToolPresetBottomSheet(
            currentPreset = currentToolPreset,
            onPresetSelected = { preset ->
                onToolPresetChange(preset)
            },
            onDismissRequest = { showToolPresetSheet = false },
            onOpenToolDefinitions = onLoadToolDefinitions?.let {
                { showToolDefinitionsSheet = true }
            }
        )
    }

    // 工具定义面板：回答「这一档预设到底装进了哪些工具」
    val toolDefinitionsLoader = onLoadToolDefinitions
    // 会话没了（新建对话/会话被重建）就顺手关掉：否则它会一直留在「开启」状态，
    // 等下一个会话出现时突然弹出来。
    LaunchedEffect(toolDefinitionsLoader == null) {
        if (toolDefinitionsLoader == null) showToolDefinitionsSheet = false
    }
    if (showToolDefinitionsSheet && toolDefinitionsLoader != null) {
        ToolDefinitionsSheet(
            load = toolDefinitionsLoader,
            onDismissRequest = { showToolDefinitionsSheet = false }
        )
    }

    // ── 全屏文件查看器：bash 完整输出 / 文件文本 / 图片 / Word / PDF / 音视频 ──
    // 手机走全屏页面：半屏 ModalBottomSheet 的 nested-scroll 会把「正文滚动」变成
    // 「sheet 拖拽」，一上滑就缩回半屏，且读到末尾下拉会误关闭。
    // 平板（≥600dp）的左聊天 + 右文档分栏见 docs/DESIGN-artifact-viewer.md。
    val viewerTitle = artifactTitle
    if (viewerTitle != null) {
        ArtifactViewerFullScreen(
            title = viewerTitle,
            path = artifactPath,
            meta = artifactMeta,
            kind = artifactKind,
            text = artifactText,
            image = artifactImage,
            pdfFile = artifactPdfFile,
            docxHtml = artifactDocxHtml,
            officePreview = artifactOffice,
            message = artifactMessage,
            rawMode = artifactRawMode,
            isLoading = isLoadingArtifact,
            isLoadingMore = isLoadingMoreArtifact,
            truncated = artifactTruncated,
            nextOffset = artifactNextOffset,
            sizeBytes = artifactSizeBytes,
            isOpeningExternally = isOpeningExternally,
            sessionCwd = sessionCwd,
            onResolveMediaSource = { p -> onResolveFileSource(p) },
            onDownloadMediaToCache = onDownloadFileToCache,
            onBack = {
                artifactRequestSeq += 1
                artifactTitle = null
                artifactText = null
                artifactImage = null
                artifactPdfFile = null
                artifactDocxHtml = null
                artifactOffice = null
                isLoadingArtifact = false
                isLoadingMoreArtifact = false
            },
            onToggleRawMode = { raw -> artifactRawMode = raw },
            onLoadMore = { loadMoreArtifact() },
            onOpenExternal = { openArtifactExternally() },
            onReload = { artifactPath?.let { openFilePreview(it) } },
            onWatchFileChanges = onWatchFileChanges,
            onOpenLink = { href, baseDir -> openLinkTarget(href, baseDir) },
            onCopyText = { value ->
                clipboardManager.setText(AnnotatedString(value))
                android.widget.Toast.makeText(context, "已复制", android.widget.Toast.LENGTH_SHORT).show()
            },
            onAtMention = { relPath ->
                val mentionText = MentionText.mention(relPath)
                val nextDraft = if (inputText.isBlank() || inputText.endsWith(' ')) {
                    inputText + mentionText
                } else {
                    "$inputText $mentionText"
                }
                updateDraft(nextDraft)
                draftPrefs.saveSessionDraftWithUndo(sessionId, nextDraft, null)
                artifactRequestSeq += 1
                artifactTitle = null
                artifactText = null
                artifactImage = null
                artifactPdfFile = null
                artifactDocxHtml = null
                artifactOffice = null
                isLoadingArtifact = false
                isLoadingMoreArtifact = false
                android.widget.Toast.makeText(context, "已引用到输入框: $mentionText", android.widget.Toast.LENGTH_SHORT).show()
            },
            onDownloadFile = { path ->
                coroutineScope.launch {
                    android.widget.Toast.makeText(context, "正在下载到手机…", android.widget.Toast.LENGTH_SHORT).show()
                    onDownloadFileToCache(path)
                        .onSuccess { cacheFile ->
                            val displayName = FileLinks.displayName(path).ifBlank { cacheFile.name }
                            val mime = artifactMime.takeIf { path == artifactPath && it.isNotBlank() }
                                ?: FileDownloader.getMimeType(displayName)
                            saveCachedFileToDownloads(context, cacheFile, displayName, mime)
                                .onSuccess { savedPath ->
                                    android.widget.Toast.makeText(
                                        context,
                                        "已下载到: $savedPath",
                                        android.widget.Toast.LENGTH_LONG
                                    ).show()
                                }
                                .onFailure { err ->
                                    android.widget.Toast.makeText(
                                        context,
                                        "下载失败: ${err.message}",
                                        android.widget.Toast.LENGTH_LONG
                                    ).show()
                                }
                        }
                        .onFailure { err ->
                            android.widget.Toast.makeText(
                                context,
                                "下载失败: ${err.message}",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                }
            }
        )
    }

    // 生成式 UI 微组件全屏查看页（容器形态与文件查看器一致：手机全屏页，不用半屏 sheet）
    val openWidget = widgetOverlay
    if (openWidget != null) {
        WidgetViewerScreen(
            payload = openWidget,
            onClose = { widgetOverlay = null }
        )
    }

    // 工作目录 Git 变更全屏界面（替换原有的 ModalBottomSheet 狭窄弹窗）
    if (showGitChangesScreen) {
        GitChangesFullScreen(
            cwd = sessionCwd.ifBlank { currentProject },
            onBack = { showGitChangesScreen = false },
            onLoadGitStatus = onLoadGitStatus,
            onLoadGitDiff = onLoadGitDiff,
            onLoadFileText = onLoadFileText,
            onOpenLinkTarget = { href, baseDir ->
                showGitChangesScreen = false
                openLinkTarget(href, baseDir)
            }
        )
    }

    if (showHudDialog) {
        TokenStatsHudDialog(
            stats = tokenStats,
            compactionRecords = compactionRecords,
            streamLastEventAtMs = streamLastEventAtMs,
            lastSnapshotAtMs = lastSnapshotAtMs,
            sseConnected = sseState == SseConnectionState.CONNECTED,
            onCompactClick = {
                showHudDialog = false
                onCompactContext()
            },
            onDismiss = { showHudDialog = false }
        )
    }

    if (showBranchTreeSheet) {
        BranchTreeBottomSheet(
            treeNodes = branchTreeNodes,
            activeLeafId = activeLeafId,
            isAgentBusy = isAgentBusy,
            onSelectEntry = { targetId ->
                showBranchTreeSheet = false
                onNavigateToEntry(targetId)
            },
            onDismiss = { showBranchTreeSheet = false }
        )
    }

    // 扩展的对话框：会话可能正因其停住（含 session_start 阶段），所以它盖在聊天页上而不是塞进某个面板
    extensionUiDialog?.let { dialog ->
        ExtensionUiDialogHost(dialog = dialog, onRespond = onExtensionUiRespond)
    }

    // 会话目录已被删除：上游 pi 的做法是「换个目录 Fork 继续」，不用另造一套入口。
    forkIntoCwdOffer?.let { offer ->
        ForkIntoCwdDialog(
            offer = offer,
            onDismiss = onDismissForkIntoCwd,
            onConfirm = { target -> onForkIntoCwd?.invoke(offer, target) }
        )
    }

    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text("重命名会话", style = MaterialTheme.typography.titleMedium) },
            text = {
                OutlinedTextField(
                    value = renameInputText,
                    onValueChange = { renameInputText = it },
                    singleLine = true,
                    label = { Text("会话标题") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val t = renameInputText.trim()
                        if (t.isNotBlank()) {
                            onRenameSession(t)
                        }
                        showRenameDialog = false
                    }
                ) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) {
                    Text("取消")
                }
            }
        )
    }
    }
}


/**
 * 对标 pi-web ChatWindow.tsx 的底部脉冲等待状态提示 ("正在等待模型...")
 */
@Composable
fun PiWebPhaseIndicator(text: String) {
    val theme = LocalAppTheme.current
    val infiniteTransition = rememberInfiniteTransition(label = "phase_pulse")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_alpha"
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp, horizontal = 2.dp)
            .alpha(alpha),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = theme.textSecondary
        )
    }
}

/**
 * pi 的条目标签气泡（pi-web `components/EntryLabel.tsx` 的 `EntryLabelMark`）。
 * 取色跟着主题的 accent（AppTheme.primary），与其他徽章保持同一套视觉。
 */
@Composable
private fun EntryLabelChips(labels: List<String>, alignEnd: Boolean) {
    val theme = LocalAppTheme.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (alignEnd) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically
    ) {
        labels.forEach { label ->
            Row(
                modifier = Modifier
                    .padding(end = 4.dp)
                    .border(1.dp, theme.primary.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                    .background(theme.primary.copy(alpha = 0.10f), RoundedCornerShape(999.dp))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "🔖 $label",
                    fontSize = 11.sp,
                    color = theme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun ChatMessageItem(
    item: ChatItem,
    showModelHeader: Boolean = false,
    defaultModelName: String = "",
    onEditFromHere: ((ChatItem) -> Unit)? = null,
    onForkFromHere: ((ChatItem) -> Unit)? = null,
    /** 打开 bash 完整输出：由 ChatScreen 注入，工具卡里才有入口 */
    onOpenBashOutput: ((path: String, title: String) -> Unit)? = null,
    /** 打开文件预览：由 ChatScreen 注入 */
    onOpenFilePreview: ((path: String) -> Unit)? = null,
    /** 打开生成式 UI 微组件（`show_widget`）：由 ChatScreen 注入 */
    onOpenWidget: ((WidgetPayload) -> Unit)? = null,
    /** Markdown 链接点击（对标 pi-web MarkdownBody 的 onOpenFile）：由 ChatScreen 注入 */
    onOpenLink: ((href: String) -> Unit)? = null,
    /** 「当前唯一在流式的那条」（对标 pi-web 的单数 streamingMessage）：只有它为真才挂实时指标 */
    isLiveStreamingTail: Boolean = false,
    /** 该条正是「从此处编辑」的编辑目标（对标 pi-web 的 isEditing）：气泡高亮 + 工具条换成「取消」 */
    isEditing: Boolean = false,
    onCancelEdit: (() -> Unit)? = null
) {
    val theme = LocalAppTheme.current
    var isThinkingExpanded by remember { mutableStateOf(false) }
    var isToolExpanded by remember { mutableStateOf(false) }
    val clipboardManager = LocalClipboardManager.current

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        // pi-web 0.25.0：pi 的条目标签（EntryLabelMark）挂在所标记消息的上方，贴该消息所在一侧。
        if (item.labels.isNotEmpty()) {
            EntryLabelChips(labels = item.labels, alignEnd = item.role == MessageRole.USER)
        }
        // 对标 pi-web MessageView.tsx：回合顶部显示模型名称 (如 Gemini 3.8 Flash High)
        // 流式期间在模型名右侧追加「↓ 估算 token + 彩色 t/s」(StreamingSpeedBadge)。
        // 注意：过程折叠组里 showModelHeader=false，所以流式徽标的显示条件不能挂在它上面，
        // 否则「最后一轮正在跑」时（那条流式气泡被算进 processItems）根本看不到速度。
        val showSpeedBadge = item.role == MessageRole.AGENT && item.isStreaming && isLiveStreamingTail
        if (showModelHeader || showSpeedBadge) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 1.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 流式期间名字必须一起显示（pi-web 的 header 是「模型名 ↓ token [t/s]」整体）
                Text(
                    text = item.modelName ?: defaultModelName,
                    fontSize = 11.sp,
                    color = theme.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (showSpeedBadge) {
                    Spacer(modifier = Modifier.width(6.dp))
                    StreamingSpeedBadge(item)
                }
            }
        }

        when (item.role) {
            MessageRole.USER -> {
                // 对标 pi-web MessageView.tsx & globals.css (--user-bg: #EFF6FF / #232C3F, border: rgba(59,130,246,0.22), color: var(--text))
                val userBubbleBg = theme.primaryContainer
                // pi-web：isEditing ? accent 14% 混入 user-bg / 边框 accent 62% / 外圈 16% 红色光环
                val editTint = theme.primary
                val bubbleBg = if (isEditing) {
                    androidx.compose.ui.graphics.lerp(userBubbleBg, editTint, 0.14f)
                } else userBubbleBg
                val bubbleBorder = if (isEditing) {
                    editTint.copy(alpha = if (theme.isDark) 0.62f else 0.55f)
                } else theme.primary.copy(alpha = if (theme.isDark) 0.28f else 0.22f)
                val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
                val context = androidx.compose.ui.platform.LocalContext.current

                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalAlignment = Alignment.End
                ) {
                    // 编辑态外圈光环（pi-web 的 boxShadow: 0 0 0 2px accent 16%）
                    Box(
                        modifier = if (isEditing) {
                            Modifier
                                .border(2.dp, editTint.copy(alpha = 0.16f), RoundedCornerShape(14.dp))
                                .padding(2.dp)
                        } else Modifier
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = bubbleBg,
                            border = BorderStroke(1.dp, bubbleBorder),
                            modifier = Modifier.widthIn(max = 330.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (item.content.isNotBlank()) {
                                    // 被引用的会话（pi-web 的 `#` 引用）在服务端展开成 `<session-reference>` 块，
                                    // 整段丢给 Markdown 会变成「html 代码卡 + 裸正文」；这里按片段渲染。
                                    val segments = remember(item.content) { SessionReferenceBlocks.split(item.content) }
                                    segments.forEachIndexed { index, segment ->
                                        // key：片段数变化时给每个片段稳定的身份，避免内部 remember 错位
                                        key(index, segment) {
                                            when (segment) {
                                                is MessageSegment.Markdown -> if (segment.text.isNotBlank()) {
                                                    MarkdownRenderer(
                                                        content = segment.text.trim(),
                                                        isUser = true,
                                                        onOpenLink = onOpenLink
                                                    )
                                                }
                                                is MessageSegment.Reference -> QuotedSessionCard(
                                                    quote = segment.quote,
                                                    onOpenLink = onOpenLink
                                                )
                                            }
                                        }
                                    }
                                }
                                if (item.mediaList.isNotEmpty()) {
                                    MediaAttachmentGallery(mediaList = item.mediaList)
                                }
                            }
                        }
                    }

                    // 1:1 对标 pi-web 用户消息底部的操作工具条 (复制 · 从此处编辑/取消 · 新会话 · 时间戳)
                    Row(
                        modifier = Modifier.padding(top = 3.dp, end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // 1. 复制按钮
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable {
                                    clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(item.content))
                                    android.widget.Toast.makeText(context, "已复制消息内容", android.widget.Toast.LENGTH_SHORT).show()
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = "复制", modifier = Modifier.size(11.dp), tint = theme.textMuted)
                            Text("复制", fontSize = 10.5.sp, color = theme.textMuted)
                        }

                        // 2. 从此处编辑 / 取消编辑（对标 pi-web：canEdit && !canCancelEdit，编辑中换成 Cancel）
                        if (isEditing && onCancelEdit != null) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable { onCancelEdit() }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(Icons.Default.Close, contentDescription = "取消编辑", modifier = Modifier.size(11.dp), tint = theme.primary)
                                Text("取消", fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = theme.primary)
                            }
                        } else {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable {
                                        onEditFromHere?.invoke(item)
                                    }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(Icons.Default.Edit, contentDescription = "从此处编辑", modifier = Modifier.size(11.dp), tint = theme.textMuted)
                                Text("从此处编辑", fontSize = 10.5.sp, color = theme.textMuted)
                            }
                        }

                        // 3. 新会话按钮
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable {
                                    onForkFromHere?.invoke(item)
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.CallSplit, contentDescription = "新会话", modifier = Modifier.size(11.dp), tint = theme.textMuted)
                            Text("新会话", fontSize = 10.5.sp, color = theme.textMuted)
                        }

                        // 4. 时间戳 (如 14:17)
                        val timeStr = remember(item.timestamp) {
                            try {
                                java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(item.timestamp))
                            } catch (_: Exception) { "" }
                        }
                        if (timeStr.isNotBlank()) {
                            Text(text = timeStr, fontSize = 10.sp, color = theme.textMuted)
                        }
                    }
                }
            }

            MessageRole.AGENT -> {
                // 1. 对标 pi-web ThinkingBlock：灯泡图标 + 单行预览省略 + 右侧耗时秒数 (如 14s)，点击展开完整推理
                if (!item.thinking.isNullOrBlank()) {
                    PiWebThinkingCard(
                        thinking = item.thinking,
                        durationSec = item.thinkingDurationSec,
                        isStreaming = item.isStreaming && item.content.isBlank(),
                        expanded = isThinkingExpanded,
                        onToggle = { isThinkingExpanded = !isThinkingExpanded }
                    )
                }

                // 2. 对标 pi-web 正文区：无厚重外框，直接清晰渲染 Markdown、内联图片/PDF/SVG 与复制按钮
                if (item.content.isNotBlank() || item.mediaList.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (item.content.isNotBlank()) {
                            MarkdownRenderer(
                                content = item.content,
                                isUser = false,
                                onOpenLink = onOpenLink
                            )
                        }

                        if (item.mediaList.isNotEmpty()) {
                            MediaAttachmentGallery(mediaList = item.mediaList)
                        }

                        if (!item.isStreaming && item.content.length > 80) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                                horizontalArrangement = Arrangement.End
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .clickable { clipboardManager.setText(AnnotatedString(item.content)) }
                                        .padding(horizontal = 4.dp, vertical = 2.dp)
                                ) {
                                    Icon(
                                        Icons.Default.ContentCopy,
                                        contentDescription = "复制正文",
                                        modifier = Modifier.size(11.dp),
                                        tint = theme.textMuted
                                    )
                                    Spacer(modifier = Modifier.width(3.dp))
                                    Text(
                                        text = "复制",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 10.sp,
                                        color = theme.textMuted
                                    )
                                }
                            }
                        }
                    }
                }
            }

            MessageRole.TOOL -> {
                item.toolCall?.let { tool ->
                    // 生成式 UI：`visualize_read_me` 是插件内部步骤（插件明确要求对用户不可见），
                    // `show_widget` 换成一行入口卡，其余工具仍走通用工具卡。
                    val widget = remember(tool) { showWidgetPayload(tool) }
                    when {
                        isGenerativeUiInternalTool(tool) -> Unit

                        widget != null -> WidgetToolCallCard(
                            payload = widget,
                            isRunning = tool.isRunning,
                            onOpen = { onOpenWidget?.invoke(widget) }
                        )

                        else -> {
                            val mergedMedia = remember(tool.mediaList, item.mediaList) {
                                if (item.mediaList.isEmpty()) tool.mediaList
                                else (tool.mediaList + item.mediaList).distinctBy { it.filePath ?: it.dataBase64?.take(48) ?: it.id }
                            }
                            // 先落到局部变量：filePath 是自定义 getter，无法 smart cast
                            val toolFilePath = tool.filePath
                            val toolFullOutputPath = tool.fullOutputPath
                            PiWebToolCallCard(
                                tool = if (mergedMedia.size != tool.mediaList.size) tool.copy(mediaList = mergedMedia) else tool,
                                expanded = isToolExpanded,
                                onToggle = { isToolExpanded = !isToolExpanded },
                                onCopyText = { text -> clipboardManager.setText(AnnotatedString(text)) },
                                onOpenFullOutput = if (onOpenBashOutput == null || toolFullOutputPath == null) null else {
                                    { onOpenBashOutput(toolFullOutputPath, "${tool.toolName} 完整输出") }
                                },
                                onOpenFile = if (onOpenFilePreview == null || toolFilePath == null) null else {
                                    { onOpenFilePreview(toolFilePath) }
                                }
                            )
                        }
                    }
                }
            }

            MessageRole.SYSTEM -> {
                // 压缩摘要 / 自定义注入消息：头部用单行标题（剥除 Markdown 标记），
                // 正文统一走 Markdown 渲染，彻底消除「## Goal」这类裸露标记。
                val isCompactionCard = remember(item.content) { item.content.trimStart().startsWith("📦") }
                val titleText = remember(item.content, isCompactionCard) {
                    val firstLine = item.content.lineSequence().firstOrNull()?.trim().orEmpty()
                    if (isCompactionCard) {
                        firstLine
                    } else {
                        firstLine.replace(SYSTEM_CARD_TITLE_PREFIX_CHARS, "").ifBlank { "系统状态摘要" }
                    }
                }
                val bodyMarkdown = remember(item.content, isCompactionCard) {
                    if (isCompactionCard) {
                        item.content.lineSequence().drop(1).joinToString("\n").trim()
                    } else {
                        item.content.trim()
                    }
                }
                val hasBody = bodyMarkdown.isNotBlank()
                var sysExpanded by remember { mutableStateOf(false) }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = theme.surfaceContainerLow,
                    border = BorderStroke(0.8.dp, theme.outline.copy(alpha = 0.6f)),
                    modifier = Modifier
                        .fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = hasBody) { sysExpanded = !sysExpanded },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Inventory2,
                                    contentDescription = null,
                                    tint = theme.primary,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = titleText.ifBlank { "系统状态摘要" },
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = theme.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (!sysExpanded) {
                                    Text(
                                        text = if (isCompactionCard) "查看摘要" else "展开",
                                        fontSize = 10.sp,
                                        color = theme.primary.copy(alpha = 0.85f)
                                    )
                                }
                            }
                            if (hasBody) {
                                Icon(
                                    imageVector = if (sysExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = if (sysExpanded) "收起" else "展开",
                                    tint = theme.textMuted,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                        if (sysExpanded && hasBody) {
                            Spacer(modifier = Modifier.height(6.dp))
                            HorizontalDivider(color = theme.outline.copy(alpha = 0.7f))
                            Spacer(modifier = Modifier.height(6.dp))
                            MarkdownRenderer(
                                content = bodyMarkdown,
                                modifier = Modifier.fillMaxWidth(),
                                isUser = false,
                                onOpenLink = onOpenLink
                            )
                        }
                    }
                }
            }
        }

        // pi 的提示行（缓存未命中 / 预热计费 / 摘要计费 / 推理被丢弃），一行一条，
        // 位置对齐 pi-web 的 TranscriptNoticeLines：挂在它们所属的那条消息下面。
        item.notices.forEach { line ->
            Text(
                text = line,
                fontSize = 11.sp,
                color = theme.warning,
                lineHeight = 15.sp,
                modifier = Modifier.padding(top = 2.dp)
            )
        }

        // 对标 pi-web MessageView.tsx：每回合底部展示 Token 与成本明细 (如 34,938 in · 635 out · $0.0021)
        if (!item.usageSummary.isNullOrBlank()) {
            Text(
                text = item.usageSummary,
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
                color = theme.textMuted.copy(alpha = 0.78f),
                modifier = Modifier.padding(top = 2.dp, bottom = 4.dp)
            )
        }
    }
}

/**
 * 1:1 对标 pi-web ThinkingBlock：
 * 折叠时展示灯泡图标 + 思考内容最后一行单行省略预览 + 右侧秒数 (如 14s)
 * 展开时展示完整推理过程文本
 */
@Composable
fun PiWebThinkingCard(
    thinking: String,
    durationSec: Int?,
    isStreaming: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    val theme = LocalAppTheme.current
    val previewLine = remember(thinking) {
        thinking.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .lastOrNull()
            ?.replace(THINKING_PREVIEW_NOISE_CHARS, "")
            ?.trim()
            ?: thinking.replace('\n', ' ').trim()
    }

    val borderColor = if (isStreaming) {
        theme.primary.copy(alpha = 0.55f)
    } else {
        theme.outline.copy(alpha = 0.65f)
    }

    Surface(
        shape = RoundedCornerShape(7.dp),
        color = theme.surfaceContainerLow.copy(alpha = 0.65f),
        border = BorderStroke(0.75.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
    ) {
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Lightbulb,
                    contentDescription = "思考过程",
                    modifier = Modifier.size(13.dp),
                    tint = if (isStreaming) theme.primary else theme.textSecondary
                )

                Text(
                    text = if (expanded) "思考过程" else previewLine,
                    fontSize = 11.5.sp,
                    color = theme.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                if (isStreaming) {
                    Text(
                        text = "思考中...",
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = theme.primary
                    )
                } else if (durationSec != null && durationSec > 0) {
                    Text(
                        text = "${durationSec}s",
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = theme.textSecondary
                    )
                }

                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = theme.textSecondary
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column {
                    Spacer(modifier = Modifier.height(6.dp))
                    HorizontalDivider(color = theme.outline.copy(alpha = 0.4f), thickness = 0.5.dp)
                    Spacer(modifier = Modifier.height(6.dp))
                    SelectionContainer {
                        Text(
                            text = thinking.trim(),
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = theme.textSecondary
                        )
                    }
                }
            }
        }
    }
}

/**
 * 1:1 对标 pi-web ToolCallBlock：
 * 顶栏：`▸` 折叠箭头 + 工具名徽章 (如 `bash` / `read` / `edit`) + 单行参数预览 + 右侧耗时 (如 `2.5s`) 与完成状态 (`✓` / `✗` / 旋转脉冲)
 * 展开区：结构化入参 + 配对的完整执行输出 (PairedResult)
 */
@Composable
fun PiWebToolCallCard(
    tool: ToolCallInfo,
    expanded: Boolean,
    onToggle: () -> Unit,
    onCopyText: (String) -> Unit,
    /** 有 fullOutputPath 时提供「完整输出」入口（bash 长命令聊天里只有截断预览） */
    onOpenFullOutput: (() -> Unit)? = null,
    /** 有绝对文件路径时提供「查看文件」入口 */
    onOpenFile: (() -> Unit)? = null
) {
    val theme = LocalAppTheme.current
    val hasResult = !tool.output.isNullOrBlank() || !tool.isRunning
    val isPending = tool.isRunning && tool.output.isNullOrBlank()

    val hasMedia = tool.mediaList.isNotEmpty()
    val borderColor = when {
        tool.isError -> MaterialTheme.colorScheme.error.copy(alpha = 0.65f)
        isPending -> theme.primary.copy(alpha = 0.55f)
        hasMedia -> theme.success.copy(alpha = if (theme.isDark) 0.42f else 0.35f)
        else -> theme.outline
    }

    val cardContainerColor = when {
        hasMedia && !tool.isError -> theme.success.copy(alpha = if (theme.isDark) 0.08f else 0.06f)
        else -> theme.surfaceContainerLow
    }

    val badgeBg = when {
        tool.isError -> MaterialTheme.colorScheme.error.copy(alpha = 0.14f)
        hasMedia -> theme.success.copy(alpha = 0.16f)
        else -> theme.primary.copy(alpha = 0.13f)
    }

    val badgeFg = when {
        tool.isError -> MaterialTheme.colorScheme.error
        hasMedia -> theme.success
        else -> theme.primary
    }

    val previewSummary = remember(tool.preview, tool.command, tool.output) {
        when {
            !tool.preview.isNullOrBlank() -> tool.preview
            !tool.command.isNullOrBlank() -> tool.command.replace('\n', ' ').trim().take(100)
            !tool.output.isNullOrBlank() -> tool.output.replace('\n', ' ').trim().take(80)
            else -> ""
        }
    }

    Surface(
        shape = RoundedCornerShape(7.dp),
        color = cardContainerColor,
        border = BorderStroke(0.85.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // ── 头部单行栏 (对标 pi-web ToolCallBlock Header: 紧凑 4dp 垂直高密排版 + 高对比文字) ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = if (expanded) "▾" else "▸",
                    fontSize = 11.sp,
                    color = theme.textSecondary
                )

                // 工具名称胶囊徽章
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = badgeBg
                ) {
                    Text(
                        text = tool.toolName.ifBlank { "tool" },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = badgeFg,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                    )
                }

                // 工具参数单行预览 (如文件路径、命令摘要，提升对比度不再发白发淡)
                Text(
                    text = previewSummary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = theme.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                // 右侧耗时徽章 (如 1.8s)
                tool.formattedDuration?.let { dur ->
                    Text(
                        text = dur,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        color = theme.textMuted.copy(alpha = 0.78f)
                    )
                }

                // 右侧状态指示 (旋转加载 / ✓ / ✗)
                when {
                    isPending -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(11.dp),
                            strokeWidth = 1.6.dp,
                            color = theme.primary
                        )
                    }
                    tool.isError -> {
                        Text(
                            text = "✗",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    hasResult -> {
                        Text(
                            text = "✓",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = theme.success
                        )
                    }
                }
            }

            // ── 1:1 复刻 pi-web 多媒体直出预览：当 read xxx.png / svg / pdf 等包含媒体附件时，无需展开文本参数即可在卡片内直接展示缩略图，点击全屏查看 ──
            if (hasMedia) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    MediaAttachmentGallery(
                        mediaList = tool.mediaList,
                        inToolCard = true
                    )
                }
            }

            // ── 展开详情区 (对标 pi-web ToolDetails + PairedResult) ──
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(theme.surfaceContainer.copy(alpha = 0.45f))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    HorizontalDivider(color = theme.outline.copy(alpha = 0.5f), thickness = 0.5.dp)

                    // 1. 工具输入参数
                    if (tool.fields.isNotEmpty()) {
                        tool.fields.forEach { (k, v) ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = k,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = theme.textMuted
                                    )
                                    if (v.length > 40) {
                                        Text(
                                            text = "复制",
                                            fontSize = 10.sp,
                                            color = theme.primary,
                                            modifier = Modifier.clickable { onCopyText(v) }
                                        )
                                    }
                                }
                                Surface(
                                    color = theme.background,
                                    shape = RoundedCornerShape(5.dp),
                                    border = BorderStroke(0.5.dp, theme.outline),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = v,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        lineHeight = 16.sp,
                                        color = theme.textPrimary,
                                        modifier = Modifier.padding(7.dp)
                                    )
                                }
                            }
                        }
                    } else if (!tool.command.isNullOrBlank()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("输入参数", style = MaterialTheme.typography.labelSmall, color = theme.textMuted)
                            Text(
                                text = "复制",
                                style = MaterialTheme.typography.labelSmall,
                                color = theme.primary,
                                modifier = Modifier.clickable { onCopyText(tool.command) }
                            )
                        }
                        Surface(
                            color = theme.background,
                            shape = RoundedCornerShape(5.dp),
                            border = BorderStroke(0.5.dp, theme.outline),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = tool.command,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = theme.textPrimary,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                    }

                    // 2. 配对执行结果 (PairedResult)
                    if (!tool.output.isNullOrBlank()) {
                        // 服务端「策略性拒绝」的中文解释：原文很长且是英文，直接摆在第一行
                        // （典型：只读权限下 MCP 工具没有 readOnlyHint 被挡）。未命中时不增加任何行。
                        // 用 remember 缓存：tool.output 可能几十 KB，而 explain() 是几次全文
                        // 扫描，流式刷新时每帧重算一次并不便宜。
                        val policyHint = remember(tool.isError, tool.output) {
                            if (tool.isError) ToolErrorMessages.explain(tool.output) else null
                        }
                        if (policyHint != null) {
                            Surface(
                                color = theme.warningContainer,
                                shape = RoundedCornerShape(5.dp),
                                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)
                            ) {
                                Text(
                                    text = policyHint,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = theme.textPrimary,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (tool.isError) "错误输出" else "执行结果",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (tool.isError) MaterialTheme.colorScheme.error else theme.textMuted
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                onOpenFile?.let { open ->
                                    Text(
                                        text = "查看文件",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = theme.primary,
                                        modifier = Modifier.clickable { open() }
                                    )
                                }
                                onOpenFullOutput?.let { open ->
                                    Text(
                                        text = "完整输出",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = theme.primary,
                                        modifier = Modifier.clickable { open() }
                                    )
                                }
                                // 截断且拿不回完整输出时，把原因说出来（pi 1.6.1 的 fullOutputError）；
                                // 否则用户只知道少了一段，分不清是已截断还是没存下来。
                                if (onOpenFullOutput == null) {
                                    tool.fullOutputError?.takeIf { it.isNotBlank() }?.let { reason ->
                                        Text(
                                            text = "未保存完整输出：$reason",
                                            fontSize = 10.5.sp,
                                            color = theme.warning,
                                            maxLines = 2,
                                            modifier = Modifier.widthIn(max = 150.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = "复制输出",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = theme.primary,
                                    modifier = Modifier.clickable { onCopyText(tool.output) }
                                )
                            }
                        }
                        Surface(
                            color = theme.background,
                            shape = RoundedCornerShape(5.dp),
                            border = BorderStroke(0.5.dp, if (tool.isError) MaterialTheme.colorScheme.error.copy(alpha = 0.5f) else theme.outline),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = tool.output,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = if (tool.isError) MaterialTheme.colorScheme.error else theme.textSecondary,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 从 LazyColumn 的行 key 解析回合号（key 形如 `turn_3_user_<id>` / `turn_3_process` / `turn_3_ans_<id>`）。
 * 顶部横幅、加载哨兵、阶段提示等非回合行返回 null。
 */
private fun turnNumberFromRowKey(key: Any?): Int? {
    val raw = key as? String ?: return null
    if (!raw.startsWith("turn_")) return null
    return raw.removePrefix("turn_").substringBefore('_').toIntOrNull()
}

/**
 * 只匹配「回合起始行」（用户提问行 `turn_N_user_...`），用于时间轴高亮取点。
 * 过程行/答复行也带 turn_N 前缀，但它们不是回合起点，参与取点会让高亮在长回合里跳来跳去。
 */
private fun turnStartFromRowKey(key: Any?): Int? {
    val raw = key as? String ?: return null
    if (!raw.startsWith("turn_") || !raw.contains("_user_")) return null
    return raw.removePrefix("turn_").substringBefore('_').toIntOrNull()
}

/**
 * 顶部「上滑加载更早记录」哨兵：只占一行，加载中显示细圆圈。
 *
 * 取代原先那张占满一屏的大卡片（“已折叠 N 条早期记录 · 前 50 条 · 展开全部”），
 * 交互对齐大厂 App：滑到顶自动续批，用户无需点任何按钮。
 */
@Composable
private fun HistoryTopLoader(
    isLoading: Boolean,
    hiddenCount: Int,
    onClick: () -> Unit
) {
    val theme = LocalAppTheme.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp)
            .clickable { if (!isLoading) onClick() },
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isLoading) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 1.8.dp,
                color = theme.primary
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text("正在加载更早的记录…", fontSize = 11.sp, color = theme.textMuted)
        } else {
            Icon(
                imageVector = Icons.Default.KeyboardArrowUp,
                contentDescription = null,
                tint = theme.textMuted,
                modifier = Modifier.size(13.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = if (hiddenCount > 0) "上滑加载更早的 $hiddenCount 轮" else "上滑加载更早的记录",
                fontSize = 11.sp,
                color = theme.textMuted
            )
        }
    }
}

private fun formatCompactTokenCount(tokens: Long): String {
    return when {
        tokens >= 1_000_000L -> String.format(Locale.US, "%.1fM", tokens / 1_000_000.0).removeSuffix(".0M") + if (tokens % 1_000_000L == 0L) "M" else ""
        tokens >= 10_000L -> "${tokens / 1000}k"
        tokens >= 1_000L -> String.format(Locale.US, "%.1fk", tokens / 1000.0).replace(".0k", "k")
        else -> tokens.toString()
    }
}

/** 提交类型：普通发送 / 实时引导 / 后续排队 */
private enum class SendKind { SEND, STEER, FOLLOW_UP }

/**
 * 有上限地读取 Uri 字节，防止选入超大文件导致移动端 OutOfMemoryError 闪退。
 *
 * 先问 provider 要声明大小：已知且在上限内就**一次分配到位**读完。
 * 不这么做的话只能走 ByteArrayOutputStream（翻倍扩容，最后 `toByteArray()` 再拷一份），
 * 50MB 附件会瞬时要两倍堆（100MB+）——应用没开 `largeHeap`，这一步就是拿 OOM 换「能传大文件」。
 */
private fun readBoundedBytes(
    context: android.content.Context,
    uri: android.net.Uri,
    maxBytes: Int
): ByteArray? = try {
    val declared = runCatching {
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
    }.getOrDefault(-1L)
    readBoundedStreamBytes(declared = declared, maxBytes = maxBytes) {
        context.contentResolver.openInputStream(uri)
    }
} catch (e: CancellationException) {
    throw e
} catch (_: Throwable) {
    null
}

/**
 * 纯 JVM 有上限流读取核心：支持空文件（`declared == 0L` 返回 `ByteArray(0)`）、
 * 声明偏大提前 EOF 截断、声明偏小续读及临时 `0` 字节返回，并拦截 `OutOfMemoryError`。
 */
internal fun readBoundedStreamBytes(
    declared: Long,
    maxBytes: Int,
    openStream: () -> java.io.InputStream?
): ByteArray? = try {
    if (maxBytes < 0 || declared > maxBytes) {
        null
    } else {
        openStream()?.use { input ->
            val exact = if (declared in 1..maxBytes.toLong()) ByteArray(declared.toInt()) else null
            if (exact == null) {
                // 大小未知或 declared == 0L：走逐块上限保护，允许 0 字节空文件返回 ByteArray(0)
                val output = java.io.ByteArrayOutputStream()
                if (drainBounded(input, output, alreadyRead = 0, maxBytes = maxBytes)) {
                    output.toByteArray()
                } else {
                    null
                }
            } else {
                var read = 0
                while (read < exact.size) {
                    val r = input.read(exact, read, exact.size - read)
                    if (r < 0) break
                    if (r == 0) continue
                    read += r
                }
                if (read < exact.size) {
                    // 部分云盘 Provider 预估长度偏大：提前遇到 EOF 时返回已读字节
                    exact.copyOf(read)
                } else {
                    val probe = ByteArray(1)
                    var more: Int
                    while (true) {
                        more = input.read(probe)
                        if (more != 0) break
                    }
                    if (more < 0) {
                        // 声明大小正好：本次读取零拷贝（只有这一条路径能做到）
                        exact
                    } else {
                        // 个别 provider 的 length 偏小：把多出来的按上限续读（只有这条异常路径多拷一次）
                        val rest = java.io.ByteArrayOutputStream()
                        rest.write(probe, 0, more)
                        if (drainBounded(input, rest, alreadyRead = read + more, maxBytes = maxBytes)) {
                            exact + rest.toByteArray()
                        } else {
                            null
                        }
                    }
                }
            }
        }
    }
} catch (e: CancellationException) {
    throw e
} catch (_: Throwable) {
    null
}

/** 把剩余字节读进 [output]，超过 [maxBytes]（含已读的 [alreadyRead]）则返回 false。 */
internal fun drainBounded(
    input: java.io.InputStream,
    output: java.io.ByteArrayOutputStream,
    alreadyRead: Int,
    maxBytes: Int
): Boolean {
    if (alreadyRead > maxBytes) return false
    val chunk = ByteArray(64 * 1024)
    var total = alreadyRead
    while (true) {
        val r = input.read(chunk)
        if (r < 0) return true
        if (r == 0) continue
        if (r > maxBytes - total) return false
        total += r
        output.write(chunk, 0, r)
    }
}

/**
 * 把用户挑的图片读成 pi 要求的格式：type=image、data=纯 base64、mimeType=image/xxx。
 * 返回 (可发送列表, 被跳过的张数)；超过 10MB 或读取失败的一律跳过，绝不把半截 base64 发上去。
 */
private fun encodePickedImages(
    context: android.content.Context,
    picked: List<ChatAttachment>
): Pair<List<ChatImageInput>, Int> {
    val images = mutableListOf<ChatImageInput>()
    var skipped = 0
    for (att in picked) {
        if (!att.isImage) continue
        if (images.size >= com.pi.app.network.PiApiClient.MAX_PROMPT_IMAGES) {
            skipped++
            continue
        }
        // 从历史消息回填的内联图片（无 Uri）：直接沿用它的 base64
        val inline = att.inlineBase64
        if (!inline.isNullOrBlank()) {
            images.add(
                ChatImageInput(
                    mimeType = att.inlineMimeType?.takeIf { it.startsWith("image/") } ?: "image/png",
                    base64Data = inline,
                    name = att.name
                )
            )
            continue
        }
        val sourceUri = att.uri
        if (sourceUri == null) {
            skipped++
            continue
        }
        try {
            val detectedMime = context.contentResolver.getType(sourceUri)?.takeIf { it.startsWith("image/") }
            val mime = detectedMime ?: when {
                att.name.endsWith(".jpg", ignoreCase = true) || att.name.endsWith(".jpeg", ignoreCase = true) -> "image/jpeg"
                att.name.endsWith(".webp", ignoreCase = true) -> "image/webp"
                att.name.endsWith(".gif", ignoreCase = true) -> "image/gif"
                att.name.endsWith(".bmp", ignoreCase = true) -> "image/bmp"
                else -> "image/png"
            }
            val bytes = readBoundedBytes(context, sourceUri, MAX_PROMPT_IMAGE_BYTES)
            if (bytes == null || bytes.isEmpty()) {
                skipped++
                continue
            }
            images.add(
                ChatImageInput(
                    mimeType = mime,
                    base64Data = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP),
                    name = att.name
                )
            )
        } catch (e: Exception) {
            skipped++
        }
    }
    return images to skipped
}

/** 单张图片上限：pi 服务端校验为解码后 ≤10MB */
private const val MAX_PROMPT_IMAGE_BYTES = 10 * 1024 * 1024

/** 读取待上传文件的原始字节；超过 50MB（App 侧单文件上限）或读取失败的一律跳过 */
private fun readPickedFiles(
    context: android.content.Context,
    picked: List<ChatAttachment>
): List<UploadFileInput> {
    val out = mutableListOf<UploadFileInput>()
    var totalBytes = 0L
    for (att in picked) {
        val sourceUri = att.uri ?: continue
        try {
            // 单文件 50MB、单次请求合计 100MB（服务端校验）。合计自己先扣，
            // 否则三四个大文件会先白传几百 MB，再由服务端回一个 413。
            if (totalBytes >= MAX_UPLOAD_TOTAL_BYTES) break
            val bytes = readBoundedBytes(context, sourceUri, MAX_UPLOAD_FILE_BYTES) ?: continue
            if (totalBytes + bytes.size > MAX_UPLOAD_TOTAL_BYTES) continue
            totalBytes += bytes.size
            out.add(UploadFileInput(name = att.name.ifBlank { "attachment" }, bytes = bytes))
        } catch (e: Exception) {
            // 单个文件失败不影响其它文件
        }
    }
    return out
}

/**
 * 单文件上限：50MB。
 *
 * pi-web 0.17.0 起服务端不再限单文件（旧的 25MB 校验已删），只限「一次请求合计 ≤100MB」。
 * App 侧仍卡在 50MB：附件是整块读成 ByteArray 再 multipart 发的，这个值就是峰值堆占用，
 * 再往上放大在手机上就是拿 OOM 换「能传大文件」。要吃到 100MB 得先把上传改成流式。
 */
private const val MAX_UPLOAD_FILE_BYTES = 50 * 1024 * 1024

/** 单次上传合计上限：与 pi-web `MAX_UPLOAD_TOTAL_BYTES`（100MB）一致 */
private const val MAX_UPLOAD_TOTAL_BYTES = 100L * 1024 * 1024

// ==========================================
// 文件预览面板：按类型分派（对标 pi-web FileViewer）
// ==========================================

/**
 * 预览类型。pi-web 的 FileViewer 在入口处按扩展名分派到
 * ImageViewer / AudioViewer / VideoViewer / DocumentViewer(pdf|docx) / TextFileViewer；
 * 那五种「查看器」在桌面浏览器里分别由 <img> / <audio> / <video> / <iframe> 兜底，
 * 手机上没有任何一个能白拿，所以要各自落地成原生实现。
 */
internal enum class ArtifactKind { TEXT, MARKDOWN, IMAGE, SVG, DOCX, PDF, AUDIO, VIDEO, OFFICE }

/**
 * App 侧内置的斜杠命令（对标 pi-web 的 `source:"builtin"` 命令表）。
 *
 * 它们不来自网关：pi 内核没有这些命令（`get_commands` 只回扩展 / 模板 / 技能），
 * 发上去只会变成一条普通用户消息，所以由客户端拦截执行
 * （/auto-compact → get_state → set_auto_compaction；/compact → POST {"type":"compact"}）。
 * 仍然放进面板，是为了手机上也能发现；描述文案直接沿用 pi-web 的 zh-CN。
 */
private val BUILTIN_SLASH_COMMANDS = listOf(
    SlashCommand(name = "auto-compact", description = "切换自动上下文压缩（全局设置）", source = "builtin"),
    SlashCommand(name = "compact", description = "压缩上下文（可附自定义摘要指令）", source = "builtin")
)

@Composable
internal fun ArtifactHintCard(text: String) {
    val theme = LocalAppTheme.current
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = theme.surfaceContainer.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = text,
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
            color = theme.textSecondary,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
        )
    }
}

/**
 * 对流式媒体播放源做同源校验：仅当目标 URL 与已配置网关同源时才保留 Authorization 头，
 * 防止 MediaPlayer / VideoView 向非网关地址或跨源目标直接发送凭据。
 */
internal fun sanitizePlaybackSourceForStreaming(
    source: FilePlaybackSource?,
    gatewayServerUrl: String
): FilePlaybackSource? {
    source ?: return null
    val url = source.url.trim()
    if (url.isEmpty()) return null
    val isTrustedSameOrigin = gatewayServerUrl.isNotBlank() &&
        AuthScope.shouldAttachToken(gatewayServerUrl, url)
    val filteredHeaders = if (isTrustedSameOrigin) {
        source.headers
    } else {
        source.headers.filterKeys { key ->
            !key.equals("Authorization", ignoreCase = true) &&
                !key.equals("Proxy-Authorization", ignoreCase = true)
        }
    }
    return if (filteredHeaders == source.headers) source else source.copy(headers = filteredHeaders)
}

/**
 * 音频播放器：优先通过 [onDownloadToCache] 经 OkHttp（走 [AuthScope] 与重试）下载到本地缓存文件再播放，
 * 彻底杜绝系统 MediaPlayer 在跨源 HTTP 重定向时把网关 Authorization 头带给第三方域名。
 */
@Composable
internal fun AudioArtifactCard(
    source: FilePlaybackSource?,
    errorText: String?,
    path: String? = null,
    onDownloadToCache: (suspend (String) -> Result<File>)? = null
) {
    val theme = LocalAppTheme.current
    val context = LocalContext.current
    val gatewayUrl = LocalMediaGatewayConfig.current.serverUrl
    val useLocalCache = !path.isNullOrBlank() && onDownloadToCache != null
    val streamingSource = remember(source, gatewayUrl) {
        sanitizePlaybackSourceForStreaming(source, gatewayUrl)
    }

    if (!useLocalCache && streamingSource == null) {
        ArtifactHintCard(errorText ?: "无法获取音频地址（请检查网关配置）")
        return
    }

    val mediaKey = if (useLocalCache) "cache:$path" else "stream:${streamingSource?.url.orEmpty()}"
    var cachedFile by remember(mediaKey) { mutableStateOf<File?>(null) }
    var isDownloading by remember(mediaKey) { mutableStateOf(useLocalCache) }
    var cacheFailure by remember(mediaKey) { mutableStateOf<String?>(null) }

    if (useLocalCache) {
        val latestDownload by rememberUpdatedState(onDownloadToCache)
        LaunchedEffect(path) {
            cachedFile = null
            cacheFailure = null
            isDownloading = true
            latestDownload?.invoke(path!!)?.onSuccess { file ->
                cachedFile = file
            }?.onFailure { err ->
                cacheFailure = "无法加载音频：${err.message ?: "下载失败"}"
            }
            isDownloading = false
        }
    }

    if (useLocalCache && cacheFailure != null) {
        ArtifactHintCard(errorText ?: cacheFailure!!)
        return
    }

    var isPlaying by remember(mediaKey) { mutableStateOf(false) }
    var isPreparing by remember(mediaKey) { mutableStateOf(true) }
    var durationMs by remember(mediaKey) { mutableStateOf(0) }
    var positionMs by remember(mediaKey) { mutableStateOf(0) }
    var failure by remember(mediaKey) { mutableStateOf<String?>(null) }
    val playerHolder = remember(mediaKey) { mutableStateOf<MediaPlayer?>(null) }

    val readyToBind = if (useLocalCache) cachedFile != null else streamingSource != null
    DisposableEffect(mediaKey, cachedFile, streamingSource) {
        if (!readyToBind) {
            return@DisposableEffect onDispose { }
        }
        val player = MediaPlayer()
        playerHolder.value = player
        isPreparing = true
        failure = null
        runCatching {
            val local = cachedFile
            if (local != null) {
                player.setDataSource(local.absolutePath)
            } else {
                val safe = streamingSource!!
                player.setDataSource(context, Uri.parse(safe.url), safe.headers)
            }
            player.setOnPreparedListener { mp ->
                isPreparing = false
                durationMs = mp.duration.coerceAtLeast(0)
            }
            player.setOnCompletionListener {
                isPlaying = false
                positionMs = durationMs
            }
            player.setOnErrorListener { _, what, extra ->
                failure = "播放失败（$what/$extra）"
                isPlaying = false
                isPreparing = false
                true
            }
            player.prepareAsync()
        }.onFailure {
            failure = "无法加载音频：${it.message}"
            isPreparing = false
        }
        onDispose {
            runCatching { player.release() }
            playerHolder.value = null
        }
    }

    // 进度轮询（MediaPlayer 没有进度回调），仅在播放时运行
    LaunchedEffect(mediaKey, isPlaying) {
        while (isPlaying) {
            val player = playerHolder.value
            if (player != null) {
                positionMs = runCatching { player.currentPosition }.getOrDefault(positionMs)
            }
            delay(400)
        }
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = theme.surfaceContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                IconButton(
                    onClick = {
                        val player = playerHolder.value
                        if (player != null) {
                            if (isPlaying) {
                                runCatching { player.pause() }
                                isPlaying = false
                            } else {
                                runCatching {
                                    if (durationMs > 0 && positionMs >= durationMs) player.seekTo(0)
                                    player.start()
                                }
                                isPlaying = true
                            }
                        }
                    },
                    enabled = !isDownloading && !isPreparing && failure == null
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (isPlaying) "暂停" else "播放",
                        tint = theme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Slider(
                    value = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f,
                    onValueChange = { fraction ->
                        if (durationMs > 0) positionMs = (fraction * durationMs).toInt()
                    },
                    onValueChangeFinished = {
                        playerHolder.value?.let { player -> runCatching { player.seekTo(positionMs) } }
                    },
                    enabled = durationMs > 0,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "${formatClock(positionMs)} / ${formatClock(durationMs)}",
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    color = theme.textMuted
                )
            }
            if (isDownloading || isPreparing) {
                Text(text = "正在缓冲…", fontSize = 10.5.sp, color = theme.textMuted)
            }
            val hint = failure ?: errorText
            if (hint != null) {
                Text(text = hint, fontSize = 10.5.sp, color = theme.textMuted)
            }
        }
    }
}

/**
 * 视频播放器：优先通过 [onDownloadToCache] 下载到本地缓存文件后再交给 VideoView，
 * 避免底层媒体播放器在跨源重定向时泄漏网关 Authorization 头。
 */
@Composable
internal fun VideoArtifactCard(
    source: FilePlaybackSource?,
    errorText: String?,
    path: String? = null,
    onDownloadToCache: (suspend (String) -> Result<File>)? = null
) {
    val theme = LocalAppTheme.current
    val gatewayUrl = LocalMediaGatewayConfig.current.serverUrl
    val useLocalCache = !path.isNullOrBlank() && onDownloadToCache != null
    val streamingSource = remember(source, gatewayUrl) {
        sanitizePlaybackSourceForStreaming(source, gatewayUrl)
    }

    if (!useLocalCache && streamingSource == null) {
        ArtifactHintCard(errorText ?: "无法获取视频地址（请检查网关配置）")
        return
    }

    val mediaKey = if (useLocalCache) "cache:$path" else "stream:${streamingSource?.url.orEmpty()}"
    var cachedFile by remember(mediaKey) { mutableStateOf<File?>(null) }
    var isDownloading by remember(mediaKey) { mutableStateOf(useLocalCache) }
    var cacheFailure by remember(mediaKey) { mutableStateOf<String?>(null) }
    var playbackFailure by remember(mediaKey) { mutableStateOf<String?>(null) }

    if (useLocalCache) {
        val latestDownload by rememberUpdatedState(onDownloadToCache)
        LaunchedEffect(path) {
            cachedFile = null
            cacheFailure = null
            playbackFailure = null
            isDownloading = true
            latestDownload?.invoke(path!!)?.onSuccess { file ->
                cachedFile = file
            }?.onFailure { err ->
                cacheFailure = "无法加载视频：${err.message ?: "下载失败"}"
            }
            isDownloading = false
        }
    }

    val activeFailure = cacheFailure ?: playbackFailure
    if (activeFailure != null) {
        ArtifactHintCard(errorText ?: activeFailure)
        return
    }

    if (useLocalCache && (isDownloading || cachedFile == null)) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = theme.surfaceContainer,
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = theme.primary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("正在缓冲视频…", fontSize = 12.sp, color = theme.textMuted)
            }
        }
        return
    }

    val local = cachedFile
    val safeStream = streamingSource
    key(local?.absolutePath, safeStream?.url, safeStream?.headers) {
        AndroidView(
            factory = { ctx ->
                VideoView(ctx).apply {
                    val controller = MediaController(ctx)
                    controller.setAnchorView(this)
                    setMediaController(controller)
                    setOnPreparedListener { mp -> runCatching { mp.start() } }
                    setOnErrorListener { _, what, extra ->
                        playbackFailure = "视频播放失败（$what/$extra）"
                        true
                    }
                    runCatching {
                        if (local != null) {
                            setVideoPath(local.absolutePath)
                        } else if (safeStream != null) {
                            setVideoURI(Uri.parse(safeStream.url), safeStream.headers)
                        }
                    }.onFailure {
                        playbackFailure = "无法加载视频：${it.message}"
                    }
                }
            },
            // VideoView 靠 onDetachedFromWindow 不一定释放 MediaPlayer，显式停掉避免浮在后台放
            onRelease = { view -> runCatching { view.stopPlayback() } },
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
        )
    }
}

/** 把已缓存的文件写入系统公共下载目录 `Download/πDroid`。 */
private suspend fun saveCachedFileToDownloads(
    context: Context,
    sourceFile: File,
    displayFileName: String,
    mimeType: String
): Result<String> = withContext(Dispatchers.IO) {
    try {
        val safeName = FileDownloader.sanitizeFileName(displayFileName)
        val resolvedMime = mimeType.ifBlank { FileDownloader.getMimeType(safeName) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, resolvedMime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/πDroid")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                ?: return@withContext Result.failure(java.io.IOException("无法在系统下载目录创建文件"))
            try {
                sourceFile.inputStream().use { input ->
                    resolver.openOutputStream(uri)?.use { output ->
                        input.copyTo(output)
                    } ?: throw java.io.IOException("无法写入目标输出流")
                }
                contentValues.clear()
                contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, contentValues, null, null)
                Result.success("Download/πDroid/$safeName")
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val targetDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "πDroid"
            )
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                return@withContext Result.failure(java.io.IOException("无法创建下载目录"))
            }
            var targetFile = File(targetDir, safeName)
            if (targetFile.exists()) {
                val dot = safeName.lastIndexOf('.')
                val baseName = if (dot > 0) safeName.substring(0, dot) else safeName
                val extSuffix = if (dot > 0) safeName.substring(dot) else ""
                targetFile = File(targetDir, "${baseName}_${System.currentTimeMillis()}$extSuffix")
            }
            try {
                sourceFile.inputStream().use { input ->
                    java.io.FileOutputStream(targetFile).use { output ->
                        input.copyTo(output)
                    }
                }
                Result.success(targetFile.absolutePath)
            } catch (e: Exception) {
                runCatching { targetFile.delete() }
                throw e
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}

/**
 * Word（.docx）预览：pi-web 在服务端用 mammoth 转成整页 HTML 再交给 <iframe>，
 * 所以手机端不需要解析 docx —— 拿同一份 HTML 丢进 WebView 即可。
 * 该 HTML 的图片已内联为 data URI，并带 CSP（禁脚本），因此这里也关掉 JS。
 */
@Composable
internal fun DocxArtifactCard(
    html: String?,
    message: String?,
    modifier: Modifier = Modifier.fillMaxWidth().height(380.dp)
) {
    if (html.isNullOrBlank()) {
        ArtifactHintCard(message ?: "Word 预览暂不可用")
        return
    }
    key(html) {
        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = false
                    settings.domStorageEnabled = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val uri = request?.url
                            val scheme = uri?.scheme
                            if (request?.isForMainFrame == true &&
                                request.hasGesture() &&
                                (scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true))
                            ) {
                                runCatching {
                                    ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                            }
                            return true
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            val scheme = request?.url?.scheme?.lowercase()
                            if (scheme == "data" || scheme == "about") return null
                            return WebResourceResponse(
                                "text/plain",
                                "UTF-8",
                                403,
                                "Forbidden",
                                emptyMap(),
                                ByteArrayInputStream(ByteArray(0))
                            )
                        }
                    }
                    loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
                }
            },
            onRelease = { view -> runCatching { view.destroy() } },
            modifier = modifier
        )
    }
}

/** 毫秒 → m:ss */
private fun formatClock(ms: Int): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.US, "%d:%02d", totalSeconds / 60, totalSeconds % 60)
}

/**
 * 把缓存文件交给系统/第三方应用打开（WPS、系统 PDF 阅读器、相册…）。
 *
 * 复用 Manifest 里已有的 FileProvider（`${applicationId}.fileprovider`，
 * 其 `opened/` 目录已在 res/xml/file_paths.xml 声明，正是 downloadFileToCache 的落盘位置），
 * 与 AppUpdateManager 拉起安装器是同一套做法。
 */
internal fun openFileWithOtherApp(context: Context, file: File, mime: String): Boolean = try {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime.ifBlank { "*/*" })
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(Intent.createChooser(intent, "打开方式"))
    true
} catch (e: Exception) {
    false
}

/**
 * 为提示词增强挑选上下文：只取用户/助手正文，剔除思考、工具调用、附件与流式空壳。
 *
 * 只给「最近一段」而不是整段历史：增强是改写当前这句，历史只用来消解指代。
 * 裁剪预算由 [PromptEnhancementRules.selectContext] 统一决定（纯 JVM 可单测）。
 */
private fun buildPromptEnhancementContext(history: List<ChatItem>): List<PromptEnhancementContextMessage> {
    // 聚焦最近对话问答（对标 pi-web 会话标题生成与 WorkBuddy）：
    // 过滤掉数十 KB 的冗长终端 stdout 机器日志，只保留用户指令、助手方案与简要错误提示，
    // 将手机端上行请求压缩至 1~2KB，大模型首字响应从 15s 降至 1~2s。
    val candidates = history
        .takeLast(16)
        .mapNotNull { item ->
            when (item.role) {
                MessageRole.USER ->
                    PromptEnhancementContextMessage("user", item.content)
                MessageRole.AGENT ->
                    PromptEnhancementContextMessage("assistant", item.content)
                // 工具输出：若执行失败，仅提取 1 行简要错误摘要（命令或 preview），杜绝数万字机器日志灌入
                MessageRole.TOOL -> {
                    val call = item.toolCall
                    if (call != null && call.isError) {
                        val errSnippet = call.preview?.trim()?.takeIf { it.isNotEmpty() }
                            ?: call.command?.trim()?.takeIf { it.isNotEmpty() }
                            ?: call.toolName
                        PromptEnhancementContextMessage(
                            role = "tool",
                            text = "[工具报错 ${call.toolName}] $errSnippet"
                        )
                    } else null
                }
                // 被 pi 压缩的早前历史摘要：保留关键设计决策
                MessageRole.SYSTEM -> {
                    val summary = item.content
                        .lineSequence()
                        .filterNot { it.startsWith("📦") }
                        .joinToString("\n")
                        .trim()
                    if (summary.isEmpty()) null else PromptEnhancementContextMessage("summary", summary)
                }
                else -> null
            }
        }
        .filter { it.text.isNotBlank() }
    return PromptEnhancementRules.selectContext(candidates)
}

/**
 * 「跟随底部」的触发信号：只打包**内容侧**的状态，绝不含滚动位置。
 *
 * 为什么单独抽一个数据类当 snapshotFlow 的发射值：snapshotFlow 只在发射值发生变化时
 * 才继续下发，所以当成「去重 key」用。把 `listState.layoutInfo` 当触发源是最短写法，但
 * 滚动本身就会让它每帧变一次 —— 收集端会自己触发自己；流式期间用户往下甩一把惯性滚动，
 * 就会被自己的跟随协程抢走并瞬间吸到底。pi-web 的跟随也只挂在 delta 事件上，不挂 scroll 事件。
 */
private data class FollowSignal(
    val rows: Int,
    val contentLength: Int,
    val thinkingLength: Int,
    val toolLength: Int,
    val mediaCount: Int,
    val busy: Boolean,
    /** 压缩中会在列表尾部插一行状态条，行高变了也得重新贴底 */
    val compacting: Boolean,
    val phase: String?,
    /** 当前是否应当跟随（用户贴着底部 / 键盘弹起） */
    val attached: Boolean,
    /** 首屏「瞬时定位到底部」是否已完成 */
    val initialScrolled: Boolean
)

/**
 * 扩展对话框的宿主（对齐 pi-web 的 `extension_ui_request` + `ExtensionUiResponse`）。
 *
 * `select`、`input`、`editor` 回传 `{value}`，`confirm` 回传 `{confirmed}`。
 *
 * 关闭（点外面 / 返回键）一律按 `{cancelled}` 上报，而不是把对话框从界面上抹掉：
 * 扩展还在等这一次回答，本地悄悄消失只会让会话一直卡在等输入。
 */
@Composable
private fun ExtensionUiDialogHost(
    dialog: ExtensionUiDialog,
    onRespond: (ExtensionUiDialog, String?, Boolean?, Boolean) -> Unit
) {
    val theme = LocalAppTheme.current
    val dismiss = { onRespond(dialog, null, null, true) }
    when (dialog.method) {
        ExtensionUiDialog.METHOD_SELECT -> AlertDialog(
            onDismissRequest = dismiss,
            title = { ExtensionDialogTitle(dialog.title.ifBlank { "请选择" }, dialog.expiresAt) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    dialog.options.forEach { option ->
                        Text(
                            text = option,
                            fontSize = 14.sp,
                            color = theme.primary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onRespond(dialog, option, null, false) }
                                .padding(vertical = 8.dp)
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = dismiss) { Text("取消") } }
        )

        ExtensionUiDialog.METHOD_CONFIRM -> AlertDialog(
            onDismissRequest = dismiss,
            title = { ExtensionDialogTitle(dialog.title.ifBlank { "确认" }, dialog.expiresAt) },
            text = { Text(dialog.message, fontSize = 14.sp, color = theme.textSecondary) },
            confirmButton = {
                Button(onClick = { onRespond(dialog, null, true, false) }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { onRespond(dialog, null, false, false) }) { Text("取消") }
            }
        )

        ExtensionUiDialog.METHOD_INPUT -> ExtensionUiTextDialog(
            dialog = dialog,
            initial = "",
            singleLine = true,
            onRespond = onRespond
        )

        ExtensionUiDialog.METHOD_EDITOR -> ExtensionUiTextDialog(
            dialog = dialog,
            initial = dialog.prefill,
            singleLine = false,
            onRespond = onRespond
        )

        else -> Unit
    }
}

/**
 * 带截止时间的阻塞请求的标题：多一行倒计时（对齐 pi-web `ChatWindow` 的
 * `chat.extensionExpiresIn`）。到点关闭不归这里管——服务端自己结掉请求并推
 * `extension_ui_closed`，上层按 id 摘掉对话框。
 */
@Composable
private fun ExtensionDialogTitle(title: String, expiresAt: Long?) {
    val theme = LocalAppTheme.current
    var remaining by remember(expiresAt) { mutableStateOf(extensionRemainingSeconds(expiresAt)) }
    if (expiresAt != null) {
        LaunchedEffect(expiresAt) {
            while (true) {
                remaining = extensionRemainingSeconds(expiresAt)
                delay(1000)
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        remaining?.let {
            Text("$it 秒后自动关闭", fontSize = 11.sp, color = theme.textMuted)
        }
    }
}

/** 剩余秒数向上取整（与 pi-web 的 `Math.ceil` 一致）；没有截止时间时为 null。 */
private fun extensionRemainingSeconds(expiresAt: Long?): Int? = expiresAt?.let {
    (((it - System.currentTimeMillis()) + 999) / 1000).coerceAtLeast(0).toInt()
}

/**
 * 「会话目录已被删除」的出口：把整份历史 Fork 到另一个目录继续（pi-web 0.18.0 的
 * `POST /api/sessions/[id]/fork` `{cwd}`，上游 `forkSessionIntoCwd()`）。
 *
 * 只负责收集目标目录：能不能用由服务端判定（`cwd-exists` / `cwd-invalid`）。
 */
@Composable
private fun ForkIntoCwdDialog(
    offer: ForkIntoCwdOffer,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    val theme = LocalAppTheme.current
    // 默认停在第一个已知工作区：最常见的情形就是「旧目录没了，换到现在用的那个」
    var path by remember(offer.sessionId) {
        mutableStateOf(offer.knownCwds.firstOrNull().orEmpty())
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = theme.surfaceContainerLow,
        title = { Text("文件夹已不存在", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "「${offer.sessionTitle}」的工作目录已不在：",
                    fontSize = 12.5.sp,
                    color = theme.textSecondary
                )
                Text(
                    text = offer.missingCwd,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = theme.textMuted
                )
                Text(
                    text = "可以把整段历史 Fork 到另一个目录继续（原会话保持不变）；输入还会退回输入框。",
                    fontSize = 12.sp,
                    color = theme.textSecondary
                )
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    singleLine = true,
                    label = { Text("目标目录", fontSize = 11.5.sp) },
                    placeholder = { Text("如 D:\\Projects\\my-app", fontSize = 11.5.sp) },
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = theme.textPrimary),
                    modifier = Modifier.fillMaxWidth()
                )
                offer.knownCwds.take(4).forEach { cwd ->
                    Text(
                        text = cwd,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = if (cwd == path) theme.primary else theme.textMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { path = cwd }
                            .padding(vertical = 3.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = path.isNotBlank(),
                onClick = { onConfirm(path.trim()) }
            ) { Text("Fork 到该目录") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

/** `input` / `editor` 共用的「一段文本」对话框。 */
@Composable
private fun ExtensionUiTextDialog(
    dialog: ExtensionUiDialog,
    initial: String,
    singleLine: Boolean,
    onRespond: (ExtensionUiDialog, String?, Boolean?, Boolean) -> Unit
) {
    // 按 id 重置：连续两个请求复用到同一个对话框时，不能把上一个的输入带过去。
    var text by remember(dialog.id) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = { onRespond(dialog, null, null, true) },
        title = { ExtensionDialogTitle(dialog.title.ifBlank { "输入" }, dialog.expiresAt) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = singleLine,
                placeholder = if (dialog.placeholder.isNotBlank()) {
                    { Text(dialog.placeholder) }
                } else {
                    null
                },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(onClick = { onRespond(dialog, text, null, false) }) { Text("发送") }
        },
        dismissButton = {
            TextButton(onClick = { onRespond(dialog, null, null, true) }) { Text("取消") }
        }
    )
}

/**
 * 一张被引用会话的折叠卡（pi-web `#` 引用展开出的 `<session-reference>` 块）。
 *
 * 网页端把它折成一行并给出链接；手机上同样只显示一行标题，点开才渲染那段被引用的正文。
 * 正文可能很长（上游上限 60k 字符），所以**收起时不解析 Markdown**，避免每次重组都重排一遍。
 */
@Composable
private fun QuotedSessionCard(
    quote: QuotedSession,
    onOpenLink: ((String) -> Unit)?
) {
    val theme = LocalAppTheme.current
    var expanded by remember(quote.id, quote.path) { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .border(
                width = 1.dp,
                color = theme.primary.copy(alpha = if (theme.isDark) 0.34f else 0.26f),
                shape = RoundedCornerShape(8.dp)
            )
            .clickable { expanded = !expanded }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Default.Chat,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = theme.primary
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = "引用了会话《${quote.displayTitle}》",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = theme.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            quote.messageCount?.let { count ->
                Text(
                    text = "$count 条",
                    fontSize = 10.5.sp,
                    color = theme.textMuted
                )
                Spacer(modifier = Modifier.width(4.dp))
            }
            Text(
                text = if (expanded) "收起" else "展开",
                fontSize = 10.5.sp,
                color = theme.primary
            )
        }
        if (expanded) {
            if (quote.body.isBlank()) {
                Text(
                    text = "（引用内容为空）",
                    fontSize = 11.sp,
                    color = theme.textMuted
                )
            } else {
                MarkdownRenderer(
                    content = quote.body,
                    isUser = true,
                    onOpenLink = onOpenLink
                )
            }
        }
    }
}
