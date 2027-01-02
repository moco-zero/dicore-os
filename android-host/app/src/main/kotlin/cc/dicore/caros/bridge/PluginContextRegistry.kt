package cc.dicore.caros.bridge

import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * 宿主侧真实插件上下文句柄注册表（Capability-Token 零信任调用方身份绑定器）。
 *
 * 安全架构红线：
 * 1. **彻底废除信任 JS 传入明文 `pluginId`**：`CarOSNativeBridge` 全部 `*For` / `*ForAsync` 与特权管理接口只接受本注册表签发的
 *    `256-bit` 密码学随机不透明句柄（`ctx_<64位十六进制>`），任何直接传入 `"__dashboard__"`、`"core-settings-studio"` 或任意插件名的调用一律按伪造身份硬拦截；
 * 2. **单次引导会话锁定（One-Time Bootstrap Seal）**：每次桌面页面加载（[resetPageSession]）仅允许 APK 只读 `runtime.js` 在执行任何插件脚本前
 *    认领一次 [claimRuntimeSession]，认领后立即闭锁，杜绝后续挂载的恶意插件二次认领获取 `runtimeSecret`；
 * 3. **微内核真实清单交叉校验与即时吊销**：签发插件句柄时强制反查 [RustCoreBridge.pluginsList] 确认插件真实存在且处于启用态，
 *    插件卸载或热重载时立即吊销旧句柄，实现宿主强绑定的插件生命周期隔离。
 */
