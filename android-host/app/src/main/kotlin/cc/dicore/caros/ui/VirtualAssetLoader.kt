package cc.dicore.caros.ui

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.Locale

/**
 * 纯原生零第三方依赖的 WebView HTTPS 虚拟安全域资源加载器。
 *
 * 安全设计（v0.2.3 WebView 虚拟域隔离与防穿越规范）：
 * 1. 将虚拟安全域 `https://appassets.androidplatform.net/assets/<relPath>` 精确映射至 APK `context.assets.open(relPath)`；
 * 2. 执行严格路径规范化与防目录穿越检查（硬拦截 `..`、`%2e`、`\`、`%5c`、空字节、空路径及非 `/assets/` 前缀）；
 * 3. 对任何 `file://` 或 `content://` 协议请求统一硬返回 `403 Forbidden` 空响应，彻底切断本地私有文件越权读取路径；
 * 4. 为 [StudioWindow] 提供 100% 确定性离线沙箱拦截入口（除 `https://appassets.androidplatform.net/assets/...` 外一律返回 `403`）。
 */
object VirtualAssetLoader {

    /** WebView 专属本地 APK 资产虚拟安全主机名（RFC 保留不解析外网的 Android WebView 官方惯例域名）。 */
    const val VIRTUAL_HOST = "appassets.androidplatform.net"

    /** 映射至 `AssetManager` 根目录的固定 URL 路径前缀。 */
    const val ASSETS_PATH_PREFIX = "/assets/"

    /** Layer 1 顶层透明桌面首页虚拟安全域地址。 */
    const val DASHBOARD_HOME_URL = "https://$VIRTUAL_HOST${ASSETS_PATH_PREFIX}dashboard/index.html"

    /** 独立受信插件工作室首页虚拟安全域地址。 */
    const val STUDIO_HOME_URL = "https://$VIRTUAL_HOST${ASSETS_PATH_PREFIX}dashboard/studio.html"

    /** 桌面主框架唯一允许加载的顶层 HTML 文档相对资产路径。 */
    const val DASHBOARD_HOME_REL_PATH = "dashboard/index.html"

    private val DOCUMENT_FETCH_DESTS: Set<String> = setOf("document", "iframe", "frame", "embed", "object")

    private val STATIC_CACHE_HEADERS: Map<String, String> = mapOf(
        "Cache-Control" to "public, max-age=3600",
        "X-Content-Type-Options" to "nosniff"
    )

    private val NO_STORE_HEADERS: Map<String, String> = mapOf(
        "Cache-Control" to "no-store",
        "X-Content-Type-Options" to "nosniff"
    )

    /**
     * 校验指定 [Uri] 是否为桌面顶层容器唯一允许导航的首页文档地址（`https://appassets.androidplatform.net/assets/dashboard/index.html`）。
     *
     * 严禁导航至外部 HTTP/HTTPS 站点、`studio.html`、`file://`、`content://`、`intent://`、`javascript:` 或携带 `@` 用户信息的伪造地址。
     */
    fun isAllowedDashboardDocumentUri(uri: Uri?): Boolean {
        val target = uri ?: return false
        if (!target.userInfo.isNullOrEmpty()) return false
        val scheme = target.scheme?.lowercase(Locale.ROOT).orEmpty()
        val host = target.host?.lowercase(Locale.ROOT).orEmpty()
        if (scheme != "https" || host != VIRTUAL_HOST) return false
        return normalizeSafeAssetPath(target) == DASHBOARD_HOME_REL_PATH
    }

