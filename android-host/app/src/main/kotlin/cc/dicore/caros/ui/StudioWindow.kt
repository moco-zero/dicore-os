package cc.dicore.caros.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * 独立受信的插件工作室全屏浮层（通过虚拟安全域加载 `https://appassets.androidplatform.net/assets/dashboard/studio.html`，注入桥接名 `"Studio"`）。
 *
 * 安全隔离与零泄漏生命周期规范（v0.2.3 专项加固）：
 * 1. **按需懒加载**：构造期绝不实例化 `WebView`（冷启动 `hasAllocatedWebView() == false`，省去第二个 Chromium 实例数十 MB 内存与冷启动耗时）；
 *    首次调用 [showStudio] 时通过 [ensureStudioWebView] 延迟创建并挂载，关闭 [hideStudio] 后启动 `120_000ms`（2 分钟）空闲自动销毁回收；
 * 2. **100% 确定性离线沙箱**：移除 `blockNetworkLoads = true`（避免 Android 10 Chromium 拦截 `https://appassets.androidplatform.net` 主文档），
 *    在 `shouldInterceptRequest` 中仅允许 [VirtualAssetLoader] 服务 APK 内部资产，其余任何域名/协议一律硬返回 `403 Forbidden`；
 * 3. **全量资源释放**：提供 [releaseResources] 供 `MainActivity.onDestroy()` 彻底销毁内部 `WebView`、清理 `Handler` 回调与工作线程。
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class StudioWindow @JvmOverloads constructor(
    context: Context,
    private val touchController: TouchPassThroughController,
    private val networkDelegateProvider: () -> NetworkAiDelegate?,
    private val hotReloadInvoker: (String, (String) -> Unit) -> Unit,
    private val pluginRevocationHook: (String) -> Unit = {}
) : FrameLayout(context) {

    companion object {
        const val STUDIO_ASSET_URL = VirtualAssetLoader.STUDIO_HOME_URL
        const val MODAL_TAG_STUDIO = "modal.studio.window"
        /** 关闭工作室浮层后的空闲自动回收延迟（2 分钟 = 120,000 ms）。 */
        internal const val IDLE_RECLAIM_DELAY_MS = 120_000L
        /** 深色主题预置 WebView 底色（对齐 `studio.css` `body.dark` `#0c1118`，消除首次加载 0.5s 浅色闪白）。 */
        val DARK_PRELOAD_BG_COLOR: Int = Color.parseColor("#0C1118")
        /** 浅色主题预置 WebView 底色（对齐 `studio.css` `:root` `#ecefff`）。 */
        val LIGHT_PRELOAD_BG_COLOR: Int = Color.parseColor("#ECEFFF")
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val studioExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dicore-studio-worker").apply { isDaemon = true }
    }

    /** 按需延迟分配的内部 WebView（冷启动与空闲回收后均为 `null`）。 */
    private var studioWebView: WebView? = null
    private var activeKeyDialog: AlertDialog? = null
    private var initializedPage = false
    private var latestThemeJson: String = ""

    /** 记录最近一次应用至 Studio WebView 的预置背景色（供 L3 单元测试断言无闪白预置逻辑）。 */
    internal var lastPreloadedWebViewBgColor: Int = Color.TRANSPARENT
        private set

    @Volatile
    private var activeTaskCancelled = false

    /** 关闭浮层 2 分钟仍未再次打开时自动移除并销毁 `studioWebView`，归还 Chromium 渲染内存。 */
    private val idleReclaimRunnable = Runnable {
        if (!isVisibleWindow()) {
            destroyStudioWebView()
        }
    }

    init {
        visibility = View.GONE
        setBackgroundColor(Color.parseColor("#E60B101B"))
    }

    /** 查询当前是否已分配内部 Studio `WebView` 实例（供 L3 懒加载与回收单元测试断言）。 */
    internal fun hasAllocatedWebView(): Boolean = studioWebView != null

    /** 仅供 L3 单元测试检查 `StudioWindow` 实际下发至 `evaluateJavascript` 的安全转义脚本。 */
    @JvmSynthetic
    internal fun peekStudioWebViewForTest(): WebView? = studioWebView

    /** 判断插件工作室当前是否处于可见展示态。 */
    fun isVisibleWindow(): Boolean = visibility == View.VISIBLE

    /** 呼出插件工作室浮层并立即锁死底层地图触摸穿透（首次呼出时按需创建 WebView 并预置深/浅底色，彻底消除闪白）。 */
    fun showStudio() {
        val preloadBg = resolveStudioPreloadBgColor()
        applyPreloadBackground(preloadBg)
        runOnMain {
            mainHandler.removeCallbacks(idleReclaimRunnable)
            touchController.setModalOpen(MODAL_TAG_STUDIO, true)
            val wv = ensureStudioWebView()
            applyPreloadBackground(resolveStudioPreloadBgColor())
            visibility = View.VISIBLE
            bringToFront()
            if (!initializedPage) {
                initializedPage = true
                wv.loadUrl(STUDIO_ASSET_URL)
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
        studioWebView?.setBackgroundColor(bgColor)
        setBackgroundColor(
            if (bgColor == DARK_PRELOAD_BG_COLOR) Color.parseColor("#F20B101B")
            else Color.parseColor("#F2ECEFFF")
        )
    }

    @Suppress("DEPRECATION")
    private fun ensureStudioWebView(): WebView {
        studioWebView?.let { return it }
        val initialBg = if (lastPreloadedWebViewBgColor != Color.TRANSPARENT) {
            lastPreloadedWebViewBgColor
        } else {
            resolveStudioPreloadBgColor()
        }
        val wv = WebView(context).apply {
            setBackgroundColor(initialBg)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                allowFileAccessFromFileURLs = false
                allowUniversalAccessFromFileURLs = false
                cacheMode = WebSettings.LOAD_DEFAULT
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse = VirtualAssetLoader.interceptStudioOfflineRequest(context, request?.url)

                @Deprecated("Deprecated in Java")
                override fun shouldInterceptRequest(
                    view: WebView?,
                    url: String?
                ): WebResourceResponse = VirtualAssetLoader.interceptStudioOfflineUrl(context, url)

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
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
            addJavascriptInterface(StudioBridge(), "Studio")
        }
        addView(wv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        studioWebView = wv
        initializedPage = false
        return wv
    }

    /** 关闭插件工作室浮层、释放模态穿透锁，并启动 2 分钟空闲延迟销毁定时器。 */
    fun hideStudio() {
        runOnMain {
            dismissActiveKeyDialog()
            if (visibility == View.VISIBLE) {
                RustCoreBridge.studioDiscardKey()
                visibility = View.GONE
                touchController.setModalOpen(MODAL_TAG_STUDIO, false)
                sendToStudioJs("hidden", "{}")
            }
            if (studioWebView != null) {
                mainHandler.removeCallbacks(idleReclaimRunnable)
                mainHandler.postDelayed(idleReclaimRunnable, IDLE_RECLAIM_DELAY_MS)
            }
        }
    }

    /** 安全卸载并彻底销毁内部 `studioWebView`，重置初始化状态以支持后续再次按需拉起。 */
    internal fun destroyStudioWebView() {
        mainHandler.removeCallbacks(idleReclaimRunnable)
        val wv = studioWebView ?: return
        studioWebView = null
        initializedPage = false
        runCatching { removeView(wv) }
        runCatching { wv.stopLoading() }
        runCatching { wv.removeJavascriptInterface("Studio") }
        runCatching { wv.webChromeClient = null }
        runCatching { wv.destroy() }
    }

    /** 宿主 `MainActivity.onDestroy()` 专用：取消全部回调、销毁内部 `WebView` 并关闭后台执行器。 */
    fun releaseResources() {
        activeTaskCancelled = true
        mainHandler.removeCallbacksAndMessages(null)
        touchController.setModalOpen(MODAL_TAG_STUDIO, false)
        runOnMain {
            dismissActiveKeyDialog()
            destroyStudioWebView()
        }
        runCatching { studioExecutor.shutdownNow() }
    }

    private fun dismissActiveKeyDialog() {
        val dlg = activeKeyDialog ?: return
        activeKeyDialog = null
        runCatching { if (dlg.isShowing) dlg.dismiss() }
    }

    /** 同步桌面主题配置到插件工作室界面，并即时刷新 WebView 预置底色。 */
    fun updateThemeJson(themeJson: String) {
        latestThemeJson = themeJson
        applyPreloadBackground(resolveStudioPreloadBgColor())
        if (initializedPage && studioWebView != null) {
            sendToStudioJs("theme", themeJson)
        }
    }

    /** 仅供 L3 单元测试监听 `StudioBridge` 向前端推送的 `window.receive(type, data)` 事件载荷。 */
    @Volatile
    internal var studioJsObserverForTest: ((String, String) -> Unit)? = null

    /** 向 `core-studio.js` 推送 `window.receive(type, data)` 回调（强制经 `JSONObject.quote` + `JSON.parse` 隔离，杜绝跨 WebView 字面量拼接注入）。 */
    fun sendToStudioJs(type: String, payloadJson: String) {
        val safeJson = payloadJson.trim().ifEmpty { "{}" }
        studioJsObserverForTest?.invoke(type, safeJson)
        val quotedType = JSONObject.quote(type)
        val quotedJson = JSONObject.quote(safeJson)
        runOnMain {
            studioWebView?.evaluateJavascript(
                "window.receive && window.receive($quotedType, JSON.parse($quotedJson));",
                null
            )
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun submitStudioTask(task: () -> Unit) {
        if (studioExecutor.isShutdown) return
        try {
            studioExecutor.execute(task)
        } catch (_: RejectedExecutionException) {
            // 宿主销毁期静默忽略已取消任务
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
            submitStudioTask {
                val res = executeStudioOp(json.orEmpty())
                sendToStudioJs(tok, res.toString())
            }
        }

        @JavascriptInterface
        fun model(): String = RustCoreBridge.studioModel()

        @JavascriptInterface
        fun fetchModels(token: String?, url: String?) {
            val tok = token.orEmpty()
            submitStudioTask {
                val delegate = networkDelegateProvider()
                val studioCred = runCatching { JSONObject(RustCoreBridge.studioCredentials()) }.getOrNull()
                val req = JSONObject().put("base_url", url.orEmpty()).toString()
                val res = delegate?.fetchModelsDirectSync(req, studioCred)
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
                val hostAct = context as? Activity
                if (hostAct != null && (hostAct.isFinishing || hostAct.isDestroyed)) {
                    return@post
                }
                dismissActiveKeyDialog()
                val input = EditText(context).apply {
                    hint = "请输入大模型 API Key（如 sk-...）"
                    inputType = if (reveal) {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    } else {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    }
                }
                activeKeyDialog = runCatching {
                    AlertDialog.Builder(context)
                        .setTitle("配置插件工作室 API 密钥")
                        .setView(input)
                        .setPositiveButton("暂存") { _, _ ->
                            activeKeyDialog = null
                            RustCoreBridge.studioStageKey(targetUrl, input.text?.toString().orEmpty())
                            sendToStudioJs("key.changed", "{}")
                        }
                        .setNegativeButton("取消") { _, _ -> activeKeyDialog = null }
                        .setOnDismissListener { activeKeyDialog = null }
                        .show()
                }.getOrNull()
            }
        }

        @JavascriptInterface
        fun keyState(url: String?): String = RustCoreBridge.studioKeyState(url.orEmpty())

        @JavascriptInterface
        fun configure(url: String?, model: String?, privileged: Boolean): String =
            RustCoreBridge.studioConfigure(url.orEmpty(), model.orEmpty(), privileged)

        /**
         * Studio AI 辅助生成任务入口（v0.2.x 占位契约，边界登记于 `docs/RISK_AND_TEST_BOUNDARIES.md` P3-2）：
         * 当前版本校验 Studio 独立凭据合法性并返回确定性就绪回执（标注 `placeholder = true`），
         * 尚未接入多轮自主工具调用改码循环；手工源码编辑、乐观锁保存、8 快照回滚与模型同源探测均已全量实装。
         */
        @JavascriptInterface
        fun run(id: String?, text: String?, @Suppress("UNUSED_PARAMETER") history: String?) {
            val reqId = id.orEmpty().ifEmpty { "studio_${System.currentTimeMillis()}" }
            activeTaskCancelled = false
            submitStudioTask {
                val cred = JSONObject(RustCoreBridge.studioCredentials())
                if (cred.optString("apiKey", "").isBlank() && cred.optString("url", "").contains("api.deepseek.com")) {
                    sendToStudioJs(
                        "studio.error",
                        JSONObject().put("reqId", reqId).put("error", "请先点击右上角模型设置配置 Studio API 密钥").toString()
                    )
                    return@submitStudioTask
                }
                if (!activeTaskCancelled) {
                    sendToStudioJs(
                        "studio.done",
                        JSONObject()
                            .put("reqId", reqId)
                            .put("placeholder", true)
                            .put("text", "已就绪：${text.orEmpty().take(80)}")
                            .toString()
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
                "toggle" -> {
                    val enabled = req.optBoolean("enabled", true)
                    JSONObject(RustCoreBridge.pluginSetEnabled(id, enabled)).also { r ->
                        if (!enabled && r.optBoolean("ok", false)) {
                            pluginRevocationHook(id)
                        }
                    }
                }
                "delete" -> JSONObject(RustCoreBridge.pluginDelete(id)).also { r ->
                    if (r.optBoolean("ok", false)) {
                        pluginRevocationHook(id)
                    }
                }
                "reload" -> return awaitHotReload(id)
                else -> return JSONObject().put("ok", false).put("error", "未知 Studio 指令: $op")
            }
            if (res.optBoolean("ok", false)) awaitHotReload(id) else res
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Studio 操作异常")
        }
    }
}
