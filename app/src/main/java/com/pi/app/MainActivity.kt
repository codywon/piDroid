package com.pi.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.pi.app.data.model.*
import com.pi.app.data.ServerDefaults
import com.pi.app.data.storage.AppPreferences
import com.pi.app.keepalive.KeepAliveManager
import com.pi.app.keepalive.PiForegroundService
import com.pi.app.network.AgentCommandException
import com.pi.app.network.ConnectLinkValidator
import com.pi.app.network.DynamicModelCatalog
import com.pi.app.network.GatewayErrorClassifier
import com.pi.app.network.GatewayHttpException
import com.pi.app.network.PiApiClient
import com.pi.app.network.PiSseClient
import com.pi.app.network.PromptRecovery
import com.pi.app.network.PromptRecoveryPolicy
import com.pi.app.network.RecalledPrompts
import com.pi.app.network.SessionHistoryData
import com.pi.app.notification.PiHapticsAndNotify
import com.pi.app.notification.PiNotificationPolicy
import com.pi.app.ui.ErrorToastGate
import com.pi.app.ui.chat.ChatScreen
import com.pi.app.ui.chat.ModelAndThinkingSheet
import com.pi.app.ui.chat.ThinkingLevelBottomSheet
import com.pi.app.ui.chat.openFileWithOtherApp
import com.pi.app.ui.files.FilesScreen
import com.pi.app.data.storage.FileDownloader
import com.pi.app.data.storage.SessionExporter
import com.pi.app.network.FileListParsing
import com.pi.app.ui.scanner.QrScannerScreen
import com.pi.app.ui.session.SessionListScreen
import com.pi.app.ui.session.WorktreeManagementDialog
import com.pi.app.ui.settings.GlobalSettingsScreen
import com.pi.app.ui.updater.AppUpdateDialog
import com.pi.app.ui.updater.UpdateUiState
import com.pi.app.updater.AppUpdateManager
import com.pi.app.updater.UpdateCheckResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 会话列表「自动重拉」的最小间隔（手动刷新不受限）。
 *
 * 实测 `/api/sessions` = 303KB（gzip 81KB），经 Cloudflare 隧道中位 1.5s / p90 2.6s。
 * agent 跑动时 sessionListVersion 每个回合都会 bump，逐次重拉会把手机链路常年占满，
 * 弱网下就直接表现为「获取会话列表失败：timeout」。
 */
private const val LIST_AUTO_REFRESH_MIN_INTERVAL_MS = 15_000L

/**
 * 压缩请求「UI 宽限」：超过这个时长，且服务端状态明确说「不在压缩」时，
 * 就只清掉界面上的转圈标记。
 *
 * 为什么需要：压缩请求本身**没有客户端超时**（对齐 pi-web 的裸 fetch），回执丢了的话
 * 它可能永远不返回。但“不超时”不等于“界面可以永远转圈”：只要这次状态读成功拿到
 * `isCompacting=false`，就已经能证明压缩结束了。30s 是留给「请求刚发出、pi 还没开始压」的余量。
 */
private const val COMPACT_REQUEST_UI_GRACE_MS = 30_000L

/**
 * 断流持续多久才提示「连不上网关」。
 *
 * SSE 自带退避重连，短暂抖动应自己恢复；只有持续连不上（通常意味着 PC 端网关/隧道
 * 根本没在跑）才值得打断用户一次。
 */
private const val RECONNECT_NOTICE_DELAY_MS = 20_000L

/**
 * 自动生成会话标题时剔掉的 Markdown 噪声字符（`#`、`*`、反引号、`>`、方括号）。
 *
 * 顶层常量：这段代码在每个新会话的开场消息上都会跑一次，内联 `Regex(...)` 没必要每次重编译。
 */
private val AUTO_TITLE_NOISE_CHARS = Regex("[#*`>\\[\\]]")

/**
 * 斜杠命令解析：与 pi-web 的 dispatcher 同一正则（`^\/([^\s]+)(?:\s+([\s\S]+))?$`）。
 *
 * 只用于 App 侧自己实现的内置命令（目前只有 /auto-compact）。其余命令（技能 / 模板 /
 * 扩展命令）本来就是交给 agent 解析的，不在这里拦。
 */
private val SLASH_COMMAND_PATTERN = Regex("^/([^\\s]+)(?:\\s+([\\s\\S]+))?$")

private val SSE_TEXT_DELTA_EVENTS = setOf(
    "delta",
    "message",
    "text_delta",
    "content_block_delta",
    "assistant_delta"
)

class MainActivity : ComponentActivity() {

    private lateinit var prefs: AppPreferences
    private lateinit var apiClient: PiApiClient
    private lateinit var sseClient: PiSseClient
    private lateinit var hapticsAndNotify: PiHapticsAndNotify
    private lateinit var keepAliveManager: KeepAliveManager

    /** 同一类错误一分钟内只提示一次：隧道重连时一轮会同时失败十几个请求。 */
    private val errorToastGate = ErrorToastGate()

    private var sseJob: Job? = null
    private var cachedSessions: List<Session> = emptyList()
    private var pendingTargetSessionId by mutableStateOf<String?>(null)
    private var lastFinishedTaskTitle: String? = null

    /**
     * 一条来自外部页面的 `pidroid://connect` 连接请求，等待用户确认。
     *
     * 这个 scheme 在清单里是 `BROWSABLE` 的（微信/浏览器/任意网页都能唤起），
     * 所以“收到链接”与“改变网关配置”之间必须隔着一次用户确认：
     * 换绑会把之后所有指令发往链接里给的地址，是不可逆的方向性变更。
     */
    private data class PendingConnectLink(val url: String, val token: String, val name: String)

