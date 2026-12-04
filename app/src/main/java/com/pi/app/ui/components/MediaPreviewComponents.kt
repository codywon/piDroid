package com.pi.app.ui.components

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.util.LruCache
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import com.pi.app.ui.chat.widgetTokens
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.pi.app.data.model.MediaAttachment
import com.pi.app.data.model.MediaKind
import com.pi.app.data.model.MediaLoadPolicy
import com.pi.app.network.AuthScope
import com.pi.app.ui.theme.LocalAppTheme
import com.pi.app.ui.theme.ThemePalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * 提供当前网关连接上下文，以便在工具卡片或 Markdown 中直接按路径加载远程工作区图片/PDF/SVG
 */
data class MediaGatewayConfig(
    val serverUrl: String = "",
    val authToken: String = "",
    val cwd: String = "",
    /**
     * 图片字节的磁盘池根目录（一般传 `context.cacheDir`）。
     *
     * 不传就是「只用内存池」——预览/测试场景够用，但真机上进程一结束就得全量重下，
     * 所以 MainActivity 会显式带上。
     */
    val diskCacheDir: File? = null
)

val LocalMediaGatewayConfig = compositionLocalOf { MediaGatewayConfig() }

/**
 * 不可信 SVG 的清洗正则。
 *
 * 提到顶层的原因：它们在 `remember(svgContent)` 里执行，同一份 SVG 只会跑一次，
 * 收益有限；真正的原因是这三个模式**固定不变**，内联写法把一个纯编译产物变成了
 * 藏在渲染代码里的字面量，安全审查时不好集中看。行为完全不变（仍是正则过滤，
 * 只能当纵深防御：真正的边界是 `SvgWebViewCanvas` 里的一次性 CSP nonce —— 浏览器会
 * 拒绝执行任何没有本次 nonce 的脚本与事件处理器，正则是否被绕过都不影响这一层。
 * 不可信输入永远不应该指望一串正则可以“清洗干净”。
 */
private val SVG_SCRIPT_TAG = Regex("(?i)<script\\b[^>]*>[\\s\\S]*?</script>")
private val SVG_SCRIPT_SELF_CLOSING = Regex("(?i)<script\\b[^>]*/>")
private val SVG_EVENT_HANDLER_ATTR = Regex("(?i)\\s+on[a-z]+\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s>]+)")

/**
 * 聊天页列表区域的可见视口（窗口坐标）。
 *
 * 卡片用它判断自己有没有「进过屏幕」：没进过就只画一个文件名占位、不发请求。
 * 一个回合的过程组在列表里是**单个 item**，展开时组内几十张图会在同一帧全部组合出来，
 * 光靠 LazyColumn 的可见性涋不住——必须让卡片自己看坐标。
 */
class MediaViewportState {
    var rect: Rect? by mutableStateOf(null)
        internal set
}

val LocalMediaViewport = compositionLocalOf { null as MediaViewportState? }

private object MediaByteCache {
    /** 内存池按**字节**计容量：旧实现按项数计（32 项 × 单张 15MB 最坏≈480MB）。 */
    private val byteCache = object : LruCache<String, ByteArray>(MediaLoadPolicy.MEMORY_CACHE_MAX_BYTES) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }
    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    /**
     * 同时在飞的图片请求上限。
     *
     * 网关大多经 Cloudflare 隧道，一屏十几张同时拉只会互相拖慢、把正文与事件流也排到后面；
     * OkHttp 默认每 host 允许 5，这里再收紧到 3。
     */
    private val networkPermits = Semaphore(3)

    /** 真正发请求取字节（受并发闸门约束）。
     *
     * [gatewayServerUrl] 必须是用户配置的网关地址，**不能**默认空字符串：
     * 这里会拒绝向网关以外的 host 附带 Bearer Token。原因是这个函数接收的 url 可能是
     * Markdown 里的任意外链图片（`![](https://图床/x.png)`），而网关 Token 等于「伴侣 PC
     * 的全权凭据」（能执行命令、读写文件）——旧实现无条件附加，任何图床都能接管用户电脑。
     */
    suspend fun fetchBytes(url: String, gatewayServerUrl: String, authToken: String): ByteArray? =
        networkPermits.withPermit {
            val request = runCatching {
                val reqBuilder = Request.Builder().url(url).get()
                if (authToken.isNotBlank() && AuthScope.shouldAttachToken(gatewayServerUrl, url)) {
                    reqBuilder.header("Authorization", "Bearer ${authToken.trim()}")
                }
                reqBuilder.build()
            }.getOrElse { return@withPermit null }
            val call = httpClient.newCall(request)
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = runCatching {
                            response.use { resp ->
                                if (!resp.isSuccessful) return@use null
                                val body = resp.body ?: return@use null
                                val maxBytes = MediaLoadPolicy.MAX_DISK_ENTRY_BYTES
                                val contentLength = body.contentLength()
                                if (contentLength > maxBytes) return@use null
                                val out = ByteArrayOutputStream(
                                    if (contentLength in 1..maxBytes) contentLength.toInt() else 8 * 1024
                                )
                                val buf = ByteArray(8 * 1024)
                                var total = 0
                                body.byteStream().use { input ->
                                    while (true) {
                                        val read = input.read(buf)
                                        if (read < 0) break
                                        total += read
                                        if (total > maxBytes) return@use null
                                        out.write(buf, 0, read)
                                    }
                                }
                                out.toByteArray().takeIf { it.isNotEmpty() }
                            }
                        }.getOrNull()
                        if (cont.isActive) cont.resume(result)
                    }
                })
            }
        }

    /** 磁盘池目录：`<cacheDir>/media-bytes/<sha1>`，系统可随时回收。 */
    private fun diskDir(root: File?): File? {
        root ?: return null
        val dir = File(root, "media-bytes")
        if (!dir.exists() && !dir.mkdirs()) return null
        return dir
    }

    fun get(key: String): ByteArray? = byteCache.get(key)

    fun put(key: String, bytes: ByteArray) {
        // 单张比整个池还大的图不入池（否则一放进去就把其他图全挤掉）
        if (bytes.isNotEmpty() && bytes.size <= MediaLoadPolicy.MEMORY_CACHE_MAX_BYTES) {
            byteCache.put(key, bytes)
        }
    }

    /** 命中磁盘时刷新 mtime，让淘汰策略近似 LRU。 */
    fun getDisk(root: File?, diskKey: String): ByteArray? {
        if (diskKey.isEmpty()) return null
        val dir = diskDir(root) ?: return null
        val file = File(dir, diskKey)
        if (!file.isFile || file.length() <= 0L) return null
        return runCatching {
            val bytes = file.readBytes()
            if (bytes.isEmpty()) {
                file.delete()
                null
            } else {
                file.setLastModified(System.currentTimeMillis())
                bytes
            }
        }.getOrNull()
    }

    private val diskWriteCounter = java.util.concurrent.atomic.AtomicInteger()

    fun putDisk(root: File?, diskKey: String, bytes: ByteArray) {
        if (diskKey.isEmpty() || bytes.isEmpty()) return
        if (bytes.size > MediaLoadPolicy.MAX_DISK_ENTRY_BYTES) return
        val dir = diskDir(root) ?: return
        runCatching {
            val target = File(dir, diskKey)
            // 同一张图可能被两张卡片并发拉取：tmp 名带纳秒，避免互相踩踏后把已存在的 target 删掉
            val tmp = File(dir, "$diskKey.${System.nanoTime()}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                tmp.delete()
            }
            // 每 8 次写入修剪一次，避免每次写盘都遍历目录
            if (diskWriteCounter.incrementAndGet() % 8 == 0) prune(dir)
        }
    }

    /** 超过池上限就按 mtime 从最旧开始删（仅清理 60s 以上陈旧 `.tmp` 残留，避免删掉并发写入中的临时文件）。 */
    fun prune(dir: File) {
        runCatching {
            val now = System.currentTimeMillis()
            val files = dir.listFiles()?.filter { it.isFile } ?: return
            files.filter { it.name.endsWith(".tmp") && now - it.lastModified() > 60_000L }
                .forEach { it.delete() }
            var total = files.filter { !it.name.endsWith(".tmp") }.sumOf { it.length() }
            if (total <= MediaLoadPolicy.DISK_CACHE_MAX_BYTES) return
            for (file in files.filter { !it.name.endsWith(".tmp") }.sortedBy { it.lastModified() }) {
                if (total <= MediaLoadPolicy.DISK_CACHE_MAX_BYTES) break
                total -= file.length()
                file.delete()
            }
        }
    }
}

