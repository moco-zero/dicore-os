package cc.dicore.caros.bridge

import android.content.Context
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.service.BootFlagStore
import cc.dicore.caros.service.CarAccessibilityService
import org.json.JSONObject

/**
 * `CarOSNativeBridge` 持久化 KV 分层命名空间隔离与系统控制（`sys.control`）桥接鉴权守卫。
 *
 * 安全隔离契约（v0.2.4 P1-BRG1）：
 * 1. `setKvFor` 分层命名空间隔离：
 *    - 持有 `sys.control` 的已绑定插件（含全部 14 个 `core-*` 内置插件）：允许读写常规业务 KV（拒绝明文密钥键名）；
 *    - `dashboardToken`（`__dashboard__`）：仅允许同步桌面顶层 UI 偏好键（[DASHBOARD_ALLOWED_KV_KEYS]）；
 *    - 无 `sys.control` 的普通第三方插件：严格限制在自身专属命名空间 `plugin.<boundPluginId>.*`，硬拦截一切宿主/内置核心前缀与其他插件命名空间；
 * 2. 系统导航、外部应用拉起、系统设置页跳转、按键学习、应用重启、音量/媒体控制、画中画及 Studio 主题同步统一核验真实绑定句柄。
 */
internal object BridgeAccessGuard {

    /** 桌面顶层引导句柄（`__dashboard__`）唯一允许写入的桌面 UI 偏好 KV 白名单。 */
    val DASHBOARD_ALLOWED_KV_KEYS: Set<String> = setOf(
        "theme.slot",
        "ui.virtual_navbar",
        "apps.default.nav",
        "apps.default.music",
        "apps.default.weather",
        "apps.default.radio"
    )

    private val FORBIDDEN_SECRET_KV_KEYS: Set<String> = setOf(
        "api_key",
        "volc_speech_key",
        "studio_api_key"
    )

    private val FORBIDDEN_DIRECT_CONFIG_KEYS: Set<String> = setOf(
        "api_key",
        "volc_speech_key",
        "base_url",
        "volc_speech_base"
    )

    private val DASHBOARD_ALLOWED_UI_CONFIG_KEYS: Set<String> = setOf(
        "theme_mode",
        "nav_map"
    )

    /** 校验指定已绑定插件主体当前是否获授目标能力域。 */
    fun isDomainGranted(boundPluginId: String, requiredDomain: String): Boolean = runCatching {
        JSONObject(RustCoreBridge.checkPluginDomain(boundPluginId, requiredDomain)).optBoolean("ok", false)
    }.getOrDefault(false)

    /** 校验 `callerToken` 是否对应任意已绑定且未被吊销的有效宿主上下文句柄。 */
    fun verifyBoundCaller(registry: PluginContextRegistry, callerToken: String?): Boolean =
        registry.resolveBoundPluginId(callerToken) != null

    /** 校验 `callerToken` 是否对应真实已绑定且获授指定 `requiredDomain` 的插件。 */
    fun verifyDomain(
        registry: PluginContextRegistry,
        callerToken: String?,
        requiredDomain: String?
    ): Boolean {
        val dom = requiredDomain?.trim().orEmpty()
        if (dom.isEmpty()) return false
        val boundPluginId = registry.resolveBoundPluginId(callerToken) ?: return false
        return isDomainGranted(boundPluginId, dom)
    }

    /** 校验 `callerToken` 是否对应真实已绑定且获授 `sys.control` 权限域的插件。 */
    fun verifySysControl(registry: PluginContextRegistry, callerToken: String?): Boolean =
        verifyDomain(registry, callerToken, "sys.control")

    /** 校验 `callerToken` 是否获授 `plugin.manage` 或 `sys.control`（供唤起原生 `StudioWindow` 等管理入口使用）。 */
    fun verifyPluginManageOrSysControl(registry: PluginContextRegistry, callerToken: String?): Boolean {
        val boundPluginId = registry.resolveBoundPluginId(callerToken) ?: return false
        return isDomainGranted(boundPluginId, "plugin.manage") ||
            isDomainGranted(boundPluginId, "sys.control")
    }

    /** 校验 `callerToken` 是否为桌面引导 `dashboardToken` 或已获授 `sys.control` 的插件。 */
    fun verifyDashboardOrSysControl(registry: PluginContextRegistry, callerToken: String?): Boolean {
        val boundPluginId = registry.resolveBoundPluginId(callerToken) ?: return false
        if (boundPluginId == PluginContextRegistry.DASHBOARD_SUBJECT_ID) return true
        return isDomainGranted(boundPluginId, "sys.control")
    }

