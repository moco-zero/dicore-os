package cc.dicore.caros.bridge

import android.content.Context
import android.content.res.Configuration
import android.provider.Settings
import android.webkit.JavascriptInterface
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BridgeOperatingMode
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
    private val emitter: HostEventEmitter
) {

    private val ioThreadSeq = AtomicInteger(1)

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

    val networkDelegate = NetworkAiDelegate(emitter)
    val systemDelegate = SystemMediaDelegate(context, bydRawBridge, pipHostProvider, emitter)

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

    // ==================== 1. 双层视图、空洞穿透与系统导航 ====================

    @JavascriptInterface
    fun setStudioTheme(json: String?) {
        val raw = json ?: return
        if (raw.isEmpty() || raw.length > 20_000) return
        emitter.syncStudioTheme(raw)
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
        emitter.updateImmersiveNavHidden(hidden)
    }

    @JavascriptInterface
    fun performSystemNav(action: String?) {
        emitter.performSystemNav(action.orEmpty())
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
        emitter.rebootHostApp()
    }

    // ==================== 2. 核心配置、持久化 KV 与 AI API 设置 ====================

    @JavascriptInterface
    fun getConfig(): String = RustCoreBridge.getConfig()

    @JavascriptInterface
    fun setConfig(key: String?, value: String?) {
        val k = key?.trim().orEmpty()
        if (k.isEmpty()) return
        RustCoreBridge.setConfig(k, value.orEmpty())
    }

    @JavascriptInterface
    fun getKv(key: String?, defVal: String?): String =
        RustCoreBridge.getKv(key.orEmpty(), defVal.orEmpty())

    @JavascriptInterface
    fun setKv(key: String?, value: String?) {
        val k = key?.trim().orEmpty()
        if (k.isEmpty()) return
        RustCoreBridge.setKv(k, value.orEmpty())
        if (k == "ui.force_land") {
            emitter.performSystemNav("orientation")
        }
    }

    @JavascriptInterface
    fun saveAiApiSettingsAsync(reqId: String?, payloadJson: String?) {
        val id = reqId.orEmpty()
        submitIo {
            val res = runCatching {
                JSONObject(RustCoreBridge.saveAiApiSettings(payloadJson.orEmpty()))
            }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "保存失败") }
            res.put("reqId", id)
            emitter.dispatchEventToJs("rpc.result", res.toString())
        }
    }

    @JavascriptInterface
    fun fetchLlmModelsAsync(reqId: String?, payloadJson: String?) {
        val id = reqId.orEmpty()
        submitIo { networkDelegate.fetchLlmModels(id, payloadJson.orEmpty()) }
    }

    // ==================== 3. 比亚迪车况遥测、特征检索与快捷车控 ====================

    @JavascriptInterface
    fun bydCapabilities(): String =
        RustCoreBridge.getBydCapabilities(systemDelegate.buildPrivilegeCoreJson())

    @JavascriptInterface
    fun bydTelemetry(): String = RustCoreBridge.getBydTelemetry()

    @JavascriptInterface
    fun bydSearchFids(keyword: String?, limit: Int): String =
        RustCoreBridge.searchBydFids(keyword.orEmpty(), limit)

    @JavascriptInterface
    fun bydAction(action: String?, paramsJson: String?): String =
        bydActionFor("__dashboard__", action, paramsJson)

    @JavascriptInterface
    fun bydActionFor(pluginId: String?, action: String?, paramsJson: String?): String {
        val isRealCar = bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION
        val outStr = RustCoreBridge.executeBydActionFor(
            pluginId.orEmpty(),
            action.orEmpty(),
            paramsJson.orEmpty(),
            isRealCar
        )
        val rustObj = runCatching { JSONObject(outStr) }.getOrNull() ?: return outStr
        if (!rustObj.optBoolean("ok", false)) {
            return outStr
        }
        if (isRealCar) {
            val hwOut = bydRawBridge.controller.executeQuickAction(
                action.orEmpty(),
                paramsJson.orEmpty(),
                rustObj
            )
            if (hwOut.optBoolean("ok", false)) {
                submitIo {
                    val delta = bydRawBridge.sampleRealTelemetryDeltaOnWorker(force = true)
                    if (delta != null) {
                        emitter.dispatchEventToJs("car.telemetry", delta.telemetryJson)
                        if (delta.peripheralChanged) {
                            emitter.dispatchEventToJs("car.peripherals", delta.telemetryJson)
                        }
                    }
                }
            }
            return hwOut.toString()
        }
        val delta = RustCoreBridge.pollTelemetryIfChanged(force = true)
        val snap = delta?.telemetryJson
            ?: rustObj.optJSONObject("telemetry")?.toString()
            ?: RustCoreBridge.getBydTelemetry()
        emitter.dispatchEventToJs("car.telemetry", snap)
        if (delta?.peripheralChanged == true) {
            emitter.dispatchEventToJs("car.peripherals", snap)
        }
        return outStr
    }

    @JavascriptInterface
    fun bydRead(device: String?, fid: String?): String =
        bydReadFor("__dashboard__", device, fid, "auto")

    @JavascriptInterface
    fun bydReadFor(pluginId: String?, device: String?, fid: String?, kind: String?): String {
        val preStr = RustCoreBridge.bydReadFor(pluginId.orEmpty(), device.orEmpty(), fid.orEmpty())
        if (bydRawBridge.operatingMode != BridgeOperatingMode.BYD_HARDWARE_REFLECTION) {
            return preStr
        }
        val preObj = runCatching { JSONObject(preStr) }.getOrNull() ?: return preStr
        if (!preObj.optBoolean("ok", false)) {
            return preStr
        }
        return bydRawBridge.controller.readFeature(
            deviceAlias = device.orEmpty(),
            featureKeyOrHex = fid.orEmpty(),
            preResolvedFid = preObj.optInt("fid", 0),
            kind = kind.orEmpty()
        ).toString()
    }

    @JavascriptInterface
    fun bydWrite(device: String?, fid: String?, value: Int): String =
        bydWriteFor("__dashboard__", device, fid, value)

    @JavascriptInterface
    fun bydWriteFor(pluginId: String?, device: String?, fid: String?, value: Int): String {
        val preStr = RustCoreBridge.bydWriteFor(pluginId.orEmpty(), device.orEmpty(), fid.orEmpty(), value)
        if (bydRawBridge.operatingMode != BridgeOperatingMode.BYD_HARDWARE_REFLECTION) {
            return preStr
        }
        val preObj = runCatching { JSONObject(preStr) }.getOrNull() ?: return preStr
        if (!preObj.optBoolean("ok", false)) {
            return preStr
        }
        return bydRawBridge.controller.writeFeature(
            deviceAlias = device.orEmpty(),
            featureKeyOrHex = fid.orEmpty(),
            preResolvedFid = preObj.optInt("fid", 0),
            value = value
        ).toString()
    }

    @JavascriptInterface
    fun bydWriteArrayFor(pluginId: String?, device: String?, fidsJson: String?, valuesJson: String?): String {
        val fids = runCatching { JSONArray(fidsJson.orEmpty()) }.getOrNull() ?: JSONArray()
        val vals = runCatching { JSONArray(valuesJson.orEmpty()) }.getOrNull() ?: JSONArray()
        if (fids.length() == 0 || fids.length() != vals.length()) {
            return """{"ok":false,"error":"特征数组与数值数组长度不匹配"}"""
        }
        val caller = pluginId.orEmpty()
        val dev = device.orEmpty()
        val fidInts = IntArray(fids.length())
        val valInts = IntArray(vals.length())

        // 逐项调用 RustCoreBridge.bydWriteFor 预检，确保批量写同样 100% 经过 byd.write 权限域与底盘禁写特征码硬防火墙
        for (i in 0 until fids.length()) {
            val fidKey = fids.optString(i, "")
            val itemVal = vals.optInt(i, 0)
            val preStr = RustCoreBridge.bydWriteFor(caller, dev, fidKey, itemVal)
            val preObj = runCatching { JSONObject(preStr) }.getOrNull() ?: return preStr
            if (!preObj.optBoolean("ok", false)) {
                return preStr
            }
            fidInts[i] = preObj.optInt("fid", 0)
            valInts[i] = itemVal
        }

        if (bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION) {
            return bydRawBridge.controller.writeFeatureArray(dev, fidInts, valInts).toString()
        }
        return JSONObject()
            .put("device", dev)
            .put("count", fids.length())
            .put("ok", true)
            .put("simulated", true)
            .put("channel", "Sim")
            .toString()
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
        RustCoreBridge.pluginWrite(id.orEmpty(), file.orEmpty(), content.orEmpty())

    @JavascriptInterface
    fun writePluginAsync(reqId: String?, id: String?, file: String?, content: String?) {
        val rid = reqId.orEmpty()
        submitIo {
            val res = JSONObject(RustCoreBridge.pluginWrite(id.orEmpty(), file.orEmpty(), content.orEmpty()))
            val ok = res.optBoolean("ok", false)
            emitter.dispatchRpcResult(rid, ok = ok, data = if (ok) res else null, error = res.optString("error", "").ifEmpty { null })
        }
    }

    @JavascriptInterface
    fun pluginCreate(specJson: String?): String = RustCoreBridge.pluginCreate(specJson.orEmpty())

    @JavascriptInterface
    fun pluginSetEnabled(id: String?, enabled: Boolean): String =
        RustCoreBridge.pluginSetEnabled(id.orEmpty(), enabled)

    @JavascriptInterface
    fun pluginRollback(id: String?): String = RustCoreBridge.pluginRollback(id.orEmpty())

    @JavascriptInterface
    fun pluginResetBuiltin(id: String?): String {
        val pid = id?.trim().orEmpty()
        val stockJson = PluginAssetUnpacker.readStockPluginFilesJson(context, pid)
            ?: return """{"ok":false,"error":"非内置核心插件，无法恢复出厂"}"""
        return RustCoreBridge.pluginResetBuiltin(pid, stockJson)
    }

    @JavascriptInterface
    fun pluginDelete(id: String?): String = RustCoreBridge.pluginDelete(id.orEmpty())

    @JavascriptInterface
    fun pluginInstallZipUrlAsync(reqId: String?, url: String?) {
        val rid = reqId.orEmpty()
        submitIo {
            val res = PluginAssetUnpacker.installZipFromUrl(url.orEmpty())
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
    fun privilegeStatus(pluginId: String?): String =
        RustCoreBridge.privilegeStatus(pluginId.orEmpty(), systemDelegate.buildPrivilegeCoreJson())

    @JavascriptInterface
    fun privilegeMatrix(callerPluginId: String?): String =
        RustCoreBridge.privilegeMatrix(callerPluginId.orEmpty(), systemDelegate.buildPrivilegeCoreJson())

    @JavascriptInterface
    fun setPluginPermission(callerPluginId: String?, targetPluginId: String?, perm: String?, mode: String?): String =
        RustCoreBridge.setPluginPermission(
            callerPluginId.orEmpty(),
            targetPluginId.orEmpty(),
            perm.orEmpty(),
            mode.orEmpty()
        )

    @JavascriptInterface
    fun reportPluginDiagnostics(pluginId: String?, phase: String?, mounted: Boolean, error: String?) {
        RustCoreBridge.reportPluginDiagnostics(pluginId.orEmpty(), phase.orEmpty(), mounted, error.orEmpty())
    }

    // ==================== 5. 系统特权、应用管理、画中画与媒体/语音代理 ====================

    @JavascriptInterface
    fun getSystemStatus(): String = systemDelegate.getSystemStatusJson()

    @JavascriptInterface
    fun openSystemPage(page: String?): Boolean = systemDelegate.openSystemPage(page.orEmpty())

    @JavascriptInterface
    fun oneClickAuthorizeAsync(reqId: String?) {
        val rid = reqId.orEmpty()
        submitIo { systemDelegate.oneClickAuthorize(rid) }
    }

    @JavascriptInterface
    fun toggleAdbAsync(reqId: String?, enable: Boolean) {
        val rid = reqId.orEmpty()
        submitIo { systemDelegate.toggleWirelessAdb(rid, enable) }
    }

    @JavascriptInterface
    fun collectLogsAsync(reqId: String?) {
        val rid = reqId.orEmpty()
        submitIo { systemDelegate.collectLogs(rid) }
    }

    @JavascriptInterface
    fun shellExecAsync(reqId: String?, cmd: String?, @Suppress("UNUSED_PARAMETER") useShizuku: Boolean) {
        shellExecForAsync(reqId, "__dashboard__", cmd, false, 15_000)
    }

    @JavascriptInterface
    fun shellExecForAsync(reqId: String?, pluginId: String?, cmd: String?, usePrivileged: Boolean, timeoutMs: Int) {
        val rid = reqId.orEmpty()
        submitIo {
            systemDelegate.shellExecFor(rid, pluginId.orEmpty(), cmd.orEmpty(), usePrivileged, timeoutMs)
        }
    }

    @JavascriptInterface
    fun sysGetProp(pluginId: String?, key: String?): String {
        val chk = JSONObject(RustCoreBridge.checkPluginDomain(pluginId.orEmpty(), "car.provider"))
        if (!chk.optBoolean("ok", false)) return chk.toString()
        val propKey = key?.trim().orEmpty()
        val value = runCatching {
            val sp = Class.forName("android.os.SystemProperties")
            sp.getMethod("get", String::class.java).invoke(null, propKey) as? String
        }.getOrNull().orEmpty()
        return JSONObject().put("ok", true).put("key", propKey).put("value", value).toString()
    }

    @JavascriptInterface
    fun sysQueryProviderAsync(
        reqId: String?,
        pluginId: String?,
        uri: String?,
        @Suppress("UNUSED_PARAMETER") projectionJson: String?,
        @Suppress("UNUSED_PARAMETER") selection: String?,
        @Suppress("UNUSED_PARAMETER") limit: Int
    ) {
        val rid = reqId.orEmpty()
        submitIo {
            val chk = JSONObject(RustCoreBridge.checkPluginDomain(pluginId.orEmpty(), "car.provider"))
            if (!chk.optBoolean("ok", false)) {
                emitter.dispatchEventToJs("rpc.result", chk.put("reqId", rid).toString())
                return@submitIo
            }
            emitter.dispatchRpcResult(rid, ok = true, data = JSONObject().put("uri", uri.orEmpty()).put("rows", JSONArray()))
        }
    }

    @JavascriptInterface
    fun sysSettingAsync(reqId: String?, pluginId: String?, op: String?, ns: String?, key: String?, value: String?) {
        val rid = reqId.orEmpty()
        submitIo {
            val domain = if (op.equals("put", true)) "sys.control" else "car.provider"
            val chk = JSONObject(RustCoreBridge.checkPluginDomain(pluginId.orEmpty(), domain))
            if (!chk.optBoolean("ok", false)) {
                emitter.dispatchEventToJs("rpc.result", chk.put("reqId", rid).toString())
                return@submitIo
            }
            val k = key?.trim().orEmpty()
            val cur = runCatching {
                when (ns?.lowercase()) {
                    "global" -> Settings.Global.getString(context.contentResolver, k)
                    "secure" -> Settings.Secure.getString(context.contentResolver, k)
                    else -> Settings.System.getString(context.contentResolver, k)
                }
            }.getOrNull().orEmpty()
            emitter.dispatchRpcResult(rid, ok = true, data = JSONObject().put("key", k).put("value", value ?: cur))
        }
    }

    @JavascriptInterface
    fun sysKeyEventAsync(reqId: String?, pluginId: String?, keycode: Int) {
        shellExecForAsync(reqId, pluginId, "input keyevent $keycode", true, 5_000)
    }

    @JavascriptInterface
    fun listApps(keyword: String?): String = systemDelegate.listInstalledAppsJson(keyword.orEmpty())

    @JavascriptInterface
    fun launchApp(nameOrPkg: String?): Boolean = systemDelegate.launchApp(nameOrPkg.orEmpty())

    @JavascriptInterface
    fun getLocation(): String = systemDelegate.getLastLocationJson().toString()

    @JavascriptInterface
    fun mediaVolume(stream: Int): Int = systemDelegate.getMediaVolume(stream)

    @JavascriptInterface
    fun setVolume(stream: Int, vol: Int): Int = systemDelegate.setStreamVolume(stream, vol)

    @JavascriptInterface
    fun learnButton(start: Boolean) = systemDelegate.setKeyLearnMode(start)

    @JavascriptInterface
    fun musicState(): String = systemDelegate.getMusicStateJson()

    @JavascriptInterface
    fun musicPlay(query: String?, artist: String?, mode: String?): String =
        JSONObject().put("ok", true).put("query", query.orEmpty()).put("artist", artist.orEmpty()).put("mode", mode.orEmpty()).toString()

    @JavascriptInterface
    fun musicControl(cmd: String?) = systemDelegate.sendMusicControl(cmd.orEmpty())

    @JavascriptInterface
    fun configureMapLink(@Suppress("UNUSED_PARAMETER") type: String?) {
        emitter.showToast("可在「系统设置 → 车机权限与工具」开启无线 ADB 画中画直连")
    }

    @JavascriptInterface
    fun pipOpen(mapType: String?): String =
        (pipHostProvider()?.openMapByType(mapType.orEmpty()) ?: JSONObject().put("ok", false)).toString()

    @JavascriptInterface
    fun pipOpenApp(pkg: String?): String =
        (pipHostProvider()?.openAppInPip(pkg.orEmpty()) ?: JSONObject().put("ok", false)).toString()

    @JavascriptInterface
    fun pipNavigate(dest: String?, lat: Double, lng: Double, mapType: String?): String =
        (pipHostProvider()?.navigateTo(dest.orEmpty(), lat, lng, mapType.orEmpty()) ?: JSONObject().put("ok", false)).toString()

    @JavascriptInterface
    fun pipStop(mapType: String?): String =
        (pipHostProvider()?.stopNavigation(mapType.orEmpty()) ?: JSONObject().put("ok", false)).toString()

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
        val rid = reqId.orEmpty()
        submitIo { networkDelegate.llmChat(rid, bodyJson.orEmpty()) }
    }

    @JavascriptInterface
    fun webSearchAsync(reqId: String?, query: String?) {
        val rid = reqId.orEmpty()
        submitIo { networkDelegate.webSearch(rid, query.orEmpty()) }
    }

    @JavascriptInterface
    fun httpFetchAsync(reqId: String?, url: String?, method: String?, headers: String?, body: String?) {
        val rid = reqId.orEmpty()
        submitIo {
            networkDelegate.httpFetch(rid, url.orEmpty(), method.orEmpty(), headers.orEmpty(), body.orEmpty())
        }
    }
}