/**
 * 解析并加载 MediaAttachment 的原始字节。
 *
 * 取数优先级：内存池 → 磁盘池 → Base64 内联 → data URI → 远端（工作区文件路径 / 延迟图 URL）。
 * 拿到字节同时写回两层池，所以同一张图在一次会话里最多只下载一次。
 */
suspend fun resolveMediaBytes(
    attachment: MediaAttachment,
    gateway: MediaGatewayConfig
): ByteArray? = withContext(Dispatchers.IO) {
    val memoryKey = buildString {
        append(attachment.id)
        append("|")
        append(attachment.filePath ?: "")
        append("|")
        append(attachment.dataBase64?.take(64) ?: "")
    }
    MediaByteCache.get(memoryKey)?.let { return@withContext it }

    // 磁盘 key 按「内容位置」算，不按 attachment.id（后者是随机 UUID，每次解析快照都会变，
    // 拿它当磁盘 key 等于每次冷启动全量重下）。
    val diskKey = MediaLoadPolicy.diskKey(
        attachmentId = attachment.id,
        filePath = attachment.filePath,
        url = attachment.url,
        dataBase64 = attachment.dataBase64
    )
    MediaByteCache.getDisk(gateway.diskCacheDir, diskKey)?.let { cached ->
        MediaByteCache.put(memoryKey, cached)
        return@withContext cached
    }

    fun deliver(bytes: ByteArray): ByteArray {
        MediaByteCache.put(memoryKey, bytes)
        MediaByteCache.putDisk(gateway.diskCacheDir, diskKey, bytes)
        return bytes
    }

    // 1. Base64 数据直接解码
    val b64 = attachment.dataBase64?.trim()
    if (!b64.isNullOrBlank()) {
        try {
            val cleanB64 = b64.substringAfter("base64,", b64).replace("\n", "").replace("\r", "").trim()
            val decoded = Base64.decode(cleanB64, Base64.DEFAULT)
            if (decoded != null && decoded.isNotEmpty()) {
                return@withContext deliver(decoded)
            }
        } catch (_: Exception) {}
    }

    // 2. data:... URI 解码
    val pathOrUrl = attachment.filePath?.trim() ?: ""
    if (pathOrUrl.startsWith("data:")) {
        try {
            if (pathOrUrl.contains(";base64,")) {
                val clean = pathOrUrl.substringAfter(";base64,").trim()
                val decoded = Base64.decode(clean, Base64.DEFAULT)
                if (decoded != null && decoded.isNotEmpty()) {
                    return@withContext deliver(decoded)
                }
            } else {
                val rawPayload = java.net.URLDecoder.decode(pathOrUrl.substringAfter(","), "UTF-8")
                val bytes = rawPayload.toByteArray(Charsets.UTF_8)
                return@withContext deliver(bytes)
            }
        } catch (_: Exception) {}
    }

    // 3. 远端：先试工作区文件路径（网关的 `/api/files/raw` 直接 sendFile，最便宜），
    //    再试 pi-web 的延迟图 URL（`source.url`）——那条要整份读会话文件，只当傅底。
    val candidateUrls = mutableListOf<String>()
    if (pathOrUrl.isNotBlank()) {
        // pi 在 Windows 上经常把路径写成 Git Bash 形态（`/d/...`），
        // 网关/pi-web 都不认，先还原成 `D:/...` 再请求。
        val resolvedPath = FileLinks.normalizeMsysDrivePath(pathOrUrl, gateway.cwd)
        if (resolvedPath.startsWith("http://") || resolvedPath.startsWith("https://")) {
            candidateUrls.add(resolvedPath)
        } else if (gateway.serverUrl.isNotBlank()) {
            val base = gateway.serverUrl.trim().trimEnd('/')
            val encPath = URLEncoder.encode(resolvedPath, "UTF-8")
            val encCwd = URLEncoder.encode(gateway.cwd, "UTF-8")
            candidateUrls.add("$base/api/files/raw?path=$encPath&cwd=$encCwd")
            val encodedSegments = com.pi.app.network.FileListParsing.encodeFilePath(resolvedPath)
            if (encodedSegments.isNotEmpty()) {
                candidateUrls.add("$base/api/files/$encodedSegments?type=download")
            }
            if (!resolvedPath.startsWith("/")) {
                candidateUrls.add("$base/$resolvedPath")
            }
        }
    }
    val deferredUrl = attachment.url?.trim()
    if (!deferredUrl.isNullOrBlank()) {
        MediaLoadPolicy.absoluteUrl(gateway.serverUrl, deferredUrl)?.let { candidateUrls.add(it) }
    }

    for (url in candidateUrls.distinct()) {
        // 外链图片（模型输出的公网图床、README 里的远程图片）只能裸取：
        // 是否附带 Token 由 [AuthScope] 按 host 判定，不在这里假定「都是网关」。
        val bytes = MediaByteCache.fetchBytes(url, gateway.serverUrl, gateway.authToken)
        if (bytes != null && bytes.isNotEmpty()) {
            return@withContext deliver(bytes)
        }
    }

    null
}

/**
 * 「这张卡片是否已经进过视口」。一旦进过就永久为真（滚动来回不会反复取消/重发请求）。
 *
 * 返回的 Modifier 必须挂在这张卡片最外层的可测量节点上，否则拿不到坐标。
 * 未提供 [LocalMediaViewport]（单独预览 / 全屏查看器 / 测试）时一律视为可见。
 */
@Composable
private fun rememberMediaVisibility(): Pair<Boolean, Modifier> {
    val viewport = LocalMediaViewport.current
    // everVisible 一旦为真就不再回退（滚动来回不反复取消/重发请求）
    var everVisible by remember(viewport) { mutableStateOf(viewport == null) }
    var myBounds by remember(viewport) { mutableStateOf<Rect?>(null) }
    val viewportRect = viewport?.rect

    val density = LocalDensity.current
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    // 上下各预留约 0.6 屏：滚动手感优先，进屏前就开始拉
    val prefetchPx = remember(density, screenHeightDp) {
        with(density) { (screenHeightDp.coerceAtLeast(600) * 0.6f).dp.toPx() }
    }

    // 不能只靠 onGloballyPositioned 里一次性判断：首帧里列表视口（viewport.rect）往往还没写给卡片，
    // 那一次回调就白过了，卡片会永远停在占位。所以两边都当状态，任一变化就重新判一次。
    LaunchedEffect(viewportRect, myBounds) {
        if (everVisible) return@LaunchedEffect
        val rect = viewportRect ?: return@LaunchedEffect
        val bounds = myBounds ?: return@LaunchedEffect
        if (bounds.bottom >= rect.top - prefetchPx && bounds.top <= rect.bottom + prefetchPx) {
            everVisible = true
        }
    }

    val gate = if (everVisible) {
        Modifier
    } else {
        Modifier.onGloballyPositioned { coordinates ->
            myBounds = coordinates.boundsInWindow()
        }
    }
    return everVisible to gate
}

/**
 * 计算大图全屏预览的目标长边像素。
 */
internal fun decodeTargetLongEdgePx(density: Density, screenWidthDp: Int, screenHeightDp: Int): Int {
    val longDp = maxOf(screenWidthDp, screenHeightDp)
    val longPx = if (longDp > 0) with(density) { longDp.dp.toPx().toInt() } else 0
    return (longPx * MediaLoadPolicy.DECODE_TARGET_SCREEN_FACTOR)
        .takeIf { it > 0 } ?: MediaLoadPolicy.FALLBACK_DECODE_TARGET_PX
}