    /** 通用单能力域同步门禁：通过返回 `null`，伪造句柄或能力域被拒时返回标准拒绝 JSON。 */
    fun checkDomainOrDeniedJson(
        registry: PluginContextRegistry,
        callerToken: String?,
        requiredDomain: String,
        allowDashboard: Boolean = false
    ): String? {
        val boundPluginId = registry.resolveBoundPluginId(callerToken)
            ?: return registry.buildForgedCallerDeniedJson(callerToken, requiredDomain)
        if (allowDashboard && boundPluginId == PluginContextRegistry.DASHBOARD_SUBJECT_ID) {
            return null
        }
        val chk = runCatching {
            JSONObject(RustCoreBridge.checkPluginDomain(boundPluginId, requiredDomain))
        }.getOrElse {
            JSONObject().put("ok", false).put("denied", true).put("error", "权限网关校验异常")
        }
        return if (chk.optBoolean("ok", false)) null else chk.toString()
    }

    /** 校验 `callerToken` 是否获授 `sys.control`，失败时返回标准伪造/权限拒绝 JSON。 */
    fun checkSysControlOrDeniedJson(
        registry: PluginContextRegistry,
        callerToken: String?,
        allowDashboard: Boolean = false
    ): String? = checkDomainOrDeniedJson(registry, callerToken, "sys.control", allowDashboard)

    /**
     * 校验 `callerToken` 是否为真实已绑定的内置设置中心（`core-settings-studio`）且持有 `sys.control`（联网操作还须持有 `net.access`）。
     *
     * 严格限制 OTA 在线升级入口仅供 `core-settings-studio` 调用，阻断未绑定调用、`__dashboard__` 与第三方插件越权触发下载或安装。
     */
    fun checkSettingsOtaAccessOrDeniedJson(
        registry: PluginContextRegistry,
        callerToken: String?,
        requireNetAccess: Boolean = false
    ): String? {
        val boundPluginId = registry.resolveBoundPluginId(callerToken)
            ?: return registry.buildForgedCallerDeniedJson(callerToken, "sys.control")
        if (boundPluginId != "core-settings-studio") {
            return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("pluginId", boundPluginId)
                .put("permission", "ota.settings_only")
                .put("error", "安全沙箱禁止非系统设置插件 [$boundPluginId] 调用宿主 OTA 升级接口")
                .toString()
        }
        checkDomainOrDeniedJson(registry, callerToken, "sys.control")?.let { return it }
        if (requireNetAccess) {
            checkDomainOrDeniedJson(registry, callerToken, "net.access")?.let { return it }
        }
        return null
    }

    /** 执行带句柄绑定、敏感密钥禁写与 `sys.control` 鉴权的 `setConfigFor` 写入。 */
    fun executeSetConfigFor(
        registry: PluginContextRegistry,
        callerToken: String?,
        rawKey: String?,
        rawValue: String?
    ): String {
        val k = rawKey?.trim().orEmpty()
        if (k.isEmpty()) return """{"ok":false,"error":"配置键名不能为空"}"""
        val boundPluginId = registry.resolveBoundPluginId(callerToken)
            ?: return registry.buildForgedCallerDeniedJson(callerToken, "sys.control")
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
        return RustCoreBridge.setConfig(k, rawValue.orEmpty())
    }

    /**
     * 执行带分层命名空间隔离与 `sys.control` 鉴权的 `setKvFor` 写入。
     */
    fun executeSetKvFor(
        context: Context,
        registry: PluginContextRegistry,
        emitter: HostEventEmitter,
        callerToken: String?,
        rawKey: String?,
        rawValue: String?
    ): String {
        val key = rawKey?.trim().orEmpty()
        if (key.isEmpty()) {
            return """{"ok":false,"error":"KV 键名不能为空"}"""
        }
        val boundPluginId = registry.resolveBoundPluginId(callerToken)
            ?: return registry.buildForgedCallerDeniedJson(callerToken, "sys.control")

        if (key.lowercase() in FORBIDDEN_SECRET_KV_KEYS) {
            return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("key", key)
                .put("permission", "kv.secret_forbidden")
                .put("error", "安全沙箱禁止在通用 KV 中存储明文密钥字段: $key")
                .toString()
        }

        val allowed = when {
            boundPluginId == PluginContextRegistry.DASHBOARD_SUBJECT_ID ->
                key in DASHBOARD_ALLOWED_KV_KEYS
            isDomainGranted(boundPluginId, "sys.control") -> true
            else -> {
                val ownPrefix = "plugin.$boundPluginId."
                key.startsWith(ownPrefix) && key.length > ownPrefix.length && !key.contains("..")
            }
        }

        if (!allowed) {
            return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("pluginId", boundPluginId)
                .put("key", key)
                .put("permission", "sys.control")
                .put("error", "插件 [$boundPluginId] 无权写入受保护宿主 KV 命名空间 [$key]")
                .toString()
        }

        val valStr = rawValue.orEmpty()
        RustCoreBridge.setKv(key, valStr)
        BootFlagStore.syncFromKvWrite(context, key, valStr)
        if (key == "keys.master_enabled") {
            CarAccessibilityService.refreshKeyEventFilterPolicy()
        } else if (key == "ui.force_land") {
            emitter.performSystemNav("orientation")
        } else if (key == "overlay.global_capsule") {
            emitter.performSystemNav("sync_capsule")
        }
        return JSONObject().put("ok", true).put("key", key).toString()
    }
}
