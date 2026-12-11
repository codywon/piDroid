package com.pi.app.ui.files

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pi.app.data.model.FileDirectoryListing
import com.pi.app.data.model.FileEntry
import com.pi.app.data.model.FileMeta
import com.pi.app.data.model.FilePlaybackSource
import com.pi.app.data.model.FileTextChunk
import com.pi.app.data.model.GitStatusResult
import com.pi.app.data.model.RemoteDirEntry
import com.pi.app.network.FileListParsing
import com.pi.app.ui.chat.ArtifactKind
import com.pi.app.ui.chat.ArtifactViewerFullScreen
import com.pi.app.ui.components.edgeSwipeBack
import com.pi.app.ui.theme.LocalAppTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * 独立全屏移动端文件管理器。
 *
 * 核心交互优化：
 * 1. 采用移动端最佳实践的层级导航式结构（点文件夹进入子目录，无缩进排版挤压）；
 * 2. 左上角返回键及边缘右滑手势：在子目录时平滑返回上一级，在根目录时退出文件管理器；
 * 3. 顶栏显示当前文件夹名称与绝对路径，并支持驱动器盘符（C:、D:、家目录）一键秒切；
 * 4. 具备全局文件搜索（150ms 实时防抖）、隐藏文件切换、长按快捷引用等完整能力。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FilesScreen(
    workspaceCwd: String,
    workspaceName: String,
    onBack: () -> Unit,
    onDownloadFile: (String) -> Unit,
    onOpenExternal: (String) -> Unit,
    onAtMention: (relativePath: String, isDir: Boolean) -> Unit = { _, _ -> },
    onLoadDirectory: suspend (String, Boolean) -> Result<FileDirectoryListing>,
    onSearchFiles: suspend (String, String) -> Result<List<com.pi.app.data.model.FileIndexMatch>>,
    /**
     * pi-web 0.22.0 的 `GET /api/file-index/browse`：搜索框里敲的是**路径**（`../x`、`D:/x`）
     * 时列该目录，而不是过滤项目索引。为 null 时不接这种搜索词（回到旧行为）。
     */
    onBrowsePath: (suspend (cwd: String, path: String) -> Result<com.pi.app.data.model.PathListing>)? = null,
    onLoadGitStatus: suspend (String) -> Result<GitStatusResult>,
    onLoadFileMeta: suspend (String) -> Result<FileMeta>,
    onLoadFileTextChunk: suspend (String, Long) -> Result<FileTextChunk>,
    onLoadFilePreviewHtml: suspend (String) -> Result<String>,
    onLoadFileBytes: suspend (String) -> Result<ByteArray>,
    onDownloadFileToCache: suspend (String) -> Result<File>,
    onResolveFileSource: (String) -> FilePlaybackSource?,
    onLoadDrives: (suspend () -> List<RemoteDirEntry>)? = null,
    onDirectoryChanged: ((String) -> Unit)? = null,
    /** pi-web 0.20.0 文件树写操作：新建文件夹 / 移动或重命名 / 永久删除 */
    onCreateFolder: (suspend (parentDir: String, name: String) -> Result<String>)? = null,
    onMoveEntry: (suspend (sourcePath: String, destinationDir: String, newName: String) -> Result<String>)? = null,
    onDeleteEntry: (suspend (targetPath: String) -> Result<Unit>)? = null,
    /**
     * pi-web 0.21.0 就地编辑（ADR 0009）：`POST /api/files/<path>?type=write`。
     * `base` 是打开时的 sha256；成功返回新的 sha256。为 null 时不出编辑入口。
     */
    onSaveFileText: (suspend (path: String, text: String, base: String) -> Result<String>)? = null,
    /**
     * 「浏览电脑文件」模式：起始目录只是**上次记住的位置**，不是边界，
     * 因此可以一直向上退到盘符根（如 `D:/`）才退出页面。
     */
    allowRoam: Boolean = false,
    modifier: Modifier = Modifier
) {
    val theme = LocalAppTheme.current
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val coroutineScope = rememberCoroutineScope()

    // 当前浏览路径及多级导航历史栈
    var currentPath by rememberSaveable(workspaceCwd) { mutableStateOf(workspaceCwd) }
    val navigationStack = remember(workspaceCwd) { mutableStateListOf<String>() }
    val mentionBasePath = workspaceCwd.ifBlank { currentPath }

    var showHidden by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var searchLoading by remember { mutableStateOf(false) }
    var searchResults by remember { mutableStateOf<List<SearchTreeNode>>(emptyList()) }
    var searchRefreshSeq by remember { mutableIntStateOf(0) }

    // 文件管理写操作弹窗状态（pi-web 0.20.0 mkdir / move / delete）
    var createFolderParent by remember { mutableStateOf<String?>(null) }
    var createFolderName by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<PendingFileManageTarget?>(null) }
    var renameName by remember { mutableStateOf("") }
    var moveTarget by remember { mutableStateOf<PendingFileManageTarget?>(null) }
    var moveDestination by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<PendingFileManageTarget?>(null) }
    var isFileManageBusy by remember { mutableStateOf(false) }

    var isDirectoryLoading by remember { mutableStateOf(true) }
    var directoryErrorMessage by remember { mutableStateOf<String?>(null) }
    var directoryEntries by remember { mutableStateOf<List<FileEntry>>(emptyList()) }
    var isTruncated by remember { mutableStateOf(false) }
    var gitStatus by remember { mutableStateOf<GitStatusResult?>(null) }
    var dirRequestSeq by remember { mutableIntStateOf(0) }

    // 驱动器盘符菜单状态
    var showDrivesMenu by remember { mutableStateOf(false) }
    var drivesList by remember { mutableStateOf<List<RemoteDirEntry>>(emptyList()) }

    // 预览相关状态
    var previewPath by remember { mutableStateOf<String?>(null) }
    var previewTitle by remember { mutableStateOf("") }
    var previewKind by remember { mutableStateOf(ArtifactKind.TEXT) }
    var previewMeta by remember { mutableStateOf<String?>(null) }
    var previewText by remember { mutableStateOf<String?>(null) }
    var previewImage by remember { mutableStateOf<ImageBitmap?>(null) }
    var previewPdfFile by remember { mutableStateOf<File?>(null) }
    var previewDocxHtml by remember { mutableStateOf<String?>(null) }
    var previewOffice by remember { mutableStateOf<OfficePreview?>(null) }
    var previewMessage by remember { mutableStateOf<String?>(null) }
    var previewRawMode by remember { mutableStateOf(false) }
    var isPreviewLoading by remember { mutableStateOf(false) }
    var isPreviewLoadingMore by remember { mutableStateOf(false) }
    var previewTruncated by remember { mutableStateOf(false) }
    var previewNextOffset by remember { mutableStateOf(0L) }
    var previewSizeBytes by remember { mutableStateOf(0L) }
    var previewRequestSeq by remember { mutableIntStateOf(0) }
    // 就地编辑（pi-web 0.21.0 / ADR 0009）：是否可写由首块的 `edit` 决定，基线哈希保存时原样回传
    var previewEdit by remember { mutableStateOf<com.pi.app.data.model.FileTextEdit?>(null) }
    var previewRawText by remember { mutableStateOf<String?>(null) }
    var editBaseSha by remember { mutableStateOf("") }
    var editorOpen by remember { mutableStateOf(false) }
    var editorText by remember { mutableStateOf("") }
    var editorMessage by remember { mutableStateOf<String?>(null) }
    var isSavingEdit by remember { mutableStateOf(false) }

    fun closePreview() {
        previewRequestSeq += 1
        previewPath = null
        previewText = null
        previewImage = null
        previewPdfFile = null
        previewDocxHtml = null
        previewOffice = null
        previewMessage = null
        isPreviewLoading = false
        isPreviewLoadingMore = false
        previewEdit = null
        previewRawText = null
        editBaseSha = ""
        editorOpen = false
        editorMessage = null
    }

    // 判断当前是否还能向上退回父级目录。
    // 工作区浏览（allowRoam=false）不得越过工作区；电脑文件浏览（allowRoam=true）
    // 一直可以退到 `parentPath() == null`（盘符根 / POSIX 根 / UNC 共享根）为止。
    val parentOfCurrent = remember(currentPath) { FileListParsing.parentPath(currentPath) }
    val canStepUp = parentOfCurrent != null &&
        (allowRoam || !currentPath.equals(workspaceCwd, ignoreCase = true))
    val canGoUp = navigationStack.isNotEmpty() || canStepUp

    // 统一处理返回操作（预览 -> 搜索 -> 上一级 -> 退出页面）
    fun handleBack() {
        if (previewPath != null) {
            closePreview()
        } else if (searchOpen) {
            searchOpen = false
            searchQuery = ""
        } else if (navigationStack.isNotEmpty()) {
            val prev = navigationStack.removeAt(navigationStack.lastIndex)
            currentPath = prev
            onDirectoryChanged?.invoke(prev)
        } else if (canStepUp && parentOfCurrent != null) {
            currentPath = parentOfCurrent
            onDirectoryChanged?.invoke(parentOfCurrent)
        } else {
            onBack()
        }
    }

    // 监听系统物理/手势返回键
    BackHandler { handleBack() }

    // 载入当前目录内容
    fun loadCurrentDirectory() {
        val reqSeq = ++dirRequestSeq
        isDirectoryLoading = true
        directoryErrorMessage = null
        coroutineScope.launch {
            val gitRes = onLoadGitStatus(currentPath)
            if (reqSeq != dirRequestSeq) return@launch
            gitStatus = gitRes.getOrNull()

            val dirRes = onLoadDirectory(currentPath, showHidden)
            if (reqSeq != dirRequestSeq) return@launch
            dirRes.onSuccess { listing ->
                val (capped, truncated) = FileTreeState.filterAndCapEntries(listing.entries, showHidden)
                directoryEntries = capped
                isTruncated = truncated
            }.onFailure { err ->
                directoryErrorMessage = err.message ?: "加载目录失败"
                directoryEntries = emptyList()
            }
            isDirectoryLoading = false
        }
    }

    LaunchedEffect(currentPath, showHidden) {
        loadCurrentDirectory()
    }

    // 搜索输入防抖
    LaunchedEffect(searchQuery, searchOpen, currentPath, searchRefreshSeq) {
        if (!searchOpen || searchQuery.trim().isEmpty()) {
            searchResults = emptyList()
            searchLoading = false
            return@LaunchedEffect
        }
        searchLoading = true
        delay(150)
        val query = searchQuery.trim()
        if (onBrowsePath != null && FileListParsing.isOutsideCwdPathQuery(query)) {
            // 点名目录：让服务端列真实目录（索引里没有 cwd 以外的文件），
            // 再把 `../x` 这类相对路径解成绝对路径，点击/预览/引用才能直接用。
            onBrowsePath(currentPath, query)
                .onSuccess { listing ->
                    searchResults = listing.entries.map { entry ->
                        SearchTreeNode(
                            name = entry.path.replace('\\', '/').trimEnd('/').substringAfterLast('/'),
                            path = FileListParsing.resolvePathQuery(currentPath, entry.path),
                            isDir = entry.isDir
                        )
                    }
                }
                .onFailure {
                    searchResults = emptyList()
                }
            searchLoading = false
            return@LaunchedEffect
        }
        val res = onSearchFiles(currentPath, query)
        res.onSuccess { matches ->
            val paths = matches.map { it.path }
            searchResults = FileTreeState.buildSearchTree(paths)
        }.onFailure {
            searchResults = emptyList()
        }
        searchLoading = false
    }

    fun openFilePreview(absPath: String) {
        val reqSeq = ++previewRequestSeq
        previewPath = absPath
        previewTitle = FileListParsing.displayName(absPath)
        previewText = null
        previewImage = null
        previewPdfFile = null
        previewDocxHtml = null
        previewOffice = null
        previewMessage = null
        previewRawMode = false
        previewNextOffset = 0L
        previewSizeBytes = 0L
        previewTruncated = false
        isPreviewLoadingMore = false
        isPreviewLoading = true
        previewEdit = null
        previewRawText = null
        editBaseSha = ""
        // 故意不动 editorOpen / editorMessage：文件看门狗（?type=watch）会在编辑期间触发重新加载，
        // 那里若顺手关掉编辑器，用户正在敲的正文会凭空消失。编辑器只由用户自己关。

        coroutineScope.launch {
            val dataSource = object : FilePreviewDataSource {
                override suspend fun getFileMeta(path: String) = onLoadFileMeta(path)
                override suspend fun getFileTextChunk(path: String, offset: Long) = onLoadFileTextChunk(path, offset)
                override suspend fun getFilePreviewHtml(path: String) = onLoadFilePreviewHtml(path)
                override suspend fun getFileBytes(path: String) = onLoadFileBytes(path)
                override suspend fun downloadFileToCache(path: String) = onDownloadFileToCache(path)
            }
            val data = RemoteFilePreviewLoader.load(absPath, dataSource)
            if (reqSeq != previewRequestSeq) return@launch
            previewTitle = data.title
            previewKind = data.kind
            previewMeta = data.metaLabel
            previewDocxHtml = data.docxHtml
            previewOffice = data.officePreview
            previewMessage = data.message
            previewNextOffset = data.nextOffset
            previewTruncated = data.truncated
            previewSizeBytes = data.sizeBytes
            previewPdfFile = data.pdfFile
            previewText = data.text
            previewEdit = data.edit
            previewRawText = data.rawText
            editBaseSha = data.edit?.sha256.orEmpty()

            data.imageBytes?.let { bytes ->
                val (decodedImg, dims) = com.pi.app.ui.components.decodeFullImagePreview(bytes)
                if (reqSeq != previewRequestSeq) return@launch
                previewImage = decodedImg
                if (decodedImg != null && dims.isNotBlank()) {
                    previewMeta = if (previewMeta.isNullOrBlank()) dims else "$previewMeta · $dims"
                }
                if (previewImage == null && previewMessage == null) {
                    previewMessage = "图片解码失败（可能过大或格式不支持）"
                }
            }
            isPreviewLoading = false
        }
    }

    fun loadMorePreviewText() {
        val path = previewPath ?: return
        if (isPreviewLoadingMore || !previewTruncated) return
        val reqSeq = previewRequestSeq
        isPreviewLoadingMore = true
        coroutineScope.launch {
            val res = onLoadFileTextChunk(path, previewNextOffset)
            if (reqSeq != previewRequestSeq || previewPath != path) return@launch
            res
                .onSuccess { chunk ->
                    previewText = (previewText ?: "") + chunk.content
                    previewNextOffset = chunk.nextOffset
                    previewTruncated = chunk.truncated
                    if (chunk.size > 0L) previewSizeBytes = chunk.size
                }
                .onFailure { err ->
                    Toast.makeText(context, "加载更多失败: ${err.message}", Toast.LENGTH_SHORT).show()
                }
            isPreviewLoadingMore = false
        }
    }

    // Git 变更与目录状态映射
    val gitChangesByPath = remember(gitStatus) {
        gitStatus?.files?.associateBy { it.filePath.replace('\\', '/') } ?: emptyMap()
    }
    val changedDirectories = remember(gitStatus, currentPath) {
        val files = gitStatus?.files?.map { it.filePath } ?: emptyList()
        FileTreeState.calculateChangedDirectoryPaths(files, currentPath)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            // 左边缘右滑返回：挂在根容器上（不叠透明热区），点击事件照常下发给顶栏返回按钮
            .then(if (previewPath == null) Modifier.edgeSwipeBack(onSwipeBack = { handleBack() }) else Modifier)
    ) {
        Scaffold(
            containerColor = theme.background,
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            val dirDisplayName = remember(currentPath) {
                                FileListParsing.displayName(currentPath).ifBlank { currentPath }
                            }
                            Text(
                                text = dirDisplayName,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = theme.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = currentPath,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = theme.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = { handleBack() },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = if (canGoUp) "返回上一级" else "退出文件管理器",
                                tint = theme.textPrimary
                            )
                        }
                    },
                    actions = {
                        // 1. 搜索按钮
                        IconButton(onClick = {
                            searchOpen = !searchOpen
                            if (!searchOpen) searchQuery = ""
                        }) {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = "搜索当前目录",
                                tint = if (searchOpen) theme.primary else theme.textMuted
                            )
                        }

                        // 1.5 新建文件夹（pi-web 0.20.0 mkdir）
                        if (onCreateFolder != null) {
                            IconButton(onClick = {
                                createFolderParent = currentPath
                                createFolderName = ""
                            }) {
                                Icon(
                                    imageVector = Icons.Default.CreateNewFolder,
                                    contentDescription = "新建文件夹",
                                    tint = theme.textMuted
                                )
                            }
                        }

                        // 2. 磁盘驱动器快速切换菜单
                        if (onLoadDrives != null) {
                            Box {
                                IconButton(onClick = {
                                    coroutineScope.launch {
                                        drivesList = onLoadDrives()
                                        showDrivesMenu = true
                                    }
                                }) {
                                    Icon(
                                        imageVector = Icons.Default.Storage,
                                        contentDescription = "切换磁盘",
                                        tint = theme.textMuted
                                    )
                                }
                                DropdownMenu(
                                    expanded = showDrivesMenu,
                                    onDismissRequest = { showDrivesMenu = false },
                                    modifier = Modifier.background(theme.surfaceContainer)
                                ) {
                                    Text(
                                        text = "切换磁盘盘符",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = theme.textMuted,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                                    )
                                    drivesList.forEach { drive ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = drive.name.ifBlank { drive.path },
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 13.sp,
                                                    color = theme.textPrimary
                                                )
                                            },
                                            onClick = {
                                                showDrivesMenu = false
                                                navigationStack.clear()
                                                currentPath = drive.path
                                                onDirectoryChanged?.invoke(drive.path)
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        // 3. 隐藏文件开关
                        IconButton(onClick = { showHidden = !showHidden }) {
                            Icon(
                                imageVector = if (showHidden) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                                contentDescription = "显示隐藏文件",
                                tint = if (showHidden) theme.primary else theme.textMuted
                            )
                        }

                        // 4. 刷新
                        IconButton(onClick = { loadCurrentDirectory() }) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "刷新",
                                tint = theme.textMuted
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = theme.surfaceContainer)
                )
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                Column(
                    modifier = Modifier.fillMaxSize()
                ) {
                // 搜索输入栏
                if (searchOpen) {
                    Surface(
                        color = theme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                                .background(theme.surfaceContainer, RoundedCornerShape(8.dp))
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = null,
                                tint = theme.textMuted,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            BasicTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                singleLine = true,
                                cursorBrush = SolidColor(theme.primary),
                                textStyle = androidx.compose.ui.text.TextStyle(
                                    color = theme.textPrimary,
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace
                                ),
                                modifier = Modifier.weight(1f)
                            )
                            if (searchQuery.isNotEmpty()) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "清除",
                                    tint = theme.textMuted,
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clickable { searchQuery = "" }
                                )
                            }
                        }
                    }
                }

                // Git 变更统计
                gitStatus?.let { gs ->
                    if (gs.files.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(theme.surfaceContainerLow)
                                .padding(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = "${gs.files.size} 项变更",
                                color = theme.textSecondary,
                                fontSize = 11.5.sp
                            )
                            Text(
                                text = "+${gs.additions}",
                                color = theme.success,
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(
                                text = "-${gs.deletions}",
                                color = MaterialTheme.colorScheme.error,
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }

                // 内容呈现
                when {
                    isDirectoryLoading -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = theme.primary)
                        }
                    }
                    directoryErrorMessage != null -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(
                                    text = directoryErrorMessage.orEmpty(),
                                    color = MaterialTheme.colorScheme.error,
                                    fontSize = 13.5.sp
                                )
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = theme.surfaceContainer,
                                    modifier = Modifier.clickable { loadCurrentDirectory() }
                                ) {
                                    Text("重试", color = theme.primary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 13.sp)
                                }
                            }
                        }
                    }
                    searchOpen && searchQuery.trim().isNotEmpty() -> {
                        if (searchLoading) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(strokeWidth = 2.dp, color = theme.primary, modifier = Modifier.size(24.dp))
                            }
                        } else if (searchResults.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(text = "未找到匹配文件", color = theme.textMuted, fontSize = 13.sp)
                            }
                        } else {
                            LazyColumn(modifier = Modifier.fillMaxSize()) {
                                fun renderSearchNode(node: SearchTreeNode, depth: Int) {
                                    // 路径浏览的结果已经是绝对路径（`../x` 已解开），不能再拼当前目录
                                    val fullPath = if (FileListParsing.isAbsolutePath(node.path)) {
                                        node.path.replace('\\', '/')
                                    } else {
                                        FileListParsing.joinPath(currentPath, node.path)
                                    }
                                    item(key = "search:$fullPath") {
                                        val entry = FileEntry(name = node.name, isDir = node.isDir)
                                        FileRow(
                                            entry = entry,
                                            depth = depth,
                                            fullPath = fullPath,
                                            isExpanded = true,
                                            isLoading = false,
                                            gitChange = gitChangesByPath[fullPath],
                                            containsGitChanges = changedDirectories.contains(fullPath),
                                            onClick = {
                                                if (node.isDir) {
                                                    navigationStack.add(currentPath)
                                                    currentPath = fullPath
                                                    searchOpen = false
                                                    searchQuery = ""
                                                    onDirectoryChanged?.invoke(fullPath)
                                                } else {
                                                    openFilePreview(fullPath)
                                                }
                                            },
                                            onPreview = { openFilePreview(fullPath) },
                                            onDownload = { onDownloadFile(fullPath) },
                                            onOpenExternal = { onOpenExternal(fullPath) },
                                            onCopyPath = {
                                                clipboardManager.setText(AnnotatedString(fullPath))
                                                Toast.makeText(context, "已复制路径", Toast.LENGTH_SHORT).show()
                                            },
                                            onAtMention = {
                                                val rel = FileListParsing.relativePath(fullPath, mentionBasePath)
                                                onAtMention(rel, node.isDir)
                                            },
                                            onCreateSubfolder = if (node.isDir && onCreateFolder != null) {
                                                {
                                                    createFolderParent = fullPath
                                                    createFolderName = ""
                                                }
                                            } else null,
                                            onRename = if (onMoveEntry != null) {
                                                {
                                                    renameTarget = PendingFileManageTarget(fullPath, node.name, node.isDir)
                                                    renameName = node.name
                                                }
                                            } else null,
                                            onMove = if (onMoveEntry != null) {
                                                {
                                                    moveTarget = PendingFileManageTarget(fullPath, node.name, node.isDir)
                                                    moveDestination = FileListParsing.parentPath(fullPath) ?: currentPath
                                                }
                                            } else null,
                                            onDelete = if (onDeleteEntry != null) {
                                                {
                                                    deleteTarget = PendingFileManageTarget(fullPath, node.name, node.isDir)
                                                }
                                            } else null
                                        )
                                    }
                                    for (child in node.children) {
                                        renderSearchNode(child, depth + 1)
                                    }
                                }

                                for (rootNode in searchResults) {
                                    renderSearchNode(rootNode, 0)
                                }
                            }
                        }
                    }
                    else -> {
                        // 单级层级浏览视图（干净清爽，杜绝多层深缩进）
                        LazyColumn(modifier = Modifier.fillMaxSize()) {
                            // 1. 若有上一级，列表顶首展示 [.. 返回上一级]
                            if (canGoUp && parentOfCurrent != null) {
                                item(key = ".._parent_up") {
                                    ParentDirectoryRow(
                                        parentPath = parentOfCurrent,
                                        onClick = { handleBack() }
                                    )
                                }
                            }

                            // 2. 文件夹和文件列表
                            if (directoryEntries.isEmpty()) {
                                item(key = "empty_dir_notice") {
                                    EmptyDirectoryRow(depth = 0)
                                }
                            } else {
                                items(
                                    items = directoryEntries,
                                    key = { it.name },
                                    contentType = { if (it.isDir) "dir" else "file" }
                                ) { entry ->
                                    val fullPath = FileListParsing.joinPath(currentPath, entry.name)
                                    FileRow(
                                        entry = entry,
                                        depth = 0,
                                        fullPath = fullPath,
                                        isExpanded = false,
                                        isLoading = false,
                                        gitChange = gitChangesByPath[fullPath],
                                        containsGitChanges = changedDirectories.contains(fullPath),
                                        onClick = {
                                            if (entry.isDir) {
                                                // 导航进入子目录！
                                                navigationStack.add(currentPath)
                                                currentPath = fullPath
                                                onDirectoryChanged?.invoke(fullPath)
                                            } else {
                                                openFilePreview(fullPath)
                                            }
                                        },
                                        onPreview = { openFilePreview(fullPath) },
                                        onDownload = { onDownloadFile(fullPath) },
                                        onOpenExternal = { onOpenExternal(fullPath) },
                                        onCopyPath = {
                                            clipboardManager.setText(AnnotatedString(fullPath))
                                            Toast.makeText(context, "已复制路径", Toast.LENGTH_SHORT).show()
                                        },
                                        onAtMention = {
                                            val rel = FileListParsing.relativePath(fullPath, mentionBasePath)
                                            onAtMention(rel, entry.isDir)
                                        },
                                        onCreateSubfolder = if (entry.isDir && onCreateFolder != null) {
                                            {
                                                createFolderParent = fullPath
                                                createFolderName = ""
                                            }
                                        } else null,
                                        onRename = if (onMoveEntry != null) {
                                            {
                                                renameTarget = PendingFileManageTarget(fullPath, entry.name, entry.isDir)
                                                renameName = entry.name
                                            }
                                        } else null,
                                        onMove = if (onMoveEntry != null) {
                                            {
                                                moveTarget = PendingFileManageTarget(fullPath, entry.name, entry.isDir)
                                                moveDestination = currentPath
                                            }
                                        } else null,
                                        onDelete = if (onDeleteEntry != null) {
                                            {
                                                deleteTarget = PendingFileManageTarget(fullPath, entry.name, entry.isDir)
                                            }
                                        } else null
                                    )
                                }
                            }

                            if (isTruncated) {
                                item(key = "truncated_notice") {
                                    TruncatedNoticeRow(depth = 0)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

        // 全屏文件查看器覆盖层（与 Scaffold 平级覆盖整个屏幕）
        val activePreviewPath = previewPath
        if (activePreviewPath != null) {
            ArtifactViewerFullScreen(
                title = previewTitle,
                path = activePreviewPath,
                meta = previewMeta,
                kind = previewKind,
                text = previewText,
                image = previewImage,
                pdfFile = previewPdfFile,
                docxHtml = previewDocxHtml,
                officePreview = previewOffice,
                message = previewMessage,
                rawMode = previewRawMode,
                isLoading = isPreviewLoading,
                isLoadingMore = isPreviewLoadingMore,
                truncated = previewTruncated,
                nextOffset = previewNextOffset,
                sizeBytes = previewSizeBytes,
                isOpeningExternally = false,
                sessionCwd = mentionBasePath,
                onResolveMediaSource = { p -> onResolveFileSource(p) },
                onDownloadMediaToCache = onDownloadFileToCache,
                onBack = { closePreview() },
                onToggleRawMode = { raw -> previewRawMode = raw },
                onLoadMore = { loadMorePreviewText() },
                canEdit = previewEdit?.editable == true && !previewTruncated &&
                    previewRawText != null && onSaveFileText != null,
                onStartEdit = {
                    val body = previewRawText
                    if (body != null && editBaseSha.isNotBlank()) {
                        editorText = body
                        editorMessage = null
                        editorOpen = true
                    }
                },
                onOpenExternal = { onOpenExternal(activePreviewPath) },
                onReload = { openFilePreview(activePreviewPath) },
                onOpenLink = { href, baseDir ->
                    val resolved = com.pi.app.ui.components.FileLinks.resolveLocalFileHref(href, baseDir)
                    if (resolved != null) {
                        openFilePreview(resolved)
                    } else if (com.pi.app.ui.components.FileLinks.isWebUrl(href)) {
                        runCatching {
                            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(href)))
                        }
                    }
                },
                onCopyText = { value ->
                    clipboardManager.setText(AnnotatedString(value))
                    Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                },
                onAtMention = { rel ->
                    onAtMention(rel, false)
                },
                onDownloadFile = { p ->
                    onDownloadFile(p)
                }
            )
        }

        // 就地编辑覆盖层（pi-web 0.21.0 / ADR 0009）：保存时把打开时拿到的 sha256 原样回传，
        // 磁盘上已被模型改过就 409，由服务端说了算。
        if (editorOpen && previewPath != null && onSaveFileText != null) {
            FileTextEditorOverlay(
                title = previewTitle,
                path = previewPath!!,
                initialText = editorText,
                isSaving = isSavingEdit,
                message = editorMessage,
                onCancel = { if (!isSavingEdit) editorOpen = false },
                onSave = { text ->
                    val target = previewPath
                    if (target != null && !isSavingEdit) {
                        isSavingEdit = true
                        editorMessage = null
                        coroutineScope.launch {
                            onSaveFileText(target, text, editBaseSha)
                                .onSuccess { newSha ->
                                    editBaseSha = newSha
                                    editorText = text
                                    editorOpen = false
                                    Toast.makeText(context, "已保存", Toast.LENGTH_SHORT).show()
                                    // 重新拉一次：BOM 与换行由服务端决定，界面以磁盘上的内容为准
                                    openFilePreview(target)
                                }
                                .onFailure { err ->
                                    editorMessage = err.message ?: "保存失败"
                                }
                            isSavingEdit = false
                        }
                    }
                }
            )
        }

        // 新建文件夹弹窗
        val activeCreateParent = createFolderParent
        if (activeCreateParent != null && onCreateFolder != null) {
            val createErr = if (createFolderName.isNotEmpty()) FileManageValidator.validateEntryName(createFolderName) else null
            AlertDialog(
                onDismissRequest = { if (!isFileManageBusy) createFolderParent = null },
                containerColor = theme.surfaceContainer,
                title = { Text("新建文件夹", color = theme.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = activeCreateParent,
                            color = theme.textMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        OutlinedTextField(
                            value = createFolderName,
                            onValueChange = { createFolderName = it },
                            singleLine = true,
                            enabled = !isFileManageBusy,
                            placeholder = { Text("文件夹名称", fontSize = 13.sp) },
                            isError = createErr != null,
                            supportingText = if (createErr != null) {
                                { Text(createErr, color = MaterialTheme.colorScheme.error, fontSize = 11.sp) }
                            } else null,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !isFileManageBusy && FileManageValidator.validateEntryName(createFolderName) == null,
                        onClick = {
                            val name = createFolderName.trim()
                            isFileManageBusy = true
                            coroutineScope.launch {
                                val res = onCreateFolder(activeCreateParent, name)
                                isFileManageBusy = false
                                res.onSuccess {
                                    createFolderParent = null
                                    Toast.makeText(context, "已创建文件夹: $name", Toast.LENGTH_SHORT).show()
                                    loadCurrentDirectory()
                                    if (searchOpen) searchRefreshSeq += 1
                                }.onFailure { err ->
                                    Toast.makeText(context, "创建失败: ${err.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    ) {
                        Text(if (isFileManageBusy) "创建中…" else "创建", color = theme.primary)
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !isFileManageBusy,
                        onClick = { createFolderParent = null }
                    ) {
                        Text("取消", color = theme.textMuted)
                    }
                }
            )
        }

        // 重命名弹窗
        val activeRename = renameTarget
        if (activeRename != null && onMoveEntry != null) {
            val renameErr = if (renameName.isNotEmpty()) FileManageValidator.validateEntryName(renameName) else null
            AlertDialog(
                onDismissRequest = { if (!isFileManageBusy) renameTarget = null },
                containerColor = theme.surfaceContainer,
                title = {
                    Text(
                        text = if (activeRename.isDir) "重命名文件夹" else "重命名文件",
                        color = theme.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                },
                text = {
                    OutlinedTextField(
                        value = renameName,
                        onValueChange = { renameName = it },
                        singleLine = true,
                        enabled = !isFileManageBusy,
                        placeholder = { Text("新名称", fontSize = 13.sp) },
                        isError = renameErr != null,
                        supportingText = if (renameErr != null) {
                            { Text(renameErr, color = MaterialTheme.colorScheme.error, fontSize = 11.sp) }
                        } else null,
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                confirmButton = {
                    TextButton(
                        enabled = !isFileManageBusy && FileManageValidator.validateEntryName(renameName) == null,
                        onClick = {
                            val trimmed = renameName.trim()
                            if (trimmed == activeRename.name) {
                                renameTarget = null
                            } else {
                                val parentDir = FileListParsing.parentPath(activeRename.path) ?: currentPath
                                isFileManageBusy = true
                                coroutineScope.launch {
                                    val res = onMoveEntry(activeRename.path, parentDir, trimmed)
                                    isFileManageBusy = false
                                    res.onSuccess {
                                        renameTarget = null
                                        Toast.makeText(context, "已重命名为: $trimmed", Toast.LENGTH_SHORT).show()
                                        loadCurrentDirectory()
                                        if (searchOpen) searchRefreshSeq += 1
                                    }.onFailure { err ->
                                        Toast.makeText(context, "重命名失败: ${err.message}", Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        }
                    ) {
                        Text(if (isFileManageBusy) "保存中…" else "确定", color = theme.primary)
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !isFileManageBusy,
                        onClick = { renameTarget = null }
                    ) {
                        Text("取消", color = theme.textMuted)
                    }
                }
            )
        }

        // 移动到弹窗
        val activeMove = moveTarget
        if (activeMove != null && onMoveEntry != null) {
            val moveErr = FileManageValidator.validateMove(
                sourcePath = activeMove.path,
                sourceIsDir = activeMove.isDir,
                destinationDir = moveDestination,
                newName = activeMove.name
            )
            val quickDestinations = remember(currentPath, parentOfCurrent, canStepUp, directoryEntries, activeMove) {
                buildList<Pair<String, String>> {
                    if (canStepUp && parentOfCurrent != null) {
                        add(".. 上一级" to parentOfCurrent)
                    }
                    directoryEntries
                        .filter { it.isDir && !it.isOutsideLink && !FileManageValidator.isGitName(it.name) }
                        .forEach { dir ->
                            val dirPath = FileListParsing.joinPath(currentPath, dir.name)
                            if (!dirPath.equals(activeMove.path, ignoreCase = true)) {
                                add(dir.name to dirPath)
                            }
                        }
                }
            }
            AlertDialog(
                onDismissRequest = { if (!isFileManageBusy) moveTarget = null },
                containerColor = theme.surfaceContainer,
                title = {
                    Text(
                        text = "移动到",
                        color = theme.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = activeMove.name,
                            color = theme.textPrimary,
                            fontSize = 12.5.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (quickDestinations.isNotEmpty()) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                            ) {
                                quickDestinations.forEach { (label, destPath) ->
                                    val selected = moveDestination.trim().equals(destPath, ignoreCase = true)
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = if (selected) theme.primary.copy(alpha = 0.16f) else theme.surfaceContainerLow,
                                        border = BorderStroke(
                                            1.dp,
                                            if (selected) theme.primary else theme.outline
                                        ),
                                        modifier = Modifier.clickable(enabled = !isFileManageBusy) {
                                            moveDestination = destPath
                                        }
                                    ) {
                                        Text(
                                            text = label,
                                            color = if (selected) theme.primary else theme.textPrimary,
                                            fontSize = 11.5.sp,
                                            fontFamily = FontFamily.Monospace,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                        OutlinedTextField(
                            value = moveDestination,
                            onValueChange = { moveDestination = it },
                            singleLine = true,
                            enabled = !isFileManageBusy,
                            placeholder = { Text("目标文件夹绝对路径", fontSize = 12.5.sp) },
                            isError = moveErr != null,
                            supportingText = if (moveErr != null) {
                                { Text(moveErr, color = MaterialTheme.colorScheme.error, fontSize = 11.sp) }
                            } else null,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !isFileManageBusy && moveErr == null,
                        onClick = {
                            val dest = moveDestination.trim()
                            isFileManageBusy = true
                            coroutineScope.launch {
                                val res = onMoveEntry(activeMove.path, dest, activeMove.name)
                                isFileManageBusy = false
                                res.onSuccess {
                                    moveTarget = null
                                    Toast.makeText(context, "已移动 ${activeMove.name}", Toast.LENGTH_SHORT).show()
                                    loadCurrentDirectory()
                                    if (searchOpen) searchRefreshSeq += 1
                                }.onFailure { err ->
                                    Toast.makeText(context, "移动失败: ${err.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    ) {
                        Text(if (isFileManageBusy) "移动中…" else "移动", color = theme.primary)
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !isFileManageBusy,
                        onClick = { moveTarget = null }
                    ) {
                        Text("取消", color = theme.textMuted)
                    }
                }
            )
        }

        // 永久删除确认弹窗
        val activeDelete = deleteTarget
        if (activeDelete != null && onDeleteEntry != null) {
            AlertDialog(
                onDismissRequest = { if (!isFileManageBusy) deleteTarget = null },
                containerColor = theme.surfaceContainer,
                title = {
                    Text(
                        text = if (activeDelete.isDir) "删除文件夹" else "删除文件",
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = activeDelete.name,
                            color = theme.textPrimary,
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = if (activeDelete.isDir) {
                                "将永久删除该文件夹及其全部内容，无法从回收站恢复。"
                            } else {
                                "将永久删除该文件，无法从回收站恢复。"
                            },
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 12.sp
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !isFileManageBusy,
                        onClick = {
                            isFileManageBusy = true
                            coroutineScope.launch {
                                val res = onDeleteEntry(activeDelete.path)
                                isFileManageBusy = false
                                res.onSuccess {
                                    deleteTarget = null
                                    Toast.makeText(context, "已删除 ${activeDelete.name}", Toast.LENGTH_SHORT).show()
                                    loadCurrentDirectory()
                                    if (searchOpen) searchRefreshSeq += 1
                                }.onFailure { err ->
                                    Toast.makeText(context, "删除失败: ${err.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    ) {
                        Text(
                            text = if (isFileManageBusy) "删除中…" else "永久删除",
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !isFileManageBusy,
                        onClick = { deleteTarget = null }
                    ) {
                        Text("取消", color = theme.textMuted)
                    }
                }
            )
        }
    }
}

private data class PendingFileManageTarget(
    val path: String,
    val name: String,
    val isDir: Boolean
)

/**
 * 列表顶部 ".. (返回上一级)" 导航行项。
 */
@Composable
internal fun ParentDirectoryRow(
    parentPath: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val theme = LocalAppTheme.current
    Surface(
        color = androidx.compose.ui.graphics.Color.Transparent,
        modifier = modifier
            .fillMaxWidth()
            .clickable { onClick() }
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .padding(horizontal = 14.dp)
        ) {
            Icon(
                imageVector = Icons.Default.ArrowUpward,
                contentDescription = null,
                tint = theme.primary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = ".. (返回上一级)",
                color = theme.primary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f)
            )
            val parentName = FileListParsing.displayName(parentPath).ifBlank { parentPath }
            Text(
                text = parentName,
                color = theme.textMuted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}