/**
 * 按目标长边降采样解码：`inSampleSize` 取 2 的幂，解码后长边不超过目标值。
 * 旧实现是全尺寸 `decodeByteArray`：一张 4000×3000 的 CAD 出图要占≈48MB 堆内存，
 * 而卡片最大只显示 260dp。
 */
internal fun decodeSampledImage(bytes: ByteArray, maxLongEdgePx: Int): Pair<ImageBitmap, String>? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val options = BitmapFactory.Options().apply {
        inSampleSize = MediaLoadPolicy.sampleSizeFor(bounds.outWidth, bounds.outHeight, maxLongEdgePx)
    }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    return bitmap.asImageBitmap() to "${bitmap.width}×${bitmap.height}"
}

/**
 * 全屏大图安全解码（完全对标 pi-web 原图高清呈现）。
 *
 * 覆盖常见 4K 截图与设计图（<= 4096px）：保持 1:1 原画质不压缩（inSampleSize = 1），
 * 杜绝双指放大时的像素模糊发虚；
 * 仅对 >4096px 的超大长图进行按 2 的幂次安全降采样，防止极端 Native 内存溢出。
 * 同时返回原始图片尺寸字串（例如 "3840×2160"），供顶栏对齐 pi-web naturalSize 展示。
 */
internal fun decodeFullImagePreview(
    bytes: ByteArray,
    maxLongEdgePx: Int = MediaLoadPolicy.FULLSCREEN_DECODE_TARGET_PX
): Pair<ImageBitmap?, String> {
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val origW = bounds.outWidth
        val origH = bounds.outHeight
        val dimLabel = if (origW > 0 && origH > 0) "${origW}×${origH}" else ""

        val options = BitmapFactory.Options().apply {
            inSampleSize = MediaLoadPolicy.sampleSizeFor(origW, origH, maxLongEdgePx)
            inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return Pair(null, dimLabel)
        bitmap.asImageBitmap() to dimLabel
    }.getOrElse { null to "" }
}

/**
 * 多媒体附件画廊列表：渲染工具输出或消息中包含的所有图片、SVG、PDF、脑图附件
 */
@Composable
fun MediaAttachmentGallery(
    mediaList: List<MediaAttachment>,
    modifier: Modifier = Modifier,
    inToolCard: Boolean = false
) {
    if (mediaList.isEmpty()) return
    var activeFullscreenItem by remember { mutableStateOf<MediaAttachment?>(null) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        mediaList.forEach { item ->
            MediaAttachmentCard(
                attachment = item,
                inToolCard = inToolCard,
                onOpenFullscreen = { activeFullscreenItem = item }
            )
        }
    }

    activeFullscreenItem?.let { item ->
        FullscreenMediaLightboxDialog(
            attachment = item,
            onDismiss = { activeFullscreenItem = null }
        )
    }
}

@Composable
fun MediaAttachmentCard(
    attachment: MediaAttachment,
    inToolCard: Boolean = false,
    onOpenFullscreen: () -> Unit
) {
    when (attachment.kind) {
        MediaKind.IMAGE -> ImageThumbnailCard(
            attachment = attachment,
            inToolCard = inToolCard,
            onClick = onOpenFullscreen
        )
        MediaKind.SVG -> SvgPreviewCard(
            attachment = attachment,
            onOpenFullscreen = onOpenFullscreen
        )
        MediaKind.PDF -> PdfThumbnailCard(
            attachment = attachment,
            onOpenFullscreen = onOpenFullscreen
        )
        MediaKind.DIAGRAM -> {
            MermaidDiagramCard(
                code = attachment.rawContent ?: "",
                language = "mermaid"
            )
        }
    }
}

/**
 * 1:1 复刻 pi-web 的图片缩略图渲染组件：
 * - 在 read xxx.png 工具卡片内：直接居中展示高清缩略图，带悬停角标，点击全屏查看并支持双指缩放
 * - 在普通消息内：带精致边框与文件名标题栏
 */
@Composable
private fun ImageThumbnailCard(
    attachment: MediaAttachment,
    inToolCard: Boolean,
    onClick: () -> Unit
) {
    val theme = LocalAppTheme.current
    val gateway = LocalMediaGatewayConfig.current
    // 缩略图只在 ≤260dp 的框里显示，没必要按原图解码：目标长边取屏幕宽的 2 倍（2 倍屏仍清晰）。
    val density = LocalDensity.current
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val targetLongEdgePx = remember(density, screenWidthDp) {
        if (screenWidthDp > 0) {
            with(density) {
                (screenWidthDp.dp.toPx() * MediaLoadPolicy.DECODE_TARGET_SCREEN_FACTOR).toInt()
            }
        } else {
            MediaLoadPolicy.FALLBACK_DECODE_TARGET_PX
        }
    }
    // 只有「进过视口」才真的去取字节：一个回合展开时组内几十张图会同时组合，
    // 不拦的话它们会在同一帧全部排队请求（详见 rememberMediaVisibility）。
    val (visible, gateModifier) = rememberMediaVisibility()
    var imageBitmap by remember(attachment.id, attachment.dataBase64, attachment.filePath, attachment.url, gateway) {
        mutableStateOf<ImageBitmap?>(null)
    }
    var resolutionLabel by remember { mutableStateOf<String?>(null) }
    var isLoading by remember { mutableStateOf(false) }

    LaunchedEffect(visible, attachment.id, attachment.dataBase64, attachment.filePath, attachment.url, gateway) {
        if (!visible) return@LaunchedEffect
        isLoading = true
        val bytes = resolveMediaBytes(attachment, gateway)
        if (bytes != null && bytes.isNotEmpty()) {
            val decoded = withContext(Dispatchers.IO) {
                try {
                    decodeSampledImage(bytes, targetLongEdgePx)
                } catch (_: Exception) {
                    null
                }
            }
            if (decoded != null) {
                imageBitmap = decoded.first
                resolutionLabel = decoded.second
            }
        }
        isLoading = false
    }

    val containerBg = if (inToolCard) {
        Color.Transparent
    } else {
        theme.surfaceContainerLow
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerBg,
        border = if (inToolCard) null else BorderStroke(0.8.dp, theme.outline.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .then(gateModifier)
            .clickable(enabled = imageBitmap != null) { onClick() }
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(if (inToolCard) 4.dp else 8.dp),
            contentAlignment = Alignment.Center
        ) {
            when {
                imageBitmap != null -> {
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            bitmap = imageBitmap!!,
                            contentDescription = attachment.title.ifBlank { "图片预览" },
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 90.dp, max = 260.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .border(BorderStroke(0.8.dp, theme.outline.copy(alpha = 0.35f)), RoundedCornerShape(8.dp))
                        )
                    }
                }
                isLoading -> {
                    Row(
                        modifier = Modifier.padding(vertical = 18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = theme.primary
                        )
                        Text(
                            text = "正在加载图像 ${attachment.title}...",
                            fontSize = 11.5.sp,
                            color = theme.textSecondary
                        )
                    }
                }
                // 未进视口 / 取不到字节：都退化成一行文件名占位（不转圈、不发请求）
                else -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(theme.surfaceContainer.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Image,
                            contentDescription = null,
                            tint = theme.textMuted,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = attachment.filePath ?: attachment.title.ifBlank { "图像文件" },
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = theme.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/**
 * SVG 矢量图内联预览卡片 + 源码切换 + 全屏查看
 */
@Composable
fun SvgPreviewCard(
    attachment: MediaAttachment,
    onOpenFullscreen: () -> Unit
) {
    val theme = LocalAppTheme.current
    val context = LocalContext.current
    val gateway = LocalMediaGatewayConfig.current
    var svgMarkup by remember(attachment.id, attachment.rawContent, attachment.dataBase64, attachment.filePath) {
        mutableStateOf(attachment.rawContent ?: "")
    }
    var showRawCode by remember(attachment.id, attachment.rawContent, attachment.dataBase64, attachment.filePath) {
        mutableStateOf(false)
    }

    LaunchedEffect(attachment.id, attachment.rawContent, attachment.dataBase64, attachment.filePath, gateway) {
        if (svgMarkup.isBlank()) {
            val bytes = resolveMediaBytes(attachment, gateway)
            if (bytes != null && bytes.isNotEmpty()) {
                svgMarkup = String(bytes, Charsets.UTF_8)
            }
        }
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = theme.surfaceContainerLow,
        border = BorderStroke(1.dp, theme.outline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(theme.surfaceContainer)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.Polyline,
                        contentDescription = null,
                        tint = theme.primary,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = attachment.title.ifBlank { "SVG 矢量图" },
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = theme.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = theme.primary.copy(alpha = 0.14f),
                        modifier = Modifier.clickable { showRawCode = !showRawCode }
                    ) {
                        Text(
                            text = if (showRawCode) "图形预览" else "源码",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = theme.primary,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = theme.surfaceContainerHigh,
                        modifier = Modifier.clickable(enabled = svgMarkup.isNotBlank()) { onOpenFullscreen() }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.OpenInFull,
                                contentDescription = "全屏查看",
                                tint = theme.textPrimary,
                                modifier = Modifier.size(11.dp)
                            )
                            Text("全屏", fontSize = 10.sp, color = theme.textPrimary)
                        }
                    }
                    IconButton(
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("svg", svgMarkup))
                        },
                        modifier = Modifier.size(20.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "复制 SVG",
                            tint = theme.textMuted,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                }
            }

            if (showRawCode) {
                Text(
                    text = svgMarkup,
                    style = TextStyle(
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = theme.textPrimary,
                        lineHeight = 15.5.sp
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(10.dp)
                )
            } else if (svgMarkup.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        // pi 画的流程图往往比插图高：给到 300dp（点开还能全屏缩放），
                        // 否则 SVG 会被 CSS 的 max-height 压成一条窄带看不清文字
                        .heightIn(min = 120.dp, max = 300.dp)
                        .padding(8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    SvgWebViewCanvas(
                        svgContent = svgMarkup,
                        enableZoom = false,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(260.dp)
                    )
                    // 透明全尺寸点击拦截层：原生 WebView 会拦截 AndroidView 触控事件，导致点击图面无法打开全屏
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .clickable { onOpenFullscreen() }
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("正在加载 SVG 矢量图...", fontSize = 11.5.sp, color = theme.textMuted)
                }
            }
        }
    }
}

