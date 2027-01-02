package cc.dicore.caros.bridge

import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject

/**
 * `CarOSNativeBridge` 读侧对称隐私隔离与敏感宿主状态脱敏守卫（v0.2.4 P1-SEC2）。
 *
 * 安全隔离契约：
 * 1. `getKvFor` / `canReadKvFor` 三层对称读隔离：
 *    - 持有 `sys.control` 的已绑定插件（含全部 14 个 `core-*` 内置插件）：允许读取全部非密钥常规 KV；
 *    - `dashboardToken`（`__dashboard__`）：仅允许读取桌面引导 UI 偏好键（[DASHBOARD_READABLE_KV_KEYS]）；
 *    - 无 `sys.control` 的第三方已绑定插件：仅允许读取自身命名空间 `plugin.<boundPluginId>.*`、公共外观键（[PUBLIC_APPEARANCE_KV_KEYS]），
 *      以及在持有 `byd.read` 或 `car.provider` 时读取 `car.*` / `weather.*`；严禁读取 `voice.*`、`reports.*`、`linkage.*`、
 *      `keys.*`、`ai.*`、`llm.*`、`apps.*`、`nav.*`、`launcher.*` 及其他插件命名空间（越权或无句柄一律安全返回 `defVal`）；
 * 2. `getConfigFor` 分层脱敏：
 *    - 持有 `sys.control` 的插件返回完整 24 项公开配置；
 *    - `dashboardToken` 仅返回桌面引导所需 UI 字段（`theme_mode`、`nav_map`、`wake_word` 及 `default_*`）；
 *    - 无 `sys.control` 插件与未绑定无句柄调用抹除家庭住址、公司地址、电话人设、自定义网关 URL 与按键码，仅返回 `theme_mode` 与默认常量；
 * 3. `pluginsListFor` / `pluginReadFor` / `readPluginForAsync` / `privilegeStatusFor` / `musicStateFor` / `mediaVolumeFor` 全量句柄鉴权。
 */
internal object BridgeReadPrivacyGuard {

    private const val DEFAULT_LLM_BASE_URL = "https://api.deepseek.com"
    private const val DEFAULT_CHAT_MODEL = "deepseek-flash"
    private const val DEFAULT_SPEECH_BASE_URL = "https://openspeech.bytedance.com"

    /** 桌面顶层引导句柄（`__dashboard__`）允许读取的 UI 引导偏好 KV 白名单。 */
    val DASHBOARD_READABLE_KV_KEYS: Set<String> = setOf(
        "theme.slot",
        "ui.virtual_navbar",
        "ui.view_mode",
        "ui.anim_on",
        "ui.force_land",
        "nav.auto_pip",
        "apps.default.nav",
        "apps.default.music",
        "apps.default.weather",
        "apps.default.radio"
    )

    /** 普通已绑定卡片插件无需 `sys.control` 即可读取的纯公共外观 KV 键。 */
    val PUBLIC_APPEARANCE_KV_KEYS: Set<String> = setOf(
        "theme.slot",
        "ui.virtual_navbar",
        "ui.view_mode",
        "ui.anim_on"
    )

    private val FORBIDDEN_SECRET_KV_KEYS: Set<String> = setOf(
        "api_key",
        "volc_speech_key",
        "studio_api_key"
    )

    private val SENSITIVE_HOST_KV_PREFIXES: List<String> = listOf(
        "voice.",
        "reports.",
        "linkage.",
        "keys.",
        "ai.",
        "llm.",
        "apps.",
        "nav.",
        "launcher.",
        "music.",
        "overlay.",
        "ota."
    )

    /**
     * 校验 `callerToken` 是否允许读取（或接收 `'kv.changed'` 事件通知）目标 KV 键 [rawKey]。
     */
    fun canReadKvFor(
        registry: PluginContextRegistry,
        callerToken: String?,
        rawKey: String?
    ): Boolean {
        val key = rawKey?.trim().orEmpty()
        if (key.isEmpty() || key.contains("..") || key.lowercase() in FORBIDDEN_SECRET_KV_KEYS) {
            return false
        }
        val boundPluginId = registry.resolveBoundPluginId(callerToken) ?: return false
        if (boundPluginId == PluginContextRegistry.DASHBOARD_SUBJECT_ID) {
            return key in DASHBOARD_READABLE_KV_KEYS
        }
        if (BridgeAccessGuard.isDomainGranted(boundPluginId, "sys.control")) {
            return true
        }
        if (SENSITIVE_HOST_KV_PREFIXES.any { key.startsWith(it) }) {
            return false
        }
        val ownPrefix = "plugin.$boundPluginId."
        if (key.startsWith(ownPrefix) && key.length > ownPrefix.length) {
            return true
        }
        if (key.startsWith("plugin.")) {
            return false
        }
        if (key in PUBLIC_APPEARANCE_KV_KEYS) {
            return true
        }
        if (key.startsWith("car.") || key.startsWith("weather.")) {
            return BridgeAccessGuard.isDomainGranted(boundPluginId, "byd.read") ||
                BridgeAccessGuard.isDomainGranted(boundPluginId, "car.provider")
        }
        return false
    }

