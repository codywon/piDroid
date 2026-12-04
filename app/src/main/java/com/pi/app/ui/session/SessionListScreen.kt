package com.pi.app.ui.session

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.MarkChatRead
import androidx.compose.material.icons.outlined.MarkChatUnread
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.pi.app.data.model.SessionTimeFormatting
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pi.app.data.model.ProjectMovePlanner
import com.pi.app.data.model.WorkspaceDragReorder
import com.pi.app.data.model.RemoteBrowseData
import com.pi.app.data.model.RemoteDirEntry
import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import com.pi.app.data.ServerDefaults
import com.pi.app.data.storage.AppPreferences
import com.pi.app.data.model.Session
import com.pi.app.data.model.SessionSearchHit
import com.pi.app.data.model.WorkspaceInfo
import com.pi.app.data.model.WorkspacePaths
import com.pi.app.data.model.groupWorkspaces
import com.pi.app.ui.settings.ServerConfigDialog
import com.pi.app.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.runtime.saveable.rememberSaveable
import com.pi.app.data.model.PINNED_WORKSPACE_KEY
import com.pi.app.data.model.WorkspaceSelectionDecision
import com.pi.app.data.model.decideWorkspaceSelection
import kotlin.math.abs

private enum class SessionStatusFilter {
    ALL,
    UNREAD,
    RUNNING,
    COMPLETED
}

/**
 * 1:1 还原 pi-web SidebarIcons.tsx 中的 SpinnerIcon 动态旋转圆弧图标
 */