/**
 * 对将要嵌入 HTML 模板的 SVG 片段做闭合防御：
 * 补全未闭合的 `<!-- ... -->` 注释及未闭合的 `<style>` / `<script>` / `<title>` / `<svg>`，
 * 避免畸形或截断的 SVG 吞没后续控制元素与内联缩放 `<script>`。
 */
internal fun closeDanglingSvgMarkup(svg: String): String {
    var i = 0
    val len = svg.length
    var inComment = false
    var rawTextTag: String? = null // "script" | "style" | "title"
    var rawTagHeadOpen = false
    var svgDepth = 0
    var svgHeadOpen = false

    while (i < len) {
        if (inComment) {
            if (svg.startsWith("-->", i)) {
                inComment = false
                i += 3
            } else {
                i++
            }
            continue
        }

        if (rawTextTag != null) {
            if (rawTagHeadOpen) {
                val c = svg[i]
                if (c == '"' || c == '\'') {
                    val closeQ = svg.indexOf(c, i + 1)
                    i = if (closeQ >= 0) closeQ + 1 else len
                    continue
                }
                if (c == '/' && i + 1 < len && svg[i + 1] == '>') {
                    rawTextTag = null
                    rawTagHeadOpen = false
                    i += 2
                    continue
                }
                if (c == '>') {
                    rawTagHeadOpen = false
                }
                i++
                continue
            } else {
                val closeTag = "</$rawTextTag>"
                if (svg.regionMatches(i, closeTag, 0, closeTag.length, ignoreCase = true)) {
                    rawTextTag = null
                    i += closeTag.length
                } else {
                    i++
                }
                continue
            }
        }

        if (svgHeadOpen) {
            val c = svg[i]
            if (c == '"' || c == '\'') {
                val closeQ = svg.indexOf(c, i + 1)
                i = if (closeQ >= 0) closeQ + 1 else len
                continue
            }
            if (c == '/' && i + 1 < len && svg[i + 1] == '>') {
                if (svgDepth > 0) svgDepth--
                svgHeadOpen = false
                i += 2
                continue
            }
            if (c == '>') {
                svgHeadOpen = false
            }
            i++
            continue
        }

        if (svg.startsWith("<!--", i)) {
            inComment = true
            i += 4
            continue
        }

        if (svg[i] == '<') {
            val matchedRaw = listOf("script", "style", "title").firstOrNull { tag ->
                svg.regionMatches(i + 1, tag, 0, tag.length, ignoreCase = true) &&
                    (i + 1 + tag.length == len || svg[i + 1 + tag.length].isWhitespace() ||
                        svg[i + 1 + tag.length] == '>' || svg[i + 1 + tag.length] == '/')
            }
            if (matchedRaw != null) {
                rawTextTag = matchedRaw
                rawTagHeadOpen = true
                i += 1 + matchedRaw.length
                continue
            }
            if (svg.regionMatches(i + 1, "svg", 0, 3, ignoreCase = true) &&
                (i + 4 == len || svg[i + 4].isWhitespace() || svg[i + 4] == '>' || svg[i + 4] == '/')
            ) {
                svgDepth++
                svgHeadOpen = true
                i += 4
                continue
            }
            if (svg.regionMatches(i + 1, "/svg>", 0, 5, ignoreCase = true)) {
                if (svgDepth > 0) svgDepth--
                i += 6
                continue
            }
        }
        i++
    }

    if (!inComment && rawTextTag == null && !rawTagHeadOpen && !svgHeadOpen && svgDepth == 0) {
        return svg
    }

    return buildString(svg.length + 32) {
        append(svg)
        if (inComment) append(" -->")
        if (rawTextTag != null) {
            if (rawTagHeadOpen) append('>')
            append("</").append(rawTextTag).append('>')
        }
        if (svgHeadOpen) append('>')
        repeat(svgDepth) { append("</svg>") }
    }
}

/**
 * 构建 SVG 在 WebView 中的渲染 HTML。
 *
 * 抽为独立函数以便纯 JVM 单元测试覆盖手势逻辑与安全沙箱约束（CSP nonce、脚本标签防护）。
 */