    /** 执行带读侧命名空间隔离的 `getKvFor` 读取；未授权或未绑定调用一律返回 [defVal]。 */
    fun executeGetKvFor(
        registry: PluginContextRegistry,
        callerToken: String?,
        rawKey: String?,
        defVal: String?
    ): String {
        val fallback = defVal.orEmpty()
        val key = rawKey?.trim().orEmpty()
        if (!canReadKvFor(registry, callerToken, key)) {
            return fallback
        }
        return RustCoreBridge.getKv(key, fallback)
    }

    /** 执行带身份分层隐私脱敏的 `getConfigFor` 读取。 */
    fun executeGetConfigFor(
        registry: PluginContextRegistry,
        callerToken: String?
    ): String {
        val full = runCatching { JSONObject(RustCoreBridge.getConfig()) }.getOrElse { JSONObject() }
        val boundPluginId = registry.resolveBoundPluginId(callerToken)
        if (boundPluginId != null &&
            boundPluginId != PluginContextRegistry.DASHBOARD_SUBJECT_ID &&
            BridgeAccessGuard.isDomainGranted(boundPluginId, "sys.control")
        ) {
            return full.toString()
        }
        if (boundPluginId == PluginContextRegistry.DASHBOARD_SUBJECT_ID) {
            return JSONObject()
                .put("theme_mode", full.optString("theme_mode", "light"))
                .put("nav_map", full.optString("nav_map", "amap"))
                .put("wake_word", full.optString("wake_word", "你好小迪"))
                .put("default_base_url", full.optString("default_base_url", DEFAULT_LLM_BASE_URL))
                .put("default_chat_model", full.optString("default_chat_model", DEFAULT_CHAT_MODEL))
                .put("default_volc_speech_base", full.optString("default_volc_speech_base", DEFAULT_SPEECH_BASE_URL))
                .toString()
        }
        return JSONObject()
            .put("theme_mode", full.optString("theme_mode", "light"))
            .put("default_base_url", DEFAULT_LLM_BASE_URL)
            .put("default_chat_model", DEFAULT_CHAT_MODEL)
            .put("default_volc_speech_base", DEFAULT_SPEECH_BASE_URL)
            .toString()
    }

    /** 校验插件是否有权读取目标插件源码文件：允许已绑定插件读取自身文件，或持有 `plugin.manage` 读取任意插件文件。 */
    fun canReadPluginSource(
        registry: PluginContextRegistry,
        callerToken: String?,
        targetPluginId: String?
    ): Pair<Boolean, String?> {
        val boundCaller = registry.resolveBoundPluginId(callerToken)
            ?: return false to registry.buildForgedCallerDeniedJson(callerToken, "plugin.manage")
        val target = targetPluginId?.trim().orEmpty()
        if (target.isNotEmpty() &&
            boundCaller == target &&
            boundCaller != PluginContextRegistry.DASHBOARD_SUBJECT_ID
        ) {
            return true to null
        }
        val chk = runCatching {
            JSONObject(RustCoreBridge.checkPluginDomain(boundCaller, "plugin.manage"))
        }.getOrElse {
            JSONObject().put("ok", false).put("denied", true).put("error", "权限网关校验异常")
        }
        return if (chk.optBoolean("ok", false)) true to null else false to chk.toString()
    }

    /** 校验插件是否有权读取媒体播放状态或媒体音量（需持有 `car.provider` 或 `sys.control`）。 */
    fun verifyMusicReadAccess(
        registry: PluginContextRegistry,
        callerToken: String?
    ): Pair<Boolean, String?> {
        val boundCaller = registry.resolveBoundPluginId(callerToken)
            ?: return false to registry.buildForgedCallerDeniedJson(callerToken, "car.provider")
        if (BridgeAccessGuard.isDomainGranted(boundCaller, "car.provider") ||
            BridgeAccessGuard.isDomainGranted(boundCaller, "sys.control")
        ) {
            return true to null
        }
        val denied = runCatching {
            JSONObject(RustCoreBridge.checkPluginDomain(boundCaller, "car.provider")).toString()
        }.getOrDefault("""{"ok":false,"denied":true,"permission":"car.provider"}""")
        return false to denied
    }

    /** 执行仅接受有效 `callerToken`（严禁明文 `pluginId` 直传）的 `privilegeStatusFor` 查询。 */
    fun executePrivilegeStatusFor(
        registry: PluginContextRegistry,
        systemDelegate: SystemMediaDelegate,
        callerToken: String?,
        targetPluginId: String?
    ): String {
        val boundCaller = registry.resolveBoundPluginId(callerToken)
            ?: return registry.buildForgedCallerDeniedJson(callerToken, "plugin.manage")
        val requestedTarget = targetPluginId?.trim().orEmpty()
        val effectiveTarget = if (requestedTarget.isEmpty() || requestedTarget == boundCaller) {
            boundCaller
        } else {
            val chk = runCatching {
                JSONObject(RustCoreBridge.checkPluginDomain(boundCaller, "plugin.manage"))
            }.getOrElse {
                JSONObject().put("ok", false).put("denied", true).put("error", "权限网关校验异常")
            }
            if (!chk.optBoolean("ok", false)) return chk.toString()
            requestedTarget
        }
        return RustCoreBridge.privilegeStatus(effectiveTarget, systemDelegate.buildPrivilegeCoreJson())
    }
}
