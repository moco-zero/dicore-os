package cc.dicore.caros.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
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

    companion object {
        const val DASHBOARD_ASSET_URL = VirtualAssetLoader.DASHBOARD_HOME_URL
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingJsEvents = ArrayDeque<Pair<String, String>>()

    @Volatile
    var isPageLoaded: Boolean = false
        private set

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
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
    }

    private fun configureClients() {
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? = VirtualAssetLoader.interceptDashboardRequest(context, request?.url)

            @Deprecated("Deprecated in Java")
            override fun shouldInterceptRequest(
                view: WebView?,
                url: String?
            ): WebResourceResponse? = VirtualAssetLoader.interceptDashboardUrl(context, url)

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                isPageLoaded = true
                flushQueuedEvents()
                onDashboardPageReady?.invoke()
            }
        }
        webChromeClient = object : WebChromeClient() {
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

    /** 加载原版 1:1 桌面首页。 */
    fun loadDashboardHome() {
        isPageLoaded = false
        loadUrl(DASHBOARD_ASSET_URL)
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
     * 触发前端指定插件热重载 `window.__carosHotReload(id)` 并通过回调返回执行结果 JSON。
     */
    fun requestPluginHotReload(pluginId: String, onComplete: (String) -> Unit) {
        val quotedId = JSONObject.quote(pluginId)
        mainHandler.post {
            if (!isPageLoaded) {
                onComplete("""{"ok":true,"id":$quotedId,"skipped":true}""")
                return@post
            }
            evaluateJavascript(
                "window.__carosHotReload ? window.__carosHotReload($quotedId) : {\"ok\":true,\"id\":$quotedId}"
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
        evaluateJavascript(
            "window.__carosEvent && window.__carosEvent($quotedType, $payloadJson);",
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