internal fun buildSvgHtml(
    cleanSvg: String,
    isDark: Boolean,
    enableZoom: Boolean,
    scriptNonce: String
): String {
    val safeSvg = closeDanglingSvgMarkup(cleanSvg)
    val cspMeta =
        """<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src data: blob:; script-src 'nonce-$scriptNonce'">"""
    val bgHex = if (isDark) "#14161F" else "#F8FAFC"
    val fgHex = if (isDark) "#E2E8F0" else "#1E293B"
    val tokens = widgetTokens(isDark)

    return if (!enableZoom) {
        """
        <!DOCTYPE html>
        <html>
        <head>
        <meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=no">
        $cspMeta
        <style>
          $tokens
          html, body {
            margin: 0; padding: 8px;
            background: $bgHex; color: $fgHex;
            display: flex; align-items: center; justify-content: center;
            min-height: calc(100vh - 16px);
            box-sizing: border-box;
          }
          svg { display: block; width: 100%; height: auto; max-height: 92vh; }
        </style>
        </head>
        <body>$safeSvg</body>
        </html>
        """.trimIndent()
    } else {
        val badgeBg = if (isDark) "rgba(30, 41, 59, 0.85)" else "rgba(241, 245, 249, 0.85)"
        val badgeBorder = if (isDark) "rgba(148, 163, 184, 0.3)" else "rgba(148, 163, 184, 0.4)"
        val badgeFg = if (isDark) "#94A3B8" else "#64748B"
        """
        <!DOCTYPE html>
        <html>
        <head>
        <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
        $cspMeta
        <style>
          $tokens
          * { box-sizing: border-box; }
          html, body {
            margin: 0; padding: 0; width: 100%; height: 100%;
            overflow: hidden; background: $bgHex; color: $fgHex;
            touch-action: none; -webkit-touch-callout: none;
            -webkit-user-select: none; user-select: none;
          }
          #container {
            width: 100%; height: 100%;
            display: block; position: relative; overflow: hidden;
          }
          svg {
            display: block;
            position: absolute;
            top: 0; left: 0;
            pointer-events: none;
            transform-origin: 0 0;
          }
          #zoom-badge {
            display: none;
          }
        </style>
        </head>
        <body>
        <div id="container">
          $safeSvg
        </div>
        <div id="zoom-badge">100%</div>
        <script nonce="$scriptNonce">
        (function() {
          var svg = document.querySelector('svg');
          if (!svg) return;

          var container = document.getElementById('container');
          var badge = document.getElementById('zoom-badge');

          if (badge) badge.addEventListener('click', function() { window.resetZoom(); });

          var initX = 0, initY = 0, initW = 0, initH = 0;
          var vb = svg.viewBox && svg.viewBox.baseVal;
          if (vb && vb.width > 0 && vb.height > 0) {
            initX = vb.x; initY = vb.y; initW = vb.width; initH = vb.height;
          } else {
            var rawW = parseFloat(svg.getAttribute('width'));
            var rawH = parseFloat(svg.getAttribute('height'));
            var bbox = null;
            try { bbox = svg.getBBox(); } catch(e) {}
            if (bbox && bbox.width > 0 && bbox.height > 0) {
              initX = bbox.x; initY = bbox.y; initW = bbox.width; initH = bbox.height;
            } else if (rawW > 0 && rawH > 0) {
              initX = 0; initY = 0; initW = rawW; initH = rawH;
            } else {
              var rect = svg.getBoundingClientRect();
              initX = 0; initY = 0;
              initW = rect.width || 300;
              initH = rect.height || 150;
            }
          }

          // 保持原始 intrinsic viewBox 恒定不变，彻底杜绝任何百分比子元素与文本的相对坐标畸变
          svg.setAttribute('viewBox', initX + ' ' + initY + ' ' + initW + ' ' + initH);
          svg.setAttribute('preserveAspectRatio', 'xMidYMid meet');

          var scale = 1.0;
          var panX = 0, panY = 0;
          var fitW = initW, fitH = initH;
          var lastReportedScale = 1.0;

          function getContainerSize() {
            var rect = container.getBoundingClientRect();
            var w = rect.width || window.innerWidth || 360;
            var h = rect.height || window.innerHeight || 640;
            return { w: w, h: h };
          }

          function getBaseScale(cSize) {
            if (!cSize) cSize = getContainerSize();
            return Math.min(cSize.w / initW, cSize.h / initH);
          }

          function notifyScale() {
            var rounded = Math.round(scale * 100);
            if (badge) {
              badge.innerText = rounded + '%';
            }
            if (Math.abs(scale - lastReportedScale) >= 0.005) {
              lastReportedScale = scale;
              if (window.Android && window.Android.onZoomChange) {
                try { window.Android.onZoomChange(scale); } catch(e) {}
              }
            }
          }

          function clampViewBox() {
            var cSize = getContainerSize();
            var curW = fitW * scale;
            var curH = fitH * scale;
            var margin = 28;

            if (curW > cSize.w) {
              var minX = cSize.w - curW - margin;
              var maxX = margin;
              panX = Math.min(Math.max(panX, minX), maxX);
            } else {
              panX = (cSize.w - curW) / 2;
            }

            if (curH > cSize.h) {
              var minY = cSize.h - curH - margin;
              var maxY = margin;
              panY = Math.min(Math.max(panY, minY), maxY);
            } else {
              panY = (cSize.h - curH) / 2;
            }
          }

          function applyTransform() {
            var curW = fitW * scale;
            var curH = fitH * scale;
            svg.style.width = curW + 'px';
            svg.style.height = curH + 'px';
            svg.style.transform = 'translate3d(' + panX + 'px, ' + panY + 'px, 0)';
            notifyScale();
          }

          function updateViewBox(targetScale, nextPanX, nextPanY) {
            if (typeof targetScale === 'number' && !isNaN(targetScale) && isFinite(targetScale)) {
              scale = Math.min(Math.max(targetScale, 0.5), 20.0);
            }
            var cSize = getContainerSize();
            var baseScale = getBaseScale(cSize);
            fitW = initW * baseScale;
            fitH = initH * baseScale;

            if (typeof nextPanX === 'number' && !isNaN(nextPanX) && isFinite(nextPanX)) panX = nextPanX;
            if (typeof nextPanY === 'number' && !isNaN(nextPanY) && isFinite(nextPanY)) panY = nextPanY;

            clampViewBox();
            applyTransform();
          }

          function resetZoom() {
            scale = 1.0;
            var cSize = getContainerSize();
            var baseScale = getBaseScale(cSize);
            fitW = initW * baseScale;
            fitH = initH * baseScale;
            panX = (cSize.w - fitW) / 2;
            panY = (cSize.h - fitH) / 2;
            clampViewBox();
            applyTransform();
          }

          function zoomAt(targetScale, focalX, focalY) {
            if (typeof targetScale !== 'number' || isNaN(targetScale) || !isFinite(targetScale)) return;
            targetScale = Math.min(Math.max(targetScale, 0.5), 20.0);

            var cSize = getContainerSize();
            if (typeof focalX !== 'number') focalX = cSize.w / 2;
            if (typeof focalY !== 'number') focalY = cSize.h / 2;

            var oldW = fitW * scale;
            var oldH = fitH * scale;

            var normX = (focalX - panX) / oldW;
            var normY = (focalY - panY) / oldH;

            scale = targetScale;
            var newW = fitW * scale;
            var newH = fitH * scale;

            panX = focalX - normX * newW;
            panY = focalY - normY * newH;

            clampViewBox();
            applyTransform();
          }

          function zoomAndPan(targetScale, focalX, focalY) {
            zoomAt(targetScale, focalX, focalY);
          }

          function panBy(dx, dy) {
            if (typeof dx !== 'number' || isNaN(dx) || !isFinite(dx)) dx = 0;
            if (typeof dy !== 'number' || isNaN(dy) || !isFinite(dy)) dy = 0;
            panX += dx;
            panY += dy;
            clampViewBox();
            applyTransform();
          }

          function zoomIn() {
            var cSize = getContainerSize();
            zoomAt(scale * 1.25, cSize.w / 2, cSize.h / 2);
          }

          function zoomOut() {
            var cSize = getContainerSize();
            zoomAt(scale / 1.25, cSize.w / 2, cSize.h / 2);
          }

          window.resetZoom = resetZoom;
          window.zoomIn = zoomIn;
          window.zoomOut = zoomOut;

          resetZoom();

          window.addEventListener('resize', function() {
            updateViewBox();
          });

          var lastDist = 0;
          var lastCenter = null;
          var lastPan = null;
          var lastTap = 0;

          function dist(t1, t2) {
            var dx = t1.clientX - t2.clientX;
            var dy = t1.clientY - t2.clientY;
            return Math.sqrt(dx * dx + dy * dy);
          }

          function getCenter(t1, t2) {
            return {
              x: (t1.clientX + t2.clientX) / 2,
              y: (t1.clientY + t2.clientY) / 2
            };
          }

          container.addEventListener('touchstart', function(e) {
            e.preventDefault();
            if (e.touches.length === 2) {
              lastDist = dist(e.touches[0], e.touches[1]);
              lastCenter = getCenter(e.touches[0], e.touches[1]);
              lastPan = null;
            } else if (e.touches.length === 1) {
              lastPan = { x: e.touches[0].clientX, y: e.touches[0].clientY };
              lastDist = 0;
              lastCenter = null;

              var now = Date.now();
              if (now - lastTap < 300) {
                var rect = container.getBoundingClientRect();
                var tapX = e.touches[0].clientX - rect.left;
                var tapY = e.touches[0].clientY - rect.top;
                if (scale > 1.2) {
                  resetZoom();
                } else {
                  zoomAt(2.5, tapX, tapY);
                }
                lastTap = 0;
              } else {
                lastTap = now;
              }
            }
          }, { passive: false });

          container.addEventListener('touchmove', function(e) {
            e.preventDefault();
            var rect = container.getBoundingClientRect();

            if (e.touches.length === 2 && lastDist > 5 && lastCenter) {
              var newDist = dist(e.touches[0], e.touches[1]);
              var newCenter = getCenter(e.touches[0], e.touches[1]);
              if (newDist > 5) {
                var factor = newDist / lastDist;
                lastDist = newDist;

                var centerDx = newCenter.x - lastCenter.x;
                var centerDy = newCenter.y - lastCenter.y;
                lastCenter = newCenter;

                panX += centerDx;
                panY += centerDy;
                if (isFinite(factor) && factor > 0) {
                  zoomAt(scale * factor, newCenter.x - rect.left, newCenter.y - rect.top);
                } else {
                  clampViewBox();
                  applyTransform();
                }
              }
            } else if (e.touches.length === 1 && lastPan) {
              var dx = e.touches[0].clientX - lastPan.x;
              var dy = e.touches[0].clientY - lastPan.y;
              lastPan = { x: e.touches[0].clientX, y: e.touches[0].clientY };
              panBy(dx, dy);
            }
          }, { passive: false });

          container.addEventListener('touchend', function(e) {
            if (e.touches.length === 1) {
              lastPan = { x: e.touches[0].clientX, y: e.touches[0].clientY };
              lastDist = 0;
              lastCenter = null;
            } else if (e.touches.length === 0) {
              lastPan = null;
              lastDist = 0;
              lastCenter = null;
            }
          }, { passive: false });

          container.addEventListener('touchcancel', function(e) {
            lastPan = null;
            lastDist = 0;
            lastCenter = null;
          }, { passive: false });
        })();
        </script>
        </body>
        </html>
        """.trimIndent()
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun SvgWebViewCanvas(
    svgContent: String,
    enableZoom: Boolean,
    modifier: Modifier = Modifier,
    onScaleChanged: ((Float) -> Unit)? = null,
    onWebViewReady: ((WebView?) -> Unit)? = null
) {
    val isDark = LocalAppTheme.current.isDark
    val currentOnScaleChanged by rememberUpdatedState(onScaleChanged)
    val currentOnWebViewReady by rememberUpdatedState(onWebViewReady)

    val cleanSvg = remember(svgContent) {
        // 安全防护：彻底剥除 SVG 中可能夹带的 <script> 标签（含自闭合）与 on* 事件处理器
        svgContent
            .replace(SVG_SCRIPT_TAG, "")
            .replace(SVG_SCRIPT_SELF_CLOSING, "")
            .replace(SVG_EVENT_HANDLER_ATTR, "")
    }

    /**
     * 本次渲染的 CSP nonce。
     *
     * 每次（每份 SVG）重新生成，**不可预测**，所以被嵌入的内容无法在自己的
     * `<script nonce="…">` 里伪造它 —— 这正是它比正则过滤强的地方：
     * 无论恶意脚本怎么变形，浏览器都直接拒执行。
     */
    val scriptNonce = remember(svgContent) { UUID.randomUUID().toString().replace("-", "") }

    val html = remember(cleanSvg, isDark, enableZoom, scriptNonce) {
        buildSvgHtml(cleanSvg, isDark, enableZoom, scriptNonce)
    }

    val canvasModifier = if (enableZoom) {
        modifier
    } else {
        modifier.clip(RoundedCornerShape(6.dp))
    }

    AndroidView(
        modifier = canvasModifier,
        factory = { ctx ->
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                settings.apply {
                    javaScriptEnabled = enableZoom
                    domStorageEnabled = false
                    allowFileAccess = false
                    allowContentAccess = false
                    // 禁用 WebView 原生位图缩放，全权交给 JS 矢量 viewBox 管线，保证 100% 锐利
                    setSupportZoom(false)
                    builtInZoomControls = false
                    displayZoomControls = false
                    cacheMode = WebSettings.LOAD_NO_CACHE
                }
                // 不设 WebViewClient 时，SVG 里的 <a href> 会直接在本 WebView 内导航：
                // 用户点一下图里的链接，查看器本身就变成了一个任意网页（“还以为在看着
                // 自己的图”是最典型的钓鱼面）。这里一律拦掉：这个 WebView 只用于画图，
                // 没有任何合法的跳转目的地。
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean = true
                }
                if (enableZoom) {
                    // 关键：触摸时阻止父级 ViewGroup / Compose 拦截手势，保证拖拽平移和双指缩放畅通无阻
                    setOnTouchListener { v, _ ->
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        false
                    }
                    addJavascriptInterface(
                        object {
                            @JavascriptInterface
                            fun onZoomChange(newScale: Float) {
                                post { currentOnScaleChanged?.invoke(newScale) }
                            }
                        },
                        "Android"
                    )
                }
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                onWebViewReady?.invoke(this)
            }
        },
        update = { webView ->
            currentOnWebViewReady?.invoke(webView)
            // 关键：仅在 html 实际发生变化时才重新加载，防止父级重组（如沉浸模式点击切顶栏）重置用户的缩放与平移！
            if (webView.tag != html) {
                webView.tag = html
                webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
            }
        },
        onRelease = { webView ->
            currentOnWebViewReady?.invoke(null)
            runCatching {
                webView.removeJavascriptInterface("Android")
                webView.stopLoading()
                webView.destroy()
            }
        }
    )
}