    private var pendingConnectLink by mutableStateOf<PendingConnectLink?>(null)

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // 权限回调完成后，若已开启常驻通知栏保活则确保前台服务启动
        syncPersistentForegroundService(isBusy = false, project = "默认工作区")
    }

    /**
     * 上一次进程如果是被未捕获异常带走的（`PiApp` 已落盘），这里把堆栈写进 logcat
     * 并上传给配对网关（`POST /api/mobile/crash`）——「跑一会就闪退」没有堆栈无法定位。
     * 上传成功后删除文件（避免每次启动重复上报）；失败则保留，下次再试。
     */
    private fun reportPreviousCrashIfAny() {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                val file = java.io.File(filesDir, com.pi.app.PiApp.CRASH_FILE)
                if (!file.exists()) return@withContext null
                val content = runCatching { file.readText() }.getOrNull()
                if (content.isNullOrBlank()) {
                    runCatching { file.delete() }
                    return@withContext null
                }
                content
            } ?: return@launch
            android.util.Log.e("PiCrash", text)
            apiClient.reportCrash(text)
                .onSuccess { uploaded ->
                    if (uploaded) {
                        withContext(Dispatchers.IO) {
                            runCatching { java.io.File(filesDir, com.pi.app.PiApp.CRASH_FILE).delete() }
                        }
                    }
                }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 开启标准 Edge-to-Edge 软键盘窗口自适应，配合 ChatScreen bottomBar 的 imePadding() 将输入框平滑顶起
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val app = application as PiApp
        prefs = app.prefs
        apiClient = app.apiClient
        sseClient = app.sseClient
        hapticsAndNotify = PiHapticsAndNotify(this)
        keepAliveManager = KeepAliveManager(this)

        // 初始化主题管理
        com.pi.app.ui.theme.ThemeManager.init(this)

        reportPreviousCrashIfAny()

        checkAndRequestPermissions()
        handleDeepLink(intent)
        syncPersistentForegroundService(isBusy = false, project = "默认工作区")

        setContent {
            com.pi.app.ui.theme.PiDroidTheme {
                val theme = com.pi.app.ui.theme.LocalAppTheme.current
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = theme.background
                ) {
                    MainAppNav()
                }
            }
        }
    }

    private fun syncPersistentForegroundService(
        isBusy: Boolean,
        project: String = "默认工作区",
        phase: String? = null,
        sessionTitle: String? = null,
        lastFinishedTask: String? = null,
        sessionId: String? = null
    ) {
        if (!prefs.isConfigured) {
            PiForegroundService.stop(this)
            return
        }
        val totalSessions = cachedSessions.size
        // 运行态以 isLive 为准（runningSessionIds → isRunning 与本地 active 取或），
        // 只读 active 会让通知栏长期显示「0 运行 / 全部完成」。
        val activeSessionsCount = cachedSessions.count { it.isLive }
        val runningCount = if (isBusy) maxOf(1, activeSessionsCount) else activeSessionsCount
        val effectiveRunning = isBusy || runningCount > 0

        if (effectiveRunning) {
            // 只要有任何任务在执行，立即清空历史已完成任务标记，杜绝串扰
            lastFinishedTaskTitle = null
        } else if (!lastFinishedTask.isNullOrBlank()) {
            lastFinishedTaskTitle = lastFinishedTask
        }

        if (prefs.persistentNotifyEnabled || effectiveRunning) {
            val liveSession = cachedSessions.firstOrNull { it.isLive }
            val liveTitle = liveSession?.let { prefs.getSessionCustomTitle(it.id) ?: it.name?.ifBlank { null } }
            val devName = prefs.deviceName.ifBlank { prefs.serverUrl.substringAfter("://").substringBefore(":") }.ifBlank { "Remote PC" }

            val data = PiNotificationPolicy.resolveForegroundNotification(
                isBusy = isBusy,
                activeSessionsCount = activeSessionsCount,
                totalSessions = totalSessions,
                sessionTitle = sessionTitle,
                liveSessionTitle = liveTitle,
                lastFinishedTaskTitle = lastFinishedTaskTitle,
                phase = phase,
                project = project,
                devName = devName,
                sessionId = sessionId,
                liveSessionId = liveSession?.id
            )

            PiForegroundService.start(
                context = this,
                title = data.title,
                content = data.content,
                subText = data.subText,
                bigText = data.bigText,
                targetSessionId = data.targetSessionId
            )
        } else {
            PiForegroundService.stop(this)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
        val targetSessionId = intent.getStringExtra("target_session_id")
        if (!targetSessionId.isNullOrBlank()) {
            pendingTargetSessionId = targetSessionId
        }
    }

    /**
     * 把网关/网络层的原始错误翻译成能指导操作的一句话。
     *
     * 归类见 [GatewayErrorClassifier]：隧道掉线（frp 在没客户端时回的是 404 HTML）、
     * 本机 pi-web 未启动、密钥失效、接口真不存在，四种情况的下一步动作完全不同；
     * 以前统一靠字符串猜，于是“隧道重连”被当成“地址写错”。
     */
    private fun connectErrorMessage(error: Throwable?): String =
        GatewayErrorClassifier.classify(error).userMessage

    /**
     * 提示词增强的「连接身份」：服务器地址 + token 指纹。
     *
     * 用途是判定「这条增强/撤销是否属于当前连接」，因此不能用明文 token 当键；
     * token 轮换后指纹变化，旧撤销点自然失效。
     */
    private fun buildPromptEnhancementConnectionKey(): String {
        val token = prefs.authToken
        return "${prefs.serverUrl}#${token.length}#${Integer.toHexString(token.hashCode())}"
    }

    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "pidroid" && data.host == "connect") {
            val rawUrl = data.getQueryParameter("url")?.trim()
            val token = data.getQueryParameter("token")?.trim() ?: ""
            val name = data.getQueryParameter("name")?.trim()?.ifBlank { null } ?: "Remote PC"
            intent.data = null
            val validated = ConnectLinkValidator.validate(rawUrl)
            if (validated == null) {
                Toast.makeText(this, "连接链接无效：仅支持不含账号信息的 http(s) 地址", Toast.LENGTH_LONG).show()
                return
            }
            // 只挂起，**不落盘**：等用户在确认弹窗里看清目标 host 再决定（见 MainAppNav 里的
            // ConnectLinkConfirmDialog → connectToServer）。旧实现在 ping 通后直接 saveConnection，
            // 任何网页都能不提一句就把用户换绑到攻击者服务器。
            val current = pendingConnectLink
            if (current != null && current.url == validated.normalizedUrl && current.token == token) return
            pendingConnectLink = PendingConnectLink(url = validated.normalizedUrl, token = token, name = name)
        }
    }

    private fun checkAndRequestPermissions() {
        // 相机权限延后至打开扫码页时按需申请，启动仅检查通知权限
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val needed = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) {
            requestPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    @Composable
    fun MainAppNav() {
        var isScanning by remember { mutableStateOf(false) }
        var showGlobalSettings by remember { mutableStateOf(false) }
        var showModelSheet by remember { mutableStateOf(false) }
        var showThinkingSheet by remember { mutableStateOf(false) }
        var showManualConfigDialog by remember { mutableStateOf(false) }

        // 应用内自动更新状态
        var updateUiState by remember { mutableStateOf<UpdateUiState>(UpdateUiState.Idle) }

        // 从系统设置授权「安装未知应用」权限返回时自适应续接安装
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    val permState = updateUiState as? UpdateUiState.PermissionRequired
                    if (permState != null && AppUpdateManager.canInstallPackages(this@MainActivity)) {
                        updateUiState = UpdateUiState.ReadyToInstall(permState.apkFile, permState.info)
                        if (!AppUpdateManager.installApk(this@MainActivity, permState.apkFile)) {
                            updateUiState = UpdateUiState.Error(
                                "安装包校验未通过，已阻止安装。请到官方 Release 手动下载安装。",
                                permState.info
                            )
                        }
                    }
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
        }

        // 用 SessionSaver 保存：Activity 重建（切深色模式 / 改系统字号 / 进程被回收）
        // 后仍停留在原会话，而不是被踢回列表页。
        var currentSession by rememberSaveable(stateSaver = SessionSaver) {
            mutableStateOf<Session?>(null)
        }
        var browsingWorkspaceCwd by rememberSaveable { mutableStateOf<String?>(null) }
        var browsingWorkspaceName by rememberSaveable { mutableStateOf("") }
        // true = 「浏览电脑文件」入口（可一直向上退到盘符根）；false = 工作区「浏览文件」
        var browsingWorkspaceRoam by rememberSaveable { mutableStateOf(false) }
        var sessions by remember { mutableStateOf<List<Session>>(emptyList()) }
        // 最近一次打开/创建的会话所属工作区：返回列表时用它定位工作区，冷启动优先读取持久化值
        var lastOpenedWorkspacePath by rememberSaveable { mutableStateOf(prefs.lastSelectedWorkspacePath.ifBlank { prefs.lastSelectedCwd }) }
        var isLoadingSessions by remember { mutableStateOf(false) }
        // 首份**完整**会话快照是否已到达（不是「有没有请求在飞」）。
        // 工作区初值仲裁必须等它：冷启动走静默拉取，isLoading 不会置位，
        // 拿「只有离线自定义目录」的半成品列表判「上次工作区已失效」就会钉到历史 termius。
        var sessionsSnapshotLoaded by remember { mutableStateOf(false) }
        // 全量会话列表（实测 300–400KB）的并发闸门：巡检、返回列表、手动刷新会同时触发，
        // 以前允许 2–3 条同时在飞，直接把手机带宽与隧道占满 —— 表现就是「右上角一直转圈」。
        var sessionFetchInFlight by remember { mutableStateOf(false) }
        // 最后一次成功拿到会话快照的时刻（HUD 的「同步健康」读数用）
        var lastSnapshotAtMs by remember { mutableStateOf(0L) }
        // 会话快照单飞（pi-web `loadFlightsRef`）：并发读同一会话时共享同一份请求，
        // 避免挂载 / SSE 收尾 / 边界重读同时打同一个大请求。
        val loadFlights = remember { mutableMapOf<String, kotlinx.coroutines.CompletableDeferred<Unit>>() }
        // 会话快照写代数：replaceHistory（如切分支）递增该代数，使之前发出的慢响应不反盖新分支历史。
        var historyWriteEpoch by remember { mutableStateOf(0L) }
        // 会话同步失败提示的节流时间戳（避免每轮巡检都弹一次）
        var lastHistorySyncErrorAt by remember { mutableStateOf(0L) }
        // 首屏历史是否还在路上：只用来在空白页画一具轻量骨架，不向用户投射「正在同步…」之类的噪音
        var isLoadingSessionHistory by remember { mutableStateOf(false) }
        var isAutoFillingFirstScreen by remember { mutableStateOf(false) }
        // 「窗口里没有提问行」的自动补页只对同一会话试一次，避免每轮同步都狂拉页
        var autoFillUserTurnTriedFor by remember { mutableStateOf<String?>(null) }
        // /api/agent/running 的 sessionListVersion：只有它变了才值得重拉完整会话列表
        var lastSessionListVersion by remember { mutableStateOf(0L) }
        // 网关密钥已失效（轮换 Token 后本地存的还是旧值）。置位后停掉巡检，只提示一次。
        val authRejected by com.pi.app.network.AuthRejectionSignal.rejected.collectAsState()
        var authRejectedNoticeShown by remember { mutableStateOf(false) }
        // 失效过才需要「恢复后重挂流」：首次组合时值为 false，不会多起一条 SSE
        var authRejectedBefore by remember { mutableStateOf(false) }

        var dynamicCatalog by remember { mutableStateOf(DynamicModelCatalog(emptyList(), emptyMap())) }
        // 提示词增强：网关能力探测结果。null = 尚未探测/旧网关不支持（入口隐藏）。
        var promptEnhancementCapability by remember {
            mutableStateOf<com.pi.app.prompt.PromptEnhancementCapability?>(null)
        }
        var currentDefaultModelId by remember { mutableStateOf(prefs.defaultModelId) }
        var currentDefaultProvider by remember { mutableStateOf(prefs.defaultProvider) }
        var selectedModel by remember {
            mutableStateOf(ModelInfo(id = prefs.defaultModelId, name = prefs.defaultModelId, provider = prefs.defaultProvider))
        }
        // 本地切换期间以及请求返回前启动的快照，不得撤销用户刚选的配置。
        var modelMetaRevision by remember { mutableStateOf(0L) }
        var pendingModelMetaChanges by remember { mutableStateOf(0) }
        var currentThinkingLevel by remember {
            mutableStateOf(ThinkingLevel.fromValue(prefs.defaultThinkingLevel))
        }
        var currentToolPreset by remember {
            mutableStateOf(ToolPreset.fromId(prefs.defaultToolPreset))
        }
        // 切权限的请求在飞时，早于它发出的会话快照不得把界面上的预设改回旧值。
        var pendingToolPresetChanges by remember { mutableStateOf(0) }
        // 会话被服务端重建/切换后，斜杠命令清单作废重拉（与 pi-web clearSlashCommands 对齐）
        var commandsRevision by remember { mutableStateOf(0) }

        var currentProject by remember { mutableStateOf("默认工作区") }
        var tokenStats by remember { mutableStateOf(TokenStats()) }
        var skills by remember { mutableStateOf<List<SkillInfo>>(emptyList()) }
        var plugins by remember { mutableStateOf<List<PluginPackage>>(emptyList()) }

        /**
         * 三个列表接口的失败原因（null = 上一次加载成功）
         *
         * 对标 pi-web：拉取失败要把错误交给界面（它直接写 `Failed to load models (HTTP 502)`），
         * 而不是静默保留一个空列表 —— 那样用户看到的是“一个技能也没装”，
         * 而真相是“根本没请求成功”。内容本身只用一句短原因（`HTTP 502` / `网络错误`），
         * 具体异常在 [com.pi.app.network.PiApiClient] 里已经记过日志。
         */
        var skillsLoadError by remember { mutableStateOf<String?>(null) }
        var pluginsLoadError by remember { mutableStateOf<String?>(null) }
        var modelsLoadError by remember { mutableStateOf<String?>(null) }
        var currentCompactionRecords by remember { mutableStateOf<List<CompactionRecord>>(emptyList()) }
        var currentBranchTreeNodes by remember { mutableStateOf<List<BranchTreeNode>>(emptyList()) }
        var currentActiveLeafId by remember { mutableStateOf<String?>(null) }
        var activeWorktreesResult by remember { mutableStateOf<WorktreesResult?>(null) }
        var isOperatingWorktree by remember { mutableStateOf(false) }
        var mcpConfig by remember { mutableStateOf(McpCodeModeConfig()) }
        // pi 的排队送达模式（GET /api/queue-modes）：null = 旧网关没有这条路由，设置页那一节不渲染
        var queueModes by remember { mutableStateOf<QueueModes?>(null) }
        var mcpServers by remember { mutableStateOf<List<McpServerInfo>>(emptyList()) }

        var persistentNotifyEnabled by remember { mutableStateOf(prefs.persistentNotifyEnabled) }
        var taskCompletedNotifyEnabled by remember { mutableStateOf(prefs.taskCompletedNotifyEnabled) }
        var hapticsEnabled by remember { mutableStateOf(prefs.hapticsEnabled) }
        var completionSoundEnabled by remember { mutableStateOf(prefs.completionSoundEnabled) }
        var pinnedSessionIds by remember { mutableStateOf(prefs.getPinnedSessionIds()) }
        var archivedSessionIds by remember { mutableStateOf(prefs.getArchivedSessionIds()) }
        var customTitles by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
        var customWorkspaces by remember { mutableStateOf(prefs.getCustomWorkspaces()) }

        val messages = remember { mutableStateListOf<ChatItem>() }

        /**
         * 对标 pi-web 的**单数** `streamingMessage`：任何时刻只允许一条 AGENT 气泡处于流式态。
         *
         * 之前 `isStreaming` 是逐条粘住的 —— 一回合里插了工具卡、或多段正文分成了多个气泡，
         * 就会有好几条同时为 true，于是每一条都挂着「↓ token + t/s」：
         * 前面那些早就停止增长，停在自己停下来那一刻的旧值（看起来“很快”），
         * 最新那条才刚起算（看起来“很慢 / 0”），这就是屏幕上出现多个 t/s 的直接原因。
         * 现在：一旦出现新的流式气泡、或插入工具卡（说明上一条正文已经讲完），旧的立即收尾。
         */
        fun settleStaleStreamingAgents() {
            for (i in messages.indices) {
                val m = messages[i]
                if (m.role == MessageRole.AGENT && m.isStreaming) {
                    messages[i] = m.copy(isStreaming = false)
                }
            }
        }

        /**
         * 把一条 assistant message 的**整条正文快照**写回它的气泡（对齐 pi-web 的 snapshot 覆盖语义）。
         * 落点由 [StreamingMessageMerge] 计算：同一 messageId 永远命中同一条气泡，
         * 重连补发不会在工具卡后面另开一份重复正文。
         */
        fun applyAgentTextSnapshot(
            messageId: String?,
            fullText: String,
            mediaList: List<MediaAttachment> = emptyList(),
            isStreaming: Boolean = true,
            modelName: String? = null,
            thinking: String? = null
        ) {
            val cleanThinking = thinking?.takeIf { it.isNotBlank() }
            val update = StreamingMessageMerge.resolveTextUpdate(messages, messageId, fullText)
            if (update.noop) {
                if (cleanThinking != null) {
                    val thinkTarget = StreamingMessageMerge.resolveThinkingIndex(messages, messageId)
                    if (thinkTarget != null && thinkTarget in messages.indices) {
                        val existing = messages[thinkTarget]
                        if (existing.thinking.isNullOrBlank() || cleanThinking.length >= existing.thinking.length) {
                            messages[thinkTarget] = existing.copy(
                                thinking = cleanThinking,
                                modelName = modelName ?: existing.modelName,
                                isStreaming = isStreaming,
                                streamMessageId = existing.streamMessageId ?: messageId
                            )
                        }
                    } else if (fullText.isBlank()) {
                        messages.add(
                            ChatItem(
                                role = MessageRole.AGENT,
                                content = "",
                                thinking = cleanThinking,
                                modelName = modelName ?: selectedModel.displayName,
                                mediaList = mediaList,
                                isStreaming = isStreaming,
                                streamMessageId = messageId
                            )
                        )
                    }
                }
                return
            }
            val target = update.index
            if (target != null && target in messages.indices) {
                val existing = messages[target]
                val resolvedThinking = if (cleanThinking != null &&
                    (existing.thinking.isNullOrBlank() || cleanThinking.length >= existing.thinking.length)
                ) {
                    cleanThinking
                } else {
                    existing.thinking
                }
                messages[target] = existing.copy(
                    content = update.content,
                    thinking = resolvedThinking,
                    mediaList = if (mediaList.isNotEmpty()) mediaList else existing.mediaList,
                    modelName = modelName ?: existing.modelName,
                    isStreaming = isStreaming,
                    // 认领身份：本地漏标记时的气泡在这一刻补上，后续快照/增量就能原位命中
                    streamMessageId = existing.streamMessageId ?: messageId
                )
            } else {
                messages.add(
                    ChatItem(
                        role = MessageRole.AGENT,
                        content = update.content,
                        thinking = cleanThinking,
                        modelName = modelName ?: selectedModel.displayName,
                        mediaList = mediaList,
                        isStreaming = isStreaming,
                        streamMessageId = messageId
                    )
                )
            }
        }
        // 「更早的记录」独立存放（由游标翻页追加），与主快照 messages 互不重叠：
        // 主快照继续按下标对账更新，这里只做只增不减的 prepend，互不干扰。
        var olderMessages by remember { mutableStateOf<List<ChatItem>>(emptyList()) }
        var hasEarlierOnServer by remember { mutableStateOf(false) }
        var earlierTurnCount by remember { mutableStateOf(0) }
        var olderCursor by remember { mutableStateOf<String?>(null) }
        var olderLeafId by remember { mutableStateOf<String?>(null) }
        var isLoadingOlder by remember { mutableStateOf(false) }
        // 本地刚改过队列的时间戳：PC 端状态可能还没反映出来，避免 1.5s 后一轮对账就把刚排的消息清掉
        var lastQueueMutationAt by remember { mutableStateOf(0L) }
        // pi-web 的项目（工作区）置顶与排序（来自 ui-state，小写绝对路径）
        var serverPinnedWorkspaceKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
        var serverWorkspaceOrder by remember { mutableStateOf<List<String>>(emptyList()) }
        // 服务端全文搜索（GET /api/sessions/search）：服务端要扫全部会话，故做 500ms 防抖
        var searchHits by remember { mutableStateOf<List<SessionSearchHit>>(emptyList()) }
        var isSearching by remember { mutableStateOf(false) }
        var searchJob by remember { mutableStateOf<Job?>(null) }
        // 扩展的阻塞请求也可能出现在 session_start 阶段，随会话切换清空。
        var extensionUiRequests by remember { mutableStateOf<List<ExtensionUiDialog>>(emptyList()) }
        // 会话目录已被删除时给出的 Fork 机会（pi-web 0.18.0 的 fork `{cwd}`）：非空即弹框
        var forkIntoCwdOffer by remember { mutableStateOf<ForkIntoCwdOffer?>(null) }
        // 未读标记：与 pi-web 一致，属于「本设备」状态（它存在浏览器 localStorage）
        var unreadSessionIds by remember { mutableStateOf(prefs.getUnreadSessionIds()) }
        // 追踪上一轮轻量快照中的运行中会话，用于感知后台任务何时完成以自动标为未读
        var previousRunningSessionIds by remember { mutableStateOf<Set<String>>(emptySet()) }
        val queuedMessages = remember { mutableStateListOf<QueuedMessage>() }
        // Stop / 撤回退回的提示词：交给 ChatScreen 回填一次后清空（见 RecallToComposerRequest）
        var recallRequest by remember { mutableStateOf<RecallToComposerRequest?>(null) }
        var isAgentBusy by remember { mutableStateOf(false) }
        var agentPhaseLabel by remember { mutableStateOf<String?>(null) }
        var isAutoRetrying by remember { mutableStateOf(false) }
        var isToolExecuting by remember { mutableStateOf(false) }
        var lastSseActivityAt by remember { mutableStateOf(0L) }
        // 在途 assistant message 的身份（= pi 的 message.timestamp / id），对齐 pi-web 的 streamingMessage：
        // message_start 补发的整条快照要覆盖同一条消息，而不是在工具卡后面再追加一份正文。
        var streamingMessageId by remember { mutableStateOf<String?>(null) }
        // 上一次主动重挂 SSE 的时间（避免巡检反复重挂、自己踩掉正在收事件的流）
        var lastSseReattachAt by remember { mutableStateOf(0L) }
        var taskStartedAt by remember { mutableStateOf(0L) }
        var consecutiveIdlePolls by remember { mutableStateOf(0) }
        var hasNotifiedCompletionForCurrentRun by remember { mutableStateOf(false) }
        // pi-web 0.25.0：本轮以错误结束（`agent_settled` / `prompt_done` 带 `failed: true`）。
        // 完成通知据此写成「任务失败」，而不是「任务已完成」。
        var currentRunFailed by remember { mutableStateOf(false) }
        // pi-web 0.27.0：本轮成功结束时服务端附带的回复开头，用于完成通知摘要。
        var currentRunReply by remember { mutableStateOf<String?>(null) }
        var completionSettleJob by remember { mutableStateOf<Job?>(null) }
        // 压缩上下文是**按会话**的状态（见 CompactionUiState）：以前这里是一个全局 Boolean，
        // 手动压缩的 POST 在飞时切到任何会话，界面都显示「正在压缩上下文...」。
        var compactionState by remember { mutableStateOf(CompactionUiState()) }
        // 本机乐观气泡 id → 发送时刻：用于判定「服务端到底收没收到」（见 PendingPromptSettlement）。
        // 不需要触发重组，所以用普通 map。
        val pendingPromptSentAt = remember { mutableMapOf<String, Long>() }
        // 提交请求还未返回的乐观气泡：结果未定，结算时一律不动。
        val pendingPromptSends = remember { mutableSetOf<String>() }
        // 本次压缩请求的发起时刻：压缩请求本身**没有超时**（对齐 pi-web 的裸 fetch），
        // 但回执真的丢了的时候，不能让它把界面永远锁在「正在压缩」——服务端状态明确说
        // 「不在压」且请求已超过宽限，就只清 UI 标记（不取消请求）。
        val compactionRequestStartedAt = remember { mutableMapOf<String, Long>() }
        var isGatewayOnline by remember { mutableStateOf(true) }
        var sseConnectionState by remember { mutableStateOf(SseConnectionState.DISCONNECTED) }
        // 断流起点（0 表示当前是连着的）/ 是否已提示过一次：用于“连不上网关”的一次性诊断，不刷屏
        var sseDownSince by remember { mutableStateOf(0L) }
        var reconnectNoticeShown by remember { mutableStateOf(false) }

        // 启动时静默检查更新
        LaunchedEffect(Unit) {
            when (val result = AppUpdateManager.checkUpdate(this@MainActivity, isManual = false)) {
                is UpdateCheckResult.HasUpdate -> {
                    updateUiState = UpdateUiState.HasUpdate(result.info)
                }
                else -> {}
            }
        }

        /**
         * @param modelsOnly 只要模型目录（`/api/models`，实测 2.9KB），不拉技能/插件/MCP。
         *   模型面板打开、以及周期对账时用这个，避免为了刷新一个模型列表把 4 个无关请求也发出去。
         */
        fun loadCapabilitiesAndModels(modelsOnly: Boolean = false) {
            if (!prefs.isConfigured) return
            lifecycleScope.launch {
                // 能力探测与模型目录并行：探测失败只影响增强入口，不影响模型列表。
                lifecycleScope.launch {
                    apiClient.getPromptEnhancementCapability()
                        .onSuccess { cap ->
                            // 明确应答：要么网关支持（按 available 决定可见性），要么明确不支持
                            promptEnhancementCapability = cap?.takeIf { it.available }
                        }
                        // 探测失败（ping 超时 / 断网）**保留上一次结果**。
                        // 这里曾经直接把失败当成 null，于是网络抖一下入口就消失；
                        // 更糟的是它会连带取消正在进行的增强请求，服务端随后返回 499。
                }
                apiClient.getDynamicModels()
                    .onSuccess { catalog ->
                        modelsLoadError = null
                        dynamicCatalog = catalog
                        catalog.defaultModel?.let { def ->
                            currentDefaultModelId = def.modelId
                            currentDefaultProvider = def.provider
                        }
                        selectedModel = SessionModelSelection.afterCatalogRefresh(
                            models = catalog.models,
                            current = selectedModel,
                            hasOpenSession = currentSession != null,
                            defaultProvider = catalog.defaultModel?.provider ?: prefs.defaultProvider,
                            defaultModelId = catalog.defaultModel?.modelId ?: prefs.defaultModelId
                        )
                    }
                    // 失败就把原因留下来，让界面能显示「加载失败 · 重试」
                    // （对标 pi-web：它也是把 `Failed to load models (HTTP 502)` 直接呈现给用户）。
                    .onFailure { modelsLoadError = it.message ?: "加载失败" }
                if (modelsOnly) return@launch

                val cwd = currentProject
                apiClient.getSkills(cwd).onSuccess { list ->
                    skillsLoadError = null
                    skills = list.map {
                        val customAlias = prefs.getSkillAlias(it.name)
                        if (!customAlias.isNullOrBlank()) it.copy(alias = customAlias) else it
                    }
                }.onFailure { skillsLoadError = it.message ?: "加载失败" }
                apiClient.getPlugins(cwd)
                    .onSuccess { pluginsLoadError = null; plugins = it }
                    .onFailure { pluginsLoadError = it.message ?: "加载失败" }
                apiClient.getMcpServers(cwd).onSuccess { mcpServers = it }
                // 代码模式三个旋钮在 /api/tools/settings（上游 GET），不再从 /api/mcp 里猜测
                apiClient.getToolSettings().onSuccess { mcpConfig = it.toCodeModeConfig() }
                // 排队送达模式（pi 1.6.1）：旧网关 404 → null，设置页不渲染那一节
                apiClient.getQueueModes().onSuccess { queueModes = it }
            }
        }

        fun exportSessionToHtml(sid: String, title: String?) {
            if (sid.isBlank()) return
            lifecycleScope.launch {
                Toast.makeText(this@MainActivity, "正在生成独立 HTML 会话文件…", Toast.LENGTH_SHORT).show()
                SessionExporter.exportSessionHtml(this@MainActivity, apiClient, sid, title)
                    .onSuccess { result ->
                        try {
                            startActivity(Intent.createChooser(result.shareIntent, "导出会话网页"))
                        } catch (e: Exception) {
                            Toast.makeText(this@MainActivity, "拉起分享失败：${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                    .onFailure { err ->
                        Toast.makeText(this@MainActivity, "导出失败：${err.message}", Toast.LENGTH_LONG).show()
                    }
            }
        }

        fun loadAndShowWorktrees(cwd: String) {
            lifecycleScope.launch {
                Toast.makeText(this@MainActivity, "正在检查 Worktree 状态…", Toast.LENGTH_SHORT).show()
                apiClient.getWorktrees(cwd).onSuccess { res ->
                    if (!res.isGit) {
                        Toast.makeText(this@MainActivity, "该目录不是 Git 仓库", Toast.LENGTH_SHORT).show()
                    } else {
                        activeWorktreesResult = res
                    }
                }.onFailure { err ->
                    // pi-web 0.22.0：检出已被删除的目录不再回退到仓库根，而是 400 `cwd-missing`，
                    // 服务端文案已经写明哪个目录没了，直接透出比「加载失败」有用。
                    Toast.makeText(this@MainActivity, "加载 Worktree 失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        /**
         * 拉 pi-web 的 ui-state（会话置顶/归档 + 项目置顶与排序）。
         *
         * 与 [loadSessions] 解耦：它只有几 KB，但同样要过一次隧道往返，
         * 没必要拿它拖着会话列表的转圈。
         */
        fun refreshSessionUiState() {
            lifecycleScope.launch {
                // 置顶/归档的真源在 pi-web（~/.pi 下的 session-state 文件），本地 SharedPreferences
                // 只是离线兜底。这里以服务端为准拉一次，并把结果镜像回本地。
                apiClient.getSessionUiState().onSuccess { ui ->
                    val pinned = ui.sessionFlags.filterValues { it.pinned }.keys
                    val archived = ui.sessionFlags.filterValues { it.archived }.keys
                    pinnedSessionIds = pinned
                    archivedSessionIds = archived
                    prefs.setPinnedSessionIds(pinned)
                    prefs.setArchivedSessionIds(archived)
                    // 项目（工作区）置顶与排序同样以 PC 为准
                    serverPinnedWorkspaceKeys = ui.pinnedProjectKeys
                    serverWorkspaceOrder = ui.projectOrder
                }
            }
        }

        /**
         * 全量会话列表的唯一入口。
         *
         * **右上角的转圈（[isLoadingSessions]）只覆盖「会话列表」本身**：列表一到手就停转，
         * 置顶/归档（`ui-state`）是该列表的附属数据，放到后台补，不再占着「正在同步」的指示。
         *
         * 历史上这里还串行等过一个 `POST /api/sessions/stats`：它按会话文件逐个算 token / 耗时，
         * 本机 484 条会话分 3 个分片实测 20.3s + 10.1s + 0.6s ≈ **31 秒**，而它只被放在
         * `finally` 之前，于是每次从会话返回列表，那圈都要转三十多秒（列表早就画完了）。
         * 现在整条链路已删掉：按「完全对齐 pi-web」的结论，这个接口只服务于**会话家族**
         * （`[rootSessionId, ...subagents]`，通常 1 个 id），侧栏会话行从不显示
         * token / 费用 / 耗时 —— 我们拿它给 484 张卡片取数据属于自创需求，一并移除。
         */
        fun loadSessions(silent: Boolean = false) {
            if (!prefs.isConfigured) return
            if (sessionFetchInFlight) {
                // 已经有全量拉取在飞：手动刷新只借用那一条的收尾来停转圈，
                // 绝不再叠第二条几百 KB 的请求（叠加会互相拖死，看起来就像永远同步不完）。
                if (!silent) isLoadingSessions = true
                return
            }
            sessionFetchInFlight = true
            if (!silent) isLoadingSessions = true
            lifecycleScope.launch {
                var snapshot: List<Session>? = null
                var failure: Throwable? = null
                try {
                    val fetched = apiClient.getSessions()
                    snapshot = fetched.getOrNull()
                    failure = fetched.exceptionOrNull()
                } catch (e: Exception) {
                    // 取消必须原样抛回（finally 收尾），其余异常统一记成失败，
                    // 否则闸门会卡死在 true 上，加载圈再也没有出口。
                    if (e is java.util.concurrent.CancellationException) throw e
                    failure = e
                } finally {
                    // 列表回包（成功/失败/被取消）就释放闸门与转圈：
                    // 后面的附属数据不得再拖着它跑。
                    sessionFetchInFlight = false
                    isLoadingSessions = false
                }

                val loaded = snapshot
                if (loaded == null) {
                    isGatewayOnline = false
                    val err = failure ?: IllegalStateException("未能读取会话列表")
                    // 隧道重连的那一两秒里，一轮请求会同时失败；原文案（“timeout”/“404”）
                    // 既看不懂也看不出该等还是该改配置，所以先归类再决定说什么、要不要说。
                    val classified = GatewayErrorClassifier.classify(err)
                    android.util.Log.w(
                        "PiNet",
                        "loadSessions failed: ${err.javaClass.simpleName}: ${err.message} -> ${classified.kind}"
                    )
                    if (!silent && errorToastGate.shouldShow(classified.toastKey)) {
                        Toast.makeText(
                            this@MainActivity,
                            classified.userMessage,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@launch
                }

                sessions = loaded
                // 首份完整快照到了：工作区初值仲裁从现在起才允许判「上次选区是否已失效」。
                sessionsSnapshotLoaded = true
                cachedSessions = loaded
                isGatewayOnline = true
                pinnedSessionIds = prefs.getPinnedSessionIds()
                // 清理已在服务端彻底删除的会话的本地未读残留（与 pi-web unreadEligibleIds 一致）
                val currentIds = loaded.map { s -> s.id }.toSet()
                val validUnread = SessionUnreadState.prune(unreadSessionIds, currentIds)
                if (validUnread.size != unreadSessionIds.size) {
                    unreadSessionIds = validUnread
                    prefs.setUnreadSessionIds(validUnread)
                }
                customTitles = loaded.mapNotNull { s -> prefs.getSessionCustomTitle(s.id)?.let { t -> s.id to t } }.toMap()
                syncPersistentForegroundService(isBusy = isAgentBusy, project = currentProject, phase = agentPhaseLabel)

                // 置顶/归档/项目排序：不参与首屏渲染，也不参与右上角的加载指示
                refreshSessionUiState()
            }
        }

        /**
         * 把 /api/agent/running 的轻量快照合入本地列表（不重建列表，不做无意义的状态拷贝）。
         *
         * pi-web 的 `runningSessionIds` 才是「任务真的在跑」的真源，会话条目自带的
         * `active` 字段服务端已经不再下发。
         */
        fun applyRunningSnapshot(snap: RunningSessionsSnapshot) {
            val runningIds = snap.runningIds.toSet()
            // 「还在干活」= 运行中 或 子代理仍在跑（pi-web 侧边栏就是这么并的，,#1437）：
            // 主代理本轮结束时子代理可能还在跑，用并集才能把「整组代理干完」当地标。
            val activeIds = snap.activeIds
            // 对标 pi-web SessionSidebar：后台运行完成的会话自动标为未读；重新跑的会话移出未读
            val nextUnread = SessionUnreadState.reconcileRunningSnapshot(
                currentUnread = unreadSessionIds,
                previousRunning = previousRunningSessionIds,
                currentRunning = activeIds,
                activeSessionId = currentSession?.id
            ).let { marked ->
                // 扩展命令（如 command: 状态按钮）驱动的会话不发「会话完成」，
                // 否则每次状态刷新都响一次。pi-web 用 completionNotificationSuppressedSessionIds 标记它。
                // 只影响「本轮新标上的未读」，用户自己标的/已有的未读不能被清掉。
                val newlyMarked = marked - unreadSessionIds
                (marked - newlyMarked) + (newlyMarked - snap.completionSuppressedIds)
            }
            if (nextUnread != unreadSessionIds) {
                unreadSessionIds = nextUnread
                prefs.setUnreadSessionIds(nextUnread)
            }
            val runningChanged = previousRunningSessionIds != activeIds
            val finishedSessionIds = previousRunningSessionIds - activeIds
            previousRunningSessionIds = activeIds

            fun merge(list: List<Session>): List<Session> = list.map { s ->
                val running = snap.runningIds.contains(s.id)
                val awaiting = snap.awaitingInputIds.contains(s.id)
                if (s.isRunning == running && s.awaitingInput == awaiting) s
                else s.copy(isRunning = running, awaitingInput = awaiting)
            }
            sessions = merge(sessions)
            cachedSessions = merge(cachedSessions)
            currentSession?.let { cur ->
                val running = snap.runningIds.contains(cur.id)
                val awaiting = snap.awaitingInputIds.contains(cur.id)
                if (cur.isRunning != running || cur.awaitingInput != awaiting) {
                    currentSession = cur.copy(isRunning = running, awaitingInput = awaiting)
                }
            }

            if (runningChanged) {
                val justFinishedId = finishedSessionIds.firstOrNull()
                val justFinishedTitle = if (activeIds.isEmpty() && justFinishedId != null) {
                    sessions.find { it.id == justFinishedId }?.let { prefs.getSessionCustomTitle(it.id) ?: it.name?.ifBlank { null } }
                } else null
                syncPersistentForegroundService(
                    isBusy = isAgentBusy,
                    project = currentProject,
                    phase = agentPhaseLabel,
                    lastFinishedTask = justFinishedTitle,
                    sessionId = justFinishedId
                )
            }
        }

        /** 本会话刚结束/被停止：立刻把列表与当前会话的运行态置回已完成，不必等下一轮对账。 */
        fun markSessionNotRunning(sessionId: String) {
            fun clear(list: List<Session>): List<Session> = list.map { s ->
                if (s.id == sessionId && (s.isRunning || s.active)) s.copy(isRunning = false, active = false) else s
            }
            sessions = clear(sessions)
            cachedSessions = clear(cachedSessions)
            currentSession?.let { cur ->
                if (cur.id == sessionId && (cur.isRunning || cur.active)) {
                    currentSession = cur.copy(isRunning = false, active = false)
                }
            }
        }

        /**
         * 上滑触顶时向 PC 拉取「更早的一页」记录（游标 = 当前最早一条的 entryId）。
         *
         * 页与页之间由服务端 excludeLeaf 保证不重叠；这里仍按「角色+时间戳+内容哈希」再兜一层去重，
         * 并把整页 prepend 到 olderMessages，主快照 messages 完全不动。
         */
        fun loadOlderHistory(silent: Boolean = false) {
            val sid = currentSession?.id ?: return
            // “还有更早”的两个来源：服务端 hasMore 标志与它统计的未加载回合数。
            // 只看前者时，只要一次快照把 hasMore 报成 false，上滑续批就永久停手。
            if (isLoadingOlder || (!hasEarlierOnServer && earlierTurnCount <= 0)) return
            val cursor = olderCursor
            if (cursor.isNullOrBlank()) return
            isLoadingOlder = true
            lifecycleScope.launch {
                try {
                    apiClient.getOlderContextPage(sid, cursor, tail = 60, leafId = olderLeafId)
                        .onSuccess { page ->
                            if (currentSession?.id != sid) return@onSuccess
                            olderMessages = HistoryPageDeduplicator.mergeOlderPage(
                                pageMessages = page.messages,
                                existingOlder = olderMessages,
                                existingCurrent = messages
                            )
                            olderCursor = page.oldestEntryId ?: cursor
                            hasEarlierOnServer = page.hasMore
                            earlierTurnCount = page.turnsBefore
                        }
                        .onFailure { err ->
                            if (!silent) {
                                // 与列表页同一套语义：隧道掉线时这里也只会拿到 404，
                                // 不该把“HTTP 404 /api/...”这种字串丢给用户。
                                val failure = GatewayErrorClassifier.classify(err)
                                if (errorToastGate.shouldShow(failure.toastKey)) {
                                    Toast.makeText(this@MainActivity, "加载更早记录失败：${failure.userMessage}", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                } finally {
                    // 上滑补页的加载态必须有出口：否则顶部一直转圈，且 autoFillFirstScreen
                    // 会一直等到 5s 超时白等一轮
                    isLoadingOlder = false
                }
            }
        }

        /**
         * 首屏自动补齐：服务端快照解析不出任何消息时（历史上确实出现过），
         * 自动向前翻几页直到有内容可渲染 —— 用户不需要再手点顶部「上滑加载」。
         */
        fun autoFillFirstScreen(sessionId: String, requireUserTurn: Boolean = false) {
            if (isAutoFillingFirstScreen) return
            if (requireUserTurn) {
                if (autoFillUserTurnTriedFor == sessionId) return
                autoFillUserTurnTriedFor = sessionId
            }
            isAutoFillingFirstScreen = true
            // 首屏本来是空的才需要骨架；已经有正文只是缺提问行的话不要再盖一层加载态
            if (!requireUserTurn) isLoadingSessionHistory = true
            lifecycleScope.launch {
                try {
                    val satisfied: () -> Boolean = {
                        if (requireUserTurn) {
                            messages.any { it.role == MessageRole.USER } ||
                                olderMessages.any { it.role == MessageRole.USER }
                        } else {
                            messages.isNotEmpty() || olderMessages.isNotEmpty()
                        }
                    }
                    repeat(4) {
                        if (currentSession?.id != sessionId) return@launch
                        if (satisfied()) return@launch
                        if (!hasEarlierOnServer && earlierTurnCount <= 0) return@launch
                        val before = olderMessages.size
                        loadOlderHistory(silent = true)
                        var waited = 0
                        while (olderMessages.size == before && isLoadingOlder && waited < 5_000) {
                            kotlinx.coroutines.delay(100)
                            waited += 100
                        }
                    }
                } finally {
                    isAutoFillingFirstScreen = false
                    isLoadingSessionHistory = false
                }
            }
        }

        /** 列表页搜索框输入变化：500ms 防抖后请求服务端全文搜索 */
        fun searchSessionsDebounced(query: String) {
            searchJob?.cancel()
            if (query.isBlank()) {
                searchHits = emptyList()
                isSearching = false
                return
            }
            searchJob = lifecycleScope.launch {
                try {
                    kotlinx.coroutines.delay(500)
                    isSearching = true
                    apiClient.searchSessions(query).onSuccess {
                        searchHits = it
                    }.onFailure {
                        searchHits = emptyList()
                    }
                } finally {
                    isSearching = false
                }
            }
        }

        fun autoGenerateTitleForSession(sessionId: String) {
            lifecycleScope.launch {
                Toast.makeText(this@MainActivity, "正在用当前上下文生成标题…", Toast.LENGTH_SHORT).show()
                val result = apiClient.autoGenerateSessionTitle(sessionId)
                result.onSuccess { generatedTitle ->
                    if (generatedTitle.isNotBlank()) {
                        prefs.saveSessionCustomTitle(sessionId, generatedTitle)
                        customTitles = customTitles + (sessionId to generatedTitle)
                        if (currentSession?.id == sessionId) {
                            currentSession = currentSession?.copy(name = generatedTitle)
                        }
                        Toast.makeText(this@MainActivity, "已生成标题：${generatedTitle}", Toast.LENGTH_SHORT).show()
                        loadSessions(silent = true)
                    }
                }.onFailure { err ->
                    val firstUserMsg = if (currentSession?.id == sessionId) {
                        messages.firstOrNull { it.role == MessageRole.USER }?.content
                    } else null
                    val fallbackTitle = if (!firstUserMsg.isNullOrBlank()) {
                        val clean = firstUserMsg.lines().firstOrNull { it.isNotBlank() }?.trim() ?: firstUserMsg.trim()
                        clean.take(24).filter { it !in "#*`>[]" }
                    } else null

                    if (!fallbackTitle.isNullOrBlank()) {
                        prefs.saveSessionCustomTitle(sessionId, fallbackTitle)
                        customTitles = customTitles + (sessionId to fallbackTitle)
                        if (currentSession?.id == sessionId) {
                            currentSession = currentSession?.copy(name = fallbackTitle)
                        }
                        Toast.makeText(this@MainActivity, "上下文不足，改用提要：${fallbackTitle}", Toast.LENGTH_SHORT).show()
                        loadSessions(silent = true)
                    } else {
                        Toast.makeText(this@MainActivity, "生成标题失败：${err.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        // 声明 startListeningEvents 与同步回调
        var reattachSseCallback: ((String, Boolean) -> Unit)? = null
        var syncSnapshotCallback: ((String) -> Unit)? = null

        fun markAgentRunActive(phase: String? = null, clearPhaseIfNull: Boolean = false) {
            completionSettleJob?.cancel()
            completionSettleJob = null
            val now = System.currentTimeMillis()
            lastSseActivityAt = now
            consecutiveIdlePolls = 0
            if (!isAgentBusy) {
                isAgentBusy = true
                taskStartedAt = now
                hasNotifiedCompletionForCurrentRun = false
                currentRunFailed = false
                currentRunReply = null
                keepAliveManager.acquireWakeLock()
            } else {
                keepAliveManager.renewWakeLockIfNeeded()
            }
            if (phase != null) {
                agentPhaseLabel = phase
            } else if (clearPhaseIfNull) {
                agentPhaseLabel = null
            }
            val cur = currentSession
            val title = cur?.let { prefs.getSessionCustomTitle(it.id) ?: it.name?.ifBlank { null } }
            syncPersistentForegroundService(
                isBusy = true,
                project = currentProject,
                phase = agentPhaseLabel,
                sessionTitle = title,
                sessionId = cur?.id
            )
        }

        fun completeAgentSessionRun(sessionId: String, syncSnapshot: Boolean = true) {
            completionSettleJob?.cancel()
            completionSettleJob = null
            // 会话切换竞态保护：A 会话的收尾不能去改正在显示的 B 会话的运行态
            val isCurrent = currentSession?.id == sessionId
            val shouldNotify = isCurrent && isAgentBusy && !hasNotifiedCompletionForCurrentRun
            if (isCurrent) {
                isAgentBusy = false
                isAutoRetrying = false
                isToolExecuting = false
                agentPhaseLabel = null
                consecutiveIdlePolls = 0
                keepAliveManager.releaseWakeLock()
                if (!shouldNotify) {
                    syncPersistentForegroundService(isBusy = false, project = currentProject)
                }
            } else {
                // 后台会话在此刻完成：自动标记为未读（对标 pi-web completedWithNotifications）
                val nextUnread = SessionUnreadState.markUnread(unreadSessionIds, sessionId)
                if (nextUnread != unreadSessionIds) {
                    unreadSessionIds = nextUnread
                    prefs.setUnreadSessionIds(nextUnread)
                }
            }
            markSessionNotRunning(sessionId)

            if (shouldNotify) {
                hasNotifiedCompletionForCurrentRun = true
                if (prefs.hapticsEnabled) {
                    hapticsAndNotify.vibrateTaskCompleted()
                }
                if (prefs.completionSoundEnabled) {
                    hapticsAndNotify.playTaskCompletedSound()
                }
                val finishedTitle = currentSession?.let { prefs.getSessionCustomTitle(it.id) ?: it.name?.ifBlank { null } } ?: "当前任务"
                lastFinishedTaskTitle = finishedTitle
                // 仅在用户显式开启任务完成独立通知时发送，默认关闭避免堆叠打扰
                if (prefs.taskCompletedNotifyEnabled) {
                    hapticsAndNotify.notifyTaskCompleted(
                        sessionTitle = finishedTitle,
                        project = currentProject,
                        sessionId = sessionId,
                        failed = currentRunFailed,
                        reply = currentRunReply
                    )
                }
                // 立即更新常驻通知栏展示刚完成的任务与统计大盘
                syncPersistentForegroundService(
                    isBusy = false,
                    project = currentProject,
                    lastFinishedTask = finishedTitle,
                    sessionId = sessionId
                )
            }

            if (isCurrent) {
                for (i in messages.indices) {
                    val item = messages[i]
                    if (item.isStreaming || item.toolCall?.isRunning == true) {
                        messages[i] = item.copy(
                            isStreaming = false,
                            toolCall = item.toolCall?.copy(isRunning = false)
                        )
                    }
                }
            }

            if (syncSnapshot) {
                syncSnapshotCallback?.invoke(sessionId)
            }
        }

        /**
         * 手动压缩收尾（SSE `compaction_end`）。
         *
         * pi 的手动 `compact()` 入口就是 `await this.abort()`，压缩结束后**不会**继续跑到一半的回合，
         * 所以这里必须把运行态一起收掉。不收的话，[markAgentRunActive] 在 `compaction_start` 时设下的
         * `isAgentBusy` 要等 60s 启动宽限 + 2 次空闲巡检才会翻回空闲，期间发消息会被当成「任务执行中」。
         *
         * 与 [completeAgentSessionRun] 的区别：压缩不是任务回合，不响铃、不震动、不标未读。
         */
        fun finishManualCompaction(sessionId: String) {
            if (currentSession?.id != sessionId) return
            completionSettleJob?.cancel()
            completionSettleJob = null
            // abort 掉的回合不该再补一条「任务完成」通知；新一轮发送会把它复位。
            hasNotifiedCompletionForCurrentRun = true
            isAgentBusy = false
            isAutoRetrying = false
            isToolExecuting = false
            agentPhaseLabel = null
            consecutiveIdlePolls = 0
            keepAliveManager.releaseWakeLock()
            syncPersistentForegroundService(isBusy = false, project = currentProject)
            markSessionNotRunning(sessionId)
        }

        /**
         * 停止本轮。服务端会把压缩期间被 park 住的提示词一并退回（`{steering, followUp, images}`），
         * 这些内容必须还给输入框 —— 与 pi TUI 的 abort、pi-web 的 handleAbort 一致。
         */
        fun recallPromptsToComposer(recalled: RecalledPrompts, sid: String) {
            if (!recalled.hasAnything || currentSession?.id != sid) return
            recallRequest = RecallToComposerRequest(text = recalled.text, images = recalled.images)
        }

        /**
         * 传输失败后的对账（#1457）：服务端可能已经收下了那条提示词，只是回执丢了。
         * 这里只核对、不重发：确认在跑、或历史里已经有这条提问，就当已发送；
         * 确认没送达才把正文退回输入框。
         */
        fun settleUnconfirmedPrompt(
            sessionId: String,
            prompt: String,
            onNotDelivered: () -> Unit
        ) {
            lifecycleScope.launch {
                kotlinx.coroutines.delay(2_500L)
                // 探测失败 ≠ 没送达：隧道/网关回错误页时两个探测会同时失败，
                // 此时只补一次快照对账并保留气泡（pi-web 的 waitForPromptSettlement 同样只在
                // 拿到服务端状态后才下结论），绝不把「问不到」当成「没发出去」。
                val state = apiClient.getAgentState(sessionId)
                val running = state.getOrNull()?.running
                if (running == true) return@launch
                if (running == null) {
                    if (currentSession?.id == sessionId) syncSnapshotCallback?.invoke(sessionId)
                    return@launch
                }
                // 运行态可能刚好在中间结束：再对一次正文，避免把已经落盘的提问当失败
                // 比较走 [UserPromptText.samePrompt]：带图片的提问落盘后正文末尾会被 pi 追加一行
                // 尺寸提示（`[Image: original …]`），直接比 trim 后的原文会把已送达当成失败。
                val detail = apiClient.getSessionDetail(sessionId)
                val lastUserText = detail.getOrNull()?.messages
                    ?.lastOrNull { it.role == MessageRole.USER }?.content
                if (lastUserText != null && UserPromptText.samePrompt(lastUserText, prompt)) return@launch
                if (detail.isFailure) {
                    if (currentSession?.id == sessionId) syncSnapshotCallback?.invoke(sessionId)
                    return@launch
                }
                onNotDelivered()
            }
        }

        /**
         * 会话收尾等待（对齐 pi-web `useAgentSession.ts` 的 `rh()`）：
         * 先等 initialDelayMs → **每 600ms 探一次运行态，最多 20s**；
         * 一旦读到「不在跑」立刻收尾并重读正文，20s 没结论就静默放弃。
         *
         * 与旧实现的差别：以前只探一次（读失败或还在跑就直接 return），
         * 于是「agent_end 之后服务端还差最后几笔落盘」的窗口里正文就停在半路。
         */
        fun scheduleAgentCompletionSettle(
            sessionId: String,
            initialDelayMs: Long = AgentSettlePolicy.INITIAL_DELAY_MS
        ) {
            completionSettleJob?.cancel()
            completionSettleJob = lifecycleScope.launch {
                kotlinx.coroutines.delay(initialDelayMs)
                // 起点与 pi-web 一致：从首次等待之后开始计时（`Date.now()` 在 `dC(800)` 之后）
                val startedAt = System.currentTimeMillis()
                while (currentSession?.id == sessionId) {
                    // 探不到状态 ≠ 跑完了：旧实现 `?: false` 把隧道 404/网关 502 当成「已结束」，
                    // 于是界面在任务还在跑时翻回空闲态（发送箭头又出现 → 下一次发送必然被内核拒掉）。
                    val state = apiClient.getAgentState(sessionId).getOrNull()
                    when (
                        AgentSettlePolicy.decide(
                            elapsedMs = System.currentTimeMillis() - startedAt,
                            stateKnown = state != null,
                            running = state?.running == true,
                            isToolExecuting = isToolExecuting,
                            isAutoRetrying = isAutoRetrying
                        )
                    ) {
                        AgentSettleDecision.Settle -> {
                            completeAgentSessionRun(sessionId, syncSnapshot = true)
                            return@launch
                        }
                        AgentSettleDecision.Abandon -> {
                            // 20s 超时放弃：若服务端未能探明状态（网络波动/网关无响应）且本地无工具/重试在飞，
                            // 才兜底完成收尾，避免 isAgentBusy 永久卡死；若服务端明确仍在运行（running == true）
                            // 或本地仍在执行工具，绝不能伪造完成信号
                            if (state?.running != true && !isToolExecuting && !isAutoRetrying) {
                                completeAgentSessionRun(sessionId, syncSnapshot = true)
                            }
                            return@launch
                        }
                        AgentSettleDecision.Continue ->
                            kotlinx.coroutines.delay(AgentSettlePolicy.POLL_INTERVAL_MS)
                    }
                }
            }
        }

        /**
         * 一次会话快照读取（pi-web 的 `loadSession`）：
         *
         * 1) 并行读运行时状态（`/api/agent/{id}`，轻）与历史快照（`/api/sessions/{id}`，重）；
         * 2) `snapshotRevision` 未变 → 只刷新树/叶/统计/模型，**正文与翻页游标一律不动**；
         * 3) revision 变了 → 用服务端窗口对账（`replaceHistory` 时整段替换）。
         *
         * 调用方一律走 [syncSessionSnapshot]（自带单飞）。
         */
        suspend fun syncSessionSnapshotOnce(
            sessionId: String,
            allowCompletionTransition: Boolean,
            replaceHistory: Boolean,
            force: Boolean,
            startEpoch: Long = historyWriteEpoch
        ) {
            val requestedModelMetaRevision = modelMetaRevision
            // 这份快照是什么时候**发起**的：判定「乐观提问有没有被服务端收下」时必须用它，
            // 而不是响应到达时刻（否则「快照比发送晚」这条前提会被响应延迟伪造）。
            val snapshotStartedAt = System.currentTimeMillis()
            // 本次请求**之前**的 revision（getSessionDetail 成功后会把内存缓存替换成新的，
            // 所以必须在发起前取）。pi-web 的 `revisionUnchanged` 就是拿它和响应里的比。
            val previousRevision = apiClient.getCachedSessionDetail(sessionId)?.snapshotRevision
            val localEntryCount = messages.count { !it.entryId.isNullOrBlank() }
            var keepLoadedWindow = false
            // 运行态改由 `GET /api/agent/{id}?systemPrompt=0` 判定（同理的轻量状态读，不带系统提示词），
            // 原先每次 GET /api/sessions 实测 273KB / 390 条会话，1.5s 一轮纯属浪费流量与电。
            // 同一个响应还带着 contextUsage 与排队消息，下面直接复用。
            // 注意：状态与历史快照并行拉取（以前串行等待状态，多花一个 RTT 才出正文）。
            val (runtimeResult, histResult) = coroutineScope {
                val stateAsync = async { apiClient.getAgentState(sessionId) }
                val histAsync = async { apiClient.getSessionDetail(sessionId, force = force) }
                stateAsync.await() to histAsync.await()
            }
            // ── 会话切换竞态保护（对标 pi-web：拉取回来先比对当前会话 id，不一致就丢弃）──
            // 以前：打开 A 后马上切到 B，A 的慢响应会直接并进 B 的 messages 与统计 —— 这就是「串会话」。
            if (currentSession?.id != sessionId) return
            val runtime = runtimeResult.getOrNull()
            val history = histResult.getOrNull()
            // 压缩事实以服务端为准：`get_state.isCompacting` 覆盖「PC 端触发 / 自动压缩 / 本机超时
            // 但服务端仍在压」三种本地请求标记根本看不到的情况。状态读失败时不动本地值（不能把
            // 「没问到」当成「没在压」）。
            runtime?.let { st ->
                val wasCompacting = compactionState.isCompacting(sessionId)
                compactionState = compactionState.serverChanged(sessionId, st.isCompacting)
                // 回执丢失兜底：服务端已经明确「不在压缩」时，一条超过宽限仍未返回的 compact 请求
                // 不再代表「正在压缩」（它可能只是因为隧道断了永远拿不到回执）。
                // 只清界面标记，不取消请求 —— 这仍然符合 pi-web「请求不设超时」的语义。
                if (!st.isCompacting) {
                    val startedAt = compactionRequestStartedAt[sessionId]
                    if (startedAt != null &&
                        System.currentTimeMillis() - startedAt >= COMPACT_REQUEST_UI_GRACE_MS
                    ) {
                        compactionState = compactionState.requestFinished(sessionId)
                        compactionRequestStartedAt.remove(sessionId)
                    }
                }
                // 断流时收不到 compaction_end：用「之前在压、现在不在压且没在跑」兜底收尾。
                // 手动压缩不会接着跑，`!st.running` 保证自动压缩后继续的回合不被误判成结束。
                if (wasCompacting && !st.isCompacting && !st.running &&
                    sessionId !in compactionState.requestInFlight
                ) {
                    finishManualCompaction(sessionId)
                }
            }
            // 与 pi-web 一致：本地切换 > 存活 runtime > 会话历史；每次同步均对齐 PC 的选择。
            // 元数据独立于历史正文处理，历史请求失败时仍可使用 runtime。
            if (pendingModelMetaChanges == 0 && modelMetaRevision == requestedModelMetaRevision) {
                SessionModelSelection.fromSnapshot(
                    models = dynamicCatalog.models,
                    runtime = runtime,
                    historyProvider = history?.provider,
                    historyModelId = history?.modelId
                )?.let { resolved ->
                    selectedModel = resolved
                    // 服务端才是权威：每次对账都把这条会话的身份落盘，下次「回到会话」直接用它
                    prefs.saveSessionModelIdentity(sessionId, resolved.provider, resolved.id)
                }
                val thinking = runtime?.takeIf { it.runtimeAlive }?.thinkingLevel
                    ?.takeIf { it.isNotBlank() }
                if (thinking != null) {
                    currentThinkingLevel = ThinkingLevel.fromValue(thinking)
                } else if (history != null) {
                    currentThinkingLevel = history.thinkingLevel
                }
                modelMetaRevision++
            }
            // 权限模式跟着每次对账刷新：会话钉住的工具清单才是真相，界面不能停在本机旧偏好上
            // （pi-web 同样在每次读会话时用 toolNames 重算，见 useAgentSession.loadData）。
            if (pendingToolPresetChanges == 0 && history != null) {
                currentToolPreset = ToolPreset.fromToolNames(history.toolNames)
            }
            val runningResult = if (runtime != null) {
                Result.success(runtime.running)
            } else {
                Result.failure(runtimeResult.exceptionOrNull() ?: IllegalStateException("state unavailable"))
            }
            val serverRunning = runtime?.running ?: isAgentBusy
            val effectiveRunning = serverRunning || (isAgentBusy && (!allowCompletionTransition || isAutoRetrying || isToolExecuting || consecutiveIdlePolls < 2))

            // 排队消息与 PC 对账：离开会话页再回来、或在 PC 端撤回，这里都能拉齐
            if (runtime != null && System.currentTimeMillis() - lastQueueMutationAt > 3_000L) {
                val serverQueue = runtime.steering.map { QueuedMessage("steer", it) } +
                    runtime.followUp.map { QueuedMessage("followUp", it) }
                val serverTexts = serverQueue.map { it.kind to it.text }.toSet()
                val localTexts = queuedMessages.map { it.kind to it.text }.toSet()
                if (serverTexts != localTexts) {
                    queuedMessages.clear()
                    queuedMessages.addAll(serverQueue)
                }
            }

            histResult.onSuccess { hist ->
                isGatewayOnline = true
                lastSnapshotAtMs = System.currentTimeMillis()
                if (historyWriteEpoch != startEpoch) {
                    // 期间发起了切分支/整段替换请求，跳过旧快照覆盖，防止旧分支反盖新分支
                    return@onSuccess
                }
                currentCompactionRecords = hist.compactionRecords
                currentBranchTreeNodes = hist.branchTreeNodes
                currentActiveLeafId = hist.leafId
                if (replaceHistory || hist.messages.isNotEmpty() || !effectiveRunning) {
                    // 写回列表前兜一道 key 不变式：LazyColumn 对重复 key 是**主线程致命异常**
                    // （整个进程被杀 = 闪退），而 id 有多个生成入口 + 一次对账混合。
                    // 语义见 SessionSnapshotMerge.ensureUniqueIds（只改 id，不裁内容）。
                    val synced = SessionSnapshotMerge.ensureUniqueIds(
                        hist.messages.mapIndexed { idx, item ->
                            if (effectiveRunning && idx == hist.messages.lastIndex && item.role == MessageRole.AGENT) {
                                item.copy(isStreaming = true)
                            } else {
                                item
                            }
                        }
                    )

                    // ── revision 不变量（pi-web `useAgentSession.ts:813-849`）──
                    // 仅用于保护向前翻页的 olderCursor 游标不被 50 条窗口覆盖重置
                    keepLoadedWindow = !replaceHistory && SessionRevision.keepLoadedWindow(
                        cachedRevision = previousRevision,
                        incomingRevision = hist.snapshotRevision,
                        cachedEntryCount = localEntryCount,
                        incomingEntryCount = synced.count { !it.entryId.isNullOrBlank() }
                    )
                    if (replaceHistory) {
                        // 分支回退导航 / 手动强制刷新：直接以服务端活跃分支覆盖本地，
                        // 让被放弃分支上的旧工具输出 / 中断的思考过程在界面上瞬间消失。
                        messages.clear()
                        messages.addAll(synced)
                        // 已翻页进来的更早记录属于旧游标，分支切回后可能与新快照重叠，一并重置，
                        // 由下面的游标逻辑重新从服务端取（pi-web 的 loadSession 同样会重置 historyCursor）。
                        // 注意：olderMessages 是 immutable List 的 state，只能整体赋值（`clear()` 无法编译）。
                        olderMessages = emptyList()
                    } else if (messages.isEmpty()) {
                        messages.addAll(synced)
                    } else {
                        // 对账规则收敛至 SessionSnapshotMerge（纯 JVM，可单测）：
                        // 1) 严密保护本地乐观用户消息与实时流式在途消息，绝不因服务端 .jsonl 尚未落盘而抹去用户提问与实时输出；
                        // 2) 逐项就地更新 SnapshotStateList，保留稳定的消息 id，杜绝 Compose 重组与滚动跳动。
                        val reconciled = SessionSnapshotMerge.ensureUniqueIds(
                            SessionSnapshotMerge.reconcileList(messages, synced, effectiveRunning)
                        )
                        for (i in reconciled.indices) {
                            if (i < messages.size) {
                                if (messages[i] != reconciled[i]) {
                                    messages[i] = reconciled[i]
                                }
                            } else {
                                messages.add(reconciled[i])
                            }
                        }
                        while (messages.size > reconciled.size) {
                            messages.removeAt(messages.lastIndex)
                        }
                    }
                }
                // 上下文窗口以服务端模型配置为准：本地偏好里的 contextWindow 优先级高于
                // 统计回落的 200k 默认值，避免把 1M 上下文的模型误判成 98% 满载。
                val preferredWindow = prefs.getModelOverrides()
                    .values.firstOrNull { it.modelId.equals(hist.modelId, ignoreCase = true) }
                    ?.contextWindow
                    ?: 0L
                tokenStats = if (preferredWindow > hist.stats.maxContextWindow) {
                    hist.stats.copy(maxContextWindow = preferredWindow)
                } else {
                    hist.stats
                }
                // 翻页元数据：一旦已经往前翻过页，真·最老游标来自更早页，不能被快照覆盖。
                // （快照滞后时它的窗口只会**更早**，游标跟着它走不会跳过历史，重叠部分由
                //  loadOlderHistory 里的指纹去重兑掉；反而不能因为滞后就不设游标，否则新开的会话无法续批。）
                if (olderMessages.isEmpty() && !keepLoadedWindow) {
                    olderCursor = hist.oldestEntryId
                    olderLeafId = hist.leafId
                    hasEarlierOnServer = hist.hasMoreOnServer
                    earlierTurnCount = hist.turnsBefore
                }
                // 上下文占用以 agent 运行时为准（pi 的 getContextUsage 自带模型真实窗口）：
                // 会话快照的 context.model 不带 contextWindow，App 以前兜底 200k，
                // 1M 窗口的模型就永久显示 100%。这里复用本轮已经取回的 runtime state。
                runtime?.let { st ->
                    if (st.hasContextUsage) {
                        val window = st.contextWindow.takeIf { it > 0L } ?: tokenStats.maxContextWindow
                        tokenStats = tokenStats.copy(
                            contextTokens = st.contextTokens.takeIf { it > 0L } ?: tokenStats.contextTokens,
                            maxContextWindow = window
                        )
                    }
                }
                // 不再由 App 在阈值处自动 POST {"type":"compact"}：pi 的 manual compact
                // 内部第一步就是 await this.abort()，会把正在执行的回合直接打断成
                // 「模型服务异常: This operation was aborted」。阈值压缩交给 pi 自身的
                // auto_compaction（在 turn 边界触发，不打断进行中的请求）。
                // 窗口里一条提问都没有（工具/助手消息把 tail=60 撑满）→ 右侧时间轴会是空的。
                // 实测这种会话真实存在（164 条 / 119 条、user=0），此时自动往前补几页，
                // 把最近的提问拉进窗口，时间轴就跟内容一起回来。
                if (messages.none { it.role == MessageRole.USER } && hist.hasMoreOnServer) {
                    autoFillFirstScreen(sessionId, requireUserTurn = true)
                }
                // 首屏是否真的渲染得出内容？
                if (messages.isNotEmpty() || olderMessages.isNotEmpty()) {
                    isLoadingSessionHistory = false
                } else if (hist.hasMoreOnServer) {
                    // 快照解析不出任何消息，而服务端明确说还有更早的记录：
                    // 自动向前补几页（否则用户必须自己点顶部「上滑加载」才能看到正文）
                    android.util.Log.w(
                        "PiSync",
                        "first screen empty for $sessionId (hasMore=true, turnsBefore=${hist.turnsBefore}) → auto-fill"
                    )
                    autoFillFirstScreen(sessionId)
                } else {
                    isLoadingSessionHistory = false
                }
                // 已落盘（已有 entryId）或已离开列表的气泡立即从待结算集合剔除，
                // 避免落盘后 pendingPromptSentAt 一直非空而导致静止会话持续轮询快照。
                if (pendingPromptSentAt.isNotEmpty() || pendingPromptSends.isNotEmpty()) {
                    val uncommittedIds = messages.asSequence()
                        .filter { it.entryId.isNullOrBlank() }
                        .map { it.id }
                        .toHashSet()
                    pendingPromptSentAt.keys.retainAll(uncommittedIds)
                    pendingPromptSends.retainAll(uncommittedIds)
                }
            }

            histResult.onFailure { err ->
                // 会话正文拉取失败（隧道抖动 / 502 / 401 / 超时）必须给加载态一个出口。
                // 以前这里完全没有 onFailure：isLoadingSessionHistory 永远停在 true，
                // 用户只能看到一个永不结束的加载圈，连「失败了」都看不到。
                if (currentSession?.id == sessionId) {
                    isLoadingSessionHistory = false
                    val now = System.currentTimeMillis()
                    if (!isAutoFillingFirstScreen && now - lastHistorySyncErrorAt > 10_000L) {
                        lastHistorySyncErrorAt = now
                        android.util.Log.w("PiNet", "session snapshot failed for $sessionId: ${err.javaClass.simpleName}: ${err.message}")
                        Toast.makeText(
                            this@MainActivity,
                            connectErrorMessage(err),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }

            // ── 未确认提问的结算：把「永久乐观气泡」收回来 ──
            // 压缩开头会 `await abort()`，刚发的提问可能被丢掉；回执也可能在隧道里丢；
            // 都已落盘的提问还可能被压缩折进摘要（快照里从此没有它）。这些气泡以前既不会被清掉，
            // 又会抢走服务端快照的内容匹配（同一条指令显示两遍），还会把下面的
            // `hasUncommittedUserMessage` 永久置真（本轮永远收不了尾、不通知、唤醒锁不放）。
            // 判定规则见 [PendingPromptSettlement]：发送后发起的快照 + 已过宽限 + 服务端不 running + 不在队列。
            if (runningResult.isSuccess && histResult.isSuccess && !serverRunning && historyWriteEpoch == startEpoch) {
                val stale = PendingPromptSettlement.staleUnconfirmed(
                    items = messages,
                    sentAtById = pendingPromptSentAt,
                    snapshotStartedAt = snapshotStartedAt,
                    serverRunning = false,
                    queuedTexts = queuedMessages.map { it.text },
                    now = System.currentTimeMillis(),
                    inFlightSendIds = pendingPromptSends
                )
                if (stale.isNotEmpty()) {
                    val staleIds = stale.mapTo(HashSet()) { it.id }
                    messages.removeAll { it.id in staleIds }
                    staleIds.forEach { pendingPromptSentAt.remove(it) }
                    // 只在「列表里已经没有同文本提问」时才把正文还回输入框：
                    // 用户往往在没看到反应时又发了一遍，旧的那条退回去只会让输入框凭空多一段。
                    val restore = stale.filter { PendingPromptSettlement.shouldRestoreToComposer(messages, it) }
                    if (restore.isNotEmpty()) {
                        recallRequest = RecallToComposerRequest(
                            text = restore.joinToString("\n\n") { it.content },
                            images = restore.flatMap { item ->
                                item.mediaList.mapNotNull { it.toChatImageInputOrNull() }
                            }
                        )
                    }
                    Toast.makeText(
                        this@MainActivity,
                        if (restore.isNotEmpty()) "有 ${stale.size} 条提问未送达，已撤回并放回输入框"
                        else "有 ${stale.size} 条重复的未送达提问已撤回",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                // 已落盘/已撤回的气泡不再需要发送时刻（避免 map 随会话增长）
                if (pendingPromptSentAt.isNotEmpty() || pendingPromptSends.isNotEmpty()) {
                    val uncommittedIds = messages.asSequence()
                        .filter { it.entryId.isNullOrBlank() }
                        .map { it.id }
                        .toHashSet()
                    pendingPromptSentAt.keys.retainAll(uncommittedIds)
                    pendingPromptSends.retainAll(uncommittedIds)
                }
            }

            if (serverRunning) {
                consecutiveIdlePolls = 0
                if (!isAgentBusy) {
                    // PC 端或远端刚启动了任务：本地切到运行态
                    markAgentRunActive(phase = agentPhaseLabel ?: "正在同步实时输出...")
                }
                // 不再在这里无条件重挂 SSE：connected 事件里的 isStreaming=false 只代表
                // 「当前没在产出 token」（pi 执行工具时 isPromptRunning 仍为 true），
                // 以前它会把 isAgentBusy 清成 false，下一轮巡检又以「服务端在跑、本地没跑」
                // 为由重挂 → 取消掉正在收事件的那条流 → 1.5s 一次自我踩踏，正文永远同步不下来。
                // 重挂统一交给巡检里的「流确实断了/长时间无事件」判断。
            } else if (isAgentBusy && allowCompletionTransition && runningResult.isSuccess) {
                val now = System.currentTimeMillis()
                val hasRunningToolCard = messages.any { it.role == MessageRole.TOOL && it.toolCall?.isRunning == true }
                // 思考模型（如 Gemini 3.8 Flash Thinking / Claude 3.7 Thinking / o1 / R1）思考阶段可能长达 15–45s，
                // 且 pi 心跳为 30s。若刚启动未满 60s 或 SSE 仍在心跳窗口内正常活跃，绝不能误判为完成。
                // 阈值写成心跳的倍数（与下方“流长时间无事件 → 重挂”同口径）：
                // 以前这里写孤立 45s，等于只给心跳留 15s 余量，弱网下一条心跳迟到就会被当成“流停了”，
                // 于是误判完成 / 反复重挂，界面上就是一直转圈。
                // 另外：若本地仍有未被服务端承认落盘的乐观用户提问，同样不能提前判结束。
                val hasUncommittedUserMessage = messages.any { it.role == MessageRole.USER && it.entryId.isNullOrBlank() }
                val isRecentlyStarted = (now - taskStartedAt) < 60_000L
                val isSseRecentlyActive = sseConnectionState == SseConnectionState.CONNECTED &&
                    (now - lastSseActivityAt) < (PiSseClient.EVENT_HEARTBEAT_MS * 2.5).toLong()
                if (!isAutoRetrying && !isToolExecuting && !hasRunningToolCard && !hasUncommittedUserMessage && completionSettleJob?.isActive != true && !isRecentlyStarted && !isSseRecentlyActive) {
                    consecutiveIdlePolls += 1
                    if (consecutiveIdlePolls >= 2) {
                        completeAgentSessionRun(sessionId, syncSnapshot = false)
                    }
                } else {
                    consecutiveIdlePolls = 0
                }
            }
        }

        /**
         * 发起一次手动压缩。按钮与 `/compact [自定义指令]` 共用同一条路径（对齐 pi-web 的 `handleCompact`）。
         *
         * 三个对齐点：
         * 1) 请求本身**没有客户端超时**（pi-web 就是裸 fetch），卡住时的出口是「停止压缩」；
         * 2) 失败分三类：取消 / 服务端明确拒收 / 结果未确认（见下面的 onFailure）；
         * 3) 服务端明确拒收时把命令文本还回输入框（pi-web 的 `prependText(`/compact ...`)`）。
         */
        // 增量无损同步会话快照：
        // 1) 保留本地正在流式接收 (isStreaming = true) 或正在执行的工具尾部项，绝不因磁盘尚未落盘而抹掉实时流式文本（彻底解决“挤牙膏”与闪烁问题）
        // 2) 当检测到 PC 端刚启动任务 (!isAgentBusy && isRunning) 时，立即自动挂载 SSE 实时流
        // 3) 仅在整个会话彻底结束（排除单条工具命令执行间隙与自动重试等待期）时触发完成震动与提示音
        suspend fun syncSessionSnapshot(
            sessionId: String,
            allowCompletionTransition: Boolean = true,
            /**
             * 对标 pi-web 的 loadSession：分支回退导航后，服务端的活跃分支是唯一权威，
             * 必须整段替换本地消息，不能保留任何「流式尾部 / 乐观消息」合并逻辑，
             * 否则被放弃分支上的旧过程输出会被 inFlightTail 之类逻辑重新拼回来。
             */
            replaceHistory: Boolean = false,
            /**
             * pi-web `loadSession(..., { force: true })`：挂载 / 手动刷新 / 分支导航时让服务端
             * 从磁盘重读（`?force=1` → `evictIfDiskAhead()`），避免读到滞后的运行时 wrapper。
             */
            force: Boolean = false
        ) {
            if (replaceHistory) {
                historyWriteEpoch++
                val startEpoch = historyWriteEpoch
                syncSessionSnapshotOnce(
                    sessionId = sessionId,
                    allowCompletionTransition = allowCompletionTransition,
                    replaceHistory = true,
                    force = force,
                    startEpoch = startEpoch
                )
                return
            }
            val startEpoch = historyWriteEpoch
            // 单飞（pi-web `loadFlightsRef`）：挂载、SSE 收尾、边界重读并发时共享同一份请求。
            // 区分 force 与 allowCompletionTransition，避免不带收尾权限的挂载请求吞掉收尾校验。
            val flightKey = "$sessionId:force=$force:complete=$allowCompletionTransition"
            loadFlights[flightKey]?.let { it.await(); return }
            val flight = kotlinx.coroutines.CompletableDeferred<Unit>()
            loadFlights[flightKey] = flight
            try {
                syncSessionSnapshotOnce(
                    sessionId = sessionId,
                    allowCompletionTransition = allowCompletionTransition,
                    replaceHistory = false,
                    force = force,
                    startEpoch = startEpoch
                )
            } finally {
                loadFlights.remove(flightKey)
                flight.complete(Unit)
            }
        }

        fun startCompaction(
            sid: String,
            customInstructions: String? = null,
            onRejected: (() -> Unit)? = null
        ) {
            // 先占位再发请求：状态只跟着这条会话走，不污染其它会话；
            // 压缩中按钮会变成「停止压缩」（abort_compaction）。
            compactionState = compactionState.requestStarted(sid)
            compactionRequestStartedAt[sid] = System.currentTimeMillis()
            Toast.makeText(this@MainActivity, "正在压缩上下文…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                try {
                    apiClient.compactContext(sid, customInstructions)
                        .onSuccess {
                            compactionState = compactionState.serverFinished(sid)
                            Toast.makeText(this@MainActivity, "上下文已压缩", Toast.LENGTH_SHORT).show()
                            apiClient.getSessionStats(sid).onSuccess {
                                if (currentSession?.id == sid) tokenStats = it
                            }
                            syncSessionSnapshot(sid, allowCompletionTransition = false)
                        }
                        .onFailure { err ->
                            // 三种结局必须分开说，否则会把「服务端还在压」或「用户自己停的」报成失败：
                            // · 取消：用户按了「停止压缩」，pi 以 Compaction cancelled 拒绝；
                            // · 服务端真回了 JSON 错误（Compaction failed / Already compacted /
                            //   Nothing to compact）：真失败，命令文本还给输入框；
                            // · 其它（断流 / 隧道或 nginx 的错误页）：结果未知，服务端很可能仍在压，
                            //   保留 serverCompacting，等 SSE compaction_end 或 isCompacting 收尾。
                            val serverRejected = err is AgentCommandException && err.fromServerJson
                            if (CompactionFailure.isCancellation(err.message)) {
                                compactionState = compactionState.serverFinished(sid)
                                Toast.makeText(
                                    this@MainActivity,
                                    "已取消压缩",
                                    Toast.LENGTH_SHORT
                                ).show()
                                syncSessionSnapshot(sid, allowCompletionTransition = false)
                            } else if (serverRejected) {
                                compactionState = compactionState.serverFinished(sid)
                                Toast.makeText(
                                    this@MainActivity,
                                    "压缩失败：${err.message ?: "未知错误"}",
                                    Toast.LENGTH_LONG
                                ).show()
                                onRejected?.invoke()
                            } else {
                                compactionState = compactionState.requestFinished(sid)
                                Toast.makeText(
                                    this@MainActivity,
                                    "压缩仍在服务端进行（回执丢失），完成后会自动同步",
                                    Toast.LENGTH_LONG
                                ).show()
                                // 立刻对一次账：若服务端其实已经压完，这里就能把它收尾
                                syncSessionSnapshot(sid, allowCompletionTransition = false)
                            }
                        }
                } finally {
                    // 请求自身的转圈必须有出口（异常时不能永远转下去）；
                    // serverCompacting 不动 —— 是否真在压缩由服务端事实决定。
                    compactionState = compactionState.requestFinished(sid)
                    compactionRequestStartedAt.remove(sid)
                }
            }
        }

        syncSnapshotCallback = { sid ->
            lifecycleScope.launch {
                syncSessionSnapshot(sid, allowCompletionTransition = false)
            }
        }

        fun startListeningEvents(sessionId: String, initialBusy: Boolean = false) {
            sseJob?.cancel()
            sseJob = lifecycleScope.launch {
                if (initialBusy) {
                    markAgentRunActive(phase = "正在等待模型...")
                } else {
                    isAgentBusy = false
                    agentPhaseLabel = null
                }

                val pendingTextDelta = StringBuilder()
                val pendingDeltaMedia = mutableListOf<MediaAttachment>()
                var deltaFlushJob: Job? = null
                var lastDeltaFlushAt = 0L

                fun applyBufferedDelta(chunk: String, mediaList: List<MediaAttachment>) {
                    if (chunk.isEmpty() && mediaList.isEmpty()) return
                    isAutoRetrying = false
                    markAgentRunActive(phase = null, clearPhaseIfNull = true)
                    // 落点按「在途消息身份」算，而不是「最后一条」：
                    // 工具卡插到正文后面之后，属于同一条消息的增量仍应写回它的正文气泡。
                    val target = StreamingMessageMerge.resolveDeltaIndex(messages, streamingMessageId)
                    if (target >= 0) {
                        val last = messages[target]
                        messages[target] = last.copy(
                            content = last.content + chunk,
                            mediaList = if (mediaList.isNotEmpty()) {
                                (last.mediaList + mediaList).distinctBy { "${it.kind}:${it.url ?: it.filePath ?: it.id}" }
                            } else {
                                last.mediaList
                            },
                            isStreaming = true,
                            streamMessageId = last.streamMessageId ?: streamingMessageId
                        )
                    } else {
                        settleStaleStreamingAgents()
                        messages.add(
                            ChatItem(
                                role = MessageRole.AGENT,
                                content = chunk,
                                modelName = selectedModel.displayName,
                                mediaList = mediaList,
                                isStreaming = true,
                                streamMessageId = streamingMessageId
                            )
                        )
                    }
                }

                fun flushPendingDelta() {
                    deltaFlushJob?.cancel()
                    deltaFlushJob = null
                    if (pendingTextDelta.isEmpty() && pendingDeltaMedia.isEmpty()) return
                    val chunk = pendingTextDelta.toString()
                    val media = if (pendingDeltaMedia.isEmpty()) emptyList() else pendingDeltaMedia.toList()
                    pendingTextDelta.setLength(0)
                    pendingDeltaMedia.clear()
                    lastDeltaFlushAt = System.currentTimeMillis()
                    if (currentSession?.id == sessionId) {
                        applyBufferedDelta(chunk, media)
                    }
                }

                try {
                    sseClient.listenAgentEvents(sessionId)
                        .catch { err ->
                            android.util.Log.e("MainActivity", "SSE stream error for $sessionId", err)
                            sseConnectionState = SseConnectionState.DISCONNECTED
                        }
                        .collect { event ->
                            // 会话切换兜底：切走之后，旧会话的事件一律丢弃（不往当前列表里写入）
                            if (currentSession?.id != sessionId) return@collect
                            if (event.type !in SSE_TEXT_DELTA_EVENTS) {
                                flushPendingDelta()
                            }
                            when (event.type) {
                        "connection_state" -> {
                            sseConnectionState = when (event.connectionState) {
                                "CONNECTED" -> {
                                    isGatewayOnline = true
                                    sseDownSince = 0L
                                    reconnectNoticeShown = false
                                    SseConnectionState.CONNECTED
                                }
                                "RECONNECTING" -> {
                                    // 一直“自动重连中”通常不是 App 的问题：PC 端网关（4100）
                                    // 或隧道没起来。给一次可执行的诊断，不再让用户对着转圈猜。
                                    if (sseDownSince == 0L) sseDownSince = System.currentTimeMillis()
                                    if (!reconnectNoticeShown &&
                                        System.currentTimeMillis() - sseDownSince > RECONNECT_NOTICE_DELAY_MS
                                    ) {
                                        reconnectNoticeShown = true
                                        isGatewayOnline = false
                                        Toast.makeText(
                                            this@MainActivity,
                                            "连不上网关：请确认电脑端服务正在运行，或重新扫码配对",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                    SseConnectionState.RECONNECTING
                                }
                                "CONNECTING" -> SseConnectionState.CONNECTING
                                else -> SseConnectionState.DISCONNECTED
                            }
                        }
                        "connected" -> {
                            event.pendingExtensionUiIds?.let { pendingIds ->
                                extensionUiRequests = extensionUiRequests.filter { it.id in pendingIds }
                            }
                            isGatewayOnline = true
                            // 连上即视为活跃：否则刚开流就被「静默太久」判定为断流，立刻又重挂一次
                            lastSseActivityAt = System.currentTimeMillis()
                            if (event.isStreaming == true) {
                                markAgentRunActive(phase = "正在接收实时流...")
                            }
                            // isStreaming=false 时什么都不做（绝不能清 isAgentBusy）：
                            // pi 在工具执行/等 bash 时 isPromptRunning 仍为 true，只是没在产 token。
                            // 运行态的收尾统一由 /api/agent/{id}?systemPrompt=0 + agent_end 防抖判定。
                        }
                        "reconnected_sync" -> {
                            syncSessionSnapshot(sessionId, allowCompletionTransition = true)
                        }
                        "agent_start", "turn_start" -> {
                            isAutoRetrying = false
                            markAgentRunActive(phase = event.phaseLabel ?: "正在等待模型...")
                        }
                        "turn_end", "message_start", "message_end_other", "toolcall_delta" -> {
                            markAgentRunActive(phase = event.phaseLabel)
                        }
                        "auto_retry_start" -> {
                            isAutoRetrying = true
                            isToolExecuting = false
                            markAgentRunActive(phase = event.phaseLabel ?: "正在自动重试...")
                        }
                        "auto_retry_end" -> {
                            isAutoRetrying = false
                            if (event.done) {
                                // 重试多次后最终终止，代表整个会话结束，触发震动与提示音
                                isToolExecuting = false
                                if (!event.output.isNullOrBlank()) {
                                    val last = messages.lastOrNull()
                                    if (last != null && last.role == MessageRole.AGENT) {
                                        val errSuffix = "\n\n⚠️ ${event.output}"
                                        if (!last.content.contains(event.output)) {
                                            messages[messages.size - 1] = last.copy(
                                                content = (last.content + errSuffix).trim(),
                                                isStreaming = false
                                            )
                                        }
                                    } else {
                                        messages.add(
                                            ChatItem(
                                                role = MessageRole.AGENT,
                                                content = "⚠️ ${event.output}",
                                                modelName = selectedModel.displayName,
                                                isStreaming = false
                                            )
                                        )
                                    }
                                }
                                scheduleAgentCompletionSettle(sessionId, initialDelayMs = 300L)
                            } else {
                                markAgentRunActive(phase = event.phaseLabel ?: "重试成功，正在继续...")
                            }
                        }
                        // 压缩事件：按会话记录服务端事实，并按手动/自动分别收尾。
                        // 手动 compact 进来就是 `await abort()`，结束后不会继续跑到一半的回合，
                        // 所以 compaction_end 必须把运行态一起收掉；自动压缩在 turn 边界，只能清 phase。
                        "compaction_start", "auto_compaction_start" -> {
                            compactionState = compactionState.serverChanged(sessionId, true)
                            markAgentRunActive(
                                phase = event.phaseLabel ?: "正在压缩上下文..."
                            )
                        }
                        "compaction_end", "auto_compaction_end" -> {
                            // `*_end` 是压缩结束的权威信号（成功与失败都会发）：
                            // 连本机那次请求的转圈一起清，否则回执丢了的话它会一直转到 callTimeout。
                            compactionState = compactionState.serverFinished(sessionId)
                            agentPhaseLabel = null
                            if (event.type == "compaction_end") {
                                // 压缩本身不是任务回合：不能留下一堆 isAgentBusy，
                                // 否则最长要等 60s 启动宽限 + 2 次空闲巡检才会翻回空闲，
                                // 期间发送会被当成「任务执行中」拦住。
                                finishManualCompaction(sessionId)
                            }
                            syncSessionSnapshot(sessionId, allowCompletionTransition = false)
                        }
                        "delta", "message", "text_delta", "content_block_delta", "assistant_delta" -> {
                            val chunk = event.effectiveText
                            if (chunk.isNotEmpty() || event.mediaList.isNotEmpty()) {
                                val now = System.currentTimeMillis()
                                if (pendingTextDelta.isEmpty() && pendingDeltaMedia.isEmpty() && now - lastDeltaFlushAt >= 40L) {
                                    lastDeltaFlushAt = now
                                    applyBufferedDelta(chunk, event.mediaList)
                                } else {
                                    if (chunk.isNotEmpty()) pendingTextDelta.append(chunk)
                                    if (event.mediaList.isNotEmpty()) pendingDeltaMedia.addAll(event.mediaList)
                                    if (deltaFlushJob == null) {
                                        deltaFlushJob = launch {
                                            kotlinx.coroutines.delay(40L)
                                            flushPendingDelta()
                                        }
                                    }
                                }
                            }
                        }
                        "message_snapshot" -> {
                            // pi 的 message_start：当前在途 assistant message 的**整条快照**（重连时会补发）。
                            // 对齐 pi-web 的 `dispatch({type:"snapshot", message})`：只覆盖同一条消息，绝不追加。
                            lastSseActivityAt = System.currentTimeMillis()
                            isAutoRetrying = false
                            markAgentRunActive(phase = null, clearPhaseIfNull = true)
                            streamingMessageId = event.messageId
                            val fullText = event.effectiveText
                            if (fullText.isNotEmpty() || !event.thinking.isNullOrBlank() || event.mediaList.isNotEmpty()) {
                                applyAgentTextSnapshot(
                                    messageId = event.messageId,
                                    fullText = fullText,
                                    mediaList = event.mediaList,
                                    isStreaming = true,
                                    modelName = event.modelName,
                                    thinking = event.thinking
                                )
                            }
                        }
                        "text_replace" -> {
                            // text_end：单个正文块的权威内容。身份取在途消息（服务端该事件不带 message）。
                            val fullText = event.effectiveText
                            if (fullText.isNotEmpty() || event.mediaList.isNotEmpty()) {
                                lastSseActivityAt = System.currentTimeMillis()
                                applyAgentTextSnapshot(
                                    messageId = event.messageId ?: streamingMessageId,
                                    fullText = fullText,
                                    mediaList = event.mediaList,
                                    isStreaming = event.isStreaming ?: false,
                                    modelName = event.modelName
                                )
                            }
                        }
                        "thinking", "thinking_delta" -> {
                            val thinkChunk = event.thinking ?: event.effectiveText
                            if (thinkChunk.isNotEmpty()) {
                                isAutoRetrying = false
                                markAgentRunActive(phase = null, clearPhaseIfNull = true)
                                val target = StreamingMessageMerge.resolveDeltaIndex(messages, streamingMessageId)
                                val candidate = if (target >= 0) messages[target] else null
                                if (candidate != null && candidate.content.isEmpty()) {
                                    messages[target] = candidate.copy(
                                        thinking = (candidate.thinking ?: "") + thinkChunk,
                                        isStreaming = true,
                                        streamMessageId = candidate.streamMessageId ?: streamingMessageId
                                    )
                                } else if (candidate != null && candidate.thinking != null) {
                                    messages[target] = candidate.copy(
                                        thinking = candidate.thinking + thinkChunk,
                                        isStreaming = true,
                                        streamMessageId = candidate.streamMessageId ?: streamingMessageId
                                    )
                                } else {
                                    settleStaleStreamingAgents()
                                    messages.add(
                                        ChatItem(
                                            role = MessageRole.AGENT,
                                            content = "",
                                            thinking = thinkChunk,
                                            modelName = selectedModel.displayName,
                                            isStreaming = true,
                                            streamMessageId = streamingMessageId
                                        )
                                    )
                                }
                            }
                        }
                        "thinking_replace" -> {
                            val fullThink = event.thinking ?: ""
                            if (fullThink.isNotEmpty()) {
                                lastSseActivityAt = System.currentTimeMillis()
                                val lastIdx = StreamingMessageMerge.resolveThinkingIndex(messages, event.messageId ?: streamingMessageId)
                                if (lastIdx != null) {
                                    val existing = messages[lastIdx]
                                    messages[lastIdx] = existing.copy(thinking = fullThink)
                                }
                            }
                        }
                        "tool", "tool_call", "tool_use", "tool_start" -> {
                            isAutoRetrying = false
                            isToolExecuting = true
                            val toolName = event.effectiveToolName
                            markAgentRunActive(phase = event.phaseLabel ?: "正在准备工具 $toolName...")
                            // 工具开始执行 = 上一条正文已经讲完（pi-web 的 message_end 语义）
                            settleStaleStreamingAgents()
                            val existingIdx = if (!event.toolCallId.isNullOrBlank()) {
                                messages.indexOfLast { it.role == MessageRole.TOOL && it.toolCall?.toolCallId == event.toolCallId }
                            } else -1
                            if (existingIdx < 0) {
                                messages.add(
                                    ChatItem(
                                        role = MessageRole.TOOL,
                                        content = "",
                                        modelName = selectedModel.displayName,
                                        toolCall = ToolCallInfo(
                                            toolCallId = event.toolCallId,
                                            toolName = toolName,
                                            preview = event.preview,
                                            command = event.effectiveCommand,
                                            output = event.output,
                                            isRunning = true,
                                            durationMs = event.durationMs ?: 0L
                                        )
                                    )
                                )
                            }
                        }
                        "tool_call_ready" -> {
                            isAutoRetrying = false
                            isToolExecuting = true
                            markAgentRunActive(phase = event.phaseLabel)
                            val idx = if (!event.toolCallId.isNullOrBlank()) {
                                messages.indexOfLast { it.role == MessageRole.TOOL && it.toolCall?.toolCallId == event.toolCallId }
                            } else {
                                messages.indexOfLast { it.role == MessageRole.TOOL }
                            }
                            if (idx >= 0) {
                                val existing = messages[idx]
                                val existingTool = existing.toolCall ?: ToolCallInfo(toolName = event.effectiveToolName)
                                messages[idx] = existing.copy(
                                    toolCall = existingTool.copy(
                                        toolCallId = event.toolCallId?.takeIf { it.isNotBlank() } ?: existingTool.toolCallId,
                                        toolName = event.effectiveToolName,
                                        preview = event.preview?.takeIf { it.isNotBlank() } ?: existingTool.preview,
                                        command = event.effectiveCommand?.takeIf { it.isNotBlank() } ?: existingTool.command,
                                        isRunning = true
                                    )
                                )
                            } else {
                                messages.add(
                                    ChatItem(
                                        role = MessageRole.TOOL,
                                        content = "",
                                        modelName = selectedModel.displayName,
                                        toolCall = ToolCallInfo(
                                            toolCallId = event.toolCallId,
                                            toolName = event.effectiveToolName,
                                            preview = event.preview,
                                            command = event.effectiveCommand,
                                            isRunning = true
                                        )
                                    )
                                )
                            }
                        }
                        "tool_execution_start" -> {
                            isAutoRetrying = false
                            isToolExecuting = true
                            val toolName = event.effectiveToolName
                            markAgentRunActive(phase = event.phaseLabel ?: "正在执行 $toolName...")
                            val idx = if (!event.toolCallId.isNullOrBlank()) {
                                messages.indexOfLast { it.role == MessageRole.TOOL && it.toolCall?.toolCallId == event.toolCallId }
                            } else {
                                messages.indexOfLast { it.role == MessageRole.TOOL }
                            }
                            if (idx >= 0) {
                                val existing = messages[idx]
                                val existingTool = existing.toolCall
                                if (existingTool != null) {
                                    messages[idx] = existing.copy(
                                        toolCall = existingTool.copy(
                                            preview = event.preview?.takeIf { it.isNotBlank() } ?: existingTool.preview,
                                            command = event.effectiveCommand?.takeIf { it.isNotBlank() } ?: existingTool.command,
                                            isRunning = true
                                        )
                                    )
                                }
                            } else {
                                messages.add(
                                    ChatItem(
                                        role = MessageRole.TOOL,
                                        content = "",
                                        modelName = selectedModel.displayName,
                                        toolCall = ToolCallInfo(
                                            toolCallId = event.toolCallId,
                                            toolName = toolName,
                                            preview = event.preview,
                                            command = event.effectiveCommand,
                                            isRunning = true
                                        )
                                    )
                                )
                            }
                        }
                        "tool_result", "tool_output", "tool_end", "tool_execution_end" -> {
                            val isEndOfTool = event.type == "tool_execution_end" || event.type == "tool_end"
                            val idx = if (!event.toolCallId.isNullOrBlank()) {
                                messages.indexOfLast { it.role == MessageRole.TOOL && it.toolCall?.toolCallId == event.toolCallId }
                            } else {
                                messages.indexOfLast { it.role == MessageRole.TOOL }
                            }
                            if (idx >= 0) {
                                val existing = messages[idx]
                                val existingTool = existing.toolCall
                                if (existingTool != null) {
                                    val newOutput = event.output ?: event.effectiveText.ifBlank { existingTool.output }
                                    val mergedMedia = if (event.mediaList.isNotEmpty()) {
                                        (existingTool.mediaList + event.mediaList).distinctBy { "${it.kind}:${it.url ?: it.filePath ?: it.id}" }
                                    } else existingTool.mediaList
                                    messages[idx] = existing.copy(
                                        toolCall = existingTool.copy(
                                            output = newOutput,
                                            durationMs = event.durationMs ?: existingTool.durationMs,
                                            isError = event.isError || existingTool.isError,
                                            isRunning = if (isEndOfTool) false else (event.isStreaming ?: true),
                                            mediaList = mergedMedia
                                        )
                                    )
                                }
                            }
                            // 单个命令执行完仅更新卡片状态并继续等待模型下一轮推理，绝不触发任务完成震动或提示音
                            val anyOtherToolRunning = messages.any { it.role == MessageRole.TOOL && it.toolCall?.isRunning == true }
                            isToolExecuting = !isEndOfTool || anyOtherToolRunning
                            markAgentRunActive(
                                phase = if (isEndOfTool) (event.phaseLabel ?: "正在等待模型...") else event.phaseLabel
                            )
                        }
                        "message_end_sync" -> {
                            lastSseActivityAt = System.currentTimeMillis()
                            // 对标 pi-web (useAgentSession.ts case "message_end")：
                            // message_end 携带着当前助手消息的权威定稿全文。
                            // 即使流式期间由于网络抖动/背压丢弃了部分 delta，此处也能瞬间置入完整正文。
                            val fullText = event.effectiveText
                            if (fullText.isNotEmpty() || !event.thinking.isNullOrBlank()) {
                                applyAgentTextSnapshot(
                                    messageId = event.messageId ?: streamingMessageId,
                                    fullText = fullText,
                                    mediaList = event.mediaList,
                                    isStreaming = event.isStreaming == true,
                                    modelName = event.modelName,
                                    thinking = event.thinking
                                )
                            }
                            if (event.isStreaming == true) {
                                isToolExecuting = true
                                markAgentRunActive(phase = event.phaseLabel)
                            }
                            // 对齐 pi-web：message_end 之后这条消息不再是在途消息（streamingMessage = undefined）。
                            if (event.messageId == null || event.messageId == streamingMessageId) {
                                streamingMessageId = null
                            }
                            // 把属于这条消息的正文气泡收尾（它们可能已经不在列表尾部了）
                            if (event.messageId != null) {
                                for (i in messages.indices) {
                                    val m = messages[i]
                                    if (m.role == MessageRole.AGENT && m.streamMessageId == event.messageId && m.isStreaming) {
                                        messages[i] = m.copy(isStreaming = false)
                                    }
                                }
                            }
                            val last = messages.lastOrNull()
                            if (last != null && last.role == MessageRole.AGENT) {
                                messages[messages.size - 1] = last.copy(
                                    isStreaming = false,
                                    modelName = event.modelName ?: last.modelName,
                                    usageSummary = event.usageSummary ?: last.usageSummary
                                )
                            }
                            lifecycleScope.launch {
                                syncSessionSnapshot(sessionId, allowCompletionTransition = false)
                            }
                        }
                        // pi 每 30s 一条心跳：它证明流是活的，必须刷新活跃时间，
                        // 否则「静默 45s 就重挂」会把心跳误判为断流，反复重挂 → 反复补发快照。
                        "heartbeat" -> {
                            lastSseActivityAt = System.currentTimeMillis()
                        }
                        "message_stop" -> {
                            lastSseActivityAt = System.currentTimeMillis()
                            val last = messages.lastOrNull()
                            if (last != null && last.isStreaming) {
                                messages[messages.size - 1] = last.copy(isStreaming = false)
                            }
                        }
                        // 注：以前这里有一个 "approval_required" 分支（待审批卡片 + 高优先级通知 + 批准/拒绝），
                        // 但 pi-web（0.12.2 / 0.13.0）与 pi SDK 都没有这条事件，也没有
                        // POST /api/agent/{id}/approval —— 这条链路从来没有对端，点「批准」是静默 404。
                        // 工具权限完全由会话的 toolNames 预设决定，所以整个分支已删除。
                        "prompt_error" -> {
                            // 投递已受理、异步失败（如压缩结束后的重申被拒）：必须让用户看见错误。
                            // 收尾交给紧随其后的 prompt_done / agent_end，不在这里强行判完成。
                            lastSseActivityAt = System.currentTimeMillis()
                            val reason = event.error ?: event.output ?: "消息发送失败"
                            Toast.makeText(
                                this@MainActivity,
                                "发送失败：$reason",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        "queue_update" -> {
                            // 服务端当前真实的排队消息（含压缩期间被 park 的）。
                            // 以前只能等 3s 一轮的状态轮询，撤回/停止后本地队列会先残留一拍。
                            lastSseActivityAt = System.currentTimeMillis()
                            val next = event.steering.map { QueuedMessage("steer", it) } +
                                event.followUp.map { QueuedMessage("followUp", it) }
                            if (next.map { it.kind to it.text } != queuedMessages.map { it.kind to it.text }) {
                                queuedMessages.clear()
                                queuedMessages.addAll(next)
                                lastQueueMutationAt = System.currentTimeMillis()
                            }
                        }
                        "agent_end" -> {
                            // 仅当整个 Agent 会话执行链结束（且未处于自动重试等待期）时，经防抖确认后触发震动与提示音
                            isToolExecuting = false
                            // pi-web 0.25.0：本轮是否以错误结束（wrapper 的 `failed`），供完成通知文案使用
                            currentRunFailed = event.failed
                            // pi-web 0.27.0：成功结束时附带回复开头（`reply`），供完成通知摘要使用
                            currentRunReply = event.reply
                            // 1:1 对标 pi-web useAgentSession.ts 的 setAgentPhase(null)：
                            // 收到 agent_end 立即抹掉等待阶段，绝不留到 settle 期间甚至永久残留
                            agentPhaseLabel = null
                            // 本轮彻底结束：在途消息身份作废（对齐 pi-web 的 finishRun 清 streamingMessage）
                            streamingMessageId = null
                            settleStaleStreamingAgents()
                            if (event.subagentsActive) {
                                // 主代理本轮结束了，但子代理还在跑（pi-web 的 subagentsActive，#1437）：
                                // 正文可以收尾，“整组代理干完”的震动/推送/未读要等最后一个子代理。
                                // 它结束后会开新回合，那时再来一条不带该标记的 agent_end。
                                markAgentRunActive(phase = "子代理执行中...")
                                return@collect
                            }
                            if (event.aborted) {
                                // 任务被中断（如 PC 端或用户 Stop），严格对齐 pi-web：抑制完成提示音与震动
                                hasNotifiedCompletionForCurrentRun = true
                                completionSettleJob?.cancel()
                                completionSettleJob = null
                                completeAgentSessionRun(sessionId, syncSnapshot = true)
                            } else if (!isAutoRetrying) {
                                scheduleAgentCompletionSettle(sessionId)
                            }
                        }
                        "session_replaced" -> {
                            // pi-web 0.25.0：扩展命令的 `ctx.newSession()` 给本会话开了新 id
                            // （`session_replaced`）。桌面端带着草稿跳到新会话（useAgentSession 的
                            // `rekeyDraft`），手机端也跳过去；旧会话随后由服务端关闭。
                            val replacedSid = event.newSessionId
                            if (!replacedSid.isNullOrBlank() && replacedSid != sessionId) {
                                val draft = prefs.getSessionDraft(sessionId)
                                if (draft.isNotBlank()) {
                                    prefs.saveSessionDraft(replacedSid, draft)
                                    prefs.saveSessionDraft(sessionId, "")
                                }
                                // 新会话可能还不在本地列表里：刷新后由
                                // LaunchedEffect(pendingTargetSessionId, sessions) 切入它。
                                pendingTargetSessionId = replacedSid
                                loadSessions(silent = true)
                            }
                        }
                        "session_ended" -> {
                            // pi-web 0.16.0：会话结束时服务端推这条后主动关流（之后不会再有心跳）。
                            // 它和断线在 OkHttp 那一侧形状一样，但语义相反：不是网断了，是会话没了。
                            // 这里清理执行态和待答请求，PiSseClient 随后转为 DISCONNECTED。
                            extensionUiRequests = emptyList()
                            completionSettleJob?.cancel()
                            completionSettleJob = null
                            isAgentBusy = false
                            isAutoRetrying = false
                            isToolExecuting = false
                            agentPhaseLabel = null
                            streamingMessageId = null
                            keepAliveManager.releaseWakeLock()
                            markSessionNotRunning(sessionId)
                            syncPersistentForegroundService(isBusy = false, project = currentProject)
                            for (i in messages.indices) {
                                val item = messages[i]
                                if (item.isStreaming || item.toolCall?.isRunning == true) {
                                    messages[i] = item.copy(
                                        isStreaming = false,
                                        toolCall = item.toolCall?.copy(isRunning = false)
                                    )
                                }
                            }
                        }
                        "extension_ui_request" -> {
                            val dialog = event.extensionUi
                            if (dialog != null) {
                                when {
                                    // 通知式：不阻塞会话，只需要让用户看见一条提示。
                                    dialog.method == ExtensionUiDialog.METHOD_NOTIFY -> {
                                        val text = dialog.message
                                        if (text.isNotBlank()) {
                                            val duration = if (dialog.notifyType == "error" || dialog.notifyType == "warning") {
                                                Toast.LENGTH_LONG
                                            } else {
                                                Toast.LENGTH_SHORT
                                            }
                                            Toast.makeText(this@MainActivity, text, duration).show()
                                        }
                                    }
                                    // custom 关闭时，上游重发同一个 id 并加 closed。桌面侧边栏也不阻塞。
                                    dialog.method == ExtensionUiDialog.METHOD_CUSTOM && !dialog.isBlocking -> {
                                        extensionUiRequests = extensionUiRequests.filterNot { it.id == dialog.id }
                                    }
                                    dialog.isBlocking -> {
                                        // 重连会重放请求，自绘面板重绘时也会复用 id，就地更新队列。
                                        extensionUiRequests = if (extensionUiRequests.any { it.id == dialog.id }) {
                                            extensionUiRequests.map { if (it.id == dialog.id) dialog else it }
                                        } else {
                                            extensionUiRequests + dialog
                                        }
                                    }
                                }
                            }
                        }
                        "extension_ui_closed" -> {
                            val closedId = event.extensionUiId
                            if (closedId != null) {
                                extensionUiRequests = extensionUiRequests.filterNot { it.id == closedId }
                            }
                        }
                        "editor_paste" -> {
                            // pi-web 0.16.0：扩展往页面输入框塞文本（hooks/useAgentSession.ts 里
                            // `pasteText(stripAnsi(event.text))`）。App 没有这条「扩展→输入框」通道，
                            // 但必须显式拦住：PiSseClient 的 fallback 会把任何不带已知类型的载荷里的
                            // `text` 当成 delta，万一将来某个分支统一消费 delta，这段文本就会被
                            // 当成模型正文写进气泡。
                        }
                    }
                }
                } finally {
                    flushPendingDelta()
                }
            }
        }

        reattachSseCallback = { sid, busy ->
            startListeningEvents(sid, initialBusy = busy)
        }

        /**
         * 用**运行时状态**对账（`GET /api/agent/{id}?systemPrompt=0`，实测 **1.2 KB**）：
         * PC 端切的模型不会推 SSE 事件，只能主动拉，而全量快照 267 KB / `/state` 21 KB 都不适合进 3s 循环。
         *
         * **不能用 `context.model`（分支记录）充当真相**：实测有会话 `/context` 返回 deepseek-flash、
         * 而运行时是 gemini-3.8-flash-high（分支上的 model_change 不在当前 leaf 上），而且 `context`
         * 的回包体积随内容膨胀（实测 2.7 KB → 122 KB）。用它会让界面在两个供应商之间反复横跳。
         *
         * 运行时未存活时直接放弃：此时不存在“权威模型”，交给全量快照（`fromSnapshot`）处理。
         */
        suspend fun refreshSessionModelFromRuntime(sessionId: String) {
            if (pendingModelMetaChanges > 0) return
            val revision = modelMetaRevision
            val state = apiClient.getAgentState(sessionId).getOrNull() ?: return
            if (currentSession?.id != sessionId) return
            if (pendingModelMetaChanges > 0 || modelMetaRevision != revision) return
            if (!state.runtimeAlive) return
            val provider = state.provider?.takeIf { it.isNotBlank() }
            val modelId = state.modelId?.takeIf { it.isNotBlank() }
            if (provider != null && modelId != null && !SessionModelSelection.matches(selectedModel, provider, modelId)) {
                SessionModelSelection.resolve(dynamicCatalog.models, provider, modelId)?.let { resolved ->
                    selectedModel = resolved
                    prefs.saveSessionModelIdentity(sessionId, resolved.provider, resolved.id)
                }
            }
            state.thinkingLevel?.takeIf { it.isNotBlank() }?.let { level ->
                val parsed = ThinkingLevel.fromValue(level)
                if (parsed != currentThinkingLevel) currentThinkingLevel = parsed
            }
        }

        /**
         * 把快照里的统计 / 翻页游标落到 UI 状态（内存缓存、磁盘缓存、网络快照共用）。
         *
         * **只不写模型身份**：缓存快照（内存/磁盘）里的 `provider/modelId` 是**切换之前**的旧元数据，
         * 拿它刷新界面就会把供应商显示回上一家 —— 用户看到的就是「回到会话又从 deepseek
         * 变回 codywon」。模型身份只认两条来源：本机刚切的选择（[prefs] 里按会话记的那份）
         * 与服务端网络快照（`/api/sessions/{id}`、`/api/agent/{id}?systemPrompt=0`）。
         * 思考档位只有单值、不存在「选错供应商」，仍按快照回放。
         */
        fun applyHistoryMeta(hist: SessionHistoryData) {
            currentThinkingLevel = hist.thinkingLevel
            tokenStats = hist.stats
            hasEarlierOnServer = hist.hasMoreOnServer
            earlierTurnCount = hist.turnsBefore
            olderCursor = hist.oldestEntryId
            olderLeafId = hist.leafId
            // 权限模式必须来自会话自己钉住的工具清单（pi-web useAgentSession 每次读会话都重算），
            // 不能沿用本机上次选的那个——否则打开一个“跟随 settings.json”的会话时，
            // 界面会显示上一场的 full，让用户误以为权限已经被钉死。
            if (pendingToolPresetChanges == 0) {
                currentToolPreset = ToolPreset.fromToolNames(hist.toolNames)
            }
        }

        /**
         * 工作区选区的**唯一落盘入口**（对齐 1.8.79 引入的“单一真相”原则）。
         *
         * 之前 worktree 切换/新建/删除回落各写一遍三个字段（`lastOpenedWorkspacePath` +
         * `prefs.lastSelectedWorkspacePath` + `prefs.lastSelectedCwd`），只要新增一个入口就会漏掉
         * 其中某个——典型后果是冷启动后工作区对了、`cwd` 还是上一场的。
         */
        fun applyWorkspaceSelection(path: String, cwd: String? = null) {
            if (path.isBlank()) return
            lastOpenedWorkspacePath = path
            prefs.lastSelectedWorkspacePath = path
            // cwd 缺失时回落到工作区根：`lastSelectedCwd` 要的是「下次新会话在哪儿开」，
            // 留空会让新会话建到一个与当前工作区无关的旧目录里。
            prefs.lastSelectedCwd = cwd?.takeIf { it.isNotBlank() } ?: path
        }

        /**
         * 会话级状态一次性清空：三个入口（打开会话 / 返回列表 / 新建会话）共用。
         *
         * 一类 bug 不宣而至：只要新增一个入口忘了清其中某项，就会跨会话泄漏
         * （历史上就补过两次：压缩状态跨会话、分支树/压缩历史跨会话）。
         * 这里只把已有散装赋值搬进来，**不新增语义**；各站点专属的清理保留在调用处。
         */
        fun resetSessionScopedState() {
            historyWriteEpoch++
            recallRequest = null
            // 分页游标（更早历史）
            olderMessages = emptyList()
            olderCursor = null
            olderLeafId = null
            hasEarlierOnServer = false
            earlierTurnCount = 0
            isLoadingOlder = false
            autoFillUserTurnTriedFor = null
            // 分支树 / 压缩历史
            currentCompactionRecords = emptyList()
            currentBranchTreeNodes = emptyList()
            currentActiveLeafId = null
            // 在途身份与阶段文案（对齐 pi-web 的 finishRun：新会话不得带着上一场的流式身份）
            streamingMessageId = null
            agentPhaseLabel = null
            extensionUiRequests = emptyList()
        }

        // 打开任务会话：先建立 SSE 实时监听防止丢包，同时并发拉取完整历史快照
        fun openSessionWithHistory(session: Session) {
            completionSettleJob?.cancel()
            completionSettleJob = null
            // 打开即已读（与 pi-web 侧栏一致：本地已读集合，不跨端）
            if (unreadSessionIds.contains(session.id)) {
                prefs.markSessionRead(session.id)
                unreadSessionIds = prefs.getUnreadSessionIds()
            }
            modelMetaRevision++
            // 命令清单属于具体会话：换会话必须作废上一场的（否则斜杠菜单会给出别人的命令）
            commandsRevision++
            currentSession = session
            // 「回到会话」先按这条会话上次确认的身份还原模型：
            // 否则在服务端快照回来之前，界面只能用全局默认 / 上一条会话的模型顶着，
            // 同名模型下就表现为「供应商又变回去了」。
            prefs.getSessionModelIdentity(session.id)?.let { (p, m) ->
                SessionModelSelection.resolve(dynamicCatalog.models, p, m)?.let { selectedModel = it }
            }
            currentProject = session.workspaceName
            applyWorkspaceSelection(
                path = session.workspacePath,
                cwd = session.cwd
            )
            queuedMessages.clear()
            // 乐观气泡的发送时刻是按气泡 id 记的，换会话时旧列表会被整体丢弃，
            // 对应的记录一并清掉（否则 map 会跟着会话数量一直长）。
            pendingPromptSentAt.clear()
            pendingPromptSends.clear()
            // 切换会话：先把上一场的分页游标 / 分支树 / 压缩历史 / 在途身份一次清完，
            // **必须在下面根据 session.isRunning 重算运行态之前**——否则会把它刚算好的
            // agentPhaseLabel 又抹成 null（运行中的会话再也看不到「正在等待模型…」）。
            resetSessionScopedState()
            isAutoRetrying = false
            isToolExecuting = false
            consecutiveIdlePolls = 0
            hasNotifiedCompletionForCurrentRun = !session.isRunning
            currentRunFailed = false
            currentRunReply = null
            isAgentBusy = session.isRunning
            // 工具在跑时不要盖成「正在等待模型」（pi-web #1348，runStatePhase 规则）：
            // 否则工具明明在执行，顶部却先闪一下等待模型。
            agentPhaseLabel = if (session.isRunning && !isToolExecuting) "正在等待模型..." else null
            if (session.isRunning) {
                syncPersistentForegroundService(
                    isBusy = true,
                    project = currentProject,
                    phase = agentPhaseLabel,
                    sessionTitle = prefs.getSessionCustomTitle(session.id) ?: session.name?.ifBlank { null },
                    sessionId = session.id
                )
            }

            // 优先秒开展示内存缓存中的会话历史与配置，彻底杜绝切入会话时的白屏
            val cached = apiClient.getCachedSessionDetail(session.id)
            messages.clear()
            if (cached != null && cached.messages.isNotEmpty()) {
                messages.addAll(cached.messages)
                applyHistoryMeta(cached)
                isLoadingSessionHistory = false
            } else {
                // 没有内存缓存：先试着回放上次落盘的快照（进程被回收后也能秒出正文），
                // 同时由 syncSessionSnapshot 拉网络最新内容覆盖。
                isLoadingSessionHistory = true
                val cachedMetaRevision = modelMetaRevision
                lifecycleScope.launch {
                    val disk = apiClient.getDiskCachedSessionDetail(session.id) ?: return@launch
                    if (disk.messages.isEmpty()) return@launch
                    if (currentSession?.id != session.id || messages.isNotEmpty()) return@launch
                    messages.addAll(disk.messages)
                    if (pendingModelMetaChanges == 0 && modelMetaRevision == cachedMetaRevision) {
                        applyHistoryMeta(disk)
                    }
                    isLoadingSessionHistory = false
                }
            }

            startListeningEvents(session.id, session.isRunning)

            lifecycleScope.launch {
                // pi-web 挂载会话时带 force=1：让服务端从磁盘重读，躲开滞后的运行时 wrapper
                syncSessionSnapshot(session.id, allowCompletionTransition = false, force = true)
            }
        }

        // 点击常驻通知栏带 target_session_id 唤醒时自动响应切入目标会话
        LaunchedEffect(pendingTargetSessionId, sessions) {
            val pendingId = pendingTargetSessionId ?: return@LaunchedEffect
            val target = sessions.firstOrNull { it.id == pendingId }
            if (target != null) {
                pendingTargetSessionId = null
                // 从「完成 / 待审批」通知点进来：直接看最新运行结果，不要停在历史阅读位置
                hapticsAndNotify.clearNotification()
                openSessionWithHistory(target)
            }
        }

        // 「密钥已失效」只提示一次：轮询停手后不会反复刷屏，重新扫码成功后自动复位。
        // 判定来自 AuthRejection（网关 401 的 WWW-Authenticate 标记），
        // pi-web 自己的「模型 API Key 填错」401 不会落到这里。
        LaunchedEffect(authRejected) {
            if (authRejected) {
                authRejectedBefore = true
                if (!authRejectedNoticeShown) {
                    authRejectedNoticeShown = true
                    Toast.makeText(this@MainActivity, "密钥已失效，请重新扫码配对", Toast.LENGTH_LONG).show()
                }
                return@LaunchedEffect
            }
            authRejectedNoticeShown = false
            // 重扫成功后把因为 401 而停掉的实时流重新挂上：
            // 否则要退出会话再进来才恢复，用户看到的是「配对成功了但正文不动」。
            if (authRejectedBefore) {
                authRejectedBefore = false
                val open = currentSession ?: return@LaunchedEffect
                reattachSseCallback?.invoke(open.id, isAgentBusy)
            }
        }

        // 全场景实时同步循环（与 pi-web 同一套机制：轻量 running 快照 + SSE 实时流）：
        // 1) 首页：每 2.5s 只拉 /api/agent/running（约 230 字节）对账 runningSessionIds，
        //    只有 sessionListVersion 变化时才重拉完整会话列表（240KB），不再每 4s 全量。
        // 2) 会话页：运行中 1.5s 一轮快照；空闲时也只先拉轻量快照，只有「本会话在跑」
        //    或列表版本变化时才拉完整历史，避免对着一个静止的会话每 2.5s 下载 200KB。
        LaunchedEffect(prefs.isConfigured, currentSession?.id, authRejected) {
            if (!prefs.isConfigured) return@LaunchedEffect
            // 密钥失效时不再轮询：每 2.5s 一次「必然 401」只会把网关日志打满，界面也永远等不到数据。
            // 重新配对写进新 Token 后，第一条成功请求会把 authRejected 清零，这个 effect 自动重启。
            if (authRejected) return@LaunchedEffect
            val activeSession = currentSession
            if (activeSession == null) {
                loadSessions(silent = true)
                loadCapabilitiesAndModels()
                // 全量列表自动重拉的最小间隔。实测 /api/sessions = 303KB（gzip 81KB），
                // 经 Cloudflare 隧道中位 1.5s / p90 2.6s；agent 跑动时 sessionListVersion
                // 每个回合就 bump 一次，逐次重拉等于持续占着链路，弱网下就变成“获取会话超时”。
                // 手动刷新（onRefresh）不走这个限制。
                var lastListRefreshAt = System.currentTimeMillis()
                var pendingListRefresh = false
                while (true) {
                    kotlinx.coroutines.delay(2_500L)
                    val runningRes = apiClient.getRunningSessions()
                    val snap = runningRes.getOrNull()
                    if (snap == null) {
                        // 仅当旧版网关返回 404（无 /api/agent/running 接口）时才回退全量列表，避免断网/502 时高频拉取 303KB 全量会话
                        if ((runningRes.exceptionOrNull() as? GatewayHttpException)?.code == 404) {
                            loadSessions(silent = true)
                        }
                        continue
                    }
                    applyRunningSnapshot(snap)
                    if (lastSessionListVersion == 0L) {
                        // 首轮只记基准版本，不额外重拉一次完整列表
                        lastSessionListVersion = snap.sessionListVersion
                    } else if (snap.sessionListVersion != 0L && snap.sessionListVersion != lastSessionListVersion) {
                        lastSessionListVersion = snap.sessionListVersion
                        pendingListRefresh = true
                    }
                    val nowMs = System.currentTimeMillis()
                    if (pendingListRefresh && nowMs - lastListRefreshAt >= LIST_AUTO_REFRESH_MIN_INTERVAL_MS) {
                        pendingListRefresh = false
                        lastListRefreshAt = nowMs
                        loadSessions(silent = true)
                    }
                }
            } else {
                var lastIdleReconcileAt = 0L
                while (true) {
                    // 整轮包一层 try：单次解析/网络异常绝不能把这个 while 弄死，
                    // 否则「同步」会永久停掉（界面只能靠 SSE 正文动，模型/运行态全部冻结）。
                    try {
                        val delayMs = if (isAgentBusy || sseConnectionState == SseConnectionState.RECONNECTING) 1_500L else 3_000L
                        kotlinx.coroutines.delay(delayMs)
                        val snap = apiClient.getRunningSessions().getOrNull()
                        if (snap != null) applyRunningSnapshot(snap)
                        val versionChanged = snap != null && snap.sessionListVersion != 0L &&
                            lastSessionListVersion != 0L && snap.sessionListVersion != lastSessionListVersion
                        if (snap != null && lastSessionListVersion == 0L) {
                            lastSessionListVersion = snap.sessionListVersion
                        } else if (versionChanged && snap != null) {
                            lastSessionListVersion = snap.sessionListVersion
                        }
                        val serverSaysRunning = snap?.runningIds?.contains(activeSession.id) == true
                        // 与 pi-web `AgentEventConnection` 一致：流"就绪但长时间无任何数据
                        // （心跳也算）"超过 2.5 个心跳就判定已死并重挂。阈值写成心跳的倍数，
                        // 而不是一个孤立秒数 —— 心跳周期由 pi-web 的 events 路由决定。
                        val nowMs = System.currentTimeMillis()
                        if (serverSaysRunning) {
                            // 仅在彻底断开 (DISCONNECTED) 或流静默超时时触发重挂；
                            // 正在 RECONNECTING 时保留 PiSseClient 自身的指数退避节奏，避免每 15s 被重置回第 0 步。
                            val streamDown = sseConnectionState == SseConnectionState.DISCONNECTED
                            val streamSilent = sseConnectionState == SseConnectionState.CONNECTED &&
                                lastSseActivityAt > 0L &&
                                nowMs - lastSseActivityAt > (PiSseClient.EVENT_HEARTBEAT_MS * 2.5).toLong()
                            val stuckReconnecting = sseConnectionState == SseConnectionState.RECONNECTING &&
                                nowMs - lastSseReattachAt > 60_000L
                            if ((streamDown || streamSilent || stuckReconnecting) && nowMs - lastSseReattachAt > 15_000L) {
                                lastSseReattachAt = nowMs
                                lastSseActivityAt = nowMs
                                reattachSseCallback?.invoke(activeSession.id, true)
                            }
                        }
                        if (((isAgentBusy && !serverSaysRunning) || pendingPromptSentAt.isNotEmpty()) &&
                            nowMs - lastIdleReconcileAt >= 3_000L
                        ) {
                            lastIdleReconcileAt = nowMs
                            syncSessionSnapshot(activeSession.id, allowCompletionTransition = true)
                        }
                        // 正文**不在轮询里读**（pi-web 的 useAgentSession 同样只轮询运行态/用量）：
                        // 正文只在边界点重读 —— 挂载、agent_end、message_end、compaction_end、
                        // 工具结束、历史翻页。这里每轮只跟一下「PC 端切的模型/思考档」：
                        // pi-web 的 set_model 不发 SSE 事件，不跟就得等下一个边界才更新。
                        refreshSessionModelFromRuntime(activeSession.id)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // 单轮失败不能停掉同步循环，下一轮接着来。
                    }
                }
            }
        }

        /**
         * 会话保活：每 30s 续租当前选中的会话（pi-web `SESSION_LEASE_RENEW_INTERVAL_MS`）。
         *
         * 0.13 把「持着 SSE 流就保活」改成了「页面的续租保活」：只开流不续租，
         * 选中的空闲会话会在 10 分钟空闲超时后被回收，下次发消息得重新起 wrapper、
         * 扩展状态也跟着丢。绑定会话 id 的 LaunchedEffect 保证切会话时旧会话不再被续租。
         * 旧网关没有这个路由（supported=false）：直接结束循环，不刷屏。
         */
        LaunchedEffect(prefs.isConfigured, currentSession?.id, authRejected) {
            if (!prefs.isConfigured || authRejected) return@LaunchedEffect
            val sid = currentSession?.id ?: return@LaunchedEffect
            while (true) {
                val reply = apiClient.renewSessionLease(sid).getOrNull()
                if (reply != null && !reply.supported) return@LaunchedEffect
                if (reply != null && currentSession?.id == sid) {
                    // 页面不在前台时让掉流是为了省连接；这里只补一个“在干活就要有流”。
                    if (reply.showsActivity && sseConnectionState != SseConnectionState.CONNECTED) {
                        reattachSseCallback?.invoke(sid, true)
                    }
                }
                kotlinx.coroutines.delay(30_000L)
            }
        }

        fun clearConnectionSessionState() {
            completionSettleJob?.cancel()
            completionSettleJob = null
            sseJob?.cancel()
            sseJob = null
            currentSession = null
            isAgentBusy = false
            isAutoRetrying = false
            isToolExecuting = false
            isLoadingSessionHistory = false
            resetSessionScopedState()
            messages.clear()
            queuedMessages.clear()
            pendingPromptSentAt.clear()
            pendingPromptSends.clear()
            sessions = emptyList()
            cachedSessions = emptyList()
            sessionsSnapshotLoaded = false
            lastSessionListVersion = 0L
            previousRunningSessionIds = emptySet()
            apiClient.clearSessionCache()
            keepAliveManager.releaseWakeLock()
            tokenStats = TokenStats()
        }

        fun connectToServer(url: String, token: String, name: String) {
            val previousUrl = prefs.serverUrl
            lifecycleScope.launch {
                apiClient.ping(url, token).onSuccess {
                    val isNewServer = previousUrl.isNotBlank() &&
                        !previousUrl.trimEnd('/').equals(url.trim().trimEnd('/'), ignoreCase = true)
                    prefs.saveConnection(url, token, name)
                    if (isNewServer) {
                        clearConnectionSessionState()
                    }
                    syncPersistentForegroundService(isBusy = false, project = currentProject)
                    Toast.makeText(this@MainActivity, "已连接：$name", Toast.LENGTH_SHORT).show()
                    loadSessions()
                    loadCapabilitiesAndModels()
                }.onFailure {
                    Toast.makeText(this@MainActivity, connectErrorMessage(it), Toast.LENGTH_LONG).show()
                }
            }
        }

        if (showManualConfigDialog) {
            com.pi.app.ui.settings.ServerConfigDialog(
                initialUrl = prefs.serverUrl.ifBlank { ServerDefaults.gatewayUrlHint },
                initialToken = prefs.authToken,
                initialName = prefs.deviceName.ifBlank { "My PC" },
                onConfirm = { url, token, name ->
                    showManualConfigDialog = false
                    connectToServer(url, token, name)
                },
                onDismiss = { showManualConfigDialog = false }
            )
        }

        // 外部 `pidroid://connect` 链接的落地确认。与扫码/手动配置共用 connectToServer
        // （ping 通才落盘），区别只多这一道确认：扫码是用户自己扫的，链接是别人递过来的。
        pendingConnectLink?.let { link ->
            com.pi.app.ui.settings.ConnectLinkConfirmDialog(
                targetName = link.name,
                targetUrl = link.url,
                onConfirm = {
                    pendingConnectLink = null
                    connectToServer(link.url, link.token, link.name)
                },
                onDismiss = { pendingConnectLink = null }
            )
        }

        when {
            isScanning -> {
                QrScannerScreen(
                    onScanSuccess = { url, token, name ->
                        isScanning = false
                        connectToServer(url, token, name)
                    },
                    onManualInputClick = {
                        isScanning = false
                        showManualConfigDialog = true
                    },
                    onClose = { isScanning = false }
                )
            }
            showGlobalSettings -> {
                GlobalSettingsScreen(
                    apiClient = apiClient,
                    models = dynamicCatalog.models,
                    skillsLoadError = skillsLoadError,
                    pluginsLoadError = pluginsLoadError,
                    currentDefaultThinkingLevel = ThinkingLevel.fromValue(prefs.defaultThinkingLevel),
                    onSetDefaultThinkingLevel = { level ->
                        prefs.defaultThinkingLevel = level.value
                        if (currentSession == null) currentThinkingLevel = level
                        Toast.makeText(this@MainActivity, "已设为全局默认思考档位：${level.value}", Toast.LENGTH_SHORT).show()
                    },
                    onRefreshModels = {
                        lifecycleScope.launch {
                            Toast.makeText(this@MainActivity, "正在刷新模型目录…", Toast.LENGTH_SHORT).show()
                            apiClient.refreshModelsCatalog().onSuccess { catalog ->
                                dynamicCatalog = catalog
                                Toast.makeText(this@MainActivity, "已同步 ${catalog.models.size} 个模型", Toast.LENGTH_SHORT).show()
                            }.onFailure {
                                loadCapabilitiesAndModels()
                            }
                        }
                    },
                    skills = skills,
                    currentProject = currentProject,
                    onToggleSkill = { skill, enabled ->
                        val previous = skills
                        skills = skills.map { if (it.name == skill.name) it.copy(enabled = enabled, disableModelInvocation = !enabled) else it }
                        lifecycleScope.launch {
                            apiClient.toggleSkillOnServer(skill.filePath, disableModelInvocation = !enabled, cwd = currentProject)
                                .onSuccess {
                                    Toast.makeText(
                                        this@MainActivity,
                                        if (enabled) "已开启模型调用：${skill.name}" else "已对模型隐藏（仍可手动调用）：${skill.name}",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                                .onFailure { err ->
                                    // 服务端拒绝（旧网关 404 / 文件不可写 / cwd 不在允许范围）就别留在假状态上
                                    skills = previous
                                    Toast.makeText(this@MainActivity, "切换失败：${err.message}", Toast.LENGTH_LONG).show()
                                }
                        }
                    },
                    onToggleSkillsBatch = { skillList, enabled ->
                        val filePaths = skillList.mapNotNull { it.filePath }
                        val names = skillList.map { it.name }.toSet()
                        val previous = skills
                        skills = skills.map { if (names.contains(it.name)) it.copy(enabled = enabled, disableModelInvocation = !enabled) else it }
                        lifecycleScope.launch {
                            apiClient.toggleSkillsBatchOnServer(filePaths, disableModelInvocation = !enabled, cwd = currentProject)
                                .onSuccess { readOnlyPaths ->
                                    Toast.makeText(
                                        this@MainActivity,
                                        if (enabled) "已开启 ${skillList.size} 项技能" else "已对模型隐藏 ${skillList.size} 项技能",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    // pi-web 0.22.0：逐条报错，不可写的文件只提示，其余已生效
                                    if (readOnlyPaths.isNotEmpty()) {
                                        val names = readOnlyPaths.map { it.substringAfterLast('/').substringAfterLast('\\') }
                                        Toast.makeText(
                                            this@MainActivity,
                                            "${names.joinToString("、")} 所在位置不可写，跳过",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                    loadCapabilitiesAndModels()
                                }
                                .onFailure { err ->
                                    skills = previous
                                    Toast.makeText(this@MainActivity, "批量切换失败：${err.message}", Toast.LENGTH_LONG).show()
                                }
                        }
                    },
                    onRefreshSkills = {
                        loadCapabilitiesAndModels()
                    },
                    // MCP 测试连通后服务端会重连失败的那条（pi-web #1684），重拉能力列表跟上运行态
                    onRefreshMcp = {
                        loadCapabilitiesAndModels()
                    },
                    queueModes = queueModes,
                    onSetQueueModes = { steering, followUp ->
                        lifecycleScope.launch {
                            apiClient.setQueueModes(steeringMode = steering, followUpMode = followUp)
                                .onSuccess {
                                    // 以服务端回包为准：它会把 pi 的默认值也回填成具体字符串
                                    queueModes = it
                                }
                                .onFailure { err ->
                                    Toast.makeText(
                                        this@MainActivity,
                                        "修改排队模式失败：${err.message ?: "未知错误"}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                        }
                    },
                    onUpdateSkillAlias = { name, alias ->
                        prefs.saveSkillAlias(name, alias)
                        skills = skills.map { if (it.name == name) it.copy(alias = alias) else it }
                        Toast.makeText(this@MainActivity, "已保存别名：$alias", Toast.LENGTH_SHORT).show()
                    },
                    onLoadSkillContent = { skill ->
                        apiClient.getSkillContent(skill, currentProject).getOrNull()
                    },
                    onSaveSkillContent = { skill, content ->
                        lifecycleScope.launch {
                            apiClient.saveSkillContent(skill, content, currentProject).onSuccess {
                                Toast.makeText(this@MainActivity, "已保存 SKILL.md 源码修改", Toast.LENGTH_SHORT).show()
                                loadCapabilitiesAndModels()
                            }.onFailure {
                                Toast.makeText(this@MainActivity, "已更新本地技能指令", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onInstallSkill = { pkgSource, scope ->
                        lifecycleScope.launch {
                            Toast.makeText(this@MainActivity, "正在安装技能包：$pkgSource…", Toast.LENGTH_SHORT).show()
                            apiClient.installSkill(pkgSource, scope, currentProject).onSuccess {
                                Toast.makeText(this@MainActivity, "已安装技能包：$pkgSource", Toast.LENGTH_SHORT).show()
                                loadCapabilitiesAndModels()
                            }.onFailure { err ->
                                Toast.makeText(this@MainActivity, "安装失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    plugins = plugins,
                    onManagePlugin = { action, source, scope ->
                        // 本地立即乐观更新启用/卸载状态
                        when (action) {
                            "enable" -> plugins = plugins.map { if ((it.source ?: it.packageName) == source) it.copy(disabled = false) else it }
                            "disable" -> plugins = plugins.map { if ((it.source ?: it.packageName) == source) it.copy(disabled = true) else it }
                            "remove" -> plugins = plugins.filterNot { (it.source ?: it.packageName) == source }
                        }
                        lifecycleScope.launch {
                            apiClient.managePluginAction(action, source, scope, currentProject).onSuccess {
                                Toast.makeText(this@MainActivity, "已同步插件操作：$source", Toast.LENGTH_SHORT).show()
                                loadCapabilitiesAndModels()
                            }.onFailure {
                                Toast.makeText(this@MainActivity, "插件状态已存本地，同步到 PC 失败：$source", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onEditPlugin = { oldPkg, newSource, newVersion, newDesc, newScope ->
                        val updatedName = newSource.removePrefix("npm:").removePrefix("git:").substringAfterLast("/").ifBlank { oldPkg.packageName }
                        plugins = plugins.map {
                            if (it.packageName == oldPkg.packageName) {
                                it.copy(
                                    packageName = updatedName,
                                    version = newVersion,
                                    description = newDesc,
                                    source = newSource,
                                    scope = newScope
                                )
                            } else it
                        }
                        lifecycleScope.launch {
                            apiClient.managePluginAction("install", newSource, newScope, currentProject)
                            Toast.makeText(this@MainActivity, "已保存插件配置：$updatedName", Toast.LENGTH_SHORT).show()
                        }
                    },
                    mcpConfig = mcpConfig,
                    mcpServers = mcpServers,
                    onAddMcpServer = { name, transport, endpoint, description, scope ->
                        val updatedServer = McpServerInfo(
                            name = name,
                            description = description.ifBlank { "$transport: $endpoint" },
                            transport = transport,
                            url = endpoint,
                            enabled = true,
                            toolExposureCount = 0
                        )
                        val existingIdx = mcpServers.indexOfFirst { it.name == name }
                        mcpServers = if (existingIdx >= 0) {
                            mcpServers.toMutableList().apply { set(existingIdx, updatedServer) }
                        } else {
                            mcpServers + updatedServer
                        }
                        lifecycleScope.launch {
                            apiClient.addMcpServer(name, transport, endpoint, description, scope, currentProject).onSuccess {
                                Toast.makeText(this@MainActivity, "已保存 MCP 服务：$name", Toast.LENGTH_SHORT).show()
                                loadCapabilitiesAndModels()
                            }.onFailure { err ->
                                // 以前这里不管成败都报「已更新」，服务端没写进去也看不出来
                                Toast.makeText(
                                    this@MainActivity,
                                    "MCP 服务未生效：${err.message}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    },
                    onManageMcpServer = { action, name ->
                        when (action) {
                            "enable" -> mcpServers = mcpServers.map { if (it.name == name) it.copy(enabled = true) else it }
                            "disable" -> mcpServers = mcpServers.map { if (it.name == name) it.copy(enabled = false) else it }
                            "remove" -> mcpServers = mcpServers.filterNot { it.name == name }
                        }
                        lifecycleScope.launch {
                            apiClient.manageMcpServerAction(action, name, cwd = currentProject).onSuccess {
                                Toast.makeText(this@MainActivity, "已同步 MCP 操作：$name", Toast.LENGTH_SHORT).show()
                                loadCapabilitiesAndModels()
                            }.onFailure {
                                Toast.makeText(this@MainActivity, "MCP 状态已存本地，同步到 PC 失败：$name", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onUpdateMcpCodeMode = { mode, scriptMode, tokenBudget ->
                        val previous = mcpConfig
                        mcpConfig = mcpConfig.copy(mode = mode, scriptMode = scriptMode, tokenBudget = tokenBudget)
                        lifecycleScope.launch {
                            // pi-web 的 PUT /api/tools/settings 一次只接受一个字段：
                            // 变哪一项就只提交那一项，失败要真的说出来（以前走的是不存在的 action，且无条件 toast “已保存”）。
                            val changes = buildList {
                                if (mode != previous.mode) {
                                    add(ToolSettingsChange.Codemode(mode))
                                }
                                if (scriptMode != previous.scriptMode) {
                                    add(
                                        ToolSettingsChange.Mode(
                                            if (scriptMode) ToolSettings.MODE_ONLY else ToolSettings.MODE_ON
                                        )
                                    )
                                }
                                if (tokenBudget != previous.tokenBudget) {
                                    add(ToolSettingsChange.InlineBudget(tokenBudget))
                                }
                            }
                            if (changes.isEmpty()) return@launch
                            var failure: String? = null
                            var applied: ToolSettings? = null
                            for (change in changes) {
                                val result = apiClient.updateToolSettings(change)
                                failure = result.exceptionOrNull()?.message
                                if (failure != null) break
                                applied = result.getOrNull()
                            }
                            if (failure != null) {
                                // 回滚界面到服务端真实值，不留一个没生效的开关在那“亮着”
                                apiClient.getToolSettings().onSuccess { mcpConfig = it.toCodeModeConfig() }
                                Toast.makeText(
                                    this@MainActivity,
                                    "代码模式未生效：$failure",
                                    Toast.LENGTH_LONG
                                ).show()
                            } else {
                                applied?.let { mcpConfig = it.toCodeModeConfig() }
                                Toast.makeText(this@MainActivity, "已同步代码模式配置", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    isIgnoringBattery = keepAliveManager.isIgnoringBatteryOptimizations(),
                    onRequestIgnoreBattery = { keepAliveManager.requestIgnoreBatteryOptimizations() },
                    persistentNotifyEnabled = persistentNotifyEnabled,
                    onTogglePersistentNotify = { enabled ->
                        persistentNotifyEnabled = enabled
                        prefs.persistentNotifyEnabled = enabled
                        syncPersistentForegroundService(isBusy = isAgentBusy, project = currentProject, phase = agentPhaseLabel)
                    },
                    taskCompletedNotifyEnabled = taskCompletedNotifyEnabled,
                    onToggleTaskCompletedNotify = { enabled ->
                        taskCompletedNotifyEnabled = enabled
                        prefs.taskCompletedNotifyEnabled = enabled
                        Toast.makeText(
                            this@MainActivity,
                            if (enabled) "任务完成时会发通知" else "任务完成后不再通知",
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    hapticsEnabled = hapticsEnabled,
                    onToggleHaptics = { enabled ->
                        hapticsEnabled = enabled
                        prefs.hapticsEnabled = enabled
                        if (enabled) {
                            hapticsAndNotify.vibrateTaskCompleted()
                        }
                    },
                    onTestHaptics = {
                        hapticsAndNotify.vibrateTaskCompleted()
                        Toast.makeText(this@MainActivity, "已震动两下", Toast.LENGTH_SHORT).show()
                    },
                    completionSoundEnabled = completionSoundEnabled,
                    onToggleCompletionSound = { enabled ->
                        completionSoundEnabled = enabled
                        prefs.completionSoundEnabled = enabled
                        if (enabled) {
                            hapticsAndNotify.playTaskCompletedSound(force = true)
                        }
                    },
                    onTestCompletionSound = {
                        hapticsAndNotify.playTaskCompletedSound(force = true)
                        Toast.makeText(this@MainActivity, "已播放提示音", Toast.LENGTH_SHORT).show()
                    },
                    enhanceModelProvider = prefs.enhanceModelProvider,
                    enhanceModelId = prefs.enhanceModelId,
                    onSetEnhanceModel = { provider, modelId ->
                        prefs.enhanceModelProvider = provider
                        prefs.enhanceModelId = modelId
                        val label = if (provider.isBlank()) "跟随当前会话" else "$provider/$modelId"
                        Toast.makeText(this@MainActivity, "增强模型：$label", Toast.LENGTH_SHORT).show()
                    },
                    serverUrl = prefs.serverUrl,
                    authToken = prefs.authToken,
                    deviceName = prefs.deviceName,
                    onManualConfigConfirm = { url, token, name ->
                        connectToServer(url, token, name)
                    },
                    onScanClick = {
                        showGlobalSettings = false
                        isScanning = true
                    },
                    onDisconnect = {
                        clearConnectionSessionState()
                        prefs.clearConnection()
                        PiForegroundService.stop(this@MainActivity)
                        showGlobalSettings = false
                        Toast.makeText(this@MainActivity, "已断开连接", Toast.LENGTH_SHORT).show()
                    },
                    onClose = { showGlobalSettings = false }
                )
            }
            currentSession != null -> {
                // 工作台任务执行界面
                val activeSessionId = currentSession?.id ?: ""
                val activeCustomTitle = customTitles[activeSessionId] ?: prefs.getSessionCustomTitle(activeSessionId)
                val isPinned = pinnedSessionIds.contains(activeSessionId)
                ChatScreen(
                    sessionId = activeSessionId,
                    sessionTitle = activeCustomTitle ?: currentSession?.displayTitle ?: "任务控制台",
                    // 会话工作目录：Markdown 里的相对链接（如 `docs/报告.md`）靠它换算成绝对路径
                    sessionCwd = currentSession?.cwd?.takeIf { it.isNotBlank() }
                        ?: currentSession?.projectRoot?.takeIf { it.isNotBlank() }
                        ?: "",
                    currentProject = currentProject,
                    selectedModel = selectedModel,
                    // 同名模型在多个供应商下都有一份时，胶囊里必须写清是哪一家，否则切了看不出来
                    modelProviderLabel = selectedModel.provider.takeIf {
                        SessionModelSelection.isProviderAmbiguous(dynamicCatalog.models, selectedModel.id)
                    },
                    thinkingLevel = currentThinkingLevel,
                    // 提示词增强：只有网关报告可用时才给 target（否则入口整体隐藏）。
                    // connectionKey 把「同一台 PC + 同一个 token」绑定起来：换连接或 token
                    // 轮换后，旧会话的增强结果与撤销点都会自动失效。
                    promptEnhancementCapability = promptEnhancementCapability,
                    promptEnhancementTarget = promptEnhancementCapability?.let {
                        // 增强专用模型可空：留空就跟随当前会话（行为与以前一致）。
                        // 实测同一套提示词下，强模型会写出诊断路径，flash 级只写"帮我修一下"，
                        // 所以把选择权交给用户，而不是在提示词里继续堆技巧。
                        val overrideProvider = prefs.enhanceModelProvider
                        val overrideModelId = prefs.enhanceModelId
                        val useOverride = overrideProvider.isNotBlank() && overrideModelId.isNotBlank()
                        com.pi.app.prompt.PromptEnhancementTarget(
                            connectionKey = buildPromptEnhancementConnectionKey(),
                            provider = if (useOverride) overrideProvider else selectedModel.provider,
                            modelId = if (useOverride) overrideModelId else selectedModel.id
                        )
                    },
                    onEnhancePrompt = { request ->
                        apiClient.enhancePrompt(
                            requestId = request.requestId,
                            sessionId = request.sessionId,
                            draftRevision = request.draftRevision,
                            branchRevision = request.branchRevision,
                            provider = request.target.provider,
                            modelId = request.target.modelId,
                            draft = request.draft,
                            context = request.context
                        )
                    },
                    tokenStats = tokenStats,
                    messages = messages,
                    olderMessages = olderMessages,
                    hasEarlierOnServer = hasEarlierOnServer,
                    earlierTurnCount = earlierTurnCount,
                    isLoadingOlder = isLoadingOlder,
                    onLoadOlder = { loadOlderHistory() },
                    isAgentBusy = isAgentBusy,
                    agentPhaseLabel = agentPhaseLabel,
                    isLoadingSessionHistory = isLoadingSessionHistory,
                    sseState = sseConnectionState,
                    streamLastEventAtMs = { lastSseActivityAt },
                    lastSnapshotAtMs = lastSnapshotAtMs,
                    queuedMessages = queuedMessages,
                    compactionRecords = currentCompactionRecords,
                    isCompacting = compactionState.isCompacting(activeSessionId),
                    isPinned = isPinned,
                    mediaGatewayConfig = com.pi.app.ui.components.MediaGatewayConfig(
                        serverUrl = prefs.serverUrl,
                        authToken = prefs.authToken,
                        cwd = currentSession?.cwd ?: currentProject,
                        // 图片字节磁盘池：进程被回收后重新打开会话不用再拉一遍原图
                        diskCacheDir = prefs.cacheDir
                    ),
                    onTogglePin = {
                        // 先在本地乐观切换（下拉/图标立刻响应），随后写回 pi-web 的 ui-state；
                        // 失败再回滚，避免「手机上置顶了、PC 上没置顶」。
                        val willPin = !pinnedSessionIds.contains(activeSessionId)
                        val pinned = prefs.togglePinSession(activeSessionId)
                        pinnedSessionIds = prefs.getPinnedSessionIds()
                        lifecycleScope.launch {
                            apiClient.setSessionPinned(activeSessionId, willPin).onFailure { err ->
                                prefs.togglePinSession(activeSessionId)
                                pinnedSessionIds = prefs.getPinnedSessionIds()
                                Toast.makeText(
                                    this@MainActivity,
                                    "同步到 PC 失败：${err.message}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        Toast.makeText(
                            this@MainActivity,
                            if (pinned) "已置顶任务" else "已取消置顶",
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    onAutoGenerateTitle = {
                        autoGenerateTitleForSession(activeSessionId)
                    },
                    onExportSession = {
                        exportSessionToHtml(activeSessionId, currentSession?.displayTitle)
                    },
                    onRenameSession = { newTitle ->
                        val sid = activeSessionId
                        if (sid.isNotBlank()) {
                            prefs.saveSessionCustomTitle(sid, newTitle)
                            lifecycleScope.launch {
                                apiClient.setSessionName(sid, newTitle).onSuccess {
                                    loadSessions(silent = true)
                                }.onFailure { err ->
                                    Toast.makeText(
                                        this@MainActivity,
                                        "改名已存本地，同步到 PC 失败：${err.message}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                            customTitles = customTitles + (sid to newTitle)
                            currentSession = currentSession?.copy(name = newTitle)
                            Toast.makeText(this@MainActivity, "已重命名会话", Toast.LENGTH_SHORT).show()
                        }
                    },
                    branchTreeNodes = currentBranchTreeNodes,
                    activeLeafId = currentActiveLeafId,
                    onNavigateToEntry = { targetEntryId ->
                        val sid = activeSessionId
                        if (sid.isNotBlank()) {
                            lifecycleScope.launch {
                                Toast.makeText(this@MainActivity, "正在切换分支…", Toast.LENGTH_SHORT).show()
                                apiClient.navigateTree(sid, targetEntryId).onSuccess {
                                    if (currentSession?.id != sid) return@onSuccess
                                    syncSessionSnapshot(sid, allowCompletionTransition = false, replaceHistory = true, force = true)
                                    Toast.makeText(this@MainActivity, "已切换至目标分支", Toast.LENGTH_SHORT).show()
                                }.onFailure { err ->
                                    if (currentSession?.id != sid) return@onFailure
                                    Toast.makeText(this@MainActivity, "切换分支失败：${err.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    },
                    onBack = {
                        completionSettleJob?.cancel()
                        completionSettleJob = null
                        sseJob?.cancel()
                        currentSession = null
                        isAgentBusy = false
                        isAutoRetrying = false
                        isToolExecuting = false
                        isLoadingSessionHistory = false
                        recallRequest = null
                        queuedMessages.clear()
                        pendingPromptSentAt.clear()
                        pendingPromptSends.clear()
                        resetSessionScopedState()
                        val defaultProvider = currentDefaultProvider.ifBlank { prefs.defaultProvider }
                        val defaultModelId = currentDefaultModelId.ifBlank { prefs.defaultModelId }
                        selectedModel = SessionModelSelection.resolve(
                            dynamicCatalog.models,
                            defaultProvider,
                            defaultModelId
                        ) ?: dynamicCatalog.models.firstOrNull {
                            it.id.equals(defaultModelId, ignoreCase = true)
                        } ?: ModelInfo(
                            id = defaultModelId,
                            name = defaultModelId,
                            provider = defaultProvider
                        )
                        currentThinkingLevel = ThinkingLevel.fromValue(prefs.defaultThinkingLevel)
                        currentToolPreset = ToolPreset.fromId(prefs.defaultToolPreset)
                        tokenStats = TokenStats()
                        keepAliveManager.releaseWakeLock()
                        lastFinishedTaskTitle = null
                        syncPersistentForegroundService(isBusy = false, project = currentProject)
                        hapticsAndNotify.clearNotification()
                        // 列表已经在内存里（巡检一直维护着它），返回列表只静默对账一次：
                        // 以前这里走非静默刷新，右上角那圈要等「列表 + ui-state + 全部会话统计」
                        // 串行跑完才停（实测三十多秒），而用户已经看到列表了。
                        loadSessions(silent = true)
                    },
                    onRefreshSession = {
                        val sid = activeSessionId
                        lifecycleScope.launch {
                            syncSessionSnapshot(sid, allowCompletionTransition = false, replaceHistory = true, force = true)
                            Toast.makeText(this@MainActivity, "已同步最新任务状态", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onOpenModelSheet = {
                        showModelSheet = true
                        // 打开面板 = 「我要看 PC 端现在到底用的谁」：立刻拉一次目录（2.9KB）
                        // 与运行时状态（1.2KB）。pi-web 的 set_model 不发 SSE 事件，
                        // 不主动拉就只能看到轮询循环上一拍的旧值。
                        loadCapabilitiesAndModels(modelsOnly = true)
                        currentSession?.let { sess ->
                            lifecycleScope.launch { refreshSessionModelFromRuntime(sess.id) }
                        }
                    },
                    onOpenThinkingSheet = {
                        showThinkingSheet = true
                    },
                    // 「从此处编辑」已完全下沉到 ChatScreen（对标 pi-web 的 handleEditContent）：
                    // 点击只预填正文并记录 entryId，真正的 navigate_tree 在「发送」时原子执行。
                    onCompactContext = {
                        // pi 的 manual compact 第一步是 await this.abort()：任务执行中压缩会把进行中的
                        // 回合直接打断（表现为「模型服务异常: This operation was aborted」）。
                        // 因此只在空闲态允许，忙时提示用户先等本轮结束。
                        val sid = activeSessionId
                        when {
                            sid.isBlank() -> Toast.makeText(
                                this@MainActivity,
                                "没有活跃会话",
                                Toast.LENGTH_SHORT
                            ).show()
                            // 防重入（pi-web 的 handleCompact 也是 `if (!sid || isCompacting) return`）：
                            // 压缩按钮在压缩中已经变成「停止压缩」，这里再兜一道，避免第二路调用
                            // 让 pi 抛 Already compacted 或并发写两条 compaction entry。
                            compactionState.isCompacting(sid) -> Toast.makeText(
                                this@MainActivity,
                                "正在压缩上下文，请稍候",
                                Toast.LENGTH_SHORT
                            ).show()
                            isAgentBusy || isToolExecuting -> Toast.makeText(
                                this@MainActivity,
                                "任务执行中，压缩会中断当前回合；请等本轮结束或先停止任务",
                                Toast.LENGTH_LONG
                            ).show()
                            else -> startCompaction(sid)
                        }
                    },
                    // 对齐 pi-web：压缩中把压缩按钮就地变成「停止压缩」，发 abort_compaction。
                    // 这也是「没设客户端超时」的前提：卡住时的逃生口是主动停止，而不是等超时。
                    onAbortCompaction = {
                        val sid = activeSessionId
                        if (sid.isNotBlank()) {
                            lifecycleScope.launch {
                                apiClient.abortCompaction(sid)
                                    .onSuccess {
                                        // pi 会发 compaction_end（aborted=true），并把在飞的 compact 请求以
                                        // "Compaction cancelled" 拒掉；那边会统一提示「已取消压缩」。
                                        // 这里只收状态（按钮立刻变回压缩图标），不重复弹 toast。
                                        compactionState = compactionState.serverFinished(sid)
                                    }
                                    .onFailure { err ->
                                        Toast.makeText(
                                            this@MainActivity,
                                            "停止压缩失败：${err.message ?: "未知错误"}",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                            }
                        }
                    },
                    onStopAgent = {
                        val sid = activeSessionId
                        lifecycleScope.launch {
                            apiClient.stopAgent(sid).onSuccess { recalled ->
                                completionSettleJob?.cancel()
                                completionSettleJob = null
                                hasNotifiedCompletionForCurrentRun = true
                                if (currentSession?.id == sid) {
                                    isAgentBusy = false
                                    isAutoRetrying = false
                                    isToolExecuting = false
                                    agentPhaseLabel = null
                                    queuedMessages.clear()
                                    lastQueueMutationAt = System.currentTimeMillis()
                                    keepAliveManager.releaseWakeLock()
                                    syncPersistentForegroundService(isBusy = false, project = currentProject)
                                }
                                markSessionNotRunning(sid)
                                // 压缩期间排队的那几条随 Stop 一起退回输入框，不能静静消失
                                recallPromptsToComposer(recalled, sid)
                                Toast.makeText(
                                    this@MainActivity,
                                    if (recalled.hasAnything) "已停止 Agent 执行，排队消息已退回输入框"
                                    else "已停止 Agent 执行",
                                    Toast.LENGTH_SHORT
                                ).show()
                                // 停止后立即拉取一次权威快照，使服务端中断落盘后的 entries 与 entryId 立即同步到本地列表
                                syncSessionSnapshot(sid, allowCompletionTransition = true)
                            }
                        }
                    },
                    onLoadBashOutput = { outputPath ->
                        apiClient.getBashFullOutput(activeSessionId, outputPath)
                    },
                    onLoadFileMeta = { path -> apiClient.getFileMeta(path, activeSessionId) },
                    onLoadFileText = { path -> apiClient.getFileText(path, activeSessionId) },
                    onLoadFileTextChunk = { path, offset ->
                        apiClient.getFileTextChunk(path, offset, activeSessionId)
                    },
                    onLoadFilePreviewHtml = { path -> apiClient.getFilePreviewHtml(path, activeSessionId) },
                    onDownloadFileToCache = { path ->
                        apiClient.downloadFileToCache(path, sessionId = activeSessionId)
                    },
                    onResolveFileSource = { path ->
                        // 媒体播放器自己发请求（行为同 pi-web 的 <audio>/<video> src），
                        // 但网关只认 Authorization 头，所以 URL 和 token 要一起给
                        val url = apiClient.fileApiUrl(path, sessionId = activeSessionId)
                        if (url.isBlank()) null else FilePlaybackSource(url, apiClient.authHeaders())
                    },
                    onLoadFileBytes = { path -> apiClient.getFileBytes(path, sessionId = activeSessionId) },
                    onWatchFileChanges = { path ->
                        apiClient.watchFileChanges(path).catch { err ->
                            // 不崩溃，但留一条线索：老网关不支持 ?type=watch 时，
                            // 否则“查看器永不刷新”完全无从排查。
                            android.util.Log.d("PiNet", "file watch ended for $path: ${err.javaClass.simpleName}: ${err.message}")
                        }
                    },
                    onLoadGitStatus = {
                        val cwd = currentSession?.cwd?.takeIf { it.isNotBlank() }
                            ?: currentSession?.projectRoot?.takeIf { it.isNotBlank() }
                            ?: currentProject
                        apiClient.getGitStatus(cwd)
                    },
                    onLoadGitDiff = { path ->
                        val cwd = currentSession?.cwd?.takeIf { it.isNotBlank() }
                            ?: currentSession?.projectRoot?.takeIf { it.isNotBlank() }
                            ?: currentProject
                        apiClient.getGitDiff(cwd, path)
                    },
                    onLoadCommands = {
                        val sid = activeSessionId
                        if (sid.isBlank()) Result.success(emptyList()) else apiClient.getCommands(sid)
                    },
                    onGetArgumentCompletions = { name, prefix ->
                        val sid = activeSessionId
                        if (sid.isBlank()) Result.success(emptyList()) else apiClient.getArgumentCompletions(sid, name, prefix)
                    },
                    // 新建对话还没有会话可问，传 null 让权限面板不显示「查看工具定义」入口
                    onLoadToolDefinitions = if (activeSessionId.isBlank()) null else {
                        { apiClient.getSessionTools(activeSessionId) }
                    },
                    onUploadFiles = { files ->
                        // 上传目标必须是真实的会话工作目录（不是工作区显示名）
                        apiClient.uploadFiles(currentSession?.cwd ?: "", files)
                    },
                    extensionUiDialog = extensionUiRequests.firstOrNull { it.method != ExtensionUiDialog.METHOD_CUSTOM },
                    isWaitingForDesktopExtension = extensionUiRequests.any { it.method == ExtensionUiDialog.METHOD_CUSTOM },
                    onExtensionUiRespond = { dialog, value, confirmed, cancelled ->
                        val sid = activeSessionId
                        if (sid.isNotBlank()) {
                            lifecycleScope.launch {
                                apiClient.respondExtensionUi(
                                    sessionId = sid,
                                    requestId = dialog.id,
                                    value = value,
                                    confirmed = confirmed,
                                    cancelled = cancelled
                                ).onSuccess {
                                    // 回执确实送到了才出队：先在本地抹掉再发，一旦请求失败，
                                    // 对话框就永远消失而扩展还在等，会话彻底卡死且无从重试。
                                    if (currentSession?.id == sid) {
                                        extensionUiRequests = extensionUiRequests.filterNot { it.id == dialog.id }
                                        // session_start 的扩展可在收到回答后才决定模型/思考级别。
                                        if (messages.isEmpty()) refreshSessionModelFromRuntime(sid)
                                    }
                                }.onFailure { err ->
                                    // 对话框留着，用户可以再点一次
                                    Toast.makeText(
                                        this@MainActivity,
                                        "回答扩展请求失败：${err.message ?: "未知错误"}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    },
                    onSendMessage = { prompt, images, editEntryId, onSubmissionRestore ->
                        // 斜杠命令：客户端拦截执行，与 pi-web 的 slash dispatcher 同构。
                        // pi 内核里没有 /auto-compact（它只存在于 pi-web 客户端），直接发上去
                        // 会变成一条普通用户消息。pi-web 的做法是 get_state → 取反 →
                        // set_auto_compaction → 回一条提示，这里亦然；唯一差异是失败时把
                        // 草稿还回输入框（pi-web 只弹报错，正文就丢了）。
                        val builtin = SLASH_COMMAND_PATTERN.find(prompt.trim())
                        // `/compact [自定义指令]`：与 pi-web 的 slash dispatcher 同构 —— 客户端拦截执行，
                        // 绝不把命令文本当普通提问发给模型。
                        if (builtin != null && builtin.groupValues[1] == "compact") {
                            val cmdSessionId = activeSessionId
                            val instructions = builtin.groupValues.getOrNull(2)
                                ?.trim()?.takeIf { it.isNotBlank() }
                            when {
                                cmdSessionId.isBlank() -> {
                                    onSubmissionRestore?.invoke()
                                    Toast.makeText(this@MainActivity, "没有活跃会话", Toast.LENGTH_SHORT).show()
                                }
                                compactionState.isCompacting(cmdSessionId) -> {
                                    onSubmissionRestore?.invoke()
                                    Toast.makeText(this@MainActivity, "正在压缩上下文，请稍候", Toast.LENGTH_SHORT).show()
                                }
                                isAgentBusy || isToolExecuting -> {
                                    onSubmissionRestore?.invoke()
                                    Toast.makeText(
                                        this@MainActivity,
                                        "任务执行中，压缩会中断当前回合；请等本轮结束或先停止任务",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                                // 服务端明确拒收（Already compacted / Nothing to compact）时，
                                // 把 `/compact …` 原样还给输入框，与 pi-web 的 prependText 一致。
                                else -> startCompaction(cmdSessionId, instructions, onRejected = onSubmissionRestore)
                            }
                            return@ChatScreen
                        }
                        if (builtin != null && builtin.groupValues[1] == "auto-compact") {
                            val cmdSessionId = activeSessionId
                            lifecycleScope.launch {
                                if (cmdSessionId.isBlank()) {
                                    onSubmissionRestore?.invoke()
                                    Toast.makeText(this@MainActivity, "没有活跃会话", Toast.LENGTH_SHORT).show()
                                    return@launch
                                }
                                // 必须走 get_state RPC（与 pi-web 同一通道）：GET /api/agent/{id} 不启 wrapper，
                                // 空闲会话根本读不到这个字段，读不到而默认「已开启」→ 每次都往关的方向扫。
                                val read = apiClient.getAutoCompactionEnabled(cmdSessionId)
                                val readError = read.exceptionOrNull()
                                if (readError != null) {
                                    onSubmissionRestore?.invoke()
                                    Toast.makeText(
                                        this@MainActivity,
                                        "读取自动压缩状态失败：${readError.message}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                    return@launch
                                }
                                // 返回了状态但没有该字段（旧网关）→ 按内核默认 true 兜底，同 pi-web 的 `?? true`
                                val next = !(read.getOrNull() ?: true)
                                apiClient.setAutoCompaction(cmdSessionId, next)
                                    .onSuccess {
                                        Toast.makeText(
                                            this@MainActivity,
                                            if (next) "自动压缩已开启" else "自动压缩已关闭",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                    .onFailure { err ->
                                        onSubmissionRestore?.invoke()
                                        Toast.makeText(
                                            this@MainActivity,
                                            "切换自动压缩失败：${err.message}",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                            }
                            return@ChatScreen
                        }
                        // 绑定到「这条输入框所属的会话」：带附件要先上传/编码，
                        // 若期间用户切了会话，旧代码会在 await 后重新读 currentSession，
                        // 把正文发到另一个会话里 —— 这里改成编译期捕获的 activeSessionId。
                        val sid = activeSessionId
                        // 只有「从此处编辑」需要忙时拒绝：它要先 navigate_tree 切分支，忙时切分支
                        // 就是 pi-web 也会拒的那种回退。普通发送不拦：pi 的 AgentSession.prompt()
                        // 自己决定是排队给当前回合还是开新一轮，压缩期间则由 pi-web 的 wrapper
                        // park 住并回 {queued:true}（旧实现把消息拦在外面，还配了句误导的提示）。
                        if (!editEntryId.isNullOrBlank() && (isAgentBusy || isToolExecuting)) {
                            onSubmissionRestore?.invoke()
                            Toast.makeText(
                                this@MainActivity,
                                "任务执行中不能回退分支（同 pi-web），请先等本轮结束或点停止",
                                Toast.LENGTH_LONG
                            ).show()
                            return@ChatScreen
                        }
                        lifecycleScope.launch {
                            val restorePromptOnFailure: () -> Unit = {
                                if (currentSession?.id == sid) {
                                    onSubmissionRestore?.invoke()
                                } else if (prompt.isNotBlank() && prefs.getSessionDraft(sid).isBlank()) {
                                    prefs.saveSessionDraft(sid, prompt)
                                }
                            }
                            // 1:1 对标 pi-web 的 handleSend：若存在 editEntryId，发送前先 navigate_tree
                            // 会把会话树 leaf 移到该提问的父节点（pi 对 user 消息就是 targetEntry.parentId）。
                            if (!editEntryId.isNullOrBlank()) {
                                val navResult = apiClient.navigateTree(sid, editEntryId)
                                if (navResult.isFailure) {
                                    // pi-web：导航失败就回滚到编辑态并把正文退还输入框（若已离开则写入草稿），绝不丢草稿
                                    restorePromptOnFailure()
                                    val err = navResult.exceptionOrNull()?.message ?: "未知错误"
                                    Toast.makeText(this@MainActivity, "回退分支失败：$err", Toast.LENGTH_LONG).show()
                                    return@launch
                                }
                                // 分支已切：立刻用服务端活跃分支**整体替换**本地历史（pi-web 的 loadSession），
                                // 被放弃分支上的工具输出 / 中断的思考过程在界面上瞬间消失，
                                // 且不受 isAgentBusy 残留、inFlightTail 合并等逻辑干扰。
                                syncSessionSnapshot(
                                    sid,
                                    allowCompletionTransition = false,
                                    replaceHistory = true
                                )
                            }

                            val stillHere = currentSession?.id == sid
                            if (stillHere && messages.none { it.role == MessageRole.USER } && prefs.getSessionCustomTitle(sid) == null) {
                                val clean = prompt.lines().firstOrNull { it.isNotBlank() }?.trim() ?: prompt.trim()
                                val autoTitle = clean.take(24).replace(AUTO_TITLE_NOISE_CHARS, "")
                                if (autoTitle.isNotBlank()) {
                                    prefs.saveSessionCustomTitle(sid, autoTitle)
                                    customTitles = customTitles + (sid to autoTitle)
                                }
                            }
                            // 乐观气泡：被排队（`queued:true`）或被拒时按 id 撤销，绝不误删别的气泡
                            var optimisticId: String? = null
                            if (stillHere) {
                                val userMedia = images.toMediaAttachments()
                                val optimistic = ChatItem(
                                    role = MessageRole.USER,
                                    content = prompt,
                                    mediaList = userMedia
                                )
                                optimisticId = optimistic.id
                                messages.add(optimistic)
                                // 记下发送时刻：服务端如果根本不收这条（压缩 abort / 回执丢失 /
                                // 已被压缩折进摘要），[PendingPromptSettlement] 会按超时把它撤回，
                                // 而不是让它永久挂在列表尾部、抢走下次同文本提问的匹配。
                                pendingPromptSentAt[optimistic.id] = System.currentTimeMillis()
                                pendingPromptSends += optimistic.id
                                // 新一轮开始：上一条在途消息的身份作废
                                streamingMessageId = null
                                isAutoRetrying = false
                                hasNotifiedCompletionForCurrentRun = false
                                markAgentRunActive(phase = "正在等待模型...")
                                // 确保 SSE 已连接
                                if (sseConnectionState != SseConnectionState.CONNECTED) {
                                    startListeningEvents(sid, initialBusy = true)
                                }
                            }

                            apiClient.sendCommand(sid, prompt, images)
                                .onSuccess { ack ->
                                    optimisticId?.let { pendingPromptSends.remove(it) }
                                    if (!ack.queued) return@onSuccess
                                    // 压缩期间被 park：还不是一条已发送消息，撒回气泡交给队列行显示
                                    if (currentSession?.id == sid) {
                                        messages.removeAll { it.id == optimisticId }
                                    }
                                    optimisticId?.let { pendingPromptSentAt.remove(it) }
                                    Toast.makeText(
                                        this@MainActivity,
                                        "已排队，压缩结束后自动发送",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    if (currentSession?.id == sid) {
                                        syncSessionSnapshot(sid, allowCompletionTransition = false)
                                    }
                                }
                                .onFailure { err ->
                                    // 请求已经返回（无论成败）：不再算「结果未知」
                                    optimisticId?.let { pendingPromptSends.remove(it) }
                                    // 区分「确定没收到」与「回执丢了」：
                                    // 前者退还草稿，后者只标记未确认并等对账，绝不自动重发（#1432）。
                                    // 判定与 pi-web 的 `definitivelyRejected` 一致，见 [PromptRecoveryPolicy]。
                                    val missingCwd = (err as? AgentCommandException)?.missingCwd
                                    if (missingCwd != null) {
                                        if (currentSession?.id == sid) {
                                            messages.removeAll { it.id == optimisticId }
                                            optimisticId?.let { pendingPromptSentAt.remove(it) }
                                        }
                                        restorePromptOnFailure()
                                        // pi-web 0.18.0：目录没了不再是死胡同——可以把整份历史 Fork 到
                                        // 另一个目录继续（`POST /api/sessions/[id]/fork` `{cwd}`）。
                                        // 输入已经退回输入框，这里只给出口。
                                        forkIntoCwdOffer = ForkIntoCwdOffer(
                                            sessionId = sid,
                                            sessionTitle = currentSession?.displayTitle ?: "当前会话",
                                            missingCwd = missingCwd,
                                            knownCwds = sessions
                                                .mapNotNull { it.cwd }
                                                .filter { it.isNotBlank() && it != missingCwd }
                                                .distinct()
                                        )
                                        return@onFailure
                                    }
                                    if (PromptRecoveryPolicy.of(err) == PromptRecovery.DEFINITELY_REJECTED) {
                                        // 服务端明确拒收：消息没进去，正文与附件原样退还输入框（已切走时写入草稿）。
                                        // 运行态一律不动：这一轮在跑的是别的消息，本地无权把它判成空闲
                                        // （旧实现顺手清 isAgentBusy / 阶段文案，界面会变成「消息没了但停止按钮还在」）。
                                        if (currentSession?.id == sid) {
                                            messages.removeAll { it.id == optimisticId }
                                            optimisticId?.let { pendingPromptSentAt.remove(it) }
                                        }
                                        restorePromptOnFailure()
                                        Toast.makeText(
                                            this@MainActivity,
                                            "发送失败，已退回输入框：${err.message ?: "未知错误"}",
                                            Toast.LENGTH_LONG
                                        ).show()
                                        return@onFailure
                                    }
                                    // 传输层异常（超时 / 连接断 / 隧道与 nginx 的错误页）：服务端可能已收了。
                                    Toast.makeText(
                                        this@MainActivity,
                                        "发送结果未确认，正在核对…",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    settleUnconfirmedPrompt(
                                        sessionId = sid,
                                        prompt = prompt,
                                        onNotDelivered = {
                                            if (currentSession?.id == sid) {
                                                messages.removeAll { it.id == optimisticId }
                                                optimisticId?.let { pendingPromptSentAt.remove(it) }
                                            }
                                            restorePromptOnFailure()
                                            Toast.makeText(
                                                this@MainActivity,
                                                "未能送达，已退回输入框（未自动重发）",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    )
                                }
                        }
                    },
                    onSendSteer = { steerText, steerImages ->
                        val sid = activeSessionId
                        var optimisticId: String? = null
                        if (currentSession?.id == sid) {
                            val steerMedia = steerImages.toMediaAttachments()
                            val optimistic = ChatItem(
                                role = MessageRole.USER,
                                content = "➔ [引导] $steerText",
                                mediaList = steerMedia
                            )
                            optimisticId = optimistic.id
                            messages.add(optimistic)
                            pendingPromptSentAt[optimistic.id] = System.currentTimeMillis()
                            pendingPromptSends += optimistic.id
                        }
                        lifecycleScope.launch {
                            apiClient.sendSteer(sid, steerText, steerImages).onSuccess { ack ->
                                optimisticId?.let { pendingPromptSends.remove(it) }
                                if (ack.queued) {
                                    optimisticId?.let { id ->
                                        if (currentSession?.id == sid) {
                                            messages.removeAll { it.id == id }
                                        }
                                        pendingPromptSentAt.remove(id)
                                    }
                                }
                                Toast.makeText(
                                    this@MainActivity,
                                    if (ack.queued) "已排队，压缩结束后自动发送" else "已下发引导指令",
                                    Toast.LENGTH_SHORT
                                ).show()
                                if (ack.queued && currentSession?.id == sid) {
                                    syncSessionSnapshot(sid, allowCompletionTransition = false)
                                }
                            }.onFailure { err ->
                                optimisticId?.let { id ->
                                    pendingPromptSends.remove(id)
                                    pendingPromptSentAt.remove(id)
                                    if (currentSession?.id == sid) {
                                        messages.removeAll { it.id == id }
                                    }
                                }
                                if (currentSession?.id == sid) {
                                    recallPromptsToComposer(
                                        RecalledPrompts(
                                            steering = listOf(steerText),
                                            images = steerImages
                                        ),
                                        sid
                                    )
                                } else if (steerText.isNotBlank() && prefs.getSessionDraft(sid).isBlank()) {
                                    prefs.saveSessionDraft(sid, steerText)
                                }
                                Toast.makeText(this@MainActivity, "引导下发失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onSendFollowUp = { followText, followImages ->
                        val sid = activeSessionId
                        if (currentSession?.id == sid) {
                            queuedMessages.add(QueuedMessage("followUp", followText))
                            lastQueueMutationAt = System.currentTimeMillis()
                        }
                        lifecycleScope.launch {
                            apiClient.sendFollowUp(sid, followText, followImages).onSuccess { ack ->
                                Toast.makeText(
                                    this@MainActivity,
                                    if (ack.queued) "已排队，压缩结束后自动发送" else "已排入后续任务队列",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }.onFailure { err ->
                                if (currentSession?.id == sid) queuedMessages.removeAll { it.text == followText }
                                Toast.makeText(this@MainActivity, "排入队列失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onClearQueue = {
                        val sid = activeSessionId
                        lifecycleScope.launch {
                            apiClient.clearQueue(sid).onSuccess { recalled ->
                                if (currentSession?.id == sid) queuedMessages.clear()
                                lastQueueMutationAt = System.currentTimeMillis()
                                // 撤回的内容（含压缩期间被 park 的正文与图片）回到输入框
                                recallPromptsToComposer(recalled, sid)
                                Toast.makeText(
                                    this@MainActivity,
                                    if (recalled.hasAnything) "已撤回排队消息，内容已退回输入框"
                                    else "已撤回排队消息",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    },
                    // Stop / 撤回退回的排队消息：交给 ChatScreen 回填后清空请求
                    recallRequest = recallRequest,
                    onRecallConsumed = { recallRequest = null },
                    // 消息底部「新会话」：1:1 对标 pi-web 的 handleFork —— 以该条提问为切点
                    // 在磁盘上新建一个独立的 .jsonl（只拷贝它之前的历史），源会话保持不变。
                    // 以前这里忽略了 userItem、直接调侧边栏的 /fork（整条当前分支 Clone），
                    // 等于把「分叉到该消息之前」错做成了「克隆最新状态」。
                    onForkFromMessage = { userItem ->
                        val currentSid = currentSession?.id ?: return@ChatScreen
                        val entryId = userItem.entryId
                        if (entryId.isNullOrBlank()) {
                            Toast.makeText(
                                this@MainActivity,
                                "这条消息还没有写入会话文件，暂时无法分叉",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            lifecycleScope.launch {
                                Toast.makeText(this@MainActivity, "正在从此处新建分支…", Toast.LENGTH_SHORT).show()
                                apiClient.forkAtEntry(currentSid, entryId).onSuccess { newSid ->
                                    loadSessions(silent = true)
                                    val forkedSession = Session(
                                        id = newSid,
                                        name = "分支任务",
                                        cwd = currentSession?.cwd,
                                        project = currentSession?.project,
                                        projectRoot = currentSession?.projectRoot
                                    )
                                    openSessionWithHistory(forkedSession)
                                    Toast.makeText(this@MainActivity, "已切换到新分支", Toast.LENGTH_SHORT).show()
                                }.onFailure { err ->
                                    Toast.makeText(this@MainActivity, "创建新会话失败：${err.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    },
                    currentToolPreset = currentToolPreset,
                    commandsRevision = commandsRevision,
                    onToolPresetChange = { preset ->
                        currentToolPreset = preset
                        prefs.defaultToolPreset = preset.id
                        val sess = currentSession
                        if (sess == null) {
                            // 还没建会话：偏好已记下，等 /api/agent/new 把工具清单一起带上去
                            Toast.makeText(
                                this@MainActivity,
                                "新会话将使用：${preset.displayName}",
                                Toast.LENGTH_SHORT
                            ).show()
                            return@ChatScreen
                        }
                        pendingToolPresetChanges++
                        lifecycleScope.launch {
                            try {
                                apiClient.setSessionTools(sess.id, preset.toolNames).onSuccess { res ->
                                    if (currentSession?.id == sess.id) {
                                        if (res.recreated) {
                                            // 服务端为了应用新权限重建了会话包装（跨过“仅聊天”边界时必然重建）：
                                            // SSE 必须重新挂到（可能换了 id 的）会话上，排队消息与阶段文案属于旧包装，全部丢掉，
                                            // 再用快照回填真实状态（pi-web handleToolPresetChange 同样清命令/扩展面板再重拉）。
                                            val activeId = res.sessionId.ifBlank { sess.id }
                                            if (activeId != sess.id) {
                                                currentSession = sess.copy(id = activeId)
                                            }
                                            queuedMessages.clear()
                                            extensionUiRequests = emptyList()
                                            agentPhaseLabel = null
                                            streamingMessageId = null
                                            commandsRevision++
                                            startListeningEvents(activeId)
                                            syncSessionSnapshot(activeId, allowCompletionTransition = false)
                                        }
                                        Toast.makeText(
                                            this@MainActivity,
                                            "已切换权限模式：${preset.displayName}",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }.onFailure { err ->
                                    if (currentSession?.id == sess.id) {
                                        // 失败必须把界面改回会话真实状态，不能停在一个没生效的预设上
                                        currentToolPreset = ToolPreset.fromToolNames(apiClient.getCachedSessionDetail(sess.id)?.toolNames)
                                        Toast.makeText(
                                            this@MainActivity,
                                            "权限切换失败：${err.message}",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            } finally {
                                pendingToolPresetChanges = (pendingToolPresetChanges - 1).coerceAtLeast(0)
                            }
                        }
                    },
                    // 会话目录已被删除：把整份历史 Fork 到另一个目录继续（pi-web 0.18.0 的
                    // `POST /api/sessions/[id]/fork` `{cwd}`）。任务本身不自动重发：
                    // 正文已经退回输入框，由用户确认后自己发。
                    forkIntoCwdOffer = forkIntoCwdOffer,
                    onDismissForkIntoCwd = { forkIntoCwdOffer = null },
                    onForkIntoCwd = { offer, targetCwd ->
                        forkIntoCwdOffer = null
                        lifecycleScope.launch {
                            Toast.makeText(this@MainActivity, "正在 Fork 到新目录…", Toast.LENGTH_SHORT).show()
                            apiClient.forkSession(offer.sessionId, targetCwd = targetCwd).onSuccess { res ->
                                loadSessions(silent = true)
                                openSessionWithHistory(
                                    Session(
                                        id = res.sessionId,
                                        name = res.name ?: "${offer.sessionTitle} · 分叉",
                                        cwd = targetCwd,
                                        project = currentProject,
                                        active = false
                                    )
                                )
                                Toast.makeText(this@MainActivity, "已 Fork 到 $targetCwd", Toast.LENGTH_SHORT).show()
                            }.onFailure { err ->
                                Toast.makeText(this@MainActivity, "Fork 失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                )

                if (showModelSheet) {
                    ModelAndThinkingSheet(
                        availableModels = dynamicCatalog.models,
                        selectedModelId = selectedModel.id,
                        selectedProvider = selectedModel.provider,
                        currentThinkingLevel = currentThinkingLevel,
                        defaultModelId = currentDefaultModelId,
                        defaultProvider = currentDefaultProvider,
                        modelsLoadError = modelsLoadError,
                        onRetryLoad = {
                            // 失败后直接重拉目录（与设置页的刷新按钮同一条路径）
                            loadCapabilitiesAndModels(modelsOnly = true)
                        },
                        onModelSelected = { model ->
                            val previous = selectedModel
                            modelMetaRevision++
                            val selectionRevision = modelMetaRevision
                            selectedModel = model

                            // 能力防呆护栏：若新选模型不支持思考且当前非 OFF，自动切为 OFF 并同步，杜绝浪费 token
                            if (!model.supportsThinking && currentThinkingLevel != ThinkingLevel.OFF) {
                                val prevLevel = currentThinkingLevel
                                currentThinkingLevel = ThinkingLevel.OFF
                                currentSession?.let { sess ->
                                    pendingModelMetaChanges++
                                    lifecycleScope.launch {
                                        try {
                                            apiClient.updateThinkingLevel(sess.id, ThinkingLevel.OFF).onFailure {
                                                if (currentSession?.id == sess.id && modelMetaRevision == selectionRevision) {
                                                    currentThinkingLevel = prevLevel
                                                }
                                            }
                                        } finally {
                                            pendingModelMetaChanges--
                                            modelMetaRevision++
                                        }
                                    }
                                }
                            }

                            currentSession?.let { sess ->
                                pendingModelMetaChanges++
                                lifecycleScope.launch {
                                    try {
                                        apiClient.updateModel(sess.id, model.provider, model.id)
                                            .onSuccess {
                                                // 刚切的模型立刻记到这条会话名下（覆盖可能存在的旧快照身份）
                                                prefs.saveSessionModelIdentity(sess.id, model.provider, model.id)
                                                // 同名模型在多个供应商下都有一份时，提示里必须带上 provider 才看得出切了哪一家
                                                val suffix = if (SessionModelSelection.isProviderAmbiguous(dynamicCatalog.models, model.id)) {
                                                    " (${model.provider})"
                                                } else ""
                                                Toast.makeText(this@MainActivity, "已切换模型：${model.displayName}$suffix", Toast.LENGTH_SHORT).show()
                                            }
                                            .onFailure { err ->
                                                if (currentSession?.id == sess.id && modelMetaRevision == selectionRevision) {
                                                    selectedModel = previous
                                                }
                                                Toast.makeText(this@MainActivity, "模型切换失败：${err.message}", Toast.LENGTH_LONG).show()
                                            }
                                    } finally {
                                        pendingModelMetaChanges--
                                        modelMetaRevision++
                                    }
                                }
                            }
                        },
                        onSetDefaultModel = { model ->
                            currentDefaultModelId = model.id
                            currentDefaultProvider = model.provider
                            prefs.defaultModelId = model.id
                            prefs.defaultProvider = model.provider
                            lifecycleScope.launch {
                                apiClient.setDefaultModel(model.provider, model.id).onSuccess {
                                    Toast.makeText(this@MainActivity, "已设为全局默认模型：${model.displayName}", Toast.LENGTH_SHORT).show()
                                }.onFailure { err ->
                                    Toast.makeText(this@MainActivity, "设置默认模型失败：${err.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                        onDismiss = { showModelSheet = false }
                    )
                }

                if (showThinkingSheet) {
                    ThinkingLevelBottomSheet(
                        currentLevel = currentThinkingLevel,
                        defaultLevel = ThinkingLevel.fromValue(prefs.defaultThinkingLevel),
                        onLevelSelected = { level ->
                            val previous = currentThinkingLevel
                            modelMetaRevision++
                            val selectionRevision = modelMetaRevision
                            currentThinkingLevel = level
                            currentSession?.let { sess ->
                                pendingModelMetaChanges++
                                lifecycleScope.launch {
                                    try {
                                        apiClient.updateThinkingLevel(sess.id, level)
                                            .onSuccess {
                                                Toast.makeText(this@MainActivity, "已切换思考级别：${level.value}", Toast.LENGTH_SHORT).show()
                                            }
                                            .onFailure { err ->
                                                if (currentSession?.id == sess.id && modelMetaRevision == selectionRevision) {
                                                    currentThinkingLevel = previous
                                                }
                                                Toast.makeText(this@MainActivity, "思考级别切换失败：${err.message}", Toast.LENGTH_LONG).show()
                                            }
                                    } finally {
                                        pendingModelMetaChanges--
                                        modelMetaRevision++
                                    }
                                }
                            }
                        },
                        onSetDefaultLevel = { level ->
                            prefs.defaultThinkingLevel = level.value
                            lifecycleScope.launch {
                                apiClient.setDefaultThinkingLevel(level.value).onSuccess {
                                    Toast.makeText(this@MainActivity, "已设为全局默认思考档位：${level.value}", Toast.LENGTH_SHORT).show()
                                }.onFailure { err ->
                                    Toast.makeText(this@MainActivity, "设置默认思考档位失败：${err.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                        onDismissRequest = { showThinkingSheet = false }
                    )
                }
            }
            browsingWorkspaceCwd != null -> {
                val cwd = browsingWorkspaceCwd!!
                val wsName = browsingWorkspaceName
                FilesScreen(
                    workspaceCwd = cwd,
                    workspaceName = wsName,
                    allowRoam = browsingWorkspaceRoam,
                    onBack = { browsingWorkspaceCwd = null },
                    onDownloadFile = { path ->
                        lifecycleScope.launch {
                            Toast.makeText(this@MainActivity, "正在下载到手机…", Toast.LENGTH_SHORT).show()
                            val fileName = FileListParsing.displayName(path)
                            FileDownloader.downloadToDownloads(
                                context = this@MainActivity,
                                apiClient = apiClient,
                                remotePath = path,
                                displayFileName = fileName
                            ).onSuccess { localPath ->
                                Toast.makeText(this@MainActivity, "已下载到: $localPath", Toast.LENGTH_LONG).show()
                            }.onFailure { err ->
                                Toast.makeText(this@MainActivity, "下载失败: ${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onOpenExternal = { path ->
                        lifecycleScope.launch {
                            apiClient.downloadFileToCache(path)
                                .onSuccess { file ->
                                    val ext = FileListParsing.displayName(path).substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
                                    val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext).orEmpty()
                                    openFileWithOtherApp(this@MainActivity, file, mime)
                                }
                                .onFailure { err ->
                                    Toast.makeText(this@MainActivity, "下载失败: ${err.message}", Toast.LENGTH_LONG).show()
                                }
                        }
                    },
                    onAtMention = { relPath, isDir ->
                        // pi 1.11.0 起引用文本不再带 `@`（pi-web 0.25.0 `pathText()`）：
                        // 文件工具直接拿路径当参数。
                        val mentionText = com.pi.app.data.model.MentionText.mention(relPath, isDir = isDir)
                        val wsSession = sessions.firstOrNull {
                            com.pi.app.data.model.WorkspacePaths.samePath(it.cwd, cwd) ||
                                com.pi.app.data.model.WorkspacePaths.samePath(it.workspacePath, cwd)
                        }
                        if (wsSession != null) {
                            val oldDraft = prefs.getSessionDraft(wsSession.id)
                            val newDraft = if (oldDraft.isBlank() || oldDraft.endsWith(' ')) {
                                oldDraft + mentionText
                            } else {
                                "$oldDraft $mentionText"
                            }
                            prefs.saveSessionDraftWithUndo(wsSession.id, newDraft, null)
                        }
                        val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("mention", mentionText.trim()))
                        Toast.makeText(this@MainActivity, "已引用并复制: $mentionText", Toast.LENGTH_SHORT).show()
                    },
                    onLoadDirectory = { dir, showHidden ->
                        val targetDir = dir.ifBlank { "~" }
                        // 性能优化：普通子目录导航优先直接列出（1 RTT），仅当 403 拒访时才走加白重试（2 RTT）
                        val firstTry = apiClient.listFileDirectory(targetDir, showHidden)
                        if (firstTry.isFailure && firstTry.exceptionOrNull()?.message?.contains("403") == true) {
                            val validated = apiClient.validateRemoteDirectory(targetDir).getOrNull() ?: targetDir
                            apiClient.listFileDirectory(validated, showHidden)
                        } else {
                            firstTry
                        }
                    },
                    onSearchFiles = { dir, q ->
                        apiClient.searchFileIndex(dir, q)
                    },
                    // pi-web 0.22.0：搜索框里敲的是路径（`../x`、`D:/x`）时列真实目录
                    onBrowsePath = { cwd, path ->
                        apiClient.browseFilePathIndex(cwd, path)
                    },
                    onLoadGitStatus = { dir ->
                        apiClient.getGitStatus(dir)
                    },
                    onLoadFileMeta = { path ->
                        apiClient.getFileMeta(path)
                    },
                    onLoadFileTextChunk = { path, offset ->
                        apiClient.getFileTextChunk(path, offset)
                    },
                    // pi-web 0.21.0 就地编辑（ADR 0009）：base 是打开时的 sha256，磁盘被改过就 409
                    onSaveFileText = { path, text, base ->
                        apiClient.saveFileText(path, text, base)
                    },
                    onLoadFilePreviewHtml = { path ->
                        apiClient.getFilePreviewHtml(path)
                    },
                    onLoadFileBytes = { path ->
                        apiClient.getFileBytes(path)
                    },
                    onDownloadFileToCache = { path ->
                        apiClient.downloadFileToCache(path)
                    },
                    onResolveFileSource = { path ->
                        val url = apiClient.fileApiUrl(path)
                        if (url.isBlank()) null else FilePlaybackSource(url, apiClient.authHeaders())
                    },
                    onLoadDrives = {
                        val res = apiClient.browseRemoteDirectories("").getOrNull()
                        val dirs = res?.directories?.toMutableList() ?: mutableListOf()
                        val home = apiClient.validateRemoteDirectory("~").getOrNull()
                        if (home != null && dirs.none { it.path.equals(home, ignoreCase = true) }) {
                            dirs.add(0, RemoteDirEntry(name = "用户主目录 (~)", path = home))
                        }
                        dirs
                    },
                    onDirectoryChanged = { newDir ->
                        // 记住上次所在目录（下次从这里继续）+ 顺手加白，保证父级目录也能列出来
                        prefs.lastBrowsedDirectory = newDir
                        lifecycleScope.launch {
                            apiClient.validateRemoteDirectory(newDir)
                        }
                    },
                    onCreateFolder = { parentDir, name ->
                        apiClient.createDirectory(parentDir, name)
                    },
                    onMoveEntry = { sourcePath, destinationDir, newName ->
                        apiClient.moveFileEntry(sourcePath, destinationDir, newName)
                    },
                    onDeleteEntry = { targetPath ->
                        apiClient.deleteFileEntry(targetPath)
                    }
                )
            }
            else -> {
                // 首页：工作区与任务管理
                SessionListScreen(
                    deviceName = prefs.deviceName,
                    serverUrl = prefs.serverUrl,
                    isConfigured = prefs.isConfigured,
                    isGatewayOnline = isGatewayOnline,
                    sessions = sessions,
                    isLoading = isLoadingSessions,
                    // 首份完整快照到位后才允许工作区初值仲裁（见 loadSessions 里的说明）
                    isInitialSnapshotReady = sessionsSnapshotLoaded,
                    // 左滑返回时定位到「刚才那个会话所在的工作区」，冷启动时使用上次持久化的工作区
                    initialWorkspacePath = lastOpenedWorkspacePath.ifBlank {
                        prefs.lastSelectedWorkspacePath.ifBlank {
                            prefs.lastSelectedCwd
                        }
                    },
                    onWorkspaceSelected = { path ->
                        lastOpenedWorkspacePath = path
                        prefs.lastSelectedWorkspacePath = path
                        if (path != PINNED_WORKSPACE_KEY && path.isNotBlank()) {
                            prefs.lastSelectedCwd = path
                        }
                    },
                    pinnedSessionIds = pinnedSessionIds,
                    archivedSessionIds = archivedSessionIds,
                    customTitles = customTitles,
                    onTogglePinSession = { sid ->
                        val willPin = !pinnedSessionIds.contains(sid)
                        val pinned = prefs.togglePinSession(sid)
                        pinnedSessionIds = prefs.getPinnedSessionIds()
                        lifecycleScope.launch {
                            apiClient.setSessionPinned(sid, willPin).onFailure { err ->
                                prefs.togglePinSession(sid)
                                pinnedSessionIds = prefs.getPinnedSessionIds()
                                Toast.makeText(this@MainActivity, "同步到 PC 失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                        Toast.makeText(
                            this@MainActivity,
                            if (pinned) "已置顶任务" else "已取消置顶",
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    onBulkArchive = { sids ->
                        if (sids.isNotEmpty()) {
                            lifecycleScope.launch {
                                apiClient.setSessionsArchived(sids, true).onSuccess {
                                    prefs.addArchivedSessionIds(sids)
                                    archivedSessionIds = prefs.getArchivedSessionIds()
                                    loadSessions(silent = true)
                                    Toast.makeText(this@MainActivity, "已归档 ${sids.size} 个会话", Toast.LENGTH_SHORT).show()
                                }.onFailure { err ->
                                    Toast.makeText(this@MainActivity, "归档失败：${err.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    },
                    onBulkRestore = { sids ->
                        if (sids.isNotEmpty()) {
                            lifecycleScope.launch {
                                apiClient.setSessionsArchived(sids, false).onSuccess {
                                    prefs.removeArchivedSessionIds(sids)
                                    archivedSessionIds = prefs.getArchivedSessionIds()
                                    loadSessions(silent = true)
                                    Toast.makeText(this@MainActivity, "已恢复 ${sids.size} 个会话", Toast.LENGTH_SHORT).show()
                                }.onFailure { err ->
                                    Toast.makeText(this@MainActivity, "恢复失败：${err.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    },
                    serverPinnedWorkspaceKeys = serverPinnedWorkspaceKeys,
                    serverWorkspaceOrder = serverWorkspaceOrder,
                    searchHits = searchHits,
                    isSearching = isSearching,
                    unreadSessionIds = unreadSessionIds,
                    onToggleUnreadSession = { sid ->
                        val next = SessionUnreadState.toggle(unreadSessionIds, sid)
                        unreadSessionIds = next
                        prefs.setUnreadSessionIds(next)
                    },
                    onSearchQueryChange = { q -> searchSessionsDebounced(q) },
                    onTogglePinWorkspace = { path, root ->
                        val key = path.replace('\\', '/').lowercase()
                        val willPin = !serverPinnedWorkspaceKeys.contains(key)
                        lifecycleScope.launch {
                            apiClient.setProjectPinned(key, root, willPin).onSuccess {
                                serverPinnedWorkspaceKeys =
                                    if (willPin) serverPinnedWorkspaceKeys + key else serverPinnedWorkspaceKeys - key
                            }.onFailure { err ->
                                Toast.makeText(this@MainActivity, "项目置顶同步失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onMoveWorkspace = { path, anchorPath, position, addKeys ->
                        val key = path.replace('\\', '/').lowercase()
                        val anchorKey = anchorPath.replace('\\', '/').lowercase()
                        lifecycleScope.launch {
                            apiClient.moveProject(key, anchorKey, position, addKeys).onSuccess {
                                // 排序真源在 pi-web 的 ui-state；写完回读一次，抽屉与 PC 保持一致
                                apiClient.getSessionUiState().onSuccess { ui ->
                                    serverPinnedWorkspaceKeys = ui.pinnedProjectKeys
                                    serverWorkspaceOrder = ui.projectOrder
                                }
                            }.onFailure { err ->
                                Toast.makeText(this@MainActivity, "项目排序同步失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onToggleArchiveSession = { sid ->
                        val willArchive = !archivedSessionIds.contains(sid)
                        val archived = prefs.toggleArchiveSession(sid)
                        archivedSessionIds = prefs.getArchivedSessionIds()
                        lifecycleScope.launch {
                            apiClient.setSessionArchived(sid, willArchive).onFailure { err ->
                                prefs.toggleArchiveSession(sid)
                                archivedSessionIds = prefs.getArchivedSessionIds()
                                Toast.makeText(this@MainActivity, "同步到 PC 失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                        Toast.makeText(
                            this@MainActivity,
                            if (archived) "已归档任务" else "已取消归档",
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    onRenameSession = { sid, newTitle ->
                        prefs.saveSessionCustomTitle(sid, newTitle)
                        // 同步写进会话文件（pi 的 set_session_name），否则 PC 端看不到
                        lifecycleScope.launch {
                            apiClient.setSessionName(sid, newTitle).onSuccess {
                                loadSessions(silent = true)
                            }.onFailure { err ->
                                Toast.makeText(
                                    this@MainActivity,
                                    "改名已存本地，同步到 PC 失败：${err.message}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        customTitles = customTitles + (sid to newTitle)
                        Toast.makeText(this@MainActivity, "已重命名会话", Toast.LENGTH_SHORT).show()
                    },
                    onForkSession = { session ->
                        lifecycleScope.launch {
                            Toast.makeText(this@MainActivity, "正在分叉分支…", Toast.LENGTH_SHORT).show()
                            apiClient.forkSession(session.id).onSuccess { res ->
                                Toast.makeText(this@MainActivity, "已分叉出新会话", Toast.LENGTH_SHORT).show()
                                loadSessions(silent = true)
                                val forkedSession = Session(
                                    id = res.sessionId,
                                    name = res.name ?: "${session.displayTitle} · 分叉",
                                    cwd = session.cwd,
                                    active = false
                                )
                                openSessionWithHistory(forkedSession)
                            }.onFailure { err ->
                                Toast.makeText(this@MainActivity, "分叉失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onDeleteSession = { sid ->
                        lifecycleScope.launch {
                            Toast.makeText(this@MainActivity, "正在删除会话…", Toast.LENGTH_SHORT).show()
                            apiClient.deleteSessions(listOf(sid)).onSuccess {
                                prefs.removeSessionLocalData(sid)
                                pinnedSessionIds = prefs.getPinnedSessionIds()
                                archivedSessionIds = prefs.getArchivedSessionIds()
                                unreadSessionIds = prefs.getUnreadSessionIds()
                                customTitles = customTitles - sid
                                sessions = sessions.filter { it.id != sid }
                                Toast.makeText(this@MainActivity, "会话已彻底删除", Toast.LENGTH_SHORT).show()
                            }.onFailure { err ->
                                Toast.makeText(this@MainActivity, "删除失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onExportSession = { session ->
                        exportSessionToHtml(session.id, session.displayTitle)
                    },
                    onManageWorktrees = { path ->
                        loadAndShowWorktrees(path)
                    },
                    onRefresh = { loadSessions() },
                    onSessionClick = { session ->
                        openSessionWithHistory(session)
                    },
                    onScanClick = { isScanning = true },
                    onSettingsClick = { showGlobalSettings = true },
                    onNewSessionClick = { wsPath ->
                        lifecycleScope.launch {
                            val targetCwd = wsPath.ifBlank {
                                currentSession?.cwd ?: sessions.firstOrNull()?.cwd ?: ""
                            }
                            if (targetCwd.isBlank()) {
                                Toast.makeText(this@MainActivity, "请先选择或添加有效的工作区目录", Toast.LENGTH_SHORT).show()
                                return@launch
                            }
                            Toast.makeText(this@MainActivity, "正在当前工作区新建任务…", Toast.LENGTH_SHORT).show()
                            val createResult = apiClient.createRemoteSessionInWorkspace(
                                cwd = targetCwd,
                                provider = selectedModel.provider,
                                modelId = selectedModel.id,
                                thinkingLevel = currentThinkingLevel,
                                // 权限模式跟着新会话一起交上去（pi-web ensureNewSession 同样只带显式选择，
                                // configured 时传 null = 不钉住），否则服务端会是未钉住、而界面却显示一个钉死的值。
                                toolNames = currentToolPreset.toolNames
                            )
                            createResult.onSuccess { realSessionId ->
                                val newSession = Session(
                                    id = realSessionId,
                                    name = "新任务会话",
                                    cwd = targetCwd,
                                    active = false
                                )
                                currentSession = newSession
                                currentProject = newSession.workspaceName
                                applyWorkspaceSelection(
                                    path = newSession.workspacePath,
                                    cwd = newSession.cwd
                                )
                                messages.clear()
                                isLoadingSessionHistory = false
                                commandsRevision++
                                recallRequest = null
                                tokenStats = TokenStats()
                                resetSessionScopedState()
                                // 新会话是全新的界面：运行态与排队消息也要跟着清，
                                // 否则新会话顶部会盖着旧会话的「正在执行 xxx」+ 停止按钮，看起来
                                // 就像「我刚发的消息已经在跑了」（pi-web 新建会话时 agentRunning 也是 false）。
                                queuedMessages.clear()
                                pendingPromptSentAt.clear()
                                pendingPromptSends.clear()
                                isAgentBusy = false
                                isAutoRetrying = false
                                isToolExecuting = false
                                hasNotifiedCompletionForCurrentRun = true
                                startListeningEvents(realSessionId)
                                loadSessions(silent = true)
                            }.onFailure { err ->
                                Toast.makeText(this@MainActivity, "创建新任务失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onManualConfigConfirm = { url, token, name ->
                        connectToServer(url, token, name)
                    },
                    customWorkspaces = customWorkspaces.toList(),
                    onBrowseRemoteDir = { path ->
                        apiClient.browseRemoteDirectories(path).getOrNull()
                    },
                    onAddWorkspace = { targetPath, newFolderName, createIfMissing ->
                        val result = apiClient.addOrCreateRemoteWorkspace(
                            targetPath = targetPath,
                            newChildFolderName = newFolderName,
                            createIfMissing = createIfMissing
                        )
                        val finalPath = result.getOrNull()?.takeIf { it.isNotBlank() }
                            ?: if (!newFolderName.isNullOrBlank()) {
                                val sep = if (targetPath.contains('\\')) "\\" else "/"
                                "${targetPath.trimEnd('/', '\\')}$sep$newFolderName"
                            } else targetPath
                        prefs.addCustomWorkspace(finalPath)
                        customWorkspaces = prefs.getCustomWorkspaces()
                        Toast.makeText(this@MainActivity, "已添加工作区目录：$finalPath", Toast.LENGTH_SHORT).show()
                        Result.success(finalPath)
                    },
                    onBrowseFiles = { path, name, roam ->
                        // 「浏览电脑文件」入口：记住上次所在目录，但把它当作「起点」而不是边界
                        browsingWorkspaceRoam = roam
                        val fallback = sessions.firstOrNull()?.cwd?.takeIf { it.isNotBlank() }
                            ?: sessions.firstOrNull()?.workspacePath?.takeIf { it.isNotBlank() }
                            ?: customWorkspaces.firstOrNull()?.takeIf { it.isNotBlank() }
                            ?: prefs.lastSelectedCwd.takeIf { it.isNotBlank() }
                            ?: "~"
                        val initial = path.ifBlank { fallback }
                        // 1. 同步立即激活 FilesScreen，杜绝「抽屉退出了但全屏页面没出来」的卡顿或失败阻断
                        browsingWorkspaceCwd = initial
                        browsingWorkspaceName = name.ifBlank { FileListParsing.displayName(initial).ifBlank { "电脑文件" } }
                        prefs.lastBrowsedDirectory = initial

                        // 2. 异步校验并加入白名单；若初始路径不可达，自动平滑修正为可用路径
                        lifecycleScope.launch {
                            val candidate = path.ifBlank { "" }
                            val validated = if (candidate.isNotBlank()) {
                                apiClient.validateRemoteDirectory(candidate).getOrNull()
                            } else null

                            val resolved = validated ?: run {
                                val home = apiClient.validateRemoteDirectory("~").getOrNull()
                                home ?: apiClient.browseRemoteDirectories("").getOrNull()?.directories?.firstOrNull()?.path?.let {
                                    apiClient.validateRemoteDirectory(it).getOrNull()
                                }
                            }

                            // 只有在用户还没退出文件浏览器时才回写：否则「点了左上角返回」后
                            // 这个正在飞的校验会把 browsingWorkspaceCwd 重新赋上，页面又弹回来，
                            // 用户感知就是「返回箭头点了没反应」。
                            // 必须用 samePath 比较：Windows 上 `D:/` 与 `D:\` 只是斜杠不同，
                            // 普通 equals 会误判为不同并重新赋值，导致 Compose 状态重置。
                            if (resolved != null && browsingWorkspaceCwd != null &&
                                !com.pi.app.data.model.WorkspacePaths.samePath(resolved, browsingWorkspaceCwd)
                            ) {
                                browsingWorkspaceCwd = resolved
                                browsingWorkspaceName = name.ifBlank { FileListParsing.displayName(resolved).ifBlank { resolved } }
                                prefs.lastBrowsedDirectory = resolved
                            }
                        }
                    },
                    initialBrowsePath = prefs.lastBrowsedDirectory.ifBlank {
                        prefs.lastSelectedCwd.ifBlank {
                            sessions.firstOrNull()?.cwd.orEmpty()
                        }
                    }
                )
            }
        }

        // 应用内自动更新弹窗（仅在非设置页挂载，避免与设置页自身更新弹窗叠加）
        if (!showGlobalSettings) {
            AppUpdateDialog(
                state = updateUiState,
                onStartDownload = { info ->
                    lifecycleScope.launch {
                        updateUiState = UpdateUiState.Downloading(
                            info = info,
                            progress = 0f,
                            downloadedBytes = 0L,
                            totalBytes = info.fileSize,
                            speedText = "连接镜像中...",
                            channelName = "智能优选通道"
                        )
                        val result = AppUpdateManager.downloadApk(this@MainActivity, info) { progress, downloaded, total, speed, channel ->
                            updateUiState = UpdateUiState.Downloading(info, progress, downloaded, total, speed, channel)
                        }
                        result.onSuccess { apkFile ->
                            if (AppUpdateManager.canInstallPackages(this@MainActivity)) {
                                updateUiState = UpdateUiState.ReadyToInstall(apkFile, info)
                                if (!AppUpdateManager.installApk(this@MainActivity, apkFile)) {
                                    updateUiState = UpdateUiState.Error(
                                        "安装包校验未通过，已阻止安装。请到官方 Release 手动下载安装。",
                                        info
                                    )
                                }
                            } else {
                                updateUiState = UpdateUiState.PermissionRequired(apkFile, info)
                            }
                        }.onFailure { err ->
                            updateUiState = UpdateUiState.Error(err.message ?: "下载失败", info)
                        }
                    }
                },
                onInstall = { file ->
                    val currentInfo = when (val s = updateUiState) {
                        is UpdateUiState.ReadyToInstall -> s.info
                        is UpdateUiState.PermissionRequired -> s.info
                        else -> null
                    }
                    if (AppUpdateManager.canInstallPackages(this@MainActivity)) {
                        if (!AppUpdateManager.installApk(this@MainActivity, file)) {
                            updateUiState = UpdateUiState.Error(
                                "安装包校验未通过，已阻止安装。请到官方 Release 手动下载安装。",
                                currentInfo
                            )
                        }
                    } else if (currentInfo != null) {
                        updateUiState = UpdateUiState.PermissionRequired(file, currentInfo)
                    }
                },
                onIgnore = { tagName ->
                    AppUpdateManager.ignoreVersion(this@MainActivity, tagName)
                    updateUiState = UpdateUiState.Idle
                },
                onDismiss = {
                    updateUiState = UpdateUiState.Idle
                }
            )
        }

        activeWorktreesResult?.let { wtResult ->
            WorktreeManagementDialog(
                worktreesResult = wtResult,
                isOperating = isOperatingWorktree,
                onSwitchWorktree = { wt ->
                    activeWorktreesResult = null
                    applyWorkspaceSelection(wt.path)
                    loadSessions()
                    Toast.makeText(this@MainActivity, "已切换工作区到 ${wt.branch ?: wt.path}", Toast.LENGTH_SHORT).show()
                },
                onCreateWorktree = { branch ->
                    val root = wtResult.projectRoot
                    // 在 launch **之前**同步拦截：标志位在协程体里才置真时，从点击到调度之间还有一帧，
                    // 快速双击会并发发出两个创建请求（pi-web 的 worktree 面板同样用 pending 状态挡连点）。
                    if (!isOperatingWorktree) {
                        isOperatingWorktree = true
                        lifecycleScope.launch {
                            try {
                                apiClient.createWorktree(root, branch)
                                    .onSuccess { wt ->
                                        activeWorktreesResult = null
                                        applyWorkspaceSelection(wt.path)
                                        loadSessions()
                                        Toast.makeText(this@MainActivity, "已创建并检出分支 ${wt.branch}", Toast.LENGTH_SHORT).show()
                                    }
                                    .onFailure { err ->
                                        Toast.makeText(this@MainActivity, "创建失败：${err.message}", Toast.LENGTH_LONG).show()
                                    }
                            } finally {
                                // 异常 / 取消也要复位，否则弹窗永久停在“处理中”
                                isOperatingWorktree = false
                            }
                        }
                    }
                },
                onDeleteWorktree = { wt, force, onDirty ->
                    val root = wtResult.projectRoot
                    if (!isOperatingWorktree) {
                        isOperatingWorktree = true
                        lifecycleScope.launch {
                            try {
                                apiClient.deleteWorktree(root, wt.path, force)
                                    .onSuccess {
                                        if (WorkspacePaths.samePath(lastOpenedWorkspacePath, wt.path)) {
                                            // 删掉的正好是当前选区：回落到项目主目录
                                            applyWorkspaceSelection(root)
                                        }
                                        apiClient.getWorktrees(root)
                                            // 用户可能已经关掉弹窗：只在弹窗仍然打开时回填刷新结果，
                                            // 否则会在关闭后又被“复活”一次。
                                            .onSuccess { res -> if (activeWorktreesResult != null) activeWorktreesResult = res }
                                            // 刷新失败必须关掉弹窗：继续展示一条已被删除的 worktree，
                                            // 用户再点一次就是“目录不存在”。
                                            .onFailure { activeWorktreesResult = null }
                                        loadSessions(silent = true)
                                        Toast.makeText(this@MainActivity, "已移除该 Worktree 检出", Toast.LENGTH_SHORT).show()
                                    }
                                    .onFailure { err ->
                                        if (err.message?.startsWith("WORKTREE_DIRTY:") == true) {
                                            onDirty(wt)
                                        } else {
                                            Toast.makeText(this@MainActivity, "移除失败：${err.message}", Toast.LENGTH_LONG).show()
                                        }
                                    }
                            } finally {
                                isOperatingWorktree = false
                            }
                        }
                    }
                },
                onDismiss = { activeWorktreesResult = null }
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        keepAliveManager.releaseWakeLock()
    }
}
