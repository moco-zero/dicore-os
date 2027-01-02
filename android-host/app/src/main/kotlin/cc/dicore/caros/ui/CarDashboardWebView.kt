package cc.dicore.caros.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.MotionEvent
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject

/**
 * Layer 1 顶层全透明桌面渲染容器（通过虚拟安全域加载 `https://appassets.androidplatform.net/assets/dashboard/index.html`）。
 *
 * 核心职责（《DiCore 架构与测试总纲 v2.0》三.2 & v0.2.3 虚拟域安全隔离）：
 * 1. 全透明背景叠加在 Layer 0 `PipDisplayHost` 之上，配合前端壁纸圆角 `clip-path` 镂空展示底层导航；
 * 2. 彻底关闭 `file://` 与 `content://` 本地任意文件访问，由 [VirtualAssetLoader] 安全托管 APK 内部资产；
 * 3. 在 [onTouchEvent] 中基于 [touchController] 与 [isMapDisplayingProvider] 实现零延迟触摸穿透与模态防误触锁死；
 * 4. 提供线程安全的 `window.__carosEvent(type, payload)` 事件推送与 `window.__carosHotReload(id)` 热重载通道。
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class CarDashboardWebView(
    context: Context,
    val touchController: TouchPassThroughController = TouchPassThroughController(),
    private val isMapDisplayingProvider: () -> Boolean = { false },
    private val onDashboardPageReady: (() -> Unit)? = null
) : WebView(context) {

    /** 页面重新加载前触发的宿主会话重置钩子（用于清空旧插件句柄并重铸单次引导密钥）。 */
    var onPageSessionReset: (() -> Unit)? = null

    /** 宿主签发绑定目标 `pluginId` 的单次即焚热重载票据钩子，彻底杜绝持久 `runtimeSecret` 进入 `evaluateJavascript` 或 JS 栈帧。 */
    var hotReloadTicketIssuer: ((String) -> String)? = null

    companion object {
        const val DASHBOARD_ASSET_URL = VirtualAssetLoader.DASHBOARD_HOME_URL

        /**
         * 判定桌面容器是否必须拦截并阻断一次页面导航请求：
         * - 仅允许主框架（`isForMainFrame == true`）加载唯一受信任桌面入口 `dashboard/index.html`；
         * - 任何子框架（`<iframe>`）导航以及任何跳往外网、`intent://`、`javascript:`、`file://`、`studio.html` 的顶层外跳一律返回 `true` 硬拦截。
         */
        internal fun shouldBlockNavigation(uri: Uri?, isForMainFrame: Boolean): Boolean {
            if (!isForMainFrame) return true
            return !VirtualAssetLoader.isAllowedDashboardDocumentUri(uri)
        }

        /** 兼容旧版字符串 `shouldOverrideUrlLoading(view, url)` 的导航拦截判定。 */
        internal fun shouldBlockNavigationUrl(rawUrl: String?): Boolean =
            !VirtualAssetLoader.isAllowedDashboardDocumentUrl(rawUrl)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingJsEvents = ArrayDeque<Pair<String, String>>()

    @Volatile
    var isPageLoaded: Boolean = false
        private set

    /** 累计向 WebView 执行 `evaluateJavascript` 的真实次数（供 L3 单元测试验证后台保活期 WebView 0 开销）。 */
    @Volatile
    internal var jsEvaluateCallCount: Int = 0
        private set

    /** 仅供 L3 单元测试标记页面脚本就绪以排空并观测后续 `evaluateJavascript` 调用计数。 */
    internal fun markPageLoadedForTest() {
        isPageLoaded = true
        flushQueuedEvents()
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
        configureSettings()
        configureClients()
    }

    @Suppress("DEPRECATION")
    private fun configureSettings() {
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
    }

    private fun configureClients() {
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean = shouldBlockNavigation(
                uri = request?.url,
                isForMainFrame = request?.isForMainFrame == true
            )

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                url: String?
            ): Boolean = shouldBlockNavigationUrl(url)

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? = VirtualAssetLoader.interceptDashboardRequest(
                context = context,
                uri = request?.url,
                isMainFrame = request?.isForMainFrame == true,
                requestHeaders = request?.requestHeaders
            )

            @Deprecated("Deprecated in Java")
            override fun shouldInterceptRequest(
                view: WebView?,
                url: String?
            ): WebResourceResponse? = VirtualAssetLoader.interceptDashboardUrl(context, url)

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url == null || VirtualAssetLoader.isAllowedDashboardDocumentUrl(url)) {
                    isPageLoaded = true
                    flushQueuedEvents()
                    onDashboardPageReady?.invoke()
                }
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean = false

            override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                if (cm != null) {
                    RustCoreBridge.recordConsoleLog(
                        level = cm.messageLevel()?.name ?: "LOG",
                        message = cm.message().orEmpty(),
                        source = "${cm.sourceId().orEmpty()}:${cm.lineNumber()}"
                    )
                }
                return true
            }
        }
    }

    override fun loadUrl(url: String) {
        if (!VirtualAssetLoader.isAllowedDashboardDocumentUrl(url)) {
            return
        }
        super.loadUrl(url)
    }

    override fun loadUrl(url: String, additionalHttpHeaders: MutableMap<String, String>) {
        if (!VirtualAssetLoader.isAllowedDashboardDocumentUrl(url)) {
            return
        }
        super.loadUrl(url, additionalHttpHeaders)
    }

    /** 加载原版 1:1 桌面首页，并在发起加载前重置宿主运行时引导密钥与插件句柄会话。 */
    fun loadDashboardHome() {
        isPageLoaded = false
        onPageSessionReset?.invoke()
        super.loadUrl(DASHBOARD_ASSET_URL)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent?): Boolean {
        if (event != null && touchController.shouldPassThroughToMap(
                x = event.x,
                y = event.y,
                isMapDisplaying = isMapDisplayingProvider()
            )
        ) {
            // 零延迟返回 false，将触摸手势直接穿透给底层 Layer 0 导航画中画 SurfaceView
            return false
        }
        return super.onTouchEvent(event)
    }

    /**
     * 线程安全地向前端推送 `window.__carosEvent(type, payload)`；页面加载完成前自动入队缓存。
     */
    fun emitEventToJs(type: String, payloadJson: String) {
        val safePayload = payloadJson.trim().ifEmpty { "{}" }
        val task = Runnable {
            if (!isPageLoaded) {
                if (pendingJsEvents.size >= 64) pendingJsEvents.removeFirst()
                pendingJsEvents.addLast(type to safePayload)
                return@Runnable
            }
            evalEventNow(type, safePayload)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else mainHandler.post(task)
    }

    /**
     * 触发前端指定插件热重载 `window.__carosHotReload(id, oneTimeTicket)` 并通过回调返回执行结果 JSON。
     */
    fun requestPluginHotReload(pluginId: String, onComplete: (String) -> Unit) {
        val cleanId = pluginId.trim()
        val quotedId = JSONObject.quote(cleanId)
        mainHandler.post {
            if (!isPageLoaded || cleanId.isEmpty()) {
                onComplete("""{"ok":true,"id":$quotedId,"skipped":true}""")
                return@post
            }
            val quotedTicket = JSONObject.quote(hotReloadTicketIssuer?.invoke(cleanId).orEmpty())
            jsEvaluateCallCount++
            evaluateJavascript(
                "window.__carosHotReload ? window.__carosHotReload($quotedId, $quotedTicket) : {\"ok\":true,\"id\":$quotedId}"
            ) { rawEval ->
                val clean = unquoteEvaluateResult(rawEval)
                onComplete(clean.ifBlank { """{"ok":true,"id":$quotedId}""" })
            }
        }
    }

    private fun flushQueuedEvents() {
        while (pendingJsEvents.isNotEmpty()) {
            val (t, p) = pendingJsEvents.removeFirst()
            evalEventNow(t, p)
        }
    }

    private fun evalEventNow(type: String, payloadJson: String) {
        val quotedType = JSONObject.quote(type)
        val quotedPayloadJson = JSONObject.quote(payloadJson)
        jsEvaluateCallCount++
        evaluateJavascript(
            "window.__carosEvent && window.__carosEvent($quotedType, $quotedPayloadJson);",
            null
        )
    }

    private fun unquoteEvaluateResult(raw: String?): String {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s == "null") return ""
        return if (s.startsWith("\"") && s.endsWith("\"")) {
            runCatching { JSONObject("""{"v":$s}""").optString("v", "") }.getOrDefault("")
        } else s
    }
}