class PluginContextRegistry(
    private val activePluginVerifier: (String) -> Boolean = { id -> isPluginInstalledAndEnabled(id) }
) {

    companion object {
        /** 桌面顶层宿主内置主体标识（仅限单次引导会话内部签发句柄，绝不接受明文直传）。 */
        const val DASHBOARD_SUBJECT_ID: String = "__dashboard__"
        private const val TOKEN_PREFIX: String = "ctx_"
        private const val HOT_RELOAD_TICKET_PREFIX: String = "hrt_"
        private const val RANDOM_BYTES_LEN: Int = 32
        private const val EXPECTED_TOKEN_LENGTH: Int = TOKEN_PREFIX.length + RANDOM_BYTES_LEN * 2
        private const val EXPECTED_TICKET_LENGTH: Int = HOT_RELOAD_TICKET_PREFIX.length + RANDOM_BYTES_LEN * 2
        private const val MAX_PENDING_HOT_RELOAD_TICKETS: Int = 64
        private val HEX_DIGITS: CharArray = "0123456789abcdef".toCharArray()

        /** 严禁任何 JS 插件通过 `emit` 伪造派发的宿主专有事件集合。 */
        internal val HOST_EXCLUSIVE_EVENTS: Set<String> = setOf(
            "rpc.result",
            "car.telemetry",
            "car.peripherals",
            "car.steering",
            "hardware.key_raw",
            "host.resumed",
            "host.settings.open",
            "host.settings.close",
            "system.appearance",
            "pip.visibility",
            "music.state",
            "clock.tick",
            "kv.changed",
            "theme.changed",
            "plugins.changed",
            "plugins.perm_changed",
            "plugins.ready",
            "voice.name",
            "ota.state"
        )

        /** 必须持有 `sys.control` 权限域方可跨插件派发的受控控制事件集合。 */
        internal val SYS_CONTROL_PLUGIN_EVENTS: Set<String> = setOf(
            "keys.learn_start",
            "keys.learn_cancel",
            "keys.learned",
            "hardware.voice_key",
            "hardware.phone_key",
            "reports.clear",
            "reports.add_supply",
            "reports.record_now",
            "ai.capsule_click",
            "ui.toggleAiChat",
            "ai.overlay_sync",
            "ai.voice_state",
            "ai.state",
            "linkage.preview",
            "ui.openSettings",
            "settings.open",
            "ui.allApps",
            "ui.climate",
            "ui.driveSummary",
            "nav.home",
            "nav.back",
            "reports.updated",
            "linkage.log"
        )

        /** 反查微内核插件列表，校验目标 `pluginId` 真实已安装且未被停用。 */
        internal fun isPluginInstalledAndEnabled(pluginId: String): Boolean {
            val target = pluginId.trim()
            if (target.isEmpty() || target == DASHBOARD_SUBJECT_ID) return false
            return runCatching {
                val arr = JSONArray(RustCoreBridge.pluginsList())
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    if (item.optString("id", "") == target) {
                        return item.optBoolean("enabled", true)
                    }
                }
                false
            }.getOrDefault(false)
        }
    }

    private val secureRandom = SecureRandom()
    private val tokenToPluginId = ConcurrentHashMap<String, String>()
    private val pluginIdToToken = ConcurrentHashMap<String, String>()
    private val hotReloadTickets = ConcurrentHashMap<String, String>()

    private var runtimeMasterSecret: String = generateHexSecret()
    private var sessionClaimed: Boolean = false

    /** 页面重新加载时清空全部历史插件句柄、未核销热重载票据并重铸单次引导密钥。 */
    @Synchronized
    fun resetPageSession() {
        tokenToPluginId.clear()
        pluginIdToToken.clear()
        hotReloadTickets.clear()
        runtimeMasterSecret = generateHexSecret()
        sessionClaimed = false
    }

    /**
     * 供 APK 只读 `assets/dashboard/runtime.js` 在首帧初始化时单次认领宿主引导凭证。
     *
     * 首次认领成功后立即将 [sessionClaimed] 置为 `true`，后续任何脚本再次调用均被硬拒绝。
     */
    @Synchronized
    fun claimRuntimeSession(): String {
        if (sessionClaimed) {
            return buildForgedCallerDeniedJson(
                rawCaller = "",
                requiredDomain = "host.runtime_session",
                customReason = "宿主运行时引导会话已锁定，拒绝非法二次认领"
            )
        }
        sessionClaimed = true
        val dashboardToken = mintTokenLocked(DASHBOARD_SUBJECT_ID)
        return JSONObject()
            .put("ok", true)
            .put("runtimeSecret", runtimeMasterSecret)
            .put("dashboardToken", dashboardToken)
            .toString()
    }

    /**
     * 由持有合法 [runtimeSecret] 的宿主引导层在挂载插件时绑定并签发唯一插件上下文句柄。
     */
    @Synchronized
    fun bindPluginContext(runtimeSecret: String?, pluginId: String?): String {
        if (!verifyRuntimeSecretLocked(runtimeSecret)) {
            return buildForgedCallerDeniedJson(
                rawCaller = pluginId,
                requiredDomain = "host.plugin_context",
                customReason = "非法或未授权的运行时引导凭证，拒绝签发插件上下文"
            )
        }
        val id = pluginId?.trim().orEmpty()
        if (id.isEmpty() || id == DASHBOARD_SUBJECT_ID) {
            return buildForgedCallerDeniedJson(
                rawCaller = id,
                requiredDomain = "host.plugin_context",
                customReason = "非法的插件主体标识，禁止签发保留上下文"
            )
        }
        if (!activePluginVerifier(id)) {
            return buildForgedCallerDeniedJson(
                rawCaller = id,
                requiredDomain = "host.plugin_context",
                customReason = "插件 [$id] 未安装或已停用，宿主拒绝绑定上下文"
            )
        }
        val token = mintTokenLocked(id)
        return JSONObject()
            .put("ok", true)
            .put("pluginId", id)
            .put("contextToken", token)
            .toString()
    }

    /** 卸载插件或挂载失败回滚时立即吊销该插件已签发的上下文句柄。 */
    @Synchronized
    fun revokePluginContext(runtimeSecret: String?, pluginId: String?): String {
        if (!verifyRuntimeSecretLocked(runtimeSecret)) {
            return buildForgedCallerDeniedJson(
                rawCaller = pluginId,
                requiredDomain = "host.plugin_context",
                customReason = "非法或未授权的运行时引导凭证，拒绝吊销插件上下文"
            )
        }
        val id = pluginId?.trim().orEmpty()
        if (id.isEmpty() || id == DASHBOARD_SUBJECT_ID) {
            return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("error", "禁止吊销桌面根上下文")
                .toString()
        }
        revokePluginLocked(id)
        return JSONObject().put("ok", true).put("pluginId", id).toString()
    }

    /** 常量时间校验宿主引导密钥（仅供插件挂载崩溃自动回滚等宿主内部流程调用）。 */
    @Synchronized
    fun verifyRuntimeSecret(runtimeSecret: String?): Boolean =
        verifyRuntimeSecretLocked(runtimeSecret)

    /**
     * 为宿主原生热重载（如 `StudioWindow` 保存/回滚/启停后通知顶层桌面刷新）签发单次即焚票据（`hrt_<64位十六进制>`）。
     *
     * 安全性质：
     * 1. `@JvmSynthetic` 确保对 Java 反射与 WebView `@JavascriptInterface` 完全不可见；
     * 2. 票据强绑定目标 [pluginId] 且单次核销即销毁，使持久 `runtimeMasterSecret` 永远无需离开 `runtime.js` 私有闭包或出现在 `evaluateJavascript` 参数中。
     */
    @JvmSynthetic
    @Synchronized
    internal fun issueHotReloadTicket(pluginId: String): String {
        val target = pluginId.trim()
        require(target.isNotEmpty() && target != DASHBOARD_SUBJECT_ID) { "热重载票据绑定的 pluginId 非法" }
        if (hotReloadTickets.size >= MAX_PENDING_HOT_RELOAD_TICKETS) {
            hotReloadTickets.clear()
        }
        val ticket = HOT_RELOAD_TICKET_PREFIX + generateHexSecret()
        hotReloadTickets[ticket] = target
        return ticket
    }

    /**
     * 原子核销宿主单次热重载票据：
     * - 首次触达即通过原子 `remove` 销毁票据（单次即焚，杜绝重放与跨插件穷举探测）；
     * - 仅当票据存在且常量时间比对目标 [pluginId] 完全一致时返回 `true`。
     */
    @Synchronized
    fun consumeHotReloadTicket(ticket: String?, pluginId: String?): Boolean {
        val tok = ticket?.trim().orEmpty()
        val target = pluginId?.trim().orEmpty()
        if (tok.length != EXPECTED_TICKET_LENGTH || !tok.startsWith(HOT_RELOAD_TICKET_PREFIX) || target.isEmpty()) {
            return false
        }
        val boundTarget = hotReloadTickets.remove(tok) ?: return false
        return MessageDigest.isEqual(
            boundTarget.toByteArray(Charsets.UTF_8),
            target.toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * 校验插件调用 `invokeAiTool`（含跨插件 AI 工具调用）的真实身份、提供方活跃资格与权限超集约束：
     * 1. 调用方句柄必须为宿主已签发的有效 `ctx_*` 句柄，且调用方同时具备 `byd.write` 与 `sys.control` 能力域；
     * 2. 目标工具提供方必须处于活跃绑定且启用态（`pluginIdToToken` 存在且 `activePluginVerifier` 为真），
     *    且提供方自身当前至少获授 `sys.control` 或 `byd.write` 能力域（彻底阻断 0 权限/全 `deny` 插件抢注或注入工具）；
     * 3. 若目标工具归属于另一插件（`targetId != boundCaller`），调用方还必须持有目标插件当前获授的全部能力域超集。
     */
    fun authorizeAiToolInvocation(callerToken: String?, targetPluginId: String?): String {
        val boundCaller = resolveBoundPluginId(callerToken)
            ?: return buildForgedCallerDeniedJson(callerToken, "byd.write")
        for (reqDomain in listOf("byd.write", "sys.control")) {
            val chk = JSONObject(RustCoreBridge.checkPluginDomain(boundCaller, reqDomain))
            if (!chk.optBoolean("ok", false)) return chk.toString()
        }
        val targetId = targetPluginId?.trim().orEmpty()
        if (targetId.isEmpty() || targetId == DASHBOARD_SUBJECT_ID) {
            return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("permission", "ai.tool.invalid_provider")
                .put("error", "非法的 AI 工具提供方主体标识")
                .toString()
        }
        if (!pluginIdToToken.containsKey(targetId) || !activePluginVerifier(targetId)) {
            return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("pluginId", targetId)
                .put("permission", "ai.tool.provider_inactive")
                .put("error", "AI 工具提供方插件 [$targetId] 未挂载或已停用，拒绝执行")
                .toString()
        }
        val providerHasSysCtrl = runCatching {
            JSONObject(RustCoreBridge.checkPluginDomain(targetId, "sys.control")).optBoolean("ok", false)
        }.getOrDefault(false)
        val providerHasBydWrite = runCatching {
            JSONObject(RustCoreBridge.checkPluginDomain(targetId, "byd.write")).optBoolean("ok", false)
        }.getOrDefault(false)
        if (!providerHasSysCtrl && !providerHasBydWrite) {
            return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("pluginId", targetId)
                .put("permission", "sys.control")
                .put("error", "AI 工具提供方插件 [$targetId] 未获授 sys.control 或 byd.write，严禁向语音助手暴露工具")
                .toString()
        }
        if (targetId != boundCaller) {
            val targetStatus = runCatching { JSONObject(RustCoreBridge.privilegeStatus(targetId)) }.getOrNull()
            val targetGranted = targetStatus?.optJSONArray("granted") ?: JSONArray()
            for (i in 0 until targetGranted.length()) {
                val dom = targetGranted.optString(i, "").trim()
                if (dom.isNotEmpty()) {
                    val domChk = JSONObject(RustCoreBridge.checkPluginDomain(boundCaller, dom))
                    if (!domChk.optBoolean("ok", false)) return domChk.toString()
                }
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("callerPluginId", boundCaller)
            .put("targetPluginId", targetId)
            .toString()
    }

    /**
     * 校验插件发起 `hotReload` / `reloadAll` 的权限边界：
     * - 仅允许已绑定插件重载自身（`target == boundCaller`），或持有 `plugin.manage` 管理权限域的插件重载其他插件/全量插件。
     */
    fun authorizePluginHotReload(callerToken: String?, targetPluginId: String?): String {
        val boundCaller = resolveBoundPluginId(callerToken)
            ?: return buildForgedCallerDeniedJson(callerToken, "plugin.manage")
        val target = targetPluginId?.trim().orEmpty()
        if (target.isNotEmpty() && target != "*" && target == boundCaller) {
            return JSONObject()
                .put("ok", true)
                .put("callerPluginId", boundCaller)
                .put("targetPluginId", target)
                .toString()
        }
        val manageChk = JSONObject(RustCoreBridge.checkPluginDomain(boundCaller, "plugin.manage"))
        if (!manageChk.optBoolean("ok", false)) return manageChk.toString()
        return JSONObject()
            .put("ok", true)
            .put("callerPluginId", boundCaller)
            .put("targetPluginId", target)
            .toString()
    }

    /**
     * 校验插件通过 `ctx.api.emit(type, data)` 派发跨插件事件的权限边界，封堵事件总线 Confused Deputy 困惑副手提权：
     * 1. 宿主专有事件（[HOST_EXCLUSIVE_EVENTS] 与 `speech.*` 前缀）一律硬拒绝；
     * 2. `linkage.exec_action` 强制核验调用方真实句柄持有 `byd.write`；
     * 3. [SYS_CONTROL_PLUGIN_EVENTS] 强制核验调用方真实句柄持有 `sys.control`。
     */
    fun authorizePluginEvent(callerToken: String?, eventType: String?): String {
        val ev = eventType?.trim().orEmpty()
        if (ev.isEmpty()) {
            return JSONObject().put("ok", false).put("denied", true).put("error", "事件名称不能为空").toString()
        }
        if (ev in HOST_EXCLUSIVE_EVENTS || ev.startsWith("speech.")) {
            return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("permission", "host.event.exclusive")
                .put("error", "安全沙箱禁止插件伪造宿主专有事件: $ev")
                .toString()
        }
        val requiredDomain = when {
            ev == "linkage.exec_action" -> "byd.write"
            ev in SYS_CONTROL_PLUGIN_EVENTS -> "sys.control"
            else -> null
        }
        if (requiredDomain == null) {
            val boundCaller = resolveBoundPluginId(callerToken)
                ?: return buildForgedCallerDeniedJson(callerToken, "plugin.event")
            return JSONObject().put("ok", true).put("callerPluginId", boundCaller).put("eventType", ev).toString()
        }
        val boundCaller = resolveBoundPluginId(callerToken)
            ?: return buildForgedCallerDeniedJson(callerToken, requiredDomain)
        val chk = JSONObject(RustCoreBridge.checkPluginDomain(boundCaller, requiredDomain))
        if (!chk.optBoolean("ok", false)) return chk.toString()
        return JSONObject()
            .put("ok", true)
            .put("callerPluginId", boundCaller)
            .put("eventType", ev)
            .toString()
    }

    /**
     * 将前端传入的不透明上下文句柄解析为宿主已绑定的真实 `pluginId`。
     *
     * 安全保证：绝不回退信任任何明文 `pluginId`（传入 `"__dashboard__"`、`"core-settings-studio"`、空串或已吊销句柄均返回 `null`）。
     */
    fun resolveBoundPluginId(callerToken: String?): String? {
        val tok = callerToken?.trim().orEmpty()
        if (tok.length != EXPECTED_TOKEN_LENGTH || !tok.startsWith(TOKEN_PREFIX)) {
            return null
        }
        return tokenToPluginId[tok]
    }

    /** 生成标准的伪造/未绑定调用方拒绝 JSON。 */
    fun buildForgedCallerDeniedJson(
        rawCaller: String?,
        requiredDomain: String,
        customReason: String? = null
    ): String {
        val safeCaller = rawCaller?.trim().orEmpty().take(64)
        val msg = customReason
            ?: "安全沙箱已拦截未绑定宿主真实上下文的伪造身份调用 (caller='$safeCaller', domain='$requiredDomain')"
        return JSONObject()
            .put("ok", false)
            .put("denied", true)
            .put("forgedCaller", true)
            .put("permission", requiredDomain)
            .put("error", msg)
            .toString()
    }

    /**
     * 仅供宿主 Kotlin 侧与 L3 单元测试直接签发受控上下文句柄（`@JvmSynthetic` 确保对 Java 反射与 WebView JS 完全不可见）。
     */
    @JvmSynthetic
    @Synchronized
    internal fun issueHostBoundContextForTest(pluginId: String): String {
        val id = pluginId.trim()
        require(id.isNotEmpty()) { "pluginId 不能为空" }
        return mintTokenLocked(id)
    }

    /** 宿主侧插件被停用或删除时立即吊销其已绑定的上下文句柄（`@JvmSynthetic` 对 WebView JS 反射不可见）。 */
    @JvmSynthetic
    @Synchronized
    internal fun revokeBoundPluginFromHost(pluginId: String) {
        val target = pluginId.trim()
        if (target.isEmpty() || target == DASHBOARD_SUBJECT_ID) return
        revokePluginLocked(target)
    }

    /** 仅供宿主 Kotlin L3 单元测试吊销指定插件句柄。 */
    @JvmSynthetic
    @Synchronized
    internal fun revokeHostBoundContextForTest(pluginId: String) {
        revokeBoundPluginFromHost(pluginId)
    }

    private fun verifyRuntimeSecretLocked(candidate: String?): Boolean {
        if (!sessionClaimed || candidate.isNullOrEmpty()) return false
        val a = candidate.toByteArray(Charsets.UTF_8)
        val b = runtimeMasterSecret.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(a, b)
    }

    private fun mintTokenLocked(pluginId: String): String {
        revokePluginLocked(pluginId)
        val token = TOKEN_PREFIX + generateHexSecret()
        tokenToPluginId[token] = pluginId
        pluginIdToToken[pluginId] = token
        return token
    }

    private fun revokePluginLocked(pluginId: String) {
        val prev = pluginIdToToken.remove(pluginId)
        if (prev != null) {
            tokenToPluginId.remove(prev)
        }
    }

    private fun generateHexSecret(): String {
        val bytes = ByteArray(RANDOM_BYTES_LEN)
        secureRandom.nextBytes(bytes)
        val chars = CharArray(RANDOM_BYTES_LEN * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_DIGITS[v ushr 4]
            chars[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(chars)
    }
}