/**
 * 高性能手势缩放图片画布：支持双指自由捏合缩放（0.75x~6x）、放大后拖动平移、双击在 1x 与 2.5x 之间复位与放大。
 */
@Composable
internal fun ZoomableImageCanvas(
    bitmap: ImageBitmap,
    contentDescription: String?,
    modifier: Modifier = Modifier
) {
    val theme = LocalAppTheme.current
    var scale by remember(bitmap) { mutableFloatStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(bitmap) {
                detectTapGestures(
                    onDoubleTap = { tapOffset ->
                        if (scale > 1.05f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val maxOffsetX = (size.width * (2.5f - 1f) / 2f).coerceAtLeast(0f)
                            val maxOffsetY = (size.height * (2.5f - 1f) / 2f).coerceAtLeast(0f)
                            offset = Offset(
                                ((center.x - tapOffset.x) * 1.5f).coerceIn(-maxOffsetX, maxOffsetX),
                                ((center.y - tapOffset.y) * 1.5f).coerceIn(-maxOffsetY, maxOffsetY)
                            )
                        }
                    }
                )
            }
            .pointerInput(bitmap) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val newScale = (scale * zoom).coerceIn(0.75f, 6f)
                    scale = newScale
                    if (newScale > 1.05f) {
                        val maxOffsetX = (size.width * (newScale - 1f) / 2f).coerceAtLeast(0f)
                        val maxOffsetY = (size.height * (newScale - 1f) / 2f).coerceAtLeast(0f)
                        offset = Offset(
                            (offset.x + pan.x).coerceIn(-maxOffsetX, maxOffsetX),
                            (offset.y + pan.y).coerceIn(-maxOffsetY, maxOffsetY)
                        )
                    } else {
                        offset = Offset.Zero
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Image(
            bitmap = bitmap,
            contentDescription = contentDescription,
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
            contentScale = ContentScale.Fit
        )

        // 放大时右下角显示复位胶囊
        if (scale > 1.15f) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = theme.surfaceContainer.copy(alpha = 0.88f),
                border = BorderStroke(0.8.dp, theme.outline.copy(alpha = 0.4f)),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
                    .clickable {
                        scale = 1f
                        offset = Offset.Zero
                    }
            ) {
                Text(
                    text = "${(scale * 100).toInt()}% · 点击复位",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = theme.textPrimary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }
    }
}

/**
 * PDF 文档内联缩略图预览卡片：使用 Android 原生 PdfRenderer 渲染第一页缩略图，支持点击全屏多页阅读与缩放
 */
@Composable
private fun PdfThumbnailCard(
    attachment: MediaAttachment,
    onOpenFullscreen: () -> Unit
) {
    val theme = LocalAppTheme.current
    val context = LocalContext.current
    val gateway = LocalMediaGatewayConfig.current

    val (visible, gateModifier) = rememberMediaVisibility()
    var firstPageBitmap by remember(attachment.id, attachment.filePath, attachment.dataBase64) {
        mutableStateOf<ImageBitmap?>(null)
    }
    var pageCount by remember(attachment.id, attachment.filePath, attachment.dataBase64) {
        mutableIntStateOf(0)
    }
    var isLoading by remember(attachment.id, attachment.filePath, attachment.dataBase64) {
        mutableStateOf(false)
    }

    LaunchedEffect(visible, attachment.id, attachment.filePath, attachment.dataBase64, gateway) {
        // PDF 首页渲染（PdfRenderer）比取字节还重，同样等到进视口再做
        if (!visible) return@LaunchedEffect
        isLoading = true
        val bytes = resolveMediaBytes(attachment, gateway)
        if (bytes != null && bytes.isNotEmpty()) {
            val rendered = withContext(Dispatchers.IO) {
                // PdfRenderer 只认文件描述符，所以必须先把字节落盘。用唯一临时文件，
                // 并在 finally 里删掉：以前固定文件名且从不清理，浏览过多少 PDF 就会
                // 在 cacheDir 里攒下多少份副本。
                var tempFile: File? = null
                try {
                    val file = File.createTempFile("pdf_preview_", ".pdf", context.cacheDir)
                    tempFile = file
                    file.writeBytes(bytes)
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                        PdfRenderer(pfd).use { renderer ->
                            val count = renderer.pageCount
                            if (count > 0) {
                                renderer.openPage(0).use { page ->
                                    val w = (page.width * 1.5f).toInt().coerceIn(300, 1400)
                                    val h = (page.height * 1.5f).toInt().coerceIn(300, 1800)
                                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                    bmp.eraseColor(android.graphics.Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    bmp.asImageBitmap() to count
                                }
                            } else null
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } finally {
                    tempFile?.let { runCatching { it.delete() } }
                }
            }
            if (rendered != null) {
                firstPageBitmap = rendered.first
                pageCount = rendered.second
            }
        }
        isLoading = false
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = theme.surfaceContainerLow,
        border = BorderStroke(1.dp, theme.outline),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .then(gateModifier)
            .clickable { onOpenFullscreen() }
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(theme.surfaceContainer)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Text(
                            text = "PDF",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = attachment.title.ifBlank { attachment.filePath ?: "PDF 文档" },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = theme.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (pageCount > 0) {
                        Text(
                            text = "共 $pageCount 页",
                            fontSize = 10.5.sp,
                            color = theme.textSecondary
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = theme.primary.copy(alpha = 0.15f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.OpenInFull,
                                contentDescription = "全屏阅读 PDF",
                                tint = theme.primary,
                                modifier = Modifier.size(11.dp)
                            )
                            Text(
                                text = "全屏阅读",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = theme.primary
                            )
                        }
                    }
                }
            }

            if (firstPageBitmap != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.15f))
                        .padding(10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        bitmap = firstPageBitmap!!,
                        contentDescription = "PDF 首页预览",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .heightIn(min = 120.dp, max = 240.dp)
                            .clip(RoundedCornerShape(4.dp))
                    )
                }
            } else if (isLoading) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp, color = theme.primary)
                    Text("正在渲染 PDF 缩略图...", fontSize = 11.5.sp, color = theme.textSecondary)
                }
            } else {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Default.PictureAsPdf, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                    Text(
                        text = attachment.filePath ?: attachment.title,
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = theme.textSecondary
                    )
                }
            }
        }
    }
}

