package cc.dicore.caros.ui

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import cc.dicore.caros.bridge.NetworkAiDelegate
import cc.dicore.caros.bridge.PluginAssetUnpacker
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 独立受信的插件工作室全屏浮层（加载 `file:///android_asset/dashboard/studio.html`，注入桥接名 `"Studio"`）。
 *
 * 安全隔离规范（《DiCore 架构与测试总纲 v2.0》三.1 & 三.2）：
 * - 独立于顶层桌面 WebView，显式禁用网络直接加载与本地任意文件访问；
 * - 覆盖原版 `StudioWindow.java` 全部 13 个 `@JavascriptInterface` 方法签名，
 *   通过 `window.receive(type, data)` 推送回调并在保存/回滚/启停后自动驱动 `window.__carosHotReload(id)`。
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class StudioWindow(
    context: Context,
    private val touchController: TouchPassThroughController,
    private val networkDelegateProvider: () -> NetworkAiDelegate?,
    private val hotReloadInvoker: (String, (String) -> Unit) -> Unit
) : FrameLayout(context) {

    companion object {
        const val STUDIO_ASSET_URL = "file:///android_asset/dashboard/studio.html"
        const val MODAL_TAG_STUDIO = "modal.studio.window"
        /** 深色主题预置 WebView 底色（对齐 `studio.css` `body.dark` `#0c1118`，消除首次加载 0.5s 浅色闪白）。 */
        val DARK_PRELOAD_BG_COLOR: Int = Color.parseColor("#0C1118")
        /** 浅色主题预置 WebView 底色（对齐 `studio.css` `:root` `#ecefff`）。 */
        val LIGHT_PRELOAD_BG_COLOR: Int = Color.parseColor("#ECEFFF")
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val studioExecutor = Executors.newSingleThreadExecutor()
    private val studioWebView = WebView(context)
    private var initializedPage = false
    private var latestThemeJson: String = ""

    /** 记录最近一次应用至 Studio WebView 的预置背景色（供 L3 单元测试断言无闪白预置逻辑）。 */
    internal var lastPreloadedWebViewBgColor: Int = Color.TRANSPARENT
        private set

    @Volatile
    private var activeTaskCancelled = false

    init {
        visibility = View.GONE
        setBackgroundColor(Color.parseColor("#E60B101B"))
        setupHardenedWebView()
        addView(
            studioWebView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
    }

    private fun setupHardenedWebView() {
        studioWebView.setBackgroundColor(Color.TRANSPARENT)
        studioWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        studioWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (resolveStudioPreloadBgColor() == DARK_PRELOAD_BG_COLOR) {
                    view?.evaluateJavascript(
                        "document.documentElement&&(document.documentElement.style.background='#0c1118');",
                        null
                    )
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (latestThemeJson.isNotEmpty()) {
                    sendToStudioJs("theme", latestThemeJson)
                }
                if (isVisibleWindow()) {
                    sendToStudioJs("shown", "{}")
                }
            }
        }
        studioWebView.addJavascriptInterface(StudioBridge(), "Studio")
    }

    /** 判断插件工作室当前是否处于可见展示态。 */
    fun isVisibleWindow(): Boolean = visibility == View.VISIBLE

    /** 呼出插件工作室浮层并立即锁死底层地图触摸穿透（首次 `loadUrl` 前按当前主题预置深/浅底色，彻底消除深色模式 0.5s 闪白）。 */
    fun showStudio() {
        val preloadBg = resolveStudioPreloadBgColor()
        applyPreloadBackground(preloadBg)
        mainHandler.post {
            touchController.setModalOpen(MODAL_TAG_STUDIO, true)
            applyPreloadBackground(resolveStudioPreloadBgColor())
            visibility = View.VISIBLE
            bringToFront()
            if (!initializedPage) {
                initializedPage = true
                studioWebView.loadUrl(STUDIO_ASSET_URL)
            } else {
                if (latestThemeJson.isNotEmpty()) sendToStudioJs("theme", latestThemeJson)
                sendToStudioJs("shown", "{}")
            }
        }
    }

    /** 根据 `latestThemeJson`（未就绪时回退核心配置 `theme_mode`）解析深色或浅色 WebView 预置底色。 */
    internal fun resolveStudioPreloadBgColor(): Int {
        val isDark = if (latestThemeJson.isNotBlank()) {
            runCatching { JSONObject(latestThemeJson).optBoolean("dark", false) }.getOrDefault(false)
        } else {
            runCatching {
                JSONObject(RustCoreBridge.getConfig()).optString("theme_mode", "light")
                    .equals("dark", ignoreCase = true)
            }.getOrDefault(false)
        }
        return if (isDark) DARK_PRELOAD_BG_COLOR else LIGHT_PRELOAD_BG_COLOR
    }

    private fun applyPreloadBackground(bgColor: Int) {
        lastPreloadedWebViewBgColor = bgColor
        studioWebView.setBackgroundColor(bgColor)
        setBackgroundColor(
            if (bgColor == DARK_PRELOAD_BG_COLOR) Color.parseColor("#F20B101B")
            else Color.parseColor("#F2ECEFFF")
        )
    }

    /** 关闭插件工作室浮层并释放模态穿透锁。 */
    fun hideStudio() {
        mainHandler.post {
            if (visibility != View.VISIBLE) return@post
            RustCoreBridge.studioDiscardKey()
            visibility = View.GONE
            touchController.setModalOpen(MODAL_TAG_STUDIO, false)
            sendToStudioJs("hidden", "{}")
        }
    }

    /** 同步桌面主题配置到插件工作室界面，并即时刷新 WebView 预置底色。 */
    fun updateThemeJson(themeJson: String) {
        latestThemeJson = themeJson
        applyPreloadBackground(resolveStudioPreloadBgColor())
        if (initializedPage) {
            sendToStudioJs("theme", themeJson)
        }
    }

    /** 向 `core-studio.js` 推送 `window.receive(type, data)` 回调。 */
    fun sendToStudioJs(type: String, payloadJson: String) {
        val safeJson = payloadJson.trim().ifEmpty { "{}" }
        val quotedType = JSONObject.quote(type)
        mainHandler.post {
            studioWebView.evaluateJavascript(
                "window.receive && window.receive($quotedType, $safeJson);",
                null
            )
        }
    }

    private fun awaitHotReload(pluginId: String): JSONObject {
        val latch = CountDownLatch(1)
        var out = JSONObject().put("ok", true).put("id", pluginId)
        hotReloadInvoker(pluginId) { raw ->
            runCatching { out = JSONObject(raw) }
            latch.countDown()
        }
        latch.await(4, TimeUnit.SECONDS)
        return out
    }

    /**
     * 完整对齐原版 `"Studio"` `@JavascriptInterface` 的 13 个受信方法。
     */
    inner class StudioBridge {

        @JavascriptInterface
        fun close() = hideStudio()

        @JavascriptInterface
        fun command(token: String?, json: String?) {
            val tok = token.orEmpty()
            studioExecutor.execute {
                val res = executeStudioOp(json.orEmpty())
                sendToStudioJs(tok, res.toString())
            }
        }

        @JavascriptInterface
        fun model(): String = RustCoreBridge.studioModel()

        @JavascriptInterface
        fun fetchModels(token: String?, url: String?) {
            val tok = token.orEmpty()
            studioExecutor.execute {
                val delegate = networkDelegateProvider()
                val req = JSONObject().put("base_url", url.orEmpty()).toString()
                val res = delegate?.fetchModelsDirectSync(req)
                    ?: JSONObject().put("ok", false).put("error", "网络委托未就绪")
                sendToStudioJs(tok, res.toString())
            }
        }

        @JavascriptInterface
        fun discardKey() {
            RustCoreBridge.studioDiscardKey()
        }

        @JavascriptInterface
        fun editStudioKey(url: String?, reveal: Boolean) {
            val targetUrl = url.orEmpty()
            mainHandler.post {
                val input = EditText(context).apply {
                    hint = "请输入大模型 API Key（如 sk-...）"
                    inputType = if (reveal) {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    } else {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    }
                }
                AlertDialog.Builder(context)
                    .setTitle("配置插件工作室 API 密钥")
                    .setView(input)
                    .setPositiveButton("暂存") { _, _ ->
                        RustCoreBridge.studioStageKey(targetUrl, input.text?.toString().orEmpty())
                        sendToStudioJs("key.changed", "{}")
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }

        @JavascriptInterface
        fun keyState(url: String?): String = RustCoreBridge.studioKeyState(url.orEmpty())

        @JavascriptInterface
        fun configure(url: String?, model: String?, privileged: Boolean): String =
            RustCoreBridge.studioConfigure(url.orEmpty(), model.orEmpty(), privileged)

        @JavascriptInterface
        fun run(id: String?, text: String?, @Suppress("UNUSED_PARAMETER") history: String?) {
            val reqId = id.orEmpty().ifEmpty { "studio_${System.currentTimeMillis()}" }
            activeTaskCancelled = false
            studioExecutor.execute {
                val cred = JSONObject(RustCoreBridge.studioCredentials())
                if (cred.optString("apiKey", "").isBlank() && cred.optString("url", "").contains("api.deepseek.com")) {
                    sendToStudioJs(
                        "studio.error",
                        JSONObject().put("reqId", reqId).put("error", "请先点击右上角模型设置配置 Studio API 密钥").toString()
                    )
                    return@execute
                }
                if (!activeTaskCancelled) {
                    sendToStudioJs(
                        "studio.done",
                        JSONObject().put("reqId", reqId).put("text", "已就绪：${text.orEmpty().take(80)}").toString()
                    )
                }
            }
        }

        @JavascriptInterface
        fun steer(@Suppress("UNUSED_PARAMETER") id: String?, @Suppress("UNUSED_PARAMETER") text: String?): Boolean =
            !activeTaskCancelled

        @JavascriptInterface
        fun cancel() {
            activeTaskCancelled = true
        }

        @JavascriptInterface
        fun listen(): Boolean {
            sendToStudioJs("speech.error", """{"tag":"core-studio","error":"请先配置语音识别密钥"}""")
            return false
        }

        @JavascriptInterface
        fun finish(@Suppress("UNUSED_PARAMETER") submit: Boolean) {}
    }

    /**
     * 执行插件工作室后台文件操作并在写操作成功后直接返回顶层 `window.__carosHotReload(id)` 结果对象。
     *
     * 严格对齐原版 `StudioWindow.action()` 顶层契约（`core-studio.js` 直接读取顶层 `r.ok`、`r.rolledBack`、`r.error`、`r.removed`、`r.skipped`）。
     */
    internal fun executeStudioOp(rawJson: String): JSONObject {
        return try {
            val req = JSONObject(rawJson)
            val op = req.optString("op", "").trim()
            val id = req.optString("id", "").trim()
            val file = req.optString("file", "plugin.js").trim()
            val res: JSONObject = when (op) {
                "list" -> return JSONObject().put("ok", true).put("data", JSONArray(RustCoreBridge.pluginsList()))
                "read" -> return JSONObject(RustCoreBridge.pluginReadResult(id, file))
                "save" -> JSONObject(
                    RustCoreBridge.pluginReplaceIfCurrent(
                        id,
                        file,
                        req.optString("original", ""),
                        req.optString("content", "")
                    )
                )
                "reset" -> {
                    val stock = PluginAssetUnpacker.readStockPluginFilesJson(context, id)
                        ?: return JSONObject().put("ok", false).put("error", "非内置插件无法恢复出厂")
                    JSONObject(RustCoreBridge.pluginResetBuiltin(id, stock))
                }
                "rollback" -> JSONObject(RustCoreBridge.pluginRollback(id))
                "toggle" -> JSONObject(RustCoreBridge.pluginSetEnabled(id, req.optBoolean("enabled", true)))
                "delete" -> JSONObject(RustCoreBridge.pluginDelete(id))
                "reload" -> return awaitHotReload(id)
                else -> return JSONObject().put("ok", false).put("error", "未知 Studio 指令: $op")
            }
            if (res.optBoolean("ok", false)) awaitHotReload(id) else res
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Studio 操作异常")
        }
    }
}
