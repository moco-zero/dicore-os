package cc.dicore.caros.bridge

import android.content.Context
import android.content.res.Configuration
import android.webkit.JavascriptInterface
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.pip.PipDisplayHost
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 100% 兼容原版 `HostJsBridge.java` 全部 `@JavascriptInterface` 方法签名的 `window.CarOSNative` 同名桥接器。
 *
 * - WebView 注入名称严格固定为 `"CarOSNative"`；
 * - 所有核心业务状态、车况清洗仿真、7 域权限校验、插件文件快照回滚与配置/KV/API 脱敏均委托至 [RustCoreBridge]；
 * - 所有异步 `*Async(reqId, ...)` 方法均在后台线程池执行并通过 `window.__carosEvent("rpc.result", {reqId, ok, data, error})` 回调前端 `makeRpc`。
 */
class CarOSNativeBridge(
    private val context: Context,
    private val bydRawBridge: BydRawBridge,
    private val pipHostProvider: () -> PipDisplayHost?,
    private val emitter: HostEventEmitter,
    val networkDelegate: NetworkAiDelegate = NetworkAiDelegate(emitter)
) {

    companion object {
        private val FORBIDDEN_DIRECT_CONFIG_KEYS = setOf(
            "api_key",
            "volc_speech_key",
            "base_url",
            "volc_speech_base"
        )
        private val DASHBOARD_ALLOWED_UI_CONFIG_KEYS = setOf("theme_mode", "nav_map")
    }

    /** 有界守护 I/O 线程池（core=2, max=4, keepAlive=60s, queue=64, CallerRunsPolicy），杜绝无界线程膨胀与泄漏。 */
    private val ioExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
        2,
        4,
        60L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(64),
        ThreadFactory { r ->
            Thread(r, "dicore-bridge-io-${ioThreadSeq.getAndIncrement()}").apply {
                isDaemon = true
            }
        },
        ThreadPoolExecutor.CallerRunsPolicy()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    val systemDelegate = SystemMediaDelegate(context, bydRawBridge, pipHostProvider, emitter)
    val bydDelegate = BydBridgeDelegate(bydRawBridge, emitter) { task -> submitIo(task) }
    val sysProviderDelegate = SysProviderDelegate(context, emitter)
    private val contextRegistry = PluginContextRegistry()

    /** 重置当前桌面页面会话并吊销全部旧插件句柄（由 `CarDashboardWebView` 页面重新加载时触发）。 */
    fun resetRuntimeSession() {
        contextRegistry.resetPageSession()
    }

    /** 仅供宿主 Kotlin 侧与 L3 单测签发真实绑定句柄（`@JvmSynthetic` 确保 WebView JS 反射完全不可见）。 */
    @JvmSynthetic
    internal fun issueHostPluginContext(pluginId: String): String =
        contextRegistry.issueHostBoundContextForTest(pluginId)

    /** 仅供宿主 `CarDashboardWebView` 签发绑定目标插件的单次即焚热重载票据（`@JvmSynthetic` 对 JS 反射完全不可见）。 */
    @JvmSynthetic
    internal fun issueHostHotReloadTicket(pluginId: String): String =
        contextRegistry.issueHotReloadTicket(pluginId)

    /** 仅供宿主 Kotlin L3 单测吊销指定插件句柄。 */
    @JvmSynthetic
    internal fun revokeHostPluginContext(pluginId: String) {
        contextRegistry.revokeHostBoundContextForTest(pluginId)
    }

    /** 解析宿主强绑定上下文句柄；若传入明文 `pluginId`（如 `__dashboard__`、`core-settings-studio`）或无效句柄则立即返回拒绝 JSON。 */
    private fun resolveBoundPluginOrDeniedJson(
        callerToken: String?,
        requiredDomain: String,
        enforceGatewayDomain: Boolean = false
    ): Pair<String?, String?> {
        val boundPluginId = contextRegistry.resolveBoundPluginId(callerToken)
            ?: return null to contextRegistry.buildForgedCallerDeniedJson(callerToken, requiredDomain)
        if (enforceGatewayDomain) {
            val chk = runCatching {
                JSONObject(RustCoreBridge.checkPluginDomain(boundPluginId, requiredDomain))
            }.getOrElse {
                JSONObject().put("ok", false).put("denied", true).put("error", "权限网关校验异常")
            }
            if (!chk.optBoolean("ok", false)) {
                return null to chk.toString()
            }
        }
        return boundPluginId to null
    }

    /** 异步桥接入口统一解析真实插件句柄并校验所需能力域，伪造身份或未授权时立即派发 `denied` RPC 并阻断执行。 */
    private fun resolveBoundCallerForAsyncOrReject(
        reqId: String,
        callerToken: String?,
        vararg requiredDomains: String
    ): String? {
        val primaryDomain = requiredDomains.firstOrNull().orEmpty()
        val boundPluginId = contextRegistry.resolveBoundPluginId(callerToken)
        if (boundPluginId == null) {
            val denied = JSONObject(contextRegistry.buildForgedCallerDeniedJson(callerToken, primaryDomain))
                .put("reqId", reqId)
            emitter.dispatchEventToJs("rpc.result", denied.toString())
            return null
        }
        for (domain in requiredDomains) {
            if (!enforceAsyncDomainOrReject(reqId, boundPluginId, domain)) {
                return null
            }
        }
        return boundPluginId
    }

    /** 在宿主桥接入口统一强制核验已绑定插件的能力域，未获授权时立即回调标准 `denied` RPC 结果并阻断执行。 */
    private fun enforceAsyncDomainOrReject(
        reqId: String,
        boundPluginId: String,
        requiredDomain: String
    ): Boolean {
        val chk = runCatching {
            JSONObject(RustCoreBridge.checkPluginDomain(boundPluginId, requiredDomain))
        }.getOrElse {
            JSONObject().put("ok", false).put("denied", true).put("error", "权限网关校验异常")
        }
        if (!chk.optBoolean("ok", false)) {
            emitter.dispatchEventToJs("rpc.result", chk.put("reqId", reqId).toString())
            return false
        }
        return true
    }

    /** 释放桥接后台 I/O 线程池（由 `MainActivity.onDestroy()` 统一调用）。 */
    fun shutdown() {
        runCatching { ioExecutor.shutdownNow() }
    }

    internal fun isIoShutdown(): Boolean = ioExecutor.isShutdown

    private fun submitIo(task: () -> Unit) {
        if (ioExecutor.isShutdown) return
        try {
            ioExecutor.execute(task)
        } catch (_: RejectedExecutionException) {
            // 宿主销毁期静默忽略已拒绝的异步任务
        }
    }

    // ==================== 0. 宿主引导会话单次锁定与真实插件上下文绑定 ====================

    @JavascriptInterface
    fun claimRuntimeSession(): String = contextRegistry.claimRuntimeSession()

    @JavascriptInterface
    fun bindPluginContext(runtimeSecret: String?, pluginId: String?): String =
        contextRegistry.bindPluginContext(runtimeSecret, pluginId)

    @JavascriptInterface
    fun revokePluginContext(runtimeSecret: String?, pluginId: String?): String =
        contextRegistry.revokePluginContext(runtimeSecret, pluginId)

    @JavascriptInterface
    fun hostRollbackPluginOnMountError(runtimeSecret: String?, pluginId: String?): String {
        if (!contextRegistry.verifyRuntimeSecret(runtimeSecret)) {
            return contextRegistry.buildForgedCallerDeniedJson(pluginId, "plugin.manage")
        }
        return RustCoreBridge.pluginRollback(pluginId.orEmpty())
    }

    @JavascriptInterface
    fun authorizeAiToolInvocation(callerToken: String?, targetPluginId: String?): String =
        contextRegistry.authorizeAiToolInvocation(callerToken, targetPluginId)

    @JavascriptInterface
    fun authorizePluginHotReload(callerToken: String?, targetPluginId: String?): String =
        contextRegistry.authorizePluginHotReload(callerToken, targetPluginId)

    @JavascriptInterface
    fun authorizePluginEvent(callerToken: String?, eventType: String?): String =
        contextRegistry.authorizePluginEvent(callerToken, eventType)

    @JavascriptInterface
    fun consumeHotReloadTicket(ticket: String?, pluginId: String?): Boolean =
        contextRegistry.consumeHotReloadTicket(ticket, pluginId)

    // ==================== 1. 双层视图、空洞穿透与系统导航 ====================

    @JavascriptInterface
    fun setStudioTheme(json: String?) {
        setStudioThemeFor("", json)
    }

    @JavascriptInterface
    fun setStudioThemeFor(callerToken: String?, json: String?): Boolean {
        val raw = json?.trim().orEmpty()
        if (raw.isEmpty() || raw.length > 20_000) return false
        if (!BridgeAccessGuard.verifyDashboardOrSysControl(contextRegistry, callerToken)) return false
        val validatedJson = runCatching { JSONObject(raw).toString() }.getOrNull() ?: return false
        emitter.syncStudioTheme(validatedJson)
        return true
    }

    @JavascriptInterface
    fun toast(msg: String?) {
        if (!msg.isNullOrBlank()) emitter.showToast(msg)
    }

    @JavascriptInterface
    fun setMapPassThrough(enabled: Boolean) {
        emitter.updateMapPassThrough(enabled)
    }

    @JavascriptInterface
    fun setMapHoleRect(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {
        emitter.updateMapHoleCss(leftCss, topCss, rightCss, bottomCss)
    }

    @JavascriptInterface
    fun setImmersiveNavHidden(hidden: Boolean) {
        setImmersiveNavHiddenFor("", hidden)
    }

    @JavascriptInterface
    fun setImmersiveNavHiddenFor(callerToken: String?, hidden: Boolean): Boolean {
        if (!BridgeAccessGuard.verifyDashboardOrSysControl(contextRegistry, callerToken)) return false
        emitter.updateImmersiveNavHidden(hidden)
        return true
    }

    @JavascriptInterface
    fun performSystemNav(action: String?) {
        performSystemNavFor("", action)
    }

    @JavascriptInterface
    fun performSystemNavFor(callerToken: String?, action: String?): Boolean {
        val act = action?.trim().orEmpty()
        if (act.isEmpty()) return false
        val boundPluginId = contextRegistry.resolveBoundPluginId(callerToken) ?: return false
        val allowed = if (boundPluginId == PluginContextRegistry.DASHBOARD_SUBJECT_ID) {
            act.equals("orientation", ignoreCase = true)
        } else {
            BridgeAccessGuard.isDomainGranted(boundPluginId, "sys.control")
        }
        if (!allowed) return false
        emitter.performSystemNav(act)
        return true
    }

    @JavascriptInterface
    fun nightMode(): Boolean {
        val uiMode = context.resources?.configuration?.uiMode ?: 0
        return (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    @JavascriptInterface
    fun openStudio() {
        emitter.openStudioWindow()
    }

    @JavascriptInterface
    fun rebootApp() {
        rebootAppFor("")
    }

    @JavascriptInterface
    fun rebootAppFor(callerToken: String?): Boolean {
        if (!BridgeAccessGuard.verifySysControl(contextRegistry, callerToken)) return false
        emitter.rebootHostApp()
        return true
    }

    // ==================== 2. 核心配置、持久化 KV 与 AI API 设置 ====================

    private val ioThreadSeq = AtomicInteger(1)

    @JavascriptInterface
    fun getConfig(): String = RustCoreBridge.getConfig()

    @JavascriptInterface
    fun setConfig(key: String?, value: String?): String =
        setConfigFor("", key, value)

    @JavascriptInterface
    fun setConfigFor(callerToken: String?, key: String?, value: String?): String {
        val k = key?.trim().orEmpty()
        if (k.isEmpty()) return """{"ok":false,"error":"配置键名不能为空"}"""
        val boundPluginId = contextRegistry.resolveBoundPluginId(callerToken)
            ?: return contextRegistry.buildForgedCallerDeniedJson(callerToken, "sys.control")
        if (k in FORBIDDEN_DIRECT_CONFIG_KEYS) {
            return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("key", k)
                .put("permission", "config.secret_or_gateway_locked")
                .put("error", "安全沙箱禁止通过 setConfig 直接写入密钥或网关地址 [$k]，请统一走 saveAiApiSettingsForAsync")
                .toString()
        }
        val allowDashboardUi = boundPluginId == PluginContextRegistry.DASHBOARD_SUBJECT_ID &&
            k in DASHBOARD_ALLOWED_UI_CONFIG_KEYS
        if (!allowDashboardUi) {
            val chk = JSONObject(RustCoreBridge.checkPluginDomain(boundPluginId, "sys.control"))
            if (!chk.optBoolean("ok", false)) return chk.toString()
        }
        return RustCoreBridge.setConfig(k, value.orEmpty())
    }

    @JavascriptInterface
    fun getKv(key: String?, defVal: String?): String =
        RustCoreBridge.getKv(key.orEmpty(), defVal.orEmpty())

    @JavascriptInterface
    fun setKv(key: String?, value: String?): String =
        setKvFor("", key, value)

    @JavascriptInterface
    fun setKvFor(callerToken: String?, key: String?, value: String?): String =
        BridgeAccessGuard.executeSetKvFor(contextRegistry, emitter, callerToken, key, value)

    @JavascriptInterface
    fun saveAiApiSettingsAsync(reqId: String?, payloadJson: String?) {
        saveAiApiSettingsForAsync(reqId, "", payloadJson)
    }

    @JavascriptInterface
    fun saveAiApiSettingsForAsync(reqId: String?, callerToken: String?, payloadJson: String?) {
        val id = reqId.orEmpty()
        val tok = callerToken.orEmpty()
        submitIo {
            if (resolveBoundCallerForAsyncOrReject(id, tok, "sys.control") == null) return@submitIo
            val res = runCatching {
                JSONObject(RustCoreBridge.saveAiApiSettings(payloadJson.orEmpty()))
            }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "保存失败") }
            res.put("reqId", id)
            emitter.dispatchEventToJs("rpc.result", res.toString())
        }
    }

    @JavascriptInterface
    fun fetchLlmModelsAsync(reqId: String?, payloadJson: String?) {
        fetchLlmModelsForAsync(reqId, "", payloadJson)
    }

    @JavascriptInterface
    fun fetchLlmModelsForAsync(reqId: String?, callerToken: String?, payloadJson: String?) {
        val id = reqId.orEmpty()
        val tok = callerToken.orEmpty()
        submitIo {
            if (resolveBoundCallerForAsyncOrReject(id, tok, "net.access") == null) return@submitIo
            networkDelegate.fetchLlmModels(id, payloadJson.orEmpty())
        }
    }

    // ==================== 3. 比亚迪车况遥测、特征检索与快捷车控 ====================

    @JavascriptInterface
    fun bydCapabilities(): String =
        bydDelegate.capabilities(systemDelegate.buildPrivilegeCoreJson())

    @JavascriptInterface
    fun bydTelemetry(): String = bydDelegate.telemetry()

    @JavascriptInterface
    fun bydSearchFids(keyword: String?, limit: Int): String =
        bydDelegate.searchFids(keyword.orEmpty(), limit)

    @JavascriptInterface
    fun bydAction(action: String?, paramsJson: String?): String =
        bydActionFor("", action, paramsJson)

    @JavascriptInterface
    fun bydActionFor(callerToken: String?, action: String?, paramsJson: String?): String {
        val (boundPluginId, deniedJson) = resolveBoundPluginOrDeniedJson(callerToken, "byd.write")
        if (boundPluginId == null) return deniedJson.orEmpty()
        return bydDelegate.actionFor(boundPluginId, action.orEmpty(), paramsJson.orEmpty())
    }

    @JavascriptInterface
    fun bydRead(device: String?, fid: String?): String =
        bydReadFor("", device, fid, "auto")

    @JavascriptInterface
    fun bydReadFor(callerToken: String?, device: String?, fid: String?, kind: String?): String {
        val (boundPluginId, deniedJson) = resolveBoundPluginOrDeniedJson(callerToken, "byd.read")
        if (boundPluginId == null) return deniedJson.orEmpty()
        return bydDelegate.readFor(boundPluginId, device.orEmpty(), fid.orEmpty(), kind.orEmpty())
    }

    @JavascriptInterface
    fun bydWrite(device: String?, fid: String?, value: Int): String =
        bydWriteFor("", device, fid, value)

    @JavascriptInterface
    fun bydWriteFor(callerToken: String?, device: String?, fid: String?, value: Int): String {
        val (boundPluginId, deniedJson) = resolveBoundPluginOrDeniedJson(callerToken, "byd.write")
        if (boundPluginId == null) return deniedJson.orEmpty()
        return bydDelegate.writeFor(boundPluginId, device.orEmpty(), fid.orEmpty(), value)
    }

    @JavascriptInterface
    fun bydWriteArrayFor(callerToken: String?, device: String?, fidsJson: String?, valuesJson: String?): String {
        val (boundPluginId, deniedJson) = resolveBoundPluginOrDeniedJson(callerToken, "byd.write")
        if (boundPluginId == null) return deniedJson.orEmpty()
        return bydDelegate.writeArrayFor(
            boundPluginId,
            device.orEmpty(),
            fidsJson.orEmpty(),
            valuesJson.orEmpty()
        )
    }

    // ==================== 4. 插件生命周期管理、7 域权限矩阵与挂载诊断 ====================

    @JavascriptInterface
    fun pluginsList(): String = RustCoreBridge.pluginsList()

    @JavascriptInterface
    fun pluginRead(id: String?, file: String?): String =
        RustCoreBridge.pluginRead(id.orEmpty(), file.orEmpty())

    @JavascriptInterface
    fun readPluginAsync(reqId: String?, id: String?, file: String?) {
        val rid = reqId.orEmpty()
        submitIo {
            val res = JSONObject(RustCoreBridge.pluginReadResult(id.orEmpty(), file.orEmpty()))
            res.put("reqId", rid)
            emitter.dispatchEventToJs("rpc.result", res.toString())
        }
    }

    @JavascriptInterface
    fun pluginWrite(id: String?, file: String?, content: String?): String =
        pluginWriteFor("", id, file, content)

    @JavascriptInterface
    fun pluginWriteFor(callerToken: String?, id: String?, file: String?, content: String?): String {
        val (boundPluginId, deniedJson) = resolveBoundPluginOrDeniedJson(
            callerToken,
            "plugin.manage",
            enforceGatewayDomain = true
        )
        if (boundPluginId == null) return deniedJson.orEmpty()
        return RustCoreBridge.pluginWriteFor(boundPluginId, id.orEmpty(), file.orEmpty(), content.orEmpty())
    }

    @JavascriptInterface
    fun writePluginAsync(reqId: String?, id: String?, file: String?, content: String?) {
        writePluginForAsync(reqId, "", id, file, content)
    }

    @JavascriptInterface
    fun writePluginForAsync(reqId: String?, callerToken: String?, id: String?, file: String?, content: String?) {
        val rid = reqId.orEmpty()
        val tok = callerToken.orEmpty()
        submitIo {
            val boundPluginId = resolveBoundCallerForAsyncOrReject(rid, tok, "plugin.manage") ?: return@submitIo
            val res = JSONObject(
                RustCoreBridge.pluginWriteFor(boundPluginId, id.orEmpty(), file.orEmpty(), content.orEmpty())
            )
            val ok = res.optBoolean("ok", false)
            emitter.dispatchRpcResult(rid, ok = ok, data = if (ok) res else null, error = res.optString("error", "").ifEmpty { null })
        }
    }

    @JavascriptInterface
    fun pluginCreate(specJson: String?): String = pluginCreateFor("", specJson)

    @JavascriptInterface
    fun pluginCreateFor(callerToken: String?, specJson: String?): String {
        val (boundPluginId, deniedJson) = resolveBoundPluginOrDeniedJson(
            callerToken,
            "plugin.manage",
            enforceGatewayDomain = true
        )
        if (boundPluginId == null) return deniedJson.orEmpty()
        return RustCoreBridge.pluginCreateFor(boundPluginId, specJson.orEmpty())
    }

    @JavascriptInterface
    fun pluginSetEnabled(id: String?, enabled: Boolean): String =
        pluginSetEnabledFor("", id, enabled)

    @JavascriptInterface
    fun pluginSetEnabledFor(callerToken: String?, id: String?, enabled: Boolean): String {
        val (boundPluginId, deniedJson) = resolveBoundPluginOrDeniedJson(
            callerToken,
            "plugin.manage",
            enforceGatewayDomain = true
        )
        if (boundPluginId == null) return deniedJson.orEmpty()
        return RustCoreBridge.pluginSetEnabledFor(boundPluginId, id.orEmpty(), enabled)
    }

    @JavascriptInterface
    fun pluginRollback(id: String?): String = pluginRollbackFor("", id)

    @JavascriptInterface
    fun pluginRollbackFor(callerToken: String?, id: String?): String {
        val (boundPluginId, deniedJson) = resolveBoundPluginOrDeniedJson(
            callerToken,
            "plugin.manage",
            enforceGatewayDomain = true
        )
        if (boundPluginId == null) return deniedJson.orEmpty()
        return RustCoreBridge.pluginRollbackFor(boundPluginId, id.orEmpty())
    }

    @JavascriptInterface
    fun pluginResetBuiltin(id: String?): String = pluginResetBuiltinFor("", id)

    @JavascriptInterface
    fun pluginResetBuiltinFor(callerToken: String?, id: String?): String {
        val (boundPluginId, deniedJson) = resolveBoundPluginOrDeniedJson(
            callerToken,
            "plugin.manage",
            enforceGatewayDomain = true
        )
        if (boundPluginId == null) return deniedJson.orEmpty()
        val pid = id?.trim().orEmpty()
        val stockJson = PluginAssetUnpacker.readStockPluginFilesJson(context, pid)
            ?: return """{"ok":false,"error":"非内置核心插件，无法恢复出厂"}"""
        return RustCoreBridge.pluginResetBuiltinFor(boundPluginId, pid, stockJson)
    }

    @JavascriptInterface
    fun pluginDelete(id: String?): String = pluginDeleteFor("", id)

    @JavascriptInterface
    fun pluginDeleteFor(callerToken: String?, id: String?): String {
        val (boundPluginId, deniedJson) = resolveBoundPluginOrDeniedJson(
            callerToken,
            "plugin.manage",
            enforceGatewayDomain = true
        )
        if (boundPluginId == null) return deniedJson.orEmpty()
        return RustCoreBridge.pluginDeleteFor(boundPluginId, id.orEmpty())
    }

    @JavascriptInterface
    fun pluginInstallZipUrlAsync(reqId: String?, url: String?) {
        pluginInstallZipUrlForAsync(reqId, "", url)
    }

    @JavascriptInterface
    fun pluginInstallZipUrlForAsync(reqId: String?, callerToken: String?, url: String?) {
        val rid = reqId.orEmpty()
        val tok = callerToken.orEmpty()
        submitIo {
            if (resolveBoundCallerForAsyncOrReject(rid, tok, "plugin.manage", "net.access") == null) return@submitIo
            val pluginsRoot = context.filesDir?.let { java.io.File(it, "plugins") }
            val res = PluginAssetUnpacker.installZipFromUrl(url.orEmpty(), networkDelegate.transport, pluginsRoot)
            val ok = res.optBoolean("ok", false)
            emitter.dispatchRpcResult(rid, ok = ok, data = if (ok) res else null, error = res.optString("error", "").ifEmpty { null })
        }
    }

    @JavascriptInterface
    fun pluginInvokeDex(
        @Suppress("UNUSED_PARAMETER") id: String?,
        @Suppress("UNUSED_PARAMETER") entryClass: String?,
        @Suppress("UNUSED_PARAMETER") methodName: String?,
        @Suppress("UNUSED_PARAMETER") arg: String?
    ): String = """{"ok":false,"error":"DiCore 安全沙箱已禁用未签名动态 DEX 执行"}"""

    @JavascriptInterface
    fun privilegeStatus(pluginIdOrToken: String?): String {
        val resolved = contextRegistry.resolveBoundPluginId(pluginIdOrToken) ?: pluginIdOrToken.orEmpty()
        return RustCoreBridge.privilegeStatus(resolved, systemDelegate.buildPrivilegeCoreJson())
    }

    @JavascriptInterface
    fun privilegeMatrix(callerToken: String?): String {
        val (boundPluginId, deniedJson) = resolveBoundPluginOrDeniedJson(callerToken, "plugin.manage")
        if (boundPluginId == null) return deniedJson.orEmpty()
        return RustCoreBridge.privilegeMatrix(boundPluginId, systemDelegate.buildPrivilegeCoreJson())
    }

    @JavascriptInterface
    fun setPluginPermission(callerToken: String?, targetPluginId: String?, perm: String?, mode: String?): String {
        val (boundPluginId, deniedJson) = resolveBoundPluginOrDeniedJson(callerToken, "plugin.manage")
        if (boundPluginId == null) return deniedJson.orEmpty()
        return RustCoreBridge.setPluginPermission(
            boundPluginId,
            targetPluginId.orEmpty(),
            perm.orEmpty(),
            mode.orEmpty()
        )
    }

    @JavascriptInterface
    fun reportPluginDiagnostics(pluginId: String?, phase: String?, mounted: Boolean, error: String?) {
        RustCoreBridge.reportPluginDiagnostics(pluginId.orEmpty(), phase.orEmpty(), mounted, error.orEmpty())
    }

    // ==================== 5. 系统特权、应用管理、画中画与媒体/语音代理 ====================

    @JavascriptInterface
    fun getSystemStatus(): String = systemDelegate.getSystemStatusJson()

    @JavascriptInterface
    fun openSystemPage(page: String?): Boolean = openSystemPageFor("", page)

    @JavascriptInterface
    fun openSystemPageFor(callerToken: String?, page: String?): Boolean {
        if (!BridgeAccessGuard.verifySysControl(contextRegistry, callerToken)) return false
        return systemDelegate.openSystemPage(page.orEmpty())
    }

    @JavascriptInterface
    fun oneClickAuthorizeAsync(reqId: String?) {
        oneClickAuthorizeForAsync(reqId, "")
    }

    @JavascriptInterface
    fun oneClickAuthorizeForAsync(reqId: String?, callerToken: String?) {
        val rid = reqId.orEmpty()
        val tok = callerToken.orEmpty()
        submitIo {
            if (resolveBoundCallerForAsyncOrReject(rid, tok, "sys.shell") == null) return@submitIo
            systemDelegate.oneClickAuthorize(rid)
        }
    }

    @JavascriptInterface
    fun toggleAdbAsync(reqId: String?, enable: Boolean) {
        toggleAdbForAsync(reqId, "", enable)
    }

    @JavascriptInterface
    fun toggleAdbForAsync(reqId: String?, callerToken: String?, enable: Boolean) {
        val rid = reqId.orEmpty()
        val tok = callerToken.orEmpty()
        submitIo {
            if (resolveBoundCallerForAsyncOrReject(rid, tok, "sys.shell") == null) return@submitIo
            systemDelegate.toggleWirelessAdb(rid, enable)
        }
    }

    @JavascriptInterface
    fun collectLogsAsync(reqId: String?) {
        collectLogsForAsync(reqId, "")
    }

    @JavascriptInterface
    fun collectLogsForAsync(reqId: String?, callerToken: String?) {
        val rid = reqId.orEmpty()
        val tok = callerToken.orEmpty()
        submitIo {
            if (resolveBoundCallerForAsyncOrReject(rid, tok, "sys.shell") == null) return@submitIo
            systemDelegate.collectLogs(rid)
        }
    }

    @JavascriptInterface
    fun shellExecAsync(reqId: String?, cmd: String?, @Suppress("UNUSED_PARAMETER") useShizuku: Boolean) {
        shellExecForAsync(reqId, "", cmd, false, 15_000)
    }

    @JavascriptInterface
    fun shellExecForAsync(reqId: String?, callerToken: String?, cmd: String?, usePrivileged: Boolean, timeoutMs: Int) {
        val rid = reqId.orEmpty()
        val tok = callerToken.orEmpty()
        submitIo {
            val boundPluginId = contextRegistry.resolveBoundPluginId(tok)
            if (boundPluginId == null) {
                val denied = JSONObject(contextRegistry.buildForgedCallerDeniedJson(tok, "sys.shell"))
                    .put("reqId", rid)
                emitter.dispatchEventToJs("rpc.result", denied.toString())
                return@submitIo
            }
            systemDelegate.shellExecFor(rid, boundPluginId, cmd.orEmpty(), usePrivileged, timeoutMs)
        }
    }

    @JavascriptInterface
    fun sysGetProp(callerToken: String?, key: String?): String {
        val (boundPluginId, deniedJson) = resolveBoundPluginOrDeniedJson(callerToken, "car.provider")
        if (boundPluginId == null) return deniedJson.orEmpty()
        return sysProviderDelegate.getSystemProp(boundPluginId, key.orEmpty())
    }

    @JavascriptInterface
    fun sysQueryProviderAsync(
        reqId: String?,
        callerToken: String?,
        uri: String?,
        @Suppress("UNUSED_PARAMETER") projectionJson: String?,
        @Suppress("UNUSED_PARAMETER") selection: String?,
        @Suppress("UNUSED_PARAMETER") limit: Int
    ) {
        val rid = reqId.orEmpty()
        val tok = callerToken.orEmpty()
        submitIo {
            val boundPluginId = contextRegistry.resolveBoundPluginId(tok)
            if (boundPluginId == null) {
                val denied = JSONObject(contextRegistry.buildForgedCallerDeniedJson(tok, "car.provider"))
                    .put("reqId", rid)
                emitter.dispatchEventToJs("rpc.result", denied.toString())
                return@submitIo
            }
            sysProviderDelegate.queryProvider(rid, boundPluginId, uri.orEmpty())
        }
    }

    @JavascriptInterface
    fun sysSettingAsync(reqId: String?, callerToken: String?, op: String?, ns: String?, key: String?, value: String?) {
        val rid = reqId.orEmpty()
        val tok = callerToken.orEmpty()
        submitIo {
            val reqDomain = if (op?.trim().equals("put", ignoreCase = true)) "sys.control" else "car.provider"
            val boundPluginId = contextRegistry.resolveBoundPluginId(tok)
            if (boundPluginId == null) {
                val denied = JSONObject(contextRegistry.buildForgedCallerDeniedJson(tok, reqDomain))
                    .put("reqId", rid)
                emitter.dispatchEventToJs("rpc.result", denied.toString())
                return@submitIo
            }
            sysProviderDelegate.handleSysSetting(
                reqId = rid,
                pluginId = boundPluginId,
                op = op.orEmpty(),
                ns = ns.orEmpty(),
                key = key.orEmpty(),
                value = value
            )
        }
    }

    @JavascriptInterface
    fun sysKeyEventAsync(reqId: String?, callerToken: String?, keycode: Int) {
        shellExecForAsync(reqId, callerToken, "input keyevent $keycode", true, 5_000)
    }

    @JavascriptInterface
    fun listApps(keyword: String?): String = systemDelegate.listInstalledAppsJson(keyword.orEmpty())

    @JavascriptInterface
    fun launchApp(nameOrPkg: String?): Boolean = launchAppFor("", nameOrPkg)

    @JavascriptInterface
    fun launchAppFor(callerToken: String?, nameOrPkg: String?): Boolean {
        if (!BridgeAccessGuard.verifySysControl(contextRegistry, callerToken)) return false
        return systemDelegate.launchApp(nameOrPkg.orEmpty())
    }

    @JavascriptInterface
    fun getLocation(): String = systemDelegate.getLastLocationJson().toString()

    @JavascriptInterface
    fun mediaVolume(stream: Int): Int = systemDelegate.getMediaVolume(stream)

    @JavascriptInterface
    fun setVolume(stream: Int, vol: Int): Int = setVolumeFor("", stream, vol)

    @JavascriptInterface
    fun setVolumeFor(callerToken: String?, stream: Int, vol: Int): Int {
        if (!BridgeAccessGuard.verifySysControl(contextRegistry, callerToken)) return -1
        return systemDelegate.setStreamVolume(stream, vol)
    }

    @JavascriptInterface
    fun learnButton(start: Boolean) {
        learnButtonFor("", start)
    }

    @JavascriptInterface
    fun learnButtonFor(callerToken: String?, start: Boolean): Boolean {
        if (!BridgeAccessGuard.verifySysControl(contextRegistry, callerToken)) return false
        systemDelegate.setKeyLearnMode(start)
        return true
    }

    @JavascriptInterface
    fun musicState(): String = systemDelegate.getMusicStateJson()

    @JavascriptInterface
    fun musicPlay(query: String?, artist: String?, mode: String?): String =
        JSONObject().put("ok", true).put("query", query.orEmpty()).put("artist", artist.orEmpty()).put("mode", mode.orEmpty()).toString()

    @JavascriptInterface
    fun musicControl(cmd: String?) {
        musicControlFor("", cmd)
    }

    @JavascriptInterface
    fun musicControlFor(callerToken: String?, cmd: String?): Boolean {
        if (!BridgeAccessGuard.verifySysControl(contextRegistry, callerToken)) return false
        systemDelegate.sendMusicControl(cmd.orEmpty())
        return true
    }

    @JavascriptInterface
    fun configureMapLink(@Suppress("UNUSED_PARAMETER") type: String?) {
        emitter.showToast("可在「系统设置 → 车机权限与工具」开启无线 ADB 画中画直连")
    }

    @JavascriptInterface
    fun pipOpen(mapType: String?): String = pipOpenFor("", mapType)

    @JavascriptInterface
    fun pipOpenFor(callerToken: String?, mapType: String?): String {
        BridgeAccessGuard.checkSysControlOrDeniedJson(contextRegistry, callerToken, allowDashboard = true)
            ?.let { return it }
        return (pipHostProvider()?.openMapByType(mapType.orEmpty()) ?: JSONObject().put("ok", false)).toString()
    }

    @JavascriptInterface
    fun pipOpenApp(pkg: String?): String = pipOpenAppFor("", pkg)

    @JavascriptInterface
    fun pipOpenAppFor(callerToken: String?, pkg: String?): String {
        BridgeAccessGuard.checkSysControlOrDeniedJson(contextRegistry, callerToken)
            ?.let { return it }
        return (pipHostProvider()?.openAppInPip(pkg.orEmpty()) ?: JSONObject().put("ok", false)).toString()
    }

    @JavascriptInterface
    fun pipNavigate(dest: String?, lat: Double, lng: Double, mapType: String?): String =
        pipNavigateFor("", dest, lat, lng, mapType)

    @JavascriptInterface
    fun pipNavigateFor(callerToken: String?, dest: String?, lat: Double, lng: Double, mapType: String?): String {
        BridgeAccessGuard.checkSysControlOrDeniedJson(contextRegistry, callerToken)
            ?.let { return it }
        return (pipHostProvider()?.navigateTo(dest.orEmpty(), lat, lng, mapType.orEmpty()) ?: JSONObject().put("ok", false)).toString()
    }

    @JavascriptInterface
    fun pipStop(mapType: String?): String = pipStopFor("", mapType)

    @JavascriptInterface
    fun pipStopFor(callerToken: String?, mapType: String?): String {
        BridgeAccessGuard.checkSysControlOrDeniedJson(contextRegistry, callerToken)
            ?.let { return it }
        return (pipHostProvider()?.stopNavigation(mapType.orEmpty()) ?: JSONObject().put("ok", false)).toString()
    }

    @JavascriptInterface
    fun pipLocationAsync(reqId: String?) {
        val rid = reqId.orEmpty()
        submitIo {
            val loc = systemDelegate.getLastLocationJson().put("reqId", rid)
            emitter.dispatchEventToJs("rpc.result", loc.toString())
        }
    }

    @JavascriptInterface
    fun pipSearchPoiAsync(reqId: String?, keyword: String?, city: String?) {
        val rid = reqId.orEmpty()
        submitIo {
            val out = JSONObject()
                .put("reqId", rid)
                .put("ok", true)
                .put("keyword", keyword.orEmpty())
                .put("city", city.orEmpty())
                .put("data", JSONArray())
            emitter.dispatchEventToJs("rpc.result", out.toString())
        }
    }

    @JavascriptInterface
    fun oemVoice(text: String?): String =
        JSONObject().put("ok", false).put("text", text.orEmpty()).put("error", "当前环境未接入原车语音通道").toString()

    @JavascriptInterface
    fun voiceConversationActive(@Suppress("UNUSED_PARAMETER") active: Boolean) {}

    @JavascriptInterface
    fun assistantCue(@Suppress("UNUSED_PARAMETER") open: Boolean) {}

    @JavascriptInterface
    fun speechStartAsr(tag: String?, @Suppress("UNUSED_PARAMETER") duckAudio: Boolean, @Suppress("UNUSED_PARAMETER") playChime: Boolean) {
        val err = JSONObject().put("tag", tag.orEmpty()).put("error", "请先在语音设置页配置豆包语音密钥并授予麦克风权限")
        emitter.dispatchEventToJs("speech.error", err.toString())
    }

    @JavascriptInterface
    fun speechStopAsr(@Suppress("UNUSED_PARAMETER") submit: Boolean) {}

    @JavascriptInterface
    fun speechSpeak(@Suppress("UNUSED_PARAMETER") text: String?, @Suppress("UNUSED_PARAMETER") speakerOverride: String?, @Suppress("UNUSED_PARAMETER") releaseDuck: Boolean) {}

    @JavascriptInterface
    fun speechStopTts() {}

    @JavascriptInterface
    fun speechRefreshWake() {}

    @JavascriptInterface
    fun speechStopWake() {}

    @JavascriptInterface
    fun speechChime(@Suppress("UNUSED_PARAMETER") open: Boolean) {}

    @JavascriptInterface
    fun updateFloatingOverlay(
        @Suppress("UNUSED_PARAMETER") chatOpen: Boolean,
        @Suppress("UNUSED_PARAMETER") state: String?,
        @Suppress("UNUSED_PARAMETER") phoneMode: Boolean,
        @Suppress("UNUSED_PARAMETER") transcript: String?,
        @Suppress("UNUSED_PARAMETER") lastUser: String?,
        @Suppress("UNUSED_PARAMETER") lastAssistant: String?
    ) {}

    // ==================== 6. 大模型、联网搜索与通用 HTTP 异步 RPC ====================

    @JavascriptInterface
    fun llmChatAsync(reqId: String?, bodyJson: String?) {
        llmChatForAsync(reqId, "", bodyJson)
    }

    @JavascriptInterface
    fun llmChatForAsync(reqId: String?, callerToken: String?, bodyJson: String?) {
        val rid = reqId.orEmpty()
        val tok = callerToken.orEmpty()
        submitIo {
            if (resolveBoundCallerForAsyncOrReject(rid, tok, "net.access") == null) return@submitIo
            networkDelegate.llmChat(rid, bodyJson.orEmpty())
        }
    }

    @JavascriptInterface
    fun webSearchAsync(reqId: String?, query: String?) {
        webSearchForAsync(reqId, "", query)
    }

    @JavascriptInterface
    fun webSearchForAsync(reqId: String?, callerToken: String?, query: String?) {
        val rid = reqId.orEmpty()
        val tok = callerToken.orEmpty()
        submitIo {
            if (resolveBoundCallerForAsyncOrReject(rid, tok, "net.access") == null) return@submitIo
            networkDelegate.webSearch(rid, query.orEmpty())
        }
    }

    @JavascriptInterface
    fun httpFetchAsync(reqId: String?, url: String?, method: String?, headers: String?, body: String?) {
        httpFetchForAsync(reqId, "", url, method, headers, body)
    }

    @JavascriptInterface
    fun httpFetchForAsync(
        reqId: String?,
        callerToken: String?,
        url: String?,
        method: String?,
        headers: String?,
        body: String?
    ) {
        val rid = reqId.orEmpty()
        val tok = callerToken.orEmpty()
        submitIo {
            if (resolveBoundCallerForAsyncOrReject(rid, tok, "net.access") == null) return@submitIo
            networkDelegate.httpFetch(rid, url.orEmpty(), method.orEmpty(), headers.orEmpty(), body.orEmpty())
        }
    }
}