/**
 * 全屏多媒体查看器 (Lightbox Dialog)：
 * - 支持图片双指无级缩放 (0.8x ~ 6.0x)、双击放大/复位、拖拽平移
 * - 支持 PDF 多页翻页 + 单页高清双指缩放
 * - 支持 SVG 矢量图全屏无损缩放
 * - 支持 Mermaid 脑图/流程图全屏拖拽与双指缩放查看
 */
@Composable
fun FullscreenMediaLightboxDialog(
    attachment: MediaAttachment,
    onDismiss: () -> Unit,
    customDiagramComposable: (@Composable () -> Unit)? = null
) {
    val context = LocalContext.current
    val gateway = LocalMediaGatewayConfig.current
    val theme = LocalAppTheme.current

    // 全屏预览也必须降采样。卡片早已换成 decodeSampledImage，但查看器这里仍是全尺寸
    // decodeByteArray：一张 4000×3000 的 CAD 出图要≈48MB 堆，正是本仓库赔过的那次
    // 「一打开大图就闪退」。目标长边沿用 MediaLoadPolicy 的口径（屏宽 × 2）。
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val decodeTargetPx = remember(density, configuration) {
        decodeTargetLongEdgePx(density, configuration.screenWidthDp, configuration.screenHeightDp)
    }

    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var svgWebView by remember { mutableStateOf<WebView?>(null) }

    LaunchedEffect(attachment) {
        scale = 1f
        offset = Offset.Zero
    }

    // PDF 翻页状态与文件型 SVG 异步解码状态
    var pdfPageCount by remember(attachment) { mutableIntStateOf(0) }
    var currentPdfPage by remember(attachment) { mutableIntStateOf(0) }
    var currentBitmap by remember(attachment) { mutableStateOf<ImageBitmap?>(null) }
    var resolvedSvgContent by remember(attachment) { mutableStateOf(attachment.rawContent.orEmpty()) }
    var isLoading by remember(attachment) { mutableStateOf(true) }

    LaunchedEffect(attachment, currentPdfPage, gateway) {
        if (attachment.kind == MediaKind.IMAGE || attachment.kind == MediaKind.PDF) {
            isLoading = true
            val bytes = resolveMediaBytes(attachment, gateway)
            if (bytes != null && bytes.isNotEmpty()) {
                if (attachment.kind == MediaKind.IMAGE) {
                    currentBitmap = withContext(Dispatchers.IO) {
                        try {
                            decodeSampledImage(bytes, decodeTargetPx)?.first
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                } else if (attachment.kind == MediaKind.PDF) {
                    val result = withContext(Dispatchers.IO) {
                        try {
                            val pdfCacheDir = File(context.cacheDir, "pdf_full_cache").apply { mkdirs() }
                            val tempFile = File(pdfCacheDir, "pdf_full_${attachment.id.hashCode()}.pdf")
                            if (!tempFile.exists()) {
                                tempFile.writeBytes(bytes)
                                // 限制缓存 PDF 数量最多 6 个，避免长期累积占用存储
                                pdfCacheDir.listFiles()
                                    ?.filter { it.isFile && it != tempFile }
                                    ?.sortedByDescending { it.lastModified() }
                                    ?.drop(5)
                                    ?.forEach { runCatching { it.delete() } }
                            }
                            ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                                PdfRenderer(pfd).use { renderer ->
                                    val count = renderer.pageCount
                                    val safeIdx = currentPdfPage.coerceIn(0, (count - 1).coerceAtLeast(0))
                                    if (count > 0) {
                                        renderer.openPage(safeIdx).use { page ->
                                            val w = (page.width * 2.2f).toInt().coerceIn(600, 2400)
                                            val h = (page.height * 2.2f).toInt().coerceIn(600, 3200)
                                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                            bmp.eraseColor(android.graphics.Color.WHITE)
                                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                            bmp.asImageBitmap() to count
                                        }
                                    } else null
                                }
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                    if (result != null) {
                        currentBitmap = result.first
                        pdfPageCount = result.second
                    }
                }
            }
            isLoading = false
        } else if (attachment.kind == MediaKind.SVG) {
            if (resolvedSvgContent.isBlank()) {
                isLoading = true
                val bytes = resolveMediaBytes(attachment, gateway)
                if (bytes != null && bytes.isNotEmpty()) {
                    resolvedSvgContent = String(bytes, Charsets.UTF_8)
                }
            }
            isLoading = false
        } else {
            isLoading = false
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val view = LocalView.current
        if (!view.isInEditMode) {
            SideEffect {
                val window = ((view.parent as? DialogWindowProvider)?.window)
                    ?: (view.context as? Activity)?.window
                if (window != null) {
                    val insetsController = WindowCompat.getInsetsController(window, view)
                    insetsController.isAppearanceLightStatusBars = !theme.isDark
                    insetsController.isAppearanceLightNavigationBars = !theme.isDark
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(ThemePalette.ScrimLightbox))
        ) {
            // 顶部导航栏：独立一行物理约束，带状态栏边距，绝不遮盖主体内容
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(theme.surfaceContainerLow)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 12.dp)
                    ) {
                        Text(
                            text = attachment.title.ifBlank { "全屏预览" },
                            color = theme.textPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!attachment.filePath.isNullOrBlank()) {
                            Text(
                                text = attachment.filePath,
                                color = theme.textMuted,
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // 缩放控制胶囊：统一 34dp 高度与 17dp 胶囊圆角，与关闭按钮高度及基线完全对齐
                        Surface(
                            shape = RoundedCornerShape(17.dp),
                            color = theme.surfaceContainerHigh,
                            border = BorderStroke(0.6.dp, theme.outline.copy(alpha = 0.25f)),
                            modifier = Modifier.height(34.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(width = 30.dp, height = 34.dp)
                                        .clickable {
                                            if (attachment.kind == MediaKind.SVG) {
                                                svgWebView?.evaluateJavascript("window.zoomOut && window.zoomOut()", null)
                                            } else {
                                                scale = (scale / 1.25f).coerceAtLeast(0.75f)
                                                if (scale <= 1f) offset = Offset.Zero
                                            }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Remove,
                                        contentDescription = "缩小",
                                        tint = theme.textPrimary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }

                                Box(
                                    modifier = Modifier
                                        .defaultMinSize(minWidth = 44.dp)
                                        .height(34.dp)
                                        .clickable {
                                            if (attachment.kind == MediaKind.SVG) {
                                                svgWebView?.evaluateJavascript("window.resetZoom && window.resetZoom()", null)
                                            } else {
                                                scale = 1f
                                                offset = Offset.Zero
                                            }
                                        }
                                        .padding(horizontal = 4.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = String.format(Locale.US, "%.0f%%", scale * 100f),
                                        color = theme.textPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        fontFamily = FontFamily.Monospace,
                                        textAlign = TextAlign.Center
                                    )
                                }

                                Box(
                                    modifier = Modifier
                                        .size(width = 30.dp, height = 34.dp)
                                        .clickable {
                                            if (attachment.kind == MediaKind.SVG) {
                                                svgWebView?.evaluateJavascript("window.zoomIn && window.zoomIn()", null)
                                            } else {
                                                scale = (scale * 1.25f).coerceAtMost(6f)
                                            }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Add,
                                        contentDescription = "放大",
                                        tint = theme.textPrimary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }

                        // 关闭按钮：统一 34dp 高度与圆形胶囊匹配
                        Surface(
                            shape = CircleShape,
                            color = theme.surfaceContainerHigh,
                            border = BorderStroke(0.6.dp, theme.outline.copy(alpha = 0.25f)),
                            modifier = Modifier.size(34.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clickable(onClick = onDismiss),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "关闭全屏预览",
                                    tint = theme.textPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(
                    thickness = 0.6.dp,
                    color = theme.outline.copy(alpha = 0.2f)
                )
            }

            // 主体可缩放画布区域：占据顶部导航栏下方所有剩余视口，底部带系统导航手势条避让
            val gestureModifier = if (attachment.kind == MediaKind.SVG) {
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .navigationBarsPadding()
            } else {
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.05f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.4f
                                }
                            }
                        )
                    }
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val newScale = (scale * zoom).coerceIn(0.75f, 6f)
                            scale = newScale
                            if (newScale > 1.05f) {
                                val maxOffsetX = (size.width * (newScale - 1f) / 2f).coerceAtLeast(0f)
                                val maxOffsetY = (size.height * (newScale - 1f) / 2f).coerceAtLeast(0f)
                                offset = Offset(
                                    x = (offset.x + pan.x).coerceIn(-maxOffsetX, maxOffsetX),
                                    y = (offset.y + pan.y).coerceIn(-maxOffsetY, maxOffsetY)
                                )
                            } else {
                                offset = Offset.Zero
                            }
                        }
                    }
            }

            Box(
                modifier = gestureModifier,
                contentAlignment = Alignment.Center
            ) {
                when {
                    customDiagramComposable != null -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer(
                                    scaleX = scale,
                                    scaleY = scale,
                                    translationX = offset.x,
                                    translationY = offset.y
                                )
                                .verticalScroll(rememberScrollState())
                        ) {
                            customDiagramComposable()
                        }
                    }

                    attachment.kind == MediaKind.SVG && resolvedSvgContent.isNotBlank() -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            SvgWebViewCanvas(
                                svgContent = resolvedSvgContent,
                                enableZoom = true,
                                modifier = Modifier.fillMaxSize(),
                                onScaleChanged = { newScale -> scale = newScale },
                                onWebViewReady = { wv -> svgWebView = wv }
                            )
                        }
                    }

                    currentBitmap != null -> {
                        Image(
                            bitmap = currentBitmap!!,
                            contentDescription = attachment.title,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer(
                                    scaleX = scale,
                                    scaleY = scale,
                                    translationX = offset.x,
                                    translationY = offset.y
                                )
                        )
                    }

                    isLoading -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(color = Color.White, strokeWidth = 2.5.dp)
                            Text("正在加载高清大图...", color = Color.White.copy(alpha = 0.8f), fontSize = 13.sp)
                        }
                    }

                    else -> {
                        Text(
                            text = "无法加载媒体预览 (${attachment.title})",
                            color = Color.White.copy(alpha = 0.7f),
                            fontSize = 13.sp
                        )
                    }
                }

                // 底部控制栏：PDF 分页切换
                if (attachment.kind == MediaKind.PDF && pdfPageCount > 1) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = Color.Black.copy(alpha = 0.75f),
                        border = BorderStroke(0.8.dp, Color.White.copy(alpha = 0.2f)),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 16.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            IconButton(
                                onClick = {
                                    if (currentPdfPage > 0) {
                                        currentPdfPage--
                                        scale = 1f
                                        offset = Offset.Zero
                                    }
                                },
                                enabled = currentPdfPage > 0,
                                modifier = Modifier.size(26.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ChevronLeft,
                                    contentDescription = "上一页",
                                    tint = if (currentPdfPage > 0) Color.White else Color.White.copy(alpha = 0.35f)
                                )
                            }
                            Text(
                                text = "第 ${currentPdfPage + 1} / $pdfPageCount 页",
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                            IconButton(
                                onClick = {
                                    if (currentPdfPage < pdfPageCount - 1) {
                                        currentPdfPage++
                                        scale = 1f
                                        offset = Offset.Zero
                                    }
                                },
                                enabled = currentPdfPage < pdfPageCount - 1,
                                modifier = Modifier.size(26.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ChevronRight,
                                    contentDescription = "下一页",
                                    tint = if (currentPdfPage < pdfPageCount - 1) Color.White else Color.White.copy(alpha = 0.35f)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