    /** 校验字符串 URL 是否为桌面顶层容器唯一允许加载的首页文档地址。 */
    fun isAllowedDashboardDocumentUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.contains('\\')) return false
        val parsed = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return false
        return isAllowedDashboardDocumentUri(parsed)
    }

    /**
     * 桌面主容器 [CarDashboardWebView] 请求拦截策略：
     * - 顶层主文档（`isMainFrame == true`）或子框架（`Sec-Fetch-Dest: document/iframe/frame`）：仅允许加载 `dashboard/index.html`（且禁止一切子框架 `iframe`），其余一律硬返回 `403 Forbidden`；
     * - 命中 `https://appassets.androidplatform.net/assets/...`：校验防穿越后返回 APK 静态资源（非法路径返回 `403`，不存在返回 `404`）；
     * - 命中 `file://` 或 `content://`：一律返回 `403 Forbidden` 空响应；
     * - 其余非文档外部子资源请求（如音乐专辑封面图 `<img>`）：返回 `null` 交由 Chromium 网络栈处理。
     */
    fun interceptDashboardRequest(
        context: Context,
        uri: Uri?,
        isMainFrame: Boolean = false,
        requestHeaders: Map<String, String>? = null
    ): WebResourceResponse? {
        val target = uri ?: return if (isMainFrame) forbiddenResponse() else null
        val scheme = target.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (scheme == "file" || scheme == "content") {
            return forbiddenResponse()
        }
        val fetchDest = requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }
            ?.value?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (!isMainFrame && (fetchDest == "iframe" || fetchDest == "frame" || fetchDest == "embed" || fetchDest == "object")) {
            return forbiddenResponse()
        }
        if (isMainFrame || fetchDest in DOCUMENT_FETCH_DESTS) {
            if (!isAllowedDashboardDocumentUri(target)) {
                return forbiddenResponse()
            }
        }
        val host = target.host?.lowercase(Locale.ROOT).orEmpty()
        if (host == VIRTUAL_HOST) {
            if (scheme != "https") {
                return forbiddenResponse()
            }
            return serveVirtualAsset(context, target)
        }
        return null
    }

    /** 兼容旧版 `WebViewClient.shouldInterceptRequest(view, url: String?)` 字符串重载。 */
    fun interceptDashboardUrl(context: Context, rawUrl: String?): WebResourceResponse? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.contains('\\')) return forbiddenResponse()
        val parsed = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return forbiddenResponse()
        return interceptDashboardRequest(context, parsed)
    }

    /**
     * 插件工作室 [StudioWindow] 100% 确定性离线断网沙箱拦截策略：
     * - 仅放行 `https://appassets.androidplatform.net/assets/<relPath>` APK 内部静态资源；
     * - 其余任何域名、任何协议（`http://`、`https://外网`、`file://`、`content://`、`ws://` 等）一律硬返回 `403 Forbidden` 空响应。
     */
    fun interceptStudioOfflineRequest(context: Context, uri: Uri?): WebResourceResponse {
        val target = uri ?: return forbiddenResponse()
        val scheme = target.scheme?.lowercase(Locale.ROOT).orEmpty()
        val host = target.host?.lowercase(Locale.ROOT).orEmpty()
        if (scheme == "https" && host == VIRTUAL_HOST) {
            return serveVirtualAsset(context, target)
        }
        return forbiddenResponse()
    }

    /** 兼容旧版字符串 URL 的 [StudioWindow] 离线沙箱拦截入口。 */
    fun interceptStudioOfflineUrl(context: Context, rawUrl: String?): WebResourceResponse {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.contains('\\')) return forbiddenResponse()
        val parsed = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return forbiddenResponse()
        return interceptStudioOfflineRequest(context, parsed)
    }

    /**
     * 严格校验并规范化虚拟域 URL 路径，提取安全的 `AssetManager` 相对路径；存在任何穿越风险时返回 `null`。
     */
    internal fun normalizeSafeAssetPath(uri: Uri): String? {
        val encodedPath = uri.encodedPath.orEmpty()
        val decodedPath = uri.path.orEmpty()
        if (encodedPath.isEmpty() || decodedPath.isEmpty()) return null

        val lowerEncoded = encodedPath.lowercase(Locale.ROOT)
        if (encodedPath.contains('\\') ||
            decodedPath.contains('\\') ||
            decodedPath.contains('\u0000') ||
            lowerEncoded.contains("%2e") ||
            lowerEncoded.contains("%5c") ||
            lowerEncoded.contains("%00")
        ) {
            return null
        }

        if (!encodedPath.startsWith(ASSETS_PATH_PREFIX) || !decodedPath.startsWith(ASSETS_PATH_PREFIX)) {
            return null
        }

        val relPath = decodedPath.removePrefix(ASSETS_PATH_PREFIX)
        if (relPath.isBlank() || relPath.startsWith("/") || relPath.endsWith("/")) {
            return null
        }

        val segments = relPath.split('/')
        if (segments.isEmpty()) return null
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == "..") {
                return null
            }
        }
        return segments.joinToString("/")
    }

    /**
     * 根据静态资源文件扩展名精确识别标准 MIME 类型与字符集编码。
     */
    internal fun resolveMimeAndEncoding(relPath: String): Pair<String, String?> {
        val ext = relPath.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "html", "htm" -> "text/html" to "utf-8"
            "js", "mjs" -> "text/javascript" to "utf-8"
            "css" -> "text/css" to "utf-8"
            "json" -> "application/json" to "utf-8"
            "svg" -> "image/svg+xml" to "utf-8"
            "png" -> "image/png" to null
            "jpg", "jpeg" -> "image/jpeg" to null
            "webp" -> "image/webp" to null
            "woff2" -> "font/woff2" to null
            "woff" -> "font/woff" to null
            "ttf" -> "font/ttf" to null
            "gif" -> "image/gif" to null
            "ico" -> "image/x-icon" to null
            "txt", "lrc" -> "text/plain" to "utf-8"
            else -> "application/octet-stream" to null
        }
    }

    /** 构造统一的 `403 Forbidden` 空字节流响应。 */
    fun forbiddenResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        403,
        "Forbidden",
        NO_STORE_HEADERS,
        ByteArrayInputStream(ByteArray(0))
    )

    private fun notFoundResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        404,
        "Not Found",
        NO_STORE_HEADERS,
        ByteArrayInputStream(ByteArray(0))
    )

    private fun serveVirtualAsset(context: Context, uri: Uri): WebResourceResponse {
        val safeRelPath = normalizeSafeAssetPath(uri) ?: return forbiddenResponse()
        val stream = openAssetStreamWithDevFallback(context, safeRelPath) ?: return notFoundResponse()
        val (mimeType, encoding) = resolveMimeAndEncoding(safeRelPath)
        return WebResourceResponse(
            mimeType,
            encoding,
            200,
            "OK",
            STATIC_CACHE_HEADERS,
            stream
        )
    }

    private fun openAssetStreamWithDevFallback(context: Context, safeRelPath: String): InputStream? {
        runCatching { context.assets?.open(safeRelPath) }.getOrNull()?.let { return it }

        // 宿主机纯 JVM 无头单测未打包 APK 时的只读源码 assets 目录回退（严格做 canonicalPath 边界校验）
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val candidateRoots = listOf(
            File(cwd, "src/main/assets"),
            File(cwd, "app/src/main/assets"),
            File(cwd, "android-host/app/src/main/assets"),
            File(cwd.parentFile ?: cwd, "app/src/main/assets")
        )
        for (root in candidateRoots) {
            if (!root.isDirectory) continue
            val rootCanon = runCatching { root.canonicalFile }.getOrNull() ?: continue
            val target = File(rootCanon, safeRelPath)
            val targetCanon = runCatching { target.canonicalFile }.getOrNull() ?: continue
            if (targetCanon.isFile && targetCanon.toPath().startsWith(rootCanon.toPath())) {
                return runCatching { targetCanon.inputStream() }.getOrNull()
            }
        }
        return null
    }
}