@Composable
fun PiWebRunningSpinner(
    size: Dp = 14.dp,
    color: Color = Color(ThemePalette.LightSuccess), // 默认参数不能用 theme，取纯 Kotlin 色板常量
    strokeWidth: Dp = 2.2.dp
) {
    val infiniteTransition = rememberInfiniteTransition(label = "pi_web_spinner")
    val angle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "spin_angle"
    )
    Canvas(
        modifier = Modifier
            .size(size)
            .rotate(angle)
    ) {
        drawArc(
            color = color.copy(alpha = 0.22f),
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            style = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round)
        )
        drawArc(
            color = color,
            startAngle = -90f,
            sweepAngle = 250f,
            useCenter = false,
            style = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun SessionListScreen(
    deviceName: String,
    serverUrl: String,
    isConfigured: Boolean,
    isGatewayOnline: Boolean = true,
    sessions: List<Session>,
    /** 上次离开的工作区路径：左滑返回列表时定位到它（空/无效则回落到第一条） */
    initialWorkspacePath: String = "",
    /** 工作区选中变更回调（供上层同步状态并持久化落盘） */
    onWorkspaceSelected: (String) -> Unit = {},
    isLoading: Boolean,
    /**
     * 首份**完整**会话快照是否已到达（由上层在 `/api/sessions` 成功回包后置位）。
     *
     * ⚠️ 不能用 [isLoading] 代替：冷启动走的是静默拉取（`loadSessions(silent = true)`），
     * 那条路径不会置位 `isLoading`，于是首帧就会拿「只有离线自定义目录」的半成品列表
     * 去判「上次停留的工作区是否已失效」，把选区钉在第一个自定义项目（历史 termius 事故）。
     */
    isInitialSnapshotReady: Boolean = true,
    pinnedSessionIds: Set<String> = emptySet(),
    archivedSessionIds: Set<String> = emptySet(),
    customTitles: Map<String, String> = emptyMap(),
    onTogglePinSession: (String) -> Unit = {},
    onToggleArchiveSession: (String) -> Unit = {},
    /** 批量归档（一次提交全部 id 到 pi-web 的 ui-state） */
    onBulkArchive: (List<String>) -> Unit = {},
    /** 批量恢复归档（一次提交全部 id 到 pi-web 的 ui-state） */
    onBulkRestore: (List<String>) -> Unit = {},
    /** 服务端全文搜索命中（GET /api/sessions/search） */
    searchHits: List<SessionSearchHit> = emptyList(),
    isSearching: Boolean = false,
    /** 搜索词变化（交给上层做防抖 + 服务端搜索） */
    onSearchQueryChange: (String) -> Unit = {},
    /** 本设备未读会话 id */
    unreadSessionIds: Set<String> = emptySet(),
    /** 切换会话未读状态（标为未读 / 标为已读） */
    onToggleUnreadSession: (String) -> Unit = {},
    /** pi-web 里的项目（工作区）置顶 key 集合（小写绝对路径） */
    serverPinnedWorkspaceKeys: Set<String> = emptySet(),
    /** pi-web 里的项目排序（小写绝对路径） */
    serverWorkspaceOrder: List<String> = emptyList(),
    /** 项目置顶切换：(工作区路径, 展示用根路径) */
    onTogglePinWorkspace: (path: String, root: String) -> Unit = { _, _ -> },
    /**
     * 项目排序：(被移动的项目路径, 锚点项目路径, "before"|"after", 需一并写进 projectOrder 的同组 key)
     *
     * 对齐 pi-web `move-project` 的完整 payload；锚点必须是**移动前**的同分组邻居。
     */
    onMoveWorkspace: (path: String, anchorPath: String, position: String, addKeys: List<String>) -> Unit =
        { _, _, _, _ -> },
    onRenameSession: (sessionId: String, newTitle: String) -> Unit = { _, _ -> },
    onForkSession: (Session) -> Unit = {},
    onDeleteSession: (String) -> Unit = {},
    onExportSession: (Session) -> Unit = {},
    onManageWorktrees: (workspacePath: String) -> Unit = {},
    onRefresh: () -> Unit,
    onSessionClick: (Session) -> Unit,
    onScanClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onNewSessionClick: (workspacePath: String) -> Unit,
    onManualConfigConfirm: (url: String, token: String, name: String) -> Unit = { _, _, _ -> },
    customWorkspaces: List<String> = emptyList(),
    onBrowseRemoteDir: suspend (String) -> RemoteBrowseData? = { null },
    onAddWorkspace: suspend (targetPath: String, newFolderName: String?, createIfMissing: Boolean) -> Result<String> = { p, _, _ -> Result.success(p) },
    /** [roam] = true 表示「浏览电脑文件」入口：起始目录只是上次位置，可一直向上退到盘符根 */
    onBrowseFiles: (workspacePath: String, workspaceName: String, roam: Boolean) -> Unit = { _, _, _ -> },
    initialBrowsePath: String = ""
) {
    val context = LocalContext.current
    val prefs = remember(context) { AppPreferences(context) }
    val theme = LocalAppTheme.current
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val coroutineScope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    var showManualDialog by remember { mutableStateOf(false) }
    var showAddWorkspaceDialog by remember { mutableStateOf(false) }
    var selectedMenuWorkspace by remember { mutableStateOf<WorkspaceInfo?>(null) }
    var showRenameWsDialog by remember { mutableStateOf<WorkspaceInfo?>(null) }
    var renameWsInput by remember { mutableStateOf("") }
    var showDeleteAllSessionsDialog by remember { mutableStateOf<WorkspaceInfo?>(null) }
    var showArchivedSessionsDialog by remember { mutableStateOf<WorkspaceInfo?>(null) }
    var pinnedWorkspaces by remember { mutableStateOf(prefs.getPinnedWorkspaces()) }
    var wsOrder by remember { mutableStateOf(prefs.getWorkspaceOrder()) }
    // 长按拖动排序：
    // 拖动期间只重排「本地展示顺序」(wsOrderOverride)，不再每跨一行就发一次 move-project；
    // 交换相邻行时把位移读数减去一行的高度，行的视觉位置保持不变，因此不会一顿一跳。
    var dragWsPath by remember { mutableStateOf<String?>(null) }
    var dragWsOffset by remember { mutableStateOf(0f) }
    var dragFingerY by remember { mutableStateOf(0f) }
    var isFingerDown by remember { mutableStateOf(false) }
    var dragWsMoved by remember { mutableStateOf(false) }
    var wsOrderOverride by remember { mutableStateOf<List<String>?>(null) }
    var wsCommitTick by remember { mutableStateOf(0) }
    // 普通 HashMap 而非 mutableStateMapOf：行高只给手势回调读，写成 State 会在拖动中反复触发重组
    val wsRowHeights = remember { HashMap<String, Float>() }
    val drawerListState = rememberLazyListState()
    var searchQuery by remember { mutableStateOf("") }
    var statusFilter by remember { mutableStateOf(SessionStatusFilter.ALL) }
    var renamingSession by remember { mutableStateOf<Session?>(null) }
    var renameInputText by remember { mutableStateOf("") }
    var deletingSession by remember { mutableStateOf<Session?>(null) }
    var isArchivedExpanded by remember { mutableStateOf(false) }

    // 🌟 对标 pi-web SessionSidebar.tsx 中的 archiveView 状态：左侧抽屉内查看全量已归档任务
    var isArchiveViewOpen by remember { mutableStateOf(false) }
    var showConfirmDeleteAllArchived by remember { mutableStateOf(false) }

    val allArchivedSessions = remember(sessions, archivedSessionIds) {
        sessions.filter { archivedSessionIds.contains(it.id) }
            .sortedByDescending { it.modified ?: it.created ?: "" }
    }
    val totalArchivedCount = allArchivedSessions.size

    LaunchedEffect(drawerState.isClosed) {
        if (drawerState.isClosed) {
            isArchiveViewOpen = false
            dragWsPath = null
            dragWsOffset = 0f
            dragFingerY = 0f
            isFingerDown = false
            dragWsMoved = false
            wsOrderOverride = null
        }
    }

    // 排序提交后本地顺序继续生效，直到服务端 ui-state 回读到新顺序（或超时）才让位给真源：
    // 否则会出现「松手先闪回旧顺序、回包到了再跳一次」，这正是拖动看起来很跳的第二个原因。
    val latestServerWorkspaceOrder by rememberUpdatedState(serverWorkspaceOrder)
    LaunchedEffect(wsCommitTick) {
        if (wsCommitTick == 0) return@LaunchedEffect
        val pending = wsOrderOverride
        val baseline = latestServerWorkspaceOrder
        withTimeoutOrNull(5000L) {
            snapshotFlow { latestServerWorkspaceOrder }.first { it != baseline }
        }
        // 期间若又开始了新的拖动，覆盖已被换成新顺序，不能动它
        if (wsOrderOverride === pending) wsOrderOverride = null
    }

    // 按工作区项目路径归组，并融合用户手动添加/创建的远程工作区目录
    //
    // 🧷 分组标识用身份键（pi-web `projectKey` 口径），不是直接拿字符串当 key：
    // App 自己拼出来的 `D:\myscript\termius` 与会话/pi-web 侧的 `D:/myscript/termius`
    // 原本会分裂成两个项目（同一个目录出现两行、会话只归到其中一行）。
    // 展示路径仍取会话自己那份写法，不把已有数据处理成另一种写法。
    //
    // 🧷 对标 pi-web 的 x(sessions) 排序：未自定义排序的项目优先看最近活跃修改时间（latestModified），
    // 绝不是看谁的历史会话总数最多（避免陈年旧项目靠堆积会话数霸占首位）。
    val workspaces = remember(sessions, customWorkspaces, unreadSessionIds) {
        groupWorkspaces(sessions, customWorkspaces).map { group ->
            val list = group.sessions
            val first = list.firstOrNull()
            val name = first?.workspaceName
                ?: group.path.trimEnd('/', '\\').substringAfterLast('\\').substringAfterLast('/')
            val latestModified = list.maxOfOrNull { it.modified ?: it.created ?: "" }.orEmpty()
            WorkspaceInfo(
                path = group.path,
                name = name.ifBlank { "默认项目" },
                sessionCount = list.size,
                runningCount = list.count { it.isLive },
                awaitingCount = list.count { it.awaitingInput },
                unreadCount = list.count { unreadSessionIds.contains(it.id) },
                latestModified = latestModified
            )
        }.sortedWith(
            compareByDescending<WorkspaceInfo> { it.runningCount }
                .thenByDescending { it.latestModified }
                .thenByDescending { it.sessionCount }
        )
            // 🧷 抽屉列表用 `items(key = { it.path })` 渲染，LazyColumn 对重复 key 会直接抛
            // IllegalArgumentException（"Key ... was already used"）——那是**冷启动闪退**级别的事故，
            // 1.8.90 就因为分组键取值不一致真的裂出了重复路径。上游 groupWorkspaces 已按身份键去重，
            // 这里再做一道展示路径级别的兜底，把这个崩溃面永久关闭。
            .distinctBy { it.path.lowercase() }
    }

    // 置顶与排序以 pi-web 的 ui-state 为准；取不到时才回退到本地偏好
    fun wsKey(path: String) = path.replace('\\', '/').trimEnd('/').lowercase()
    val pinnedKeys = remember(serverPinnedWorkspaceKeys, pinnedWorkspaces, workspaces) {
        val raw = if (serverPinnedWorkspaceKeys.isNotEmpty() || serverWorkspaceOrder.isNotEmpty()) {
            serverPinnedWorkspaceKeys
        } else {
            pinnedWorkspaces.map { wsKey(it) }.toSet()
        }
        raw.map { wsKey(it) }.toSet()
    }
    val orderList = remember(serverWorkspaceOrder, wsOrder, workspaces) {
        val raw = if (serverWorkspaceOrder.isNotEmpty()) serverWorkspaceOrder else wsOrder
        raw.map { wsKey(it) }
    }
    val sortedWorkspaces = remember(workspaces, pinnedKeys, orderList) {
        workspaces.sortedWith(
            compareByDescending<WorkspaceInfo> { pinnedKeys.contains(wsKey(it.path)) }
                .thenBy { ws ->
                    val idx = orderList.indexOf(wsKey(ws.path))
                    if (idx != -1) idx else Int.MAX_VALUE
                }
        )
    }

    // 当前选中的工作区：改用 rememberSaveable 确保进程或配置恢复时平滑保留；
    // 选区变更时通过 selectWorkspace 统一回调并持久化到本地存储。
    var selectedWorkspacePath by rememberSaveable { mutableStateOf(initialWorkspacePath) }
    var appliedWorkspaceHint by rememberSaveable { mutableStateOf<String?>(null) }

    val selectWorkspace: (String) -> Unit = { targetPath ->
        selectedWorkspacePath = targetPath
        onWorkspaceSelected(targetPath)
    }

    LaunchedEffect(
        initialWorkspacePath,
        sortedWorkspaces,
        isLoading,
        sessions.isEmpty(),
        isInitialSnapshotReady
    ) {
        // 规则本体抽到纯函数里（[decideWorkspaceSelection]），便于用单测钉住：
        // 首帧数据未就绪时 Defer，绝不拿半成品列表判「上次选区已失效」。
        // 对标 pi-web 的 `0 !== sessions.length` 门禁，但判据换成「首份完整快照是否到达」——
        // 静默拉取下 isLoading 恒为 false，用它当门禁等于没门禁。
        when (
            val decision = decideWorkspaceSelection(
                currentSelection = selectedWorkspacePath,
                hint = initialWorkspacePath,
                sortedWorkspacePaths = sortedWorkspaces.map { it.path },
                hintAlreadyApplied = appliedWorkspaceHint == initialWorkspacePath,
                dataReady = isInitialSnapshotReady && !(isLoading && sessions.isEmpty())
            )
        ) {
            is WorkspaceSelectionDecision.ApplyHint -> {
                // 提示只应用一次（初次注入或切会话返回时变），之后不抢用户在抽屉手动切换的工作区
                appliedWorkspaceHint = initialWorkspacePath
                if (selectedWorkspacePath != decision.path) {
                    selectedWorkspacePath = decision.path
                }
            }
            // 🧷 铁律：系统被动兜底只更新当前的临时 UI 选区指针，绝不反向调用 onWorkspaceSelected 改写用户的持久化磁盘！
            // 只有用户在抽屉/菜单中主动点击切换，才允许调用 onWorkspaceSelected 写盘。
            is WorkspaceSelectionDecision.Fallback -> {
                if (selectedWorkspacePath != decision.path) {
                    selectedWorkspacePath = decision.path
                }
            }
            is WorkspaceSelectionDecision.Defer, is WorkspaceSelectionDecision.Keep -> Unit
        }
    }

    val isPinnedWorkspaceSelected = selectedWorkspacePath == PINNED_WORKSPACE_KEY

    // 当前选定工作区下的任务列表（若是全局置顶专区，则跨工作区聚合所有已置顶任务）
    val currentWorkspaceSessions = remember(sessions, selectedWorkspacePath, pinnedSessionIds) {
        val base = when {
            selectedWorkspacePath == PINNED_WORKSPACE_KEY -> {
                sessions.filter { pinnedSessionIds.contains(it.id) }
            }
            selectedWorkspacePath.isBlank() -> {
                sessions
            }
            else -> {
                sessions.filter { WorkspacePaths.samePath(it.workspacePath, selectedWorkspacePath) }
            }
        }
        base.sortedWith(
            compareByDescending<Session> { it.awaitingInput }
                .thenByDescending { it.isLive }
                .thenByDescending { it.modified ?: it.created ?: "" }
        )
    }

    // pi-web 的侧栏模型：已置顶的会话只出现在「Pinned」区，**不再**混进各自项目分组。
    // 这里对应到我们的「🌟 常用置顶」工作区，所以项目工作区里要把置顶会话整段排除。
    val pinnedCountInWorkspace = remember(currentWorkspaceSessions, pinnedSessionIds) {
        if (isPinnedWorkspaceSelected) 0
        else currentWorkspaceSessions.count { pinnedSessionIds.contains(it.id) }
    }
    val visibleWorkspaceSessions = remember(currentWorkspaceSessions, pinnedSessionIds, isPinnedWorkspaceSelected) {
        if (isPinnedWorkspaceSelected) currentWorkspaceSessions
        else currentWorkspaceSessions.filter { !pinnedSessionIds.contains(it.id) }
    }

    val runningInWorkspace = remember(visibleWorkspaceSessions) {
        visibleWorkspaceSessions.count { it.isLive || it.awaitingInput }
    }
    val unreadInWorkspace = remember(visibleWorkspaceSessions, unreadSessionIds) {
        visibleWorkspaceSessions.count { unreadSessionIds.contains(it.id) }
    }
    val completedInWorkspace = remember(visibleWorkspaceSessions, runningInWorkspace) {
        (visibleWorkspaceSessions.size - runningInWorkspace).coerceAtLeast(0)
    }

    val filteredSessions = remember(visibleWorkspaceSessions, statusFilter, searchQuery, customTitles, unreadSessionIds) {
        visibleWorkspaceSessions.filter { s ->
            val matchesStatus = when (statusFilter) {
                SessionStatusFilter.ALL -> true
                SessionStatusFilter.UNREAD -> unreadSessionIds.contains(s.id)
                SessionStatusFilter.RUNNING -> s.isLive || s.awaitingInput
                SessionStatusFilter.COMPLETED -> !s.isLive && !s.awaitingInput
            }
            val q = searchQuery.trim()
            val cTitle = customTitles[s.id] ?: ""
            val matchesQuery = q.isEmpty() ||
                s.displayTitle.contains(q, ignoreCase = true) ||
                cTitle.contains(q, ignoreCase = true) ||
                (s.firstMessage?.contains(q, ignoreCase = true) == true) ||
                s.workspaceName.contains(q, ignoreCase = true)
            matchesStatus && matchesQuery
        }
    }

    val currentWorkspaceName = remember(workspaces, selectedWorkspacePath) {
        if (selectedWorkspacePath == PINNED_WORKSPACE_KEY) {
            "常用置顶"
        } else {
            workspaces.firstOrNull { WorkspacePaths.samePath(it.path, selectedWorkspacePath) }?.displayName
                ?: "全部工作区"
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        // 搜索态禁用抽屉手势：命中区一旦不可滚动，垂直/斜向拖拽就会落到抽屉的横向拖拽识别上，
        // 表现为「滑列表却打开了工作区左边栏」。搜索时一律用左上角菜单按钮打开抽屉。
        gesturesEnabled = isConfigured && workspaces.isNotEmpty() && searchQuery.isBlank(),
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = theme.surfaceContainerLow,
                drawerContentColor = theme.textPrimary,
                modifier = Modifier.width(305.dp)
            ) {
                if (isArchiveViewOpen) {
                    // 🌟 归档视图：1:1 完全对标 pi-web SessionSidebar.tsx 中的 sidebar-archive-view
                    BackHandler(enabled = drawerState.isOpen) {
                        isArchiveViewOpen = false
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .padding(16.dp)
                    ) {
                        // 顶部导航栏 (对标 pi-web sidebar-archive-bar)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { isArchiveViewOpen = false }
                                    .padding(horizontal = 4.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "返回工作区",
                                    tint = theme.textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "已归档",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = theme.textPrimary
                                )
                                if (totalArchivedCount > 0) {
                                    Text(
                                        text = " · $totalArchivedCount",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Normal,
                                        color = theme.textMuted
                                    )
                                }
                            }

                            // 右侧操作菜单（对标 pi-web sidebar-archive-menu-button: 全部恢复 / 清空）
                            if (totalArchivedCount > 0) {
                                var showArchiveMenu by remember { mutableStateOf(false) }
                                Box {
                                    IconButton(
                                        onClick = { showArchiveMenu = true },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.MoreVert,
                                            contentDescription = "归档操作",
                                            tint = theme.textSecondary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = showArchiveMenu,
                                        onDismissRequest = { showArchiveMenu = false }
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("全部恢复", style = MaterialTheme.typography.bodyMedium) },
                                            leadingIcon = {
                                                Icon(Icons.Default.Unarchive, contentDescription = null, tint = theme.primary)
                                            },
                                            onClick = {
                                                showArchiveMenu = false
                                                val allIds = allArchivedSessions.map { it.id }
                                                onBulkRestore(allIds)
                                            }
                                        )
                                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                        DropdownMenuItem(
                                            text = { Text("清空已归档", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) },
                                            leadingIcon = {
                                                Icon(Icons.Default.DeleteOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                                            },
                                            onClick = {
                                                showArchiveMenu = false
                                                showConfirmDeleteAllArchived = true
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = theme.outline.copy(alpha = 0.35f), thickness = 0.5.dp)
                        Spacer(modifier = Modifier.height(6.dp))

                        if (allArchivedSessions.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(32.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(
                                        imageVector = Icons.Default.Archive,
                                        contentDescription = null,
                                        modifier = Modifier.size(36.dp),
                                        tint = theme.textMuted.copy(alpha = 0.45f)
                                    )
                                    Spacer(modifier = Modifier.height(10.dp))
                                    Text(
                                        text = "暂无已归档任务",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = theme.textMuted
                                    )
                                }
                            }
                        } else {
                            // 归档列表按项目分组展示 (完全对标 pi-web buildArchiveRows)
                            val archivedByProject = remember(allArchivedSessions) {
                                allArchivedSessions.groupBy { it.workspaceKey }
                            }
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                archivedByProject.forEach { (wsPath, sList) ->
                                    // wsPath 这里是身份键，找展示名时同样比身份键
                                    val wsName = workspaces
                                        .firstOrNull { WorkspacePaths.samePath(it.path, wsPath) }?.displayName
                                        ?: sList.firstOrNull()?.workspaceName
                                        ?: wsPath.takeLast(24)
                                    item(key = "arch_group_$wsPath") {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 4.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                Icons.Default.Folder,
                                                contentDescription = null,
                                                modifier = Modifier.size(14.dp),
                                                tint = theme.textMuted
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = wsName,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = theme.textMuted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Text(
                                                text = "${sList.size}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = theme.textMuted
                                            )
                                        }
                                    }
                                    items(sList, key = { "arch_${it.id}" }) { session ->
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = theme.surfaceContainer,
                                            border = BorderStroke(0.6.dp, theme.outline.copy(alpha = 0.5f)),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    isArchiveViewOpen = false
                                                    coroutineScope.launch { drawerState.close() }
                                                    onSessionClick(session)
                                                }
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = customTitles[session.id] ?: session.displayTitle,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        fontWeight = FontWeight.Medium,
                                                        color = theme.textPrimary,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    val timeStr = session.modified ?: session.created ?: ""
                                                    Text(
                                                        text = if (timeStr.length >= 10) timeStr.take(10) else timeStr,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontSize = 10.sp,
                                                        color = theme.textMuted
                                                    )
                                                }
                                                // 单项恢复按钮 (对标 pi-web restoreFamily，写回 ui-state 同步到 PC)
                                                IconButton(
                                                    onClick = { onToggleArchiveSession(session.id) },
                                                    modifier = Modifier.size(28.dp)
                                                ) {
                                                    Icon(
                                                        Icons.Default.Unarchive,
                                                        contentDescription = "恢复任务",
                                                        tint = theme.primary,
                                                        modifier = Modifier.size(15.dp)
                                                    )
                                                }
                                                // 单项删除按钮
                                                IconButton(
                                                    onClick = { deletingSession = session },
                                                    modifier = Modifier.size(28.dp)
                                                ) {
                                                    Icon(
                                                        Icons.Default.DeleteOutline,
                                                        contentDescription = "删除任务",
                                                        tint = MaterialTheme.colorScheme.error,
                                                        modifier = Modifier.size(15.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .padding(16.dp)
                    ) {
                    // 🌟 顶栏：标题 + 右侧新增项目 [+] 小图标 + 关闭按钮 (释放顶部宝贵高度)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "工作区项目",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = theme.textPrimary
                            )
                            Text(
                                text = "共 ${workspaces.size} 个活动目录 · ${sessions.count { it.isLive }} 个运行中",
                                style = MaterialTheme.typography.labelSmall,
                                color = theme.textMuted
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { showAddWorkspaceDialog = true },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.Add, contentDescription = "新建/添加项目", tint = theme.primary, modifier = Modifier.size(20.dp))
                            }
                            Spacer(modifier = Modifier.width(2.dp))
                            IconButton(
                                onClick = { coroutineScope.launch { drawerState.close() } },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.Close, contentDescription = "关闭", tint = theme.textSecondary, modifier = Modifier.size(18.dp))
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    val globalPinnedCount = remember(sessions, pinnedSessionIds) {
                        sessions.count { pinnedSessionIds.contains(it.id) }
                    }

                    // 拖动过程中的展示顺序：拖动/提交后立即生效（wsOrderOverride），
                    // 未拖动时就是真源顺序，两者一致，因此松手瞬间不会二次跳动。
                    val displayWorkspaces = remember(sortedWorkspaces, wsOrderOverride) {
                        val order = wsOrderOverride ?: return@remember sortedWorkspaces
                        val byPath = sortedWorkspaces.associateBy { it.path }
                        val orderSet = order.toHashSet()
                        order.mapNotNull { byPath[it] } + sortedWorkspaces.filterNot { orderSet.contains(it.path) }
                    }
                    // 相邻行之间有 spacedBy(6.dp) 的间隙，换位补偿要一起算上，否则每换一行残留 6dp 偏位
                    val wsRowGapPx = with(LocalDensity.current) { 6.dp.toPx() }
                    val wsEdgeZonePx = with(LocalDensity.current) { 72.dp.toPx() }
                    val wsMaxScrollSpeedPxPerSec = with(LocalDensity.current) { 700.dp.toPx() }
                    val wsMinScrollSpeedPxPerSec = with(LocalDensity.current) { 180.dp.toPx() }
                    val wsMaxOvershootPx = with(LocalDensity.current) { 28.dp.toPx() }
                    val defaultRowHeightPx = with(LocalDensity.current) { 56.dp.toPx() }

                    // 松手时一次性提交：本地镜像 + 一条 move-project（锚点取「落位之后」紧邻的同分组邻居）
                    // 返回是否真的换了顺序，用于决定本地顺序覆盖要不要保留。
                    val commitWsDragOrder: (String, List<String>) -> Boolean = { draggedPath, finalPaths ->
                        val currentPaths = sortedWorkspaces.map { it.path }
                        if (finalPaths == currentPaths) {
                            false
                        } else {
                            // 本地偏好只做镜像（真源在 pi-web 的 projectOrder）
                            prefs.saveWorkspaceOrder(finalPaths)
                            wsOrder = finalPaths
                            val draggedKey = wsKey(draggedPath)
                            // 只在同一（置顶 / 非置顶）分组内移动，跨分组服务端不接受
                            val bandPaths = finalPaths.filter {
                                pinnedKeys.contains(wsKey(it)) == pinnedKeys.contains(draggedKey)
                            }
                            val bandKeys = bandPaths.map { wsKey(it) }
                            val anchor = WorkspaceDragReorder.anchorFor(bandKeys, draggedKey)
                            if (anchor == null) {
                                true
                            } else {
                                onMoveWorkspace(
                                    draggedPath,
                                    bandPaths.firstOrNull { wsKey(it) == anchor.anchorKey } ?: anchor.anchorKey,
                                    anchor.position,
                                    ProjectMovePlanner.collectAddKeys(
                                        bandKeys,
                                        orderList,
                                        draggedKey,
                                        anchor.anchorKey
                                    )
                                )
                                true
                            }
                        }
                    }
                    // pointerInput 不随列表重排重启（否则拖到一半会被打断），因此用 updated 引用取最新一份
                    val latestCommitWsDragOrder by rememberUpdatedState(commitWsDragOrder)
                    val latestPinnedKeys by rememberUpdatedState(pinnedKeys)
                    val latestDisplayPaths by rememberUpdatedState(displayWorkspaces.map { it.path })

                    // 拖拽至列表顶部/底部边缘时的平滑自动滚动协程
                    LaunchedEffect(dragWsPath) {
                        val activePath = dragWsPath ?: return@LaunchedEffect
                        var lastTimeNanos = 0L
                        while (isActive && isFingerDown) {
                            val currentOrder = wsOrderOverride ?: latestDisplayPaths
                            val selfPinned = latestPinnedKeys.contains(wsKey(activePath))
                            val layoutInfo = drawerListState.layoutInfo
                            val viewportHeight = (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset).toFloat()

                            if (viewportHeight > 0f) {
                                val canUp = drawerListState.canScrollBackward && WorkspaceDragReorder.canSwapUp(currentOrder, activePath) {
                                    latestPinnedKeys.contains(wsKey(it)) == selfPinned
                                }
                                val canDown = drawerListState.canScrollForward && WorkspaceDragReorder.canSwapDown(currentOrder, activePath) {
                                    latestPinnedKeys.contains(wsKey(it)) == selfPinned
                                }

                                val speedPxPerSec = WorkspaceDragReorder.calculateScrollSpeed(
                                    fingerY = dragFingerY,
                                    viewportHeight = viewportHeight,
                                    edgeZonePx = wsEdgeZonePx,
                                    maxSpeedPxPerSec = wsMaxScrollSpeedPxPerSec,
                                    minSpeedPxPerSec = wsMinScrollSpeedPxPerSec,
                                    canScrollUp = canUp,
                                    canScrollDown = canDown
                                )

                                val now = System.nanoTime()
                                val dt = if (lastTimeNanos == 0L) 0.016f else ((now - lastTimeNanos) / 1_000_000_000f).coerceIn(0.004f, 0.05f)
                                lastTimeNanos = now

                                if (speedPxPerSec != 0f) {
                                    val scrollDelta = speedPxPerSec * dt
                                    val consumed = drawerListState.scrollBy(scrollDelta)
                                    if (consumed != 0f) {
                                        dragWsOffset += consumed
                                        val step = WorkspaceDragReorder.settle(
                                            order = currentOrder,
                                            draggedPath = activePath,
                                            offset = dragWsOffset,
                                            rowGap = wsRowGapPx,
                                            heightOf = { path -> wsRowHeights[path] ?: defaultRowHeightPx },
                                            sameBand = { path ->
                                                latestPinnedKeys.contains(wsKey(path)) == selfPinned
                                            }
                                        )
                                        if (step.order != currentOrder) {
                                            wsOrderOverride = step.order
                                            if (prefs.hapticsEnabled) {
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                        }
                                        val nowCanUp = WorkspaceDragReorder.canSwapUp(step.order, activePath) {
                                            latestPinnedKeys.contains(wsKey(it)) == selfPinned
                                        }
                                        val nowCanDown = WorkspaceDragReorder.canSwapDown(step.order, activePath) {
                                            latestPinnedKeys.contains(wsKey(it)) == selfPinned
                                        }
                                        dragWsOffset = WorkspaceDragReorder.clampResidualOffset(
                                            offset = step.offset,
                                            canSwapUp = nowCanUp,
                                            canSwapDown = nowCanDown,
                                            maxOvershootPx = wsMaxOvershootPx
                                        )
                                    }
                                    delay(16)
                                } else {
                                    lastTimeNanos = 0L
                                    delay(20)
                                }
                            } else {
                                lastTimeNanos = 0L
                                delay(20)
                            }
                        }
                    }

                    Text(
                        text = "项目工作区 (${workspaces.size})",
                        style = MaterialTheme.typography.labelSmall,
                        color = theme.textMuted,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                    Spacer(modifier = Modifier.height(4.dp))

                    LazyColumn(
                        state = drawerListState,
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        // 常用置顶（永远排在工作区列表第 1 项，与常规工作区样式完全一致）
                        item(key = "workspace_pinned_item") {
                            val isPinnedSelected = selectedWorkspacePath == PINNED_WORKSPACE_KEY
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isPinnedSelected) theme.primary.copy(alpha = 0.14f) else Color.Transparent,
                                border = if (isPinnedSelected) BorderStroke(1.dp, theme.primary) else null,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selectWorkspace(PINNED_WORKSPACE_KEY)
                                        coroutineScope.launch { drawerState.close() }
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Folder,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = if (isPinnedSelected) theme.primary else theme.textSecondary
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "常用置顶",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (isPinnedSelected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (isPinnedSelected) theme.primary else theme.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "跨工作区聚合置顶",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontSize = 11.sp,
                                            color = theme.textMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (sessions.any { pinnedSessionIds.contains(it.id) && it.isLive }) {
                                        PiWebRunningSpinner(size = 10.dp, color = theme.success, strokeWidth = 1.8.dp)
                                        Spacer(modifier = Modifier.width(4.dp))
                                    }
                                    Surface(
                                        shape = CircleShape,
                                        color = if (isPinnedSelected) theme.primary.copy(alpha = 0.22f) else theme.surfaceContainerHigh,
                                        modifier = Modifier.padding(start = 4.dp)
                                    ) {
                                        Text(
                                            text = "$globalPinnedCount",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isPinnedSelected) theme.primary else theme.textSecondary,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                        }



                        items(displayWorkspaces, key = { it.path }) { ws ->
                            val isSelected = WorkspacePaths.samePath(ws.path, selectedWorkspacePath)
                            val isPinned = pinnedKeys.contains(wsKey(ws.path))
                            val isDragging = dragWsPath == ws.path
                            val customName = prefs.getWorkspaceCustomName(ws.path)
                            val displayName = customName ?: ws.displayName

                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = when {
                                    isSelected -> theme.primary.copy(alpha = 0.14f)
                                    isDragging -> theme.surfaceContainerHigh
                                    else -> Color.Transparent
                                },
                                border = if (isSelected) BorderStroke(1.dp, theme.primary) else null,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    // 被拖行浮在最上层，其余行换位时用 animateItem 平滑上/下平移
                                    .zIndex(if (isDragging) 2f else 0f)
                                    .then(if (isDragging) Modifier else Modifier.animateItem())
                                    .graphicsLayer {
                                        if (isDragging) translationY = dragWsOffset
                                    }
                                    .onGloballyPositioned {
                                        wsRowHeights[ws.path] = it.size.height.toFloat()
                                    }
                                    .combinedClickable(
                                        onClick = {
                                            selectWorkspace(ws.path)
                                            coroutineScope.launch { drawerState.close() }
                                        }
                                    )
                                    // 长按拖动排序；松手时若没真正拖动过，则仍按旧行为弹出项目菜单
                                    .pointerInput(ws.path) {
                                        detectDragGesturesAfterLongPress(
                                            onDragStart = { offset ->
                                                // 和全局「触感反馈」开关保持一致
                                                if (prefs.hapticsEnabled) {
                                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                }
                                                dragWsPath = ws.path
                                                dragWsOffset = 0f
                                                dragWsMoved = false
                                                isFingerDown = true
                                                // 拖动起点固定在「当前展示顺序」上，拖动期间不再接受服务端回包改顺序
                                                wsOrderOverride = latestDisplayPaths
                                                val itemInfo = drawerListState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == ws.path }
                                                val fallbackTop = (drawerListState.layoutInfo.viewportEndOffset / 2f) - ((wsRowHeights[ws.path] ?: defaultRowHeightPx) / 2f)
                                                val itemTop = itemInfo?.offset?.toFloat() ?: fallbackTop
                                                dragFingerY = itemTop + offset.y
                                            },
                                            onDrag = { change, amount ->
                                                change.consume()
                                                dragWsOffset += amount.y
                                                val itemInfo = drawerListState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == ws.path }
                                                if (itemInfo != null) {
                                                    dragFingerY = itemInfo.offset.toFloat() + dragWsOffset + change.position.y
                                                } else {
                                                    dragFingerY += amount.y
                                                }
                                                if (!dragWsMoved && abs(dragWsOffset) > 8f) dragWsMoved = true
                                                val selfPinned = latestPinnedKeys.contains(wsKey(ws.path))
                                                val order = wsOrderOverride
                                                if (order != null) {
                                                    // 换位算法见 WorkspaceDragReorder：自己的中心越过邻居中心才换位，
                                                    // 换位后抹掉那一行的高度（旧实现把读数归零，于是每换一次都往回弹半行）
                                                    val step = WorkspaceDragReorder.settle(
                                                        order = order,
                                                        draggedPath = ws.path,
                                                        offset = dragWsOffset,
                                                        rowGap = wsRowGapPx,
                                                        heightOf = { path -> wsRowHeights[path] ?: defaultRowHeightPx },
                                                        sameBand = { path ->
                                                            latestPinnedKeys.contains(wsKey(path)) == selfPinned
                                                        }
                                                    )
                                                    if (step.order != order) {
                                                        wsOrderOverride = step.order
                                                        if (prefs.hapticsEnabled) {
                                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                        }
                                                    }
                                                    val canUp = WorkspaceDragReorder.canSwapUp(step.order, ws.path) {
                                                        latestPinnedKeys.contains(wsKey(it)) == selfPinned
                                                    }
                                                    val canDown = WorkspaceDragReorder.canSwapDown(step.order, ws.path) {
                                                        latestPinnedKeys.contains(wsKey(it)) == selfPinned
                                                    }
                                                    dragWsOffset = WorkspaceDragReorder.clampResidualOffset(
                                                        offset = step.offset,
                                                        canSwapUp = canUp,
                                                        canSwapDown = canDown,
                                                        maxOvershootPx = wsMaxOvershootPx
                                                    )
                                                }
                                            },
                                            onDragEnd = {
                                                isFingerDown = false
                                                dragFingerY = 0f
                                                val currentOrder = wsOrderOverride ?: latestDisplayPaths
                                                val selfPinned = latestPinnedKeys.contains(wsKey(ws.path))
                                                val settled = WorkspaceDragReorder.settle(
                                                    order = currentOrder,
                                                    draggedPath = ws.path,
                                                    offset = dragWsOffset,
                                                    rowGap = wsRowGapPx,
                                                    heightOf = { path -> wsRowHeights[path] ?: defaultRowHeightPx },
                                                    sameBand = { path -> latestPinnedKeys.contains(wsKey(path)) == selfPinned }
                                                )
                                                val finalPaths = settled.order
                                                dragWsOffset = settled.offset
                                                if (!dragWsMoved) selectedMenuWorkspace = ws
                                                val baselinePaths = sortedWorkspaces.map { it.path }
                                                if (finalPaths != baselinePaths && latestCommitWsDragOrder(ws.path, finalPaths)) {
                                                    // 顺序已提交：本地覆盖保留到服务端回读到新顺序为止
                                                    wsCommitTick++
                                                } else {
                                                    wsOrderOverride = null
                                                }
                                                // 让残位移用一个小动画落回格子，避免松手瞬间硬跳半行
                                                val residual = dragWsOffset
                                                if (dragWsMoved && abs(residual) > 0.5f) {
                                                    coroutineScope.launch {
                                                        animate(residual, 0f, animationSpec = tween(110)) { v, _ ->
                                                            dragWsOffset = v
                                                        }
                                                        dragWsPath = null
                                                        dragWsOffset = 0f
                                                    }
                                                } else {
                                                    dragWsPath = null
                                                    dragWsOffset = 0f
                                                }
                                                dragWsMoved = false
                                            },
                                            onDragCancel = {
                                                isFingerDown = false
                                                dragFingerY = 0f
                                                val currentOrder = wsOrderOverride ?: latestDisplayPaths
                                                val selfPinned = latestPinnedKeys.contains(wsKey(ws.path))
                                                val settled = WorkspaceDragReorder.settle(
                                                    order = currentOrder,
                                                    draggedPath = ws.path,
                                                    offset = dragWsOffset,
                                                    rowGap = wsRowGapPx,
                                                    heightOf = { path -> wsRowHeights[path] ?: defaultRowHeightPx },
                                                    sameBand = { path -> latestPinnedKeys.contains(wsKey(path)) == selfPinned }
                                                )
                                                val finalPaths = settled.order
                                                dragWsOffset = settled.offset
                                                val baselinePaths = sortedWorkspaces.map { it.path }
                                                if (dragWsMoved && finalPaths != baselinePaths && latestCommitWsDragOrder(ws.path, finalPaths)) {
                                                    wsCommitTick++
                                                } else {
                                                    wsOrderOverride = null
                                                }
                                                dragWsPath = null
                                                dragWsOffset = 0f
                                                dragWsMoved = false
                                            }
                                        )
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = if (isPinned) Icons.Default.PushPin else Icons.Default.Folder,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = if (isPinned) theme.pinActive else (if (isSelected) theme.primary else theme.textSecondary)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = displayName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (isSelected) theme.primary else theme.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = ws.path.takeLast(32),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontSize = 11.sp,
                                            color = theme.textMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    // 对标 pi-web SessionTree ActivitySummary：工作区右侧展示动态旋转图标 + 运行数
                                    if (ws.runningCount > 0) {
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = theme.success.copy(alpha = 0.15f),
                                            border = BorderStroke(0.8.dp, theme.success.copy(alpha = 0.4f))
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                PiWebRunningSpinner(size = 10.dp, color = theme.success, strokeWidth = 1.8.dp)
                                                Text(
                                                    text = "${ws.runningCount}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontWeight = FontWeight.Bold,
                                                    color = theme.success
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.width(4.dp))
                                    }

                                    // 对标 pi-web SessionTree ActivitySummary：未读活动提示 (青蓝微光圆点 + 数量)
                                    if (ws.unreadCount > 0) {
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = theme.info.copy(alpha = 0.15f),
                                            border = BorderStroke(0.8.dp, theme.info.copy(alpha = 0.4f))
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Surface(
                                                    modifier = Modifier.size(6.dp),
                                                    shape = CircleShape,
                                                    color = theme.info
                                                ) {}
                                                Text(
                                                    text = "${ws.unreadCount}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontWeight = FontWeight.Bold,
                                                    color = theme.info
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.width(4.dp))
                                    }

                                    Surface(
                                        shape = CircleShape,
                                        color = if (isSelected) theme.primary else theme.surfaceContainerHigh
                                    ) {
                                        Text(
                                            text = "${ws.sessionCount}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (isSelected) Color.White else theme.textSecondary,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                        )
                                    }

                                    // 快捷操作图标 (点击也可直接呼出项目维护菜单)
                                    IconButton(
                                        onClick = { selectedMenuWorkspace = ws },
                                        modifier = Modifier.size(26.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.MoreVert,
                                            contentDescription = "项目操作",
                                            modifier = Modifier.size(15.dp),
                                            tint = theme.textMuted
                                        )
                                    }
                                }
                            }
                        }

                        // ── 底部页脚操作 (完全对标 pi-web SessionTree.tsx footer-open & footer-archived) ──
                        item(key = "footer_divider") {
                            HorizontalDivider(
                                color = theme.outline.copy(alpha = 0.35f),
                                thickness = 0.5.dp,
                                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
                            )
                        }

                        // 0. 小图标 + 浏览电脑文件... (对标 pi-web SessionSidebar 文件管理器与 DirectoryPicker)
                        item(key = "footer_browse_files") {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Color.Transparent,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val defaultPath = initialBrowsePath.ifBlank {
                                            prefs.lastBrowsedDirectory.ifBlank {
                                                prefs.lastSelectedCwd.ifBlank {
                                                    sessions.firstOrNull()?.cwd?.takeIf { it.isNotBlank() }
                                                        ?: customWorkspaces.firstOrNull()?.takeIf { it.isNotBlank() }
                                                        ?: ""
                                                }
                                            }
                                        }
                                        onBrowseFiles(defaultPath, "电脑文件", true)
                                        coroutineScope.launch {
                                            drawerState.close()
                                        }
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Folder,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = theme.primary
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "浏览电脑文件...",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontSize = 12.5.sp,
                                        color = theme.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        // 1. 小图标 + 打开其他项目... (对标 pi-web footer-open)
                        item(key = "footer_open_project") {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Color.Transparent,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { showAddWorkspaceDialog = true }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.CreateNewFolder,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = theme.textSecondary
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "打开其他项目...",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontSize = 12.5.sp,
                                        color = theme.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        // 2. 小图标 + 已归档 (对标 pi-web footer-archived)
                        item(key = "footer_archived") {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Color.Transparent,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { isArchiveViewOpen = true }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Archive,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = theme.textSecondary
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = if (totalArchivedCount > 0) "已归档 · $totalArchivedCount" else "已归档",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontSize = 12.5.sp,
                                        color = theme.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Icon(
                                        imageVector = Icons.Default.ChevronRight,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                        tint = theme.textMuted
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(16.dp))
                        }
                    }
                }
            }
        }
    }
    ) {
        Scaffold(
            containerColor = theme.background,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = theme.background,
                        titleContentColor = theme.textPrimary
                    ),
                    navigationIcon = {
                        if (isConfigured && workspaces.isNotEmpty()) {
                            IconButton(onClick = { coroutineScope.launch { drawerState.open() } }) {
                                Icon(Icons.Default.Menu, contentDescription = "工作区抽屉", tint = theme.primary)
                            }
                        }
                    },
                    title = {
                        Column(
                            modifier = if (isConfigured && workspaces.isNotEmpty()) {
                                Modifier.clickable { coroutineScope.launch { drawerState.open() } }
                            } else Modifier
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (isConfigured) currentWorkspaceName else "πDroid",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = theme.textPrimary
                                )
                                if (isConfigured && workspaces.isNotEmpty()) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(
                                        Icons.Default.ArrowDropDown,
                                        contentDescription = "切换工作区",
                                        modifier = Modifier.size(18.dp),
                                        tint = theme.textSecondary
                                    )
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val dotColor = when {
                                    !isConfigured -> theme.textMuted
                                    isGatewayOnline -> theme.success
                                    else -> theme.warning
                                }
                                Surface(
                                    modifier = Modifier.size(6.dp),
                                    shape = CircleShape,
                                    color = dotColor
                                ) {}
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = when {
                                        !isConfigured -> "未连接主机网关"
                                        isGatewayOnline -> "${deviceName.ifEmpty { "已连接主机" }} · 在线"
                                        else -> "${deviceName.ifEmpty { "主机网关" }} · 自动重连中..."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (!isConfigured || isGatewayOnline) theme.textSecondary else theme.warning
                                )
                            }
                        }
                    },
                    actions = {
                        if (isConfigured) {
                            // 添加 / 新建项目目录入口保留在左侧工作区抽屉里（顶部横幅 [+] 与底部
                            // 「打开 / 添加其他项目...」两处），顶栏不再放这个图标，避免列表页误触。
                            IconButton(onClick = onRefresh, enabled = !isLoading) {
                                if (isLoading) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = theme.primary
                                    )
                                } else {
                                    Icon(Icons.Default.Refresh, contentDescription = "同步会话与连接状态", tint = theme.textSecondary)
                                }
                            }
                        }
                        // 扫码配对入口不放顶栏：未连接时有横幅主按钮、已连接后由「系统设置中心」
                        // 的配对入口承担，顶栏留白避免误触。
                        IconButton(onClick = onSettingsClick) {
                            Icon(Icons.Default.Settings, contentDescription = "系统设置中心", tint = theme.textPrimary)
                        }
                    }
                )
            },
            floatingActionButton = {
                if (isConfigured) {
                    FloatingActionButton(
                        onClick = {
                            val targetPath = if (selectedWorkspacePath == PINNED_WORKSPACE_KEY) {
                                workspaces.firstOrNull()?.path ?: ""
                            } else {
                                // 一律用列表里真实的那份路径，别把历史遗留的分隔符写法传给网关
                                workspaces.firstOrNull { WorkspacePaths.samePath(it.path, selectedWorkspacePath) }?.path
                                    ?: selectedWorkspacePath
                            }
                            onNewSessionClick(targetPath)
                        },
                        containerColor = theme.primary,
                        contentColor = theme.onPrimary, // 琥珀/翡翠主题下白字仅 1.7:1
                        shape = CircleShape
                    ) {
                        Icon(
                            Icons.Default.Add,
                            contentDescription = "新建任务",
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                if (!isConfigured) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = theme.surfaceContainerLow,
                            border = BorderStroke(1.dp, theme.outline),
                            modifier = Modifier.widthIn(max = 380.dp).fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Text(
                                    text = "连接您 PC 上的网关",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = theme.textPrimary
                                )
                                Text(
                                    text = "支持相机扫码、从相册识别二维码截图，或直接输入网关地址与安全 Token",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = theme.textSecondary,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Button(
                                    onClick = onScanClick,
                                    colors = ButtonDefaults.buttonColors(containerColor = theme.primary),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.QrCodeScanner, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("扫码 / 相册识别连接", color = Color.White, fontWeight = FontWeight.SemiBold)
                                }
                                OutlinedButton(
                                    onClick = { showManualDialog = true },
                                    border = BorderStroke(1.dp, theme.outline),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Edit, contentDescription = null, tint = theme.primary, modifier = Modifier.size(17.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("手动输入地址与 Token", color = theme.textPrimary, fontWeight = FontWeight.Medium)
                                }
                            }
                        }
                    }
                } else {
                    HorizontalDivider(color = theme.outline)

                    // ── 对标 pi-web SessionSidebar：顶部任务状态筛选胶囊 + 快速搜索栏 ──
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(theme.background)
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // 搜索框
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = theme.surfaceContainerLow,
                            border = BorderStroke(1.dp, theme.outline),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.Search,
                                    contentDescription = "搜索任务",
                                    modifier = Modifier.size(15.dp),
                                    tint = theme.textMuted
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Box(modifier = Modifier.weight(1f)) {
                                    if (searchQuery.isEmpty()) {
                                        Text(
                                            text = "搜索任务标题或指令内容...",
                                            fontSize = 12.sp,
                                            color = theme.textMuted
                                        )
                                    }
                                    BasicTextField(
                                        value = searchQuery,
                                        onValueChange = {
                                            searchQuery = it
                                            onSearchQueryChange(it)
                                        },
                                        singleLine = true,
                                        textStyle = TextStyle(
                                            color = theme.textPrimary,
                                            fontSize = 12.5.sp
                                        ),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                if (searchQuery.isNotEmpty()) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "清除",
                                        modifier = Modifier
                                            .size(15.dp)
                                            .clickable {
                                                searchQuery = ""
                                                onSearchQueryChange("")
                                            },
                                        tint = theme.textMuted
                                    )
                                }
                            }
                        }

                        // 状态过滤标签：全部 | 未读 (带未读圆点) | 运行中 (带动态旋转 Spinner) | 已完成 (带完成图标)
                        // 窄屏 / 大字号下四个胶囊必然放不下，这里必须单行 + 横向滚动：
                        // 一旦让 Row 去压缩最后一个胶囊，标签就会在胶囊内部折成两行（「已完成」/「(71)」），
                        // 撑高整行、把右侧视觉重心顶歪。滚动测量给的是无界宽度，胶囊永远按内容单行展开。
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilterPill(
                                selected = statusFilter == SessionStatusFilter.ALL,
                                onClick = { statusFilter = SessionStatusFilter.ALL },
                                label = "全部 (${visibleWorkspaceSessions.size})"
                            )
                            if (unreadInWorkspace > 0) {
                                FilterPill(
                                    selected = statusFilter == SessionStatusFilter.UNREAD,
                                    onClick = { statusFilter = SessionStatusFilter.UNREAD },
                                    label = "未读 ($unreadInWorkspace)",
                                    activeColor = theme.info,
                                    leadingIcon = {
                                        Surface(
                                            modifier = Modifier.size(6.dp),
                                            shape = CircleShape,
                                            color = if (statusFilter == SessionStatusFilter.UNREAD) theme.info else theme.info.copy(alpha = 0.6f)
                                        ) {}
                                    }
                                )
                            }
                            FilterPill(
                                selected = statusFilter == SessionStatusFilter.RUNNING,
                                onClick = { statusFilter = SessionStatusFilter.RUNNING },
                                label = "运行中 ($runningInWorkspace)",
                                activeColor = theme.success,
                                leadingIcon = {
                                    if (runningInWorkspace > 0) {
                                        PiWebRunningSpinner(
                                            size = 11.dp,
                                            color = if (statusFilter == SessionStatusFilter.RUNNING) theme.success else theme.success,
                                            strokeWidth = 1.8.dp
                                        )
                                    } else {
                                        Surface(
                                            modifier = Modifier.size(6.dp),
                                            shape = CircleShape,
                                            color = theme.textMuted
                                        ) {}
                                    }
                                }
                            )
                            FilterPill(
                                selected = statusFilter == SessionStatusFilter.COMPLETED,
                                onClick = { statusFilter = SessionStatusFilter.COMPLETED },
                                label = "已完成 ($completedInWorkspace)",
                                leadingIcon = {
                                    Icon(
                                        Icons.Outlined.CheckCircle,
                                        contentDescription = null,
                                        modifier = Modifier.size(12.dp),
                                        tint = if (statusFilter == SessionStatusFilter.COMPLETED) theme.primary else theme.textMuted
                                    )
                                }
                            )
                        }
                    }

                    // 任务列表
                    // 正文命中（服务端全文检索）现在跟着会话列表一起滚动，不再压在头部把列表顶出屏幕。
                    val hasBodyHits = searchQuery.isNotBlank() && (searchHits.isNotEmpty() || isSearching)
                    if (isLoading && sessions.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = theme.primary)
                        }
                    } else if (filteredSessions.isEmpty() && !hasBodyHits) {
                        val isPinnedZone = selectedWorkspacePath == PINNED_WORKSPACE_KEY
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .padding(horizontal = 32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(52.dp)
                                        .background(
                                            if (isPinnedZone) theme.pinActive.copy(alpha = 0.14f) else theme.surfaceContainerHigh,
                                            CircleShape
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = when {
                                            isPinnedZone -> Icons.Default.PushPin
                                            searchQuery.isNotBlank() -> Icons.Default.Search
                                            else -> Icons.Default.FolderOpen
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(24.dp),
                                        tint = if (isPinnedZone) theme.pinActive else theme.textMuted
                                    )
                                }

                                Spacer(modifier = Modifier.height(14.dp))

                                Text(
                                    text = when {
                                        searchQuery.isNotBlank() -> "未找到匹配任务"
                                        isPinnedZone -> "暂无置顶任务"
                                        // 本工作区的任务全被置顶了：别让用户以为任务没了
                                        pinnedCountInWorkspace > 0 && statusFilter == SessionStatusFilter.ALL ->
                                            "本工作区的 $pinnedCountInWorkspace 个任务都已置顶，见「常用置顶」"
                                        statusFilter == SessionStatusFilter.UNREAD -> "暂无未读任务"
                                        statusFilter == SessionStatusFilter.RUNNING -> "暂无运行中的任务"
                                        statusFilter == SessionStatusFilter.COMPLETED -> "暂无已完成的任务"
                                        else -> "当前工作区暂无任务"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = theme.textSecondary,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                )

                                if (isPinnedZone) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = "点击会话菜单即可置顶常用任务",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = theme.textMuted,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                    )
                                }
                            }
                        }
                    } else {
                        // 会话分组：如果在置顶专区则全量展示置顶项；若在普通项目区，则将已归档会话分离到末尾折叠区
                        val isPinnedZone = selectedWorkspacePath == PINNED_WORKSPACE_KEY
                        val (archivedSessions, activeSessions) = remember(filteredSessions, archivedSessionIds, isPinnedZone) {
                            if (isPinnedZone) {
                                emptyList<Session>() to filteredSessions
                            } else {
                                filteredSessions.partition { archivedSessionIds.contains(it.id) }
                            }
                        }


                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .padding(horizontal = 14.dp),
                            contentPadding = PaddingValues(bottom = 84.dp, top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (hasBodyHits) {
                                item(key = "search_body_hits") {
                                    SessionSearchHitsCard(
                                        searchHits = searchHits,
                                        isSearching = isSearching,
                                        onSessionClick = onSessionClick
                                    )
                                }
                            }
                            if (filteredSessions.isEmpty()) {
                                item(key = "search_no_title_match") {
                                    Text(
                                        text = "没有标题匹配的会话，正文命中见上方",
                                        fontSize = 11.5.sp,
                                        color = theme.textMuted,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)
                                    )
                                }
                            }
                            // 已置顶的会话不在这里出现（与 pi-web 一致：置顶只活在置顶区），
                            // 给一行可点的轻提示，避免用户以为任务丢了。
                            if (pinnedCountInWorkspace > 0 && searchQuery.isBlank() && !isPinnedWorkspaceSelected) {
                                item(key = "pinned_moved_hint") {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable { selectWorkspace(PINNED_WORKSPACE_KEY) }
                                            .padding(horizontal = 4.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.PushPin,
                                            contentDescription = null,
                                            modifier = Modifier.size(12.dp),
                                            tint = theme.pinActive.copy(alpha = 0.9f)
                                        )
                                        Text(
                                            text = "$pinnedCountInWorkspace 个置顶任务已归入「常用置顶」",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = theme.textMuted
                                        )
                                        Spacer(modifier = Modifier.weight(1f))
                                        Text(
                                            text = "查看",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = theme.primary
                                        )
                                    }
                                }
                            }

                            items(activeSessions, key = { it.id }) { session ->
                                SessionCard(
                                    session = session,
                                    isPinned = pinnedSessionIds.contains(session.id),
                                    isArchived = archivedSessionIds.contains(session.id),
                                    isUnread = unreadSessionIds.contains(session.id),
                                    customTitle = customTitles[session.id],
                                    onTogglePin = { onTogglePinSession(session.id) },
                                    onRename = {
                                        renamingSession = session
                                        renameInputText = customTitles[session.id] ?: session.displayTitle
                                    },
                                    onFork = { onForkSession(session) },
                                    onToggleArchive = { onToggleArchiveSession(session.id) },
                                    onToggleUnread = { onToggleUnreadSession(session.id) },
                                    onDelete = { deletingSession = session },
                                    onExport = { onExportSession(session) },
                                    onClick = { onSessionClick(session) }
                                )
                            }

                            // 🗃️ 已归档会话折叠区域 (1:1 对标 pi-web 侧边栏底部 Archived 专区)
                            if (archivedSessions.isNotEmpty()) {
                                item(key = "section_archived_toggle") {
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = theme.surfaceContainer,
                                        border = BorderStroke(0.8.dp, theme.outline.copy(alpha = 0.5f)),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 10.dp)
                                            .clickable { isArchivedExpanded = !isArchivedExpanded }
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 8.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Icon(
                                                    Icons.Default.Archive,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(15.dp),
                                                    tint = theme.textMuted
                                                )
                                                Spacer(modifier = Modifier.width(8.dp))
                                                Text(
                                                    text = "已归档任务 (${archivedSessions.size})",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = theme.textSecondary
                                                )
                                            }
                                            Icon(
                                                imageVector = if (isArchivedExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                                contentDescription = if (isArchivedExpanded) "收起" else "展开",
                                                modifier = Modifier.size(18.dp),
                                                tint = theme.textSecondary
                                            )
                                        }
                                    }
                                }

                                if (isArchivedExpanded) {
                                    items(archivedSessions, key = { "archived_${it.id}" }) { session ->
                                        SessionCard(
                                            session = session,
                                            isPinned = pinnedSessionIds.contains(session.id),
                                            isArchived = true,
                                            isUnread = unreadSessionIds.contains(session.id),
                                            customTitle = customTitles[session.id],
                                            onTogglePin = { onTogglePinSession(session.id) },
                                            onRename = {
                                                renamingSession = session
                                                renameInputText = customTitles[session.id] ?: session.displayTitle
                                            },
                                            onFork = { onForkSession(session) },
                                            onToggleArchive = { onToggleArchiveSession(session.id) },
                                            onToggleUnread = { onToggleUnreadSession(session.id) },
                                            onDelete = { deletingSession = session },
                                            onExport = { onExportSession(session) },
                                            onClick = { onSessionClick(session) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showManualDialog) {
        ServerConfigDialog(
            initialUrl = serverUrl.ifBlank { ServerDefaults.gatewayUrlHint },
            initialToken = "",
            initialName = deviceName.ifBlank { "My PC" },
            onConfirm = { url, token, name ->
                showManualDialog = false
                onManualConfigConfirm(url, token, name)
            },
            onDismiss = { showManualDialog = false }
        )
    }


    // ==========================================
    // 🌟 对标 pi-web 源码级实现：工作区项目长按维护操作面板
    // ==========================================
    val menuWsTarget = selectedMenuWorkspace
    if (menuWsTarget != null) {
        val targetWs = menuWsTarget
        val isPinned = if (serverPinnedWorkspaceKeys.isNotEmpty() || serverWorkspaceOrder.isNotEmpty()) {
            serverPinnedWorkspaceKeys.contains(targetWs.path.replace('\\', '/').trimEnd('/').lowercase())
        } else {
            // 本地置顶表里可能是旧版本的反斜杠写法，按身份键比，别因为分隔符不同丢掉置顶状态
            prefs.isWorkspacePinned(targetWs.path)
        }
        val customName = prefs.getWorkspaceCustomName(targetWs.path)
        val wsDisplayName = customName ?: targetWs.displayName
        val menuSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

        ModalBottomSheet(
            onDismissRequest = { selectedMenuWorkspace = null },
            sheetState = menuSheetState,
            containerColor = theme.surfaceContainerLow,
            dragHandle = {
                // 默认 DragHandle 自带 22dp 上下内边距，标题上方会多出一大块空白
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp, bottom = 2.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 32.dp, height = 4.dp)
                            .background(theme.textMuted.copy(alpha = 0.6f), RoundedCornerShape(2.dp))
                    )
                }
            }
        ) {
            // 内容可滚动 + 默认全展开：条目多时（10 项操作）不会再把底部危险操作裁掉
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                // 头部：项目名称与全路径
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = theme.primary.copy(alpha = 0.12f),
                        border = BorderStroke(0.8.dp, theme.primary.copy(alpha = 0.35f)),
                        modifier = Modifier.size(36.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Folder, contentDescription = null, tint = theme.primary, modifier = Modifier.size(20.dp))
                        }
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = wsDisplayName,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = theme.textPrimary
                            )
                            if (isPinned) {
                                Spacer(modifier = Modifier.width(4.dp))
                                Icon(Icons.Default.PushPin, contentDescription = "已置顶", tint = theme.pinActive, modifier = Modifier.size(13.dp))
                            }
                        }
                        Text(
                            text = targetWs.path,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = theme.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                HorizontalDivider(color = theme.outline.copy(alpha = 0.35f), thickness = 0.5.dp)
                Spacer(modifier = Modifier.height(2.dp))

                // 板块 1：核心属性与快速进入
                // 1. 置顶项目 / 取消置顶项目
                WorkspaceMenuActionItem(
                    icon = if (isPinned) Icons.Default.PushPin else Icons.Outlined.PushPin,
                    iconTint = if (isPinned) theme.pinActive else theme.primary,
                    title = if (isPinned) "取消置顶项目" else "置顶项目",
                    onClick = {
                        // 项目置顶的真源在 pi-web 的 ui-state（pin-project），本地只做乐观镜像
                        val willPin = !isPinned
                        prefs.togglePinWorkspace(targetWs.path)
                        pinnedWorkspaces = prefs.getPinnedWorkspaces()
                        onTogglePinWorkspace(targetWs.path, targetWs.path)
                        selectedMenuWorkspace = null
                        Toast.makeText(context, if (willPin) "已置顶该项目" else "已取消置顶", Toast.LENGTH_SHORT).show()
                    }
                )

                // 2. 重命名项目…（当前别名已由面板头部显示，无需再写一行说明）
                WorkspaceMenuActionItem(
                    icon = Icons.Default.Edit,
                    iconTint = theme.textPrimary,
                    title = "重命名项目…",
                    onClick = {
                        renameWsInput = wsDisplayName
                        showRenameWsDialog = targetWs
                        selectedMenuWorkspace = null
                    }
                )

                // 3. 在新会话中打开
                WorkspaceMenuActionItem(
                    icon = Icons.Default.OpenInNew,
                    iconTint = theme.primary,
                    title = "在新会话中打开",
                    onClick = {
                        selectWorkspace(targetWs.path)
                        selectedMenuWorkspace = null
                        coroutineScope.launch {
                            drawerState.close()
                            onNewSessionClick(targetWs.path)
                        }
                    }
                )

                // 3.5 浏览文件 (对标 pi-web files tab)
                WorkspaceMenuActionItem(
                    icon = Icons.Default.Folder,
                    iconTint = theme.primary,
                    title = "浏览文件",
                    onClick = {
                        val path = targetWs.path
                        val name = wsDisplayName
                        selectedMenuWorkspace = null
                        onBrowseFiles(path, name, false)
                        coroutineScope.launch {
                            drawerState.close()
                        }
                    }
                )

                // 3.6 Git Worktrees 管理… (对标 pi-web sidebar.worktrees)
                WorkspaceMenuActionItem(
                    icon = Icons.Default.AltRoute,
                    iconTint = theme.primary,
                    title = "Git Worktrees 检出管理…",
                    onClick = {
                        val path = targetWs.path
                        selectedMenuWorkspace = null
                        coroutineScope.launch {
                            drawerState.close()
                            onManageWorktrees(path)
                        }
                    }
                )

                HorizontalDivider(color = theme.outline.copy(alpha = 0.35f), thickness = 0.5.dp)
                Spacer(modifier = Modifier.height(2.dp))

                // 板块 3：会话生命周期与清理维护 (对标 pi-web)
                val projectSessions = remember(sessions, targetWs) {
                    sessions.filter {
                        WorkspacePaths.samePath(it.workspacePath, targetWs.path) ||
                            WorkspacePaths.samePath(it.cwd, targetWs.path) ||
                            (it.projectRoot.isNullOrBlank() && it.cwd.isNullOrBlank() && it.projectKey.isNullOrBlank() && it.project == targetWs.displayName)
                    }
                }
                val weekAgo = remember { System.currentTimeMillis() - 7 * 86400000L }
                val olderSessions = remember(projectSessions, weekAgo, archivedSessionIds) {
                    projectSessions.filter { s ->
                        if (s.isLive || archivedSessionIds.contains(s.id)) return@filter false
                        val t = SessionTimeFormatting.parseMillis(s.modified ?: s.created)
                        t in 1..<weekAgo
                    }
                }
                val archivedCount = remember(projectSessions, archivedSessionIds) {
                    projectSessions.count { archivedSessionIds.contains(it.id) }
                }

                // 4. 归档 7 天前的会话 · N
                WorkspaceMenuActionItem(
                    icon = Icons.Default.Archive,
                    iconTint = if (olderSessions.isNotEmpty()) theme.primary else theme.textMuted,
                    title = "归档 7 天前的会话 · ${olderSessions.size}",
                    enabled = olderSessions.isNotEmpty(),
                    onClick = {
                        // 一次提交全部 id 到 pi-web 的 ui-state（本地标记由外层回调同步）
                        onBulkArchive(olderSessions.map { it.id })
                        selectedMenuWorkspace = null
                    }
                )

                // 5. 查看已归档会话 · N
                WorkspaceMenuActionItem(
                    icon = Icons.Default.FolderZip,
                    iconTint = if (archivedCount > 0) theme.featureThinking else theme.textMuted,
                    title = "查看已归档会话 · $archivedCount",
                    enabled = archivedCount > 0,
                    onClick = {
                        showArchivedSessionsDialog = targetWs
                        selectedMenuWorkspace = null
                    }
                )

                // 6. 删除该项目全部会话（危险区：独立分隔线 + 淡红底容器，避免误触）
                HorizontalDivider(color = theme.outline.copy(alpha = 0.35f), thickness = 0.5.dp)
                Spacer(modifier = Modifier.height(4.dp))
                WorkspaceMenuActionItem(
                    icon = Icons.Default.DeleteForever,
                    iconTint = MaterialTheme.colorScheme.error,
                    title = "删除该项目全部会话 · ${projectSessions.size}",
                    subtitle = "正在运行的会话不受影响",
                    titleColor = MaterialTheme.colorScheme.error,
                    danger = true,
                    enabled = projectSessions.isNotEmpty(),
                    onClick = {
                        showDeleteAllSessionsDialog = targetWs
                        selectedMenuWorkspace = null
                    }
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }

    // 弹窗 A：重命名项目别名对话框 (支持恢复默认名称)
    val renameTarget = showRenameWsDialog
    if (renameTarget != null) {
        val target = renameTarget
        AlertDialog(
            onDismissRequest = { showRenameWsDialog = null },
            containerColor = theme.surfaceContainerLow,
            title = {
                Text("重命名项目名称", fontWeight = FontWeight.Bold, color = theme.textPrimary, fontSize = 16.sp)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("路径: ${target.path}", fontSize = 11.sp, color = theme.textMuted, fontFamily = FontFamily.Monospace)
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = theme.surfaceContainer,
                        border = BorderStroke(1.dp, theme.outline),
                        modifier = Modifier.fillMaxWidth().height(42.dp)
                    ) {
                        Box(contentAlignment = Alignment.CenterStart, modifier = Modifier.padding(horizontal = 10.dp)) {
                            BasicTextField(
                                value = renameWsInput,
                                onValueChange = { renameWsInput = it },
                                singleLine = true,
                                textStyle = TextStyle(color = theme.textPrimary, fontSize = 13.sp),
                                cursorBrush = androidx.compose.ui.graphics.SolidColor(theme.primary),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        prefs.saveWorkspaceCustomName(target.path, renameWsInput.trim())
                        showRenameWsDialog = null
                        Toast.makeText(context, "已更新项目名称", Toast.LENGTH_SHORT).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = theme.primary)
                ) {
                    Text("保存别名", color = Color.White)
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (prefs.getWorkspaceCustomName(target.path) != null) {
                        TextButton(
                            onClick = {
                                prefs.saveWorkspaceCustomName(target.path, null)
                                showRenameWsDialog = null
                                Toast.makeText(context, "已恢复项目默认名称", Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Text("恢复默认", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    TextButton(onClick = { showRenameWsDialog = null }) {
                        Text("取消", color = theme.textSecondary)
                    }
                }
            }
        )
    }

    // 弹窗 B：删除全部会话二次危险确认对话框 (对标 pi-web)
    val deleteTarget = showDeleteAllSessionsDialog
    if (deleteTarget != null) {
        val target = deleteTarget
        val projectSessions = remember(sessions, target) {
            sessions.filter {
                WorkspacePaths.samePath(it.workspacePath, target.path) ||
                    WorkspacePaths.samePath(it.cwd, target.path) ||
                    (it.projectRoot.isNullOrBlank() && it.cwd.isNullOrBlank() && it.projectKey.isNullOrBlank() && it.project == target.displayName)
            }
        }
        val runningSessions = remember(projectSessions) { projectSessions.filter { it.isLive } }
        val toDeleteSessions = remember(projectSessions) { projectSessions.filterNot { it.isLive } }

        AlertDialog(
            onDismissRequest = { showDeleteAllSessionsDialog = null },
            containerColor = theme.surfaceContainerLow,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("删除 ${target.displayName} 的全部会话", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error, fontSize = 15.sp)
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "此操作不可逆！置顶和已归档的历史会话均将被永久删除。",
                        fontSize = 12.sp,
                        color = theme.textPrimary
                    )
                    if (runningSessions.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = theme.success.copy(alpha = 0.12f),
                            border = BorderStroke(0.8.dp, theme.success.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "💡 正在运行中的 ${runningSessions.size} 个活跃会话会被完整保留。",
                                fontSize = 11.5.sp,
                                color = theme.success,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                    }
                    Text(
                        text = "即将永久删除 ${toDeleteSessions.size} 个会话。",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = theme.textMuted
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val count = toDeleteSessions.size
                        toDeleteSessions.forEach { s ->
                            onDeleteSession(s.id)
                        }
                        showDeleteAllSessionsDialog = null
                        Toast.makeText(context, "已删除 $count 个历史会话" + (if (runningSessions.isNotEmpty()) "，保留 ${runningSessions.size} 个运行中会话" else ""), Toast.LENGTH_SHORT).show()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text("确认删除 (${toDeleteSessions.size})", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteAllSessionsDialog = null }) {
                    Text("取消", color = theme.textSecondary)
                }
            }
        )
    }

    // 弹窗 C：查看与管理项目已归档会话弹窗
    val archiveTarget = showArchivedSessionsDialog
    if (archiveTarget != null) {
        val target = archiveTarget
        val archivedList = remember(sessions, target, archivedSessionIds) {
            sessions.filter {
                (
                    WorkspacePaths.samePath(it.workspacePath, target.path) ||
                        WorkspacePaths.samePath(it.cwd, target.path) ||
                        (it.projectRoot.isNullOrBlank() && it.cwd.isNullOrBlank() && it.projectKey.isNullOrBlank() && it.project == target.displayName)
                ) && archivedSessionIds.contains(it.id)
            }
        }

        AlertDialog(
            onDismissRequest = { showArchivedSessionsDialog = null },
            containerColor = theme.surfaceContainerLow,
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.FolderZip, contentDescription = null, tint = theme.featureThinking, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("${target.displayName} 已归档会话 (${archivedList.size})", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = theme.textPrimary)
                    }
                    IconButton(onClick = { showArchivedSessionsDialog = null }, modifier = Modifier.size(24.dp)) {
                        Icon(Icons.Default.Close, contentDescription = "关闭", modifier = Modifier.size(16.dp))
                    }
                }
            },
            text = {
                if (archivedList.isEmpty()) {
                    Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text("暂无归档会话", color = theme.textMuted, fontSize = 12.sp)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(archivedList, key = { it.id }) { s ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = theme.surfaceContainer,
                                border = BorderStroke(0.6.dp, theme.outline),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = s.name ?: s.id.take(8),
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                            color = theme.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "ID: ${s.id.take(12)}...",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = theme.textMuted,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 10.sp
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(6.dp))
                                    OutlinedButton(
                                        onClick = {
                                            onToggleArchiveSession(s.id)
                                            Toast.makeText(context, "已恢复会话「${s.name ?: s.id.take(6)}」", Toast.LENGTH_SHORT).show()
                                        },
                                        shape = RoundedCornerShape(6.dp),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier.height(26.dp)
                                    ) {
                                        Icon(Icons.Default.Unarchive, contentDescription = null, modifier = Modifier.size(11.dp))
                                        Spacer(modifier = Modifier.width(2.dp))
                                        Text("恢复", fontSize = 10.5.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showArchivedSessionsDialog = null }) {
                    Text("关闭", color = theme.primary)
                }
            }
        )
    }

        if (showAddWorkspaceDialog) {
        RemoteWorkspaceDialog(
            initialPath = selectedWorkspacePath,
            onBrowseRemoteDir = onBrowseRemoteDir,
            onDismiss = { showAddWorkspaceDialog = false },
            onConfirm = { targetPath, newFolderName, createIfMissing, startSessionNow ->
                coroutineScope.launch {
                    val result = onAddWorkspace(targetPath, newFolderName, createIfMissing)
                    result
                        .onSuccess { finalPath ->
                            selectWorkspace(finalPath)
                            showAddWorkspaceDialog = false
                            drawerState.close()
                            if (startSessionNow) {
                                onNewSessionClick(finalPath)
                            }
                        }
                        .onFailure { err ->
                            Toast.makeText(
                                context,
                                err.message ?: "添加工作区失败，请检查路径是否存在",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                }
            }
        )
    }

    // ✏️ 重命名会话对话框
    renamingSession?.let { sess ->
        AlertDialog(
            onDismissRequest = { renamingSession = null },
            title = { Text("重命名会话", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text(
                        "为任务设置易于辨识的备注名称：",
                        style = MaterialTheme.typography.bodySmall,
                        color = theme.textMuted
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = renameInputText,
                        onValueChange = { renameInputText = it },
                        singleLine = true,
                        placeholder = { Text(sess.displayTitle) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val clean = renameInputText.trim()
                        if (clean.isNotBlank()) {
                            onRenameSession(sess.id, clean)
                        }
                        renamingSession = null
                    }
                ) {
                    Text("保存", fontWeight = FontWeight.Bold, color = theme.primary)
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingSession = null }) {
                    Text("取消", color = theme.textSecondary)
                }
            }
        )
    }

    // 🗑️ 删除会话确认对话框
    deletingSession?.let { sess ->
        AlertDialog(
            onDismissRequest = { deletingSession = null },
            title = { Text("删除任务会话", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error) },
            text = {
                Text("确定要彻底删除任务「${customTitles[sess.id] ?: sess.displayTitle}」吗？\n删除后任务上下文与历史记录将无法恢复。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteSession(sess.id)
                        deletingSession = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("确认删除", color = Color.White, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { deletingSession = null }) {
                    Text("取消", color = theme.textSecondary)
                }
            }
        )
    }

    if (showConfirmDeleteAllArchived) {
        AlertDialog(
            onDismissRequest = { showConfirmDeleteAllArchived = false },
            containerColor = theme.surfaceContainerLow,
            title = { Text("清空已归档会话", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error) },
            text = { Text("确定要彻底删除全部 ${allArchivedSessions.size} 个已归档任务吗？\n删除后任务上下文与历史记录将无法恢复。") },
            confirmButton = {
                Button(
                    onClick = {
                        val ids = allArchivedSessions.map { it.id }
                        showConfirmDeleteAllArchived = false
                        ids.forEach { onDeleteSession(it) }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("确认清空", color = Color.White, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showConfirmDeleteAllArchived = false }) {
                    Text("取消", color = theme.textSecondary)
                }
            }
        )
    }
}

@Composable
private fun RemoteWorkspaceDialog(
    initialPath: String,
    onBrowseRemoteDir: suspend (String) -> RemoteBrowseData?,
    onDismiss: () -> Unit,
    onConfirm: (targetPath: String, newFolderName: String?, createIfMissing: Boolean, startSessionNow: Boolean) -> Unit
) {
    val theme = LocalAppTheme.current
    val scope = rememberCoroutineScope()
    var pathInput by remember { mutableStateOf(initialPath) }
    var newChildName by remember { mutableStateOf("") }
    var createIfMissing by remember { mutableStateOf(true) }
    var isBrowsing by remember { mutableStateOf(false) }
    var browseData by remember { mutableStateOf<RemoteBrowseData?>(null) }

    fun loadDirectory(dirPath: String) {
        scope.launch {
            isBrowsing = true
            val res = onBrowseRemoteDir(dirPath)
            if (res != null) {
                browseData = res
                if (res.currentPath.isNotBlank()) {
                    pathInput = res.currentPath
                }
            }
            isBrowsing = false
        }
    }

    LaunchedEffect(Unit) {
        loadDirectory(initialPath)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = theme.surfaceContainerLow,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Default.CreateNewFolder, contentDescription = null, tint = theme.primary, modifier = Modifier.size(18.dp))
                Text(
                    text = "添加 / 新建远程项目目录",
                    color = theme.textPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "可直接输入 PC 上的目标工程路径，或从下方远程目录列表中点击选择、新建子目录：",
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 11.sp,
                    color = theme.textSecondary
                )

                OutlinedTextField(
                    value = pathInput,
                    onValueChange = { pathInput = it },
                    label = { Text("远程工程目录路径", fontSize = 11.5.sp, color = theme.textSecondary, maxLines = 1, softWrap = false) },
                    placeholder = { Text("如 D:\\Projects\\my-app 或 ~/projects/app", fontSize = 11.5.sp, color = theme.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = theme.textPrimary),
                    singleLine = true,
                    trailingIcon = {
                        IconButton(onClick = { loadDirectory(pathInput) }) {
                            Icon(Icons.Default.FolderOpen, contentDescription = "浏览该路径", tint = theme.primary, modifier = Modifier.size(18.dp))
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = newChildName,
                    onValueChange = { newChildName = it },
                    label = { Text("在此路径下新建子文件夹 (选填)", fontSize = 11.5.sp, color = theme.textSecondary, maxLines = 1, softWrap = false) },
                    placeholder = { Text("如 new-feature-project", fontSize = 11.5.sp, color = theme.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = theme.textPrimary),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // 远程目录浏览器面板
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = theme.surfaceContainer,
                    border = BorderStroke(1.dp, theme.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "PC 远程目录浏览",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = theme.textSecondary,
                                fontSize = 11.sp
                            )
                            val parentPath = browseData?.parentPath
                            if (!parentPath.isNullOrBlank()) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = theme.surfaceContainerLow,
                                    border = BorderStroke(0.8.dp, theme.outline),
                                    modifier = Modifier.clickable { loadDirectory(parentPath) }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Icon(Icons.Default.ArrowUpward, contentDescription = null, modifier = Modifier.size(12.dp), tint = theme.primary)
                                        Text("上一级", fontSize = 10.5.sp, color = theme.primary, maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        if (isBrowsing) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(110.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = theme.primary)
                            }
                        } else {
                            val dirs = browseData?.directories.orEmpty()
                            if (dirs.isEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 14.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "可直接手动输入任意 PC 目录路径并自动创建",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = theme.textMuted,
                                        fontSize = 11.sp
                                    )
                                }
                            } else {
                                LazyColumn(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 150.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    items(dirs, key = { it.path }) { dirEntry ->
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = theme.surfaceContainerLow,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    pathInput = dirEntry.path
                                                    loadDirectory(dirEntry.path)
                                                }
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(15.dp), tint = theme.primary)
                                                Text(
                                                    text = dirEntry.name,
                                                    fontSize = 11.5.sp,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = theme.textPrimary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Icon(Icons.Default.ChevronRight, contentDescription = null, modifier = Modifier.size(14.dp), tint = theme.textMuted)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "若远程目录不存在则自动在 PC 上创建",
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 11.5.sp,
                        color = theme.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = createIfMissing,
                        onCheckedChange = { createIfMissing = it }
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = {
                        if (pathInput.isNotBlank()) {
                            onConfirm(pathInput.trim(), newChildName.trim().takeIf { it.isNotBlank() }, createIfMissing, false)
                        }
                    },
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, theme.outline),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text("仅添加目录", fontSize = 11.5.sp, color = theme.textPrimary, maxLines = 1, softWrap = false)
                }
                Button(
                    onClick = {
                        if (pathInput.isNotBlank()) {
                            onConfirm(pathInput.trim(), newChildName.trim().takeIf { it.isNotBlank() }, createIfMissing, true)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = theme.primary, contentColor = theme.onPrimary),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text("添加并新建任务", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = theme.textMuted, maxLines = 1, softWrap = false)
            }
        }
    )
}

/**
 * 会话正文命中卡片（服务端全文检索 GET /api/sessions/search）。
 *
 * 之前它被直接渲染在主列表上方的静态 Column 里：命中一多就把会话列表顶出屏幕，而且这块区域
 * 不消费垂直拖拽，手指在命中区上下滑时手势会落到 ModalNavigationDrawer 的横向拖拽识别上，
 * 表现成「滑动列表却打开了工作区左边栏」。现在作为主列表的首个 item，跟着列表一起滚。
 */
@Composable
private fun SessionSearchHitsCard(
    searchHits: List<SessionSearchHit>,
    isSearching: Boolean,
    onSessionClick: (Session) -> Unit,
    modifier: Modifier = Modifier
) {
    val theme = LocalAppTheme.current
    val shown = searchHits.take(20)
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = theme.surfaceContainerLow,
        border = BorderStroke(1.dp, theme.primary.copy(alpha = 0.3f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isSearching) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 1.6.dp,
                        color = theme.primary
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text(
                    text = if (isSearching) "正在检索全部会话正文…" else "正文命中 · ${searchHits.size} 条",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = theme.primary
                )
            }
            shown.forEach { hit ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSessionClick(hit.session) }
                        .padding(vertical = 5.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = hit.session.displayTitle,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = theme.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = hit.snippet,
                        fontSize = 10.5.sp,
                        color = theme.textMuted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (searchHits.size > shown.size) {
                Text(
                    text = "仅显示前 ${shown.size} 条（共 ${searchHits.size} 条命中）",
                    fontSize = 11.sp,
                    color = theme.textMuted
                )
            }
        }
    }
}

@Composable
private fun FilterPill(
    selected: Boolean,
    onClick: () -> Unit,
    label: String,
    activeColor: Color? = null,
    leadingIcon: (@Composable () -> Unit)? = null
) {
    val theme = LocalAppTheme.current
    val highlight = activeColor ?: theme.primary
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (selected) highlight.copy(alpha = 0.14f) else theme.surfaceContainerLow,
        border = BorderStroke(1.dp, if (selected) highlight.copy(alpha = 0.6f) else theme.outline),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            leadingIcon?.invoke()
            // 胶囊标签永远单行：折行会让整个胶囊变形，宁可整行横向滚动
            Text(
                text = label,
                fontSize = 11.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) highlight else theme.textSecondary,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip
            )
        }
    }
}

/**
 * 对标 pi-web SessionTree.tsx 的任务行卡片：
 * - 正在运行 (`session.isLive`)：左侧动态旋转圆弧 `PiWebRunningSpinner` + 右侧绿色 `运行中` 徽章 + 翠绿高亮边框
 * - 等待输入 (`session.awaitingInput`)：左侧琥珀色脉冲圆点 + 右侧 `等待确认` 徽章
 * - 已完成 (`!session.isLive`)：左侧已完成打勾图标 (`CheckCircle`) + 右侧相对时间
 *   （置顶区里改为显示它所属的项目名，与 pi-web 的置顶槽位一致）
 * - 卡片**不再**显示耗时 / token / 费用：pi-web 侧栏会话行没有这些读数，
 *   它们来自 `POST /api/sessions/stats`（服务端按会话文件逐个解析的重活）
 * - 支持置顶与自定义上下文取名展示
 */
@Composable
fun SessionCard(
    session: Session,
    isPinned: Boolean = false,
    isArchived: Boolean = false,
    isUnread: Boolean = false,
    customTitle: String? = null,
    onTogglePin: () -> Unit = {},
    onRename: () -> Unit = {},
    onFork: () -> Unit = {},
    onToggleArchive: () -> Unit = {},
    onToggleUnread: () -> Unit = {},
    onExport: () -> Unit = {},
    onDelete: () -> Unit = {},
    onClick: () -> Unit
) {
    val theme = LocalAppTheme.current
    var showMenu by remember { mutableStateOf(false) }
    val timeRaw = session.modified ?: session.created ?: ""
    // 右侧槽位的相对时间：1:1 对标 pi-web `Rg()`（刚刚 / N分 / N小时 / N天 / N周 / N个月 / N年）。
    // 旧实现把 UTC ISO 串按本地时区格式成 "MM-dd HH:mm"，既与 pi-web 不一致，也踩过时区；
    // 而卡片上曾经那行「耗时 · token · 费用」已整个删掉（侧栏会话行不显示统计读数）。
    val relativeTime = remember(timeRaw) { SessionTimeFormatting.formatRelative(timeRaw) }

    val isRunning = session.isLive
    val isAwaiting = session.awaitingInput
    val titleText = customTitle ?: session.displayTitle

    // 置顶不再用底色/描边强调（置顶本身已有「置顶」小徽章与图钉图标），
    // 只有「等待确认 / 运行中 / 未读」这类需要注意的状态才着色。
    val borderStroke = when {
        isAwaiting -> BorderStroke(1.dp, theme.warning.copy(alpha = 0.55f))
        isRunning -> BorderStroke(1.dp, theme.success.copy(alpha = 0.45f))
        isUnread -> BorderStroke(1.dp, theme.info.copy(alpha = 0.45f))
        else -> BorderStroke(1.dp, theme.outline)
    }

    val cardBg = when {
        isAwaiting -> theme.warning.copy(alpha = if (theme.isDark) 0.07f else 0.04f)
        isRunning -> theme.success.copy(alpha = if (theme.isDark) 0.06f else 0.03f)
        isUnread -> theme.info.copy(alpha = if (theme.isDark) 0.08f else 0.04f)
        else -> theme.surfaceContainerLow
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = cardBg,
        border = borderStroke,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // ── 左侧动态状态图标 (对标 pi-web SessionTree status slot) ──
                    when {
                        isAwaiting -> {
                            Surface(
                                modifier = Modifier.size(10.dp),
                                shape = CircleShape,
                                color = theme.warning
                            ) {}
                        }
                        isRunning -> {
                            PiWebRunningSpinner(
                                size = 14.dp,
                                color = theme.success,
                                strokeWidth = 2.dp
                            )
                        }
                        isUnread -> {
                            // 未读发光圆点 (1:1 对标 pi-web session-tree-unread)
                            Box(
                                modifier = Modifier.size(14.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Surface(
                                    modifier = Modifier.size(14.dp),
                                    shape = CircleShape,
                                    color = theme.info.copy(alpha = 0.22f)
                                ) {}
                                Surface(
                                    modifier = Modifier.size(6.5.dp),
                                    shape = CircleShape,
                                    color = theme.info
                                ) {}
                            }
                        }
                        else -> {
                            Icon(
                                imageVector = Icons.Outlined.CheckCircle,
                                contentDescription = "已完成",
                                modifier = Modifier.size(15.dp),
                                tint = theme.success.copy(alpha = 0.75f)
                            )
                        }
                    }

                    // 置顶不再额外挂彩色胶囊：置顶区里每张都是置顶，右侧小图钉足够表达
                    Text(
                        text = titleText,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = if (isRunning || isAwaiting) FontWeight.Bold else FontWeight.SemiBold,
                        color = theme.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    // ── 右侧状态徽章或时间 (对标 pi-web SessionTree meta column) ──
                    when {
                        isAwaiting -> {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = theme.warning.copy(alpha = 0.16f),
                                border = BorderStroke(0.5.dp, theme.warning.copy(alpha = 0.5f))
                            ) {
                                Text(
                                    text = "等待确认",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = theme.warning,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        isRunning -> {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = theme.success.copy(alpha = 0.15f),
                                border = BorderStroke(0.5.dp, theme.success.copy(alpha = 0.45f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = "运行中",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false,
                                        color = theme.success
                                    )
                                }
                            }
                        }
                        isUnread -> {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = theme.info.copy(alpha = 0.15f),
                                border = BorderStroke(0.5.dp, theme.info.copy(alpha = 0.45f))
                            ) {
                                Text(
                                    text = "未读",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false,
                                    color = theme.info,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        else -> {
                            // 对齐 pi-web 的右侧槽位：置顶区显示它所属的项目名，其余显示相对时间。
                            // （侧栏会话行只在这里放「状态 / 时间 / 项目名」，没有 token / 费用 / 耗时）
                            val slotText = if (isPinned) session.workspaceName else relativeTime
                            if (slotText.isNotBlank()) {
                                Text(
                                    text = slotText,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 10.5.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                    color = theme.textMuted,
                                    // 项目名可能很长（如 eldercare-agent-platform）：
                                    // 限个宽度，否则会把左侧标题挤成 "…"
                                    modifier = Modifier.widthIn(max = 96.dp)
                                )
                            }
                        }
                    }

                    if (isPinned) {
                        Icon(
                            imageVector = Icons.Default.PushPin,
                            contentDescription = "已置顶",
                            tint = theme.pinActive,
                            modifier = Modifier.size(14.dp)
                        )
                    }

                    Box {
                        IconButton(
                            onClick = { showMenu = true },
                            modifier = Modifier.size(24.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = "更多操作",
                                tint = theme.textSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }

                        DropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(if (isPinned) "取消置顶" else "置顶", style = MaterialTheme.typography.bodyMedium) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.PushPin,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = if (isPinned) theme.pinActive else theme.textSecondary
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    onTogglePin()
                                }
                            )

                            DropdownMenuItem(
                                text = { Text("重命名", style = MaterialTheme.typography.bodyMedium) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Edit,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = theme.textSecondary
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    onRename()
                                }
                            )

                            DropdownMenuItem(
                                text = { Text("分叉", style = MaterialTheme.typography.bodyMedium) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.AltRoute,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = theme.textSecondary
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    onFork()
                                }
                            )

                            DropdownMenuItem(
                                text = { Text("导出 HTML", style = MaterialTheme.typography.bodyMedium) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.FileDownload,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = theme.textSecondary
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    onExport()
                                }
                            )

                            DropdownMenuItem(
                                text = { Text(if (isUnread) "标为已读" else "标为未读", style = MaterialTheme.typography.bodyMedium) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (isUnread) Icons.Outlined.MarkChatRead else Icons.Outlined.MarkChatUnread,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = if (isUnread) theme.textSecondary else theme.info
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    onToggleUnread()
                                }
                            )

                            DropdownMenuItem(
                                text = { Text(if (isArchived) "取消归档" else "归档", style = MaterialTheme.typography.bodyMedium) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Archive,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = theme.textSecondary
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    onToggleArchive()
                                }
                            )

                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                            DropdownMenuItem(
                                text = { Text("删除...", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.DeleteOutline,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    onDelete()
                                }
                            )
                        }
                    }
                }
            }

            if (!session.firstMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = session.firstMessage.replace('\n', ' ').trim(),
                    style = MaterialTheme.typography.bodySmall,
                    color = theme.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 22.dp)
                )
            }
        }
    }
}


@Composable
private fun WorkspaceMenuActionItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String? = null,
    iconTint: Color = MaterialTheme.colorScheme.primary,
    titleColor: Color = LocalAppTheme.current.textPrimary,
    enabled: Boolean = true,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    val theme = LocalAppTheme.current
    Surface(
        shape = RoundedCornerShape(8.dp),
        // 禁用态用 surfaceContainer（sheet 底色是 surfaceContainerLow，旧写法几乎看不见）
        color = when {
            !enabled -> theme.surfaceContainer.copy(alpha = 0.6f)
            danger -> MaterialTheme.colorScheme.error.copy(alpha = 0.08f)
            else -> Color.Transparent
        },
        border = if (danger && enabled) {
            BorderStroke(0.6.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f))
        } else {
            null
        },
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.55f)
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) iconTint else theme.textMuted,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = if (enabled) titleColor else theme.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 10.5.sp,
                        lineHeight = 14.sp,
                        color = theme.textMuted,
                        // 中文说明在窄屏下 1 行装不下，放宽到 2 行，避免被截成半句
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}


