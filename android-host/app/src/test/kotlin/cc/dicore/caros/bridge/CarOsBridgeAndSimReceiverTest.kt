package cc.dicore.caros.bridge

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.provider.Settings
import android.util.Base64
import cc.dicore.caros.debug.SimDebugReceiver
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.ui.HoleRect
import cc.dicore.caros.ui.StudioWindow
import cc.dicore.caros.ui.TouchPassThroughController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import java.io.File
import java.lang.reflect.Modifier
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * L3 Android 宿主契约单元测试（《DiCore 架构与测试总纲 v2.0》四.3）：
 * 1. `CarOSNative` 核心同步/异步桥接冒烟测试（`getConfig` 密钥脱敏、`getKv/setKv` 默认主题、`bydTelemetry` 45+ 字段、
 *    `pluginsList` 完整解包全部 14 个 `core-*` 内置插件与品牌白名单校验）；
 * 2. `setMapHoleRect` CSS 像素乘 `density` 转物理像素与 `setMapPassThrough(false)` 模态防穿透锁测试；
 * 3. `SimDebugReceiver` 双广播 Action（`cc.dicore.caros.SIM_STATE` / `com.xiaodi.caros.SIM_STATE`）补丁更新、
 *    UID 2000 权限门禁与真车环境防篡改保护测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CarOsBridgeAndSimReceiverTest {

    private class RecordingEmitter(
        val touchController: TouchPassThroughController = TouchPassThroughController(),
        private val density: Float = 2.0f
    ) : HostEventEmitter {
        val events = mutableListOf<Pair<String, String>>()
        override fun dispatchEventToJs(type: String, payloadJson: String) {
            events.add(type to payloadJson)
        }
        override fun showToast(message: String) {}
        override fun updateMapHoleCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {
            touchController.updateMapHoleRectFromCss(leftCss, topCss, rightCss, bottomCss, density)
        }
        override fun updateMapPassThrough(enabled: Boolean) {
            touchController.setBasePassThrough(enabled)
        }
        override fun updateImmersiveNavHidden(hidden: Boolean) {}
        override fun performSystemNav(action: String) {}
        override fun openStudioWindow() {}
        override fun syncStudioTheme(themeJson: String) {}
        override fun rebootHostApp() {}
    }

    @Test
    fun testCarOsNativeCoreContractsAnd14BuiltinPluginsUnpacking() {
        val context: Context = RuntimeEnvironment.getApplication()
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)

        val emitter = RecordingEmitter(density = 1.75f)
        val bridge = CarOSNativeBridge(
            context = context,
            bydRawBridge = rawBridge,
            pipHostProvider = { null },
            emitter = emitter
        )

        // 1. getConfig / getConfigFor / saveAiApiSettings 密钥脱敏、读侧隐私分层与 setConfig 明文密钥硬拒绝校验
        val settingsToken = bridge.issueHostPluginContext("core-settings-studio")
        assertFalse(JSONObject(bridge.setConfig("api_key", "sk-directBlocked")).optBoolean("ok", true))
        assertTrue(
            JSONObject(
                RustCoreBridge.saveAiApiSettings(
                    """{"llm":{"base":"https://api.deepseek.com","key":"sk-testSecretKeyShouldNotLeak"}}"""
                )
            ).optBoolean("ok", false)
        )
        val unboundCfg = JSONObject(bridge.getConfig())
        assertFalse("未绑定 getConfig 严禁暴露网关地址或密钥配置态", unboundCfg.has("base_url") || unboundCfg.has("api_key_set"))
        assertEquals("https://api.deepseek.com", unboundCfg.optString("default_base_url"))

        val cfgText = bridge.getConfigFor(settingsToken)
        val cfg = JSONObject(cfgText)
        assertEquals("https://api.deepseek.com", cfg.optString("base_url"))
        assertTrue(cfg.optBoolean("api_key_set"))
        assertFalse("getConfigFor 严禁回传明文 API Key", cfgText.contains("sk-testSecretKeyShouldNotLeak"))

        // 2. getKv / getKvFor / setKvFor 默认主题与横屏策略校验（未绑定旧版 getKv 返回默认值，setKv 硬拒绝）
        assertEquals("0", bridge.getKv("theme.slot", "0"))
        assertEquals("5", bridge.getKvFor(settingsToken, "theme.slot", "0"))
        assertEquals("true", bridge.getKvFor(settingsToken, "ui.force_land", "false"))
        assertTrue("未绑定旧 setKv 必须被硬拒绝", JSONObject(bridge.setKv("theme.slot", "9")).optBoolean("forgedCaller", false))
        assertEquals("5", bridge.getKvFor(settingsToken, "theme.slot", "0"))
        assertTrue(JSONObject(bridge.setKvFor(settingsToken, "theme.slot", "9")).optBoolean("ok", false))
        assertEquals("9", bridge.getKvFor(settingsToken, "theme.slot", "5"))

        // 3. bydTelemetryFor 45+ 标准字段与胎压单位契约校验（未绑定旧版 bydTelemetry 硬拒绝）
        assertTrue(JSONObject(bridge.bydTelemetry()).optBoolean("forgedCaller", false))
        val tel = JSONObject(bridge.bydTelemetryFor(settingsToken))
        assertEquals(0, tel.optInt("speed", -1))
        assertEquals("P", tel.optString("gear"))
        assertEquals("2.15bar", tel.optString("tyreFL"))
        assertEquals("face", tel.optString("acWindMode"))
        assertTrue("标准遥测字段数必须 >= 45", tel.length() >= 45)

        // 4. pluginsListFor 解包全部 14 个原版 core-* 内置插件与品牌白名单校验（未绑定旧入口硬拒绝）
        assertTrue(JSONObject(bridge.pluginsList()).optBoolean("forgedCaller", false))
        assertEquals("", bridge.pluginRead("core-settings-studio", "plugin.js"))
        val pluginsArr = JSONArray(bridge.pluginsListFor(settingsToken))
        assertEquals("必须完整解包全部 14 个核心内置插件", 14, pluginsArr.length())
        val unpackedIds = (0 until pluginsArr.length())
            .map { pluginsArr.getJSONObject(it).getString("id") }
            .toSet()
        assertEquals(PluginAssetUnpacker.CORE_BUILTIN_IDS.toSet(), unpackedIds)

        val settingsJs = bridge.pluginReadFor(settingsToken, "core-settings-studio", "plugin.js")
        assertTrue(settingsJs.contains("DiCore / 迪核 CarOS"))
        assertTrue(settingsJs.contains("cc.dicore.caros"))

        val steeringJs = bridge.pluginReadFor(settingsToken, "core-steering-keys", "plugin.js")
        assertTrue(steeringJs.contains("api.launchApp('cc.dicore.caros')"))

        // 5. setMapHoleRectFor CSS 像素转物理像素与 setMapPassThroughFor(false) 防穿透锁（未绑定旧入口硬拒绝）
        val dashToken = bridge.issueHostPluginContext("__dashboard__")
        bridge.setMapHoleRect(16f, 40f, 616f, 440f)
        assertEquals(HoleRect(0, 0, 0, 0), emitter.touchController.mapHoleRectPx)
        assertTrue(bridge.setMapHoleRectFor(dashToken, 16f, 40f, 616f, 440f))
        assertEquals(HoleRect(28, 70, 1078, 770), emitter.touchController.mapHoleRectPx)
        assertTrue(emitter.touchController.shouldPassThroughToMap(400f, 300f, isMapDisplaying = true))

        bridge.setMapPassThrough(false)
        assertTrue("无句柄旧 setMapPassThrough 不得篡改穿透锁", emitter.touchController.shouldPassThroughToMap(400f, 300f, isMapDisplaying = true))
        assertTrue(bridge.setMapPassThroughFor(dashToken, false))
        assertFalse(emitter.touchController.shouldPassThroughToMap(400f, 300f, isMapDisplaying = true))
    }

    @Test
    fun testSimDebugReceiverPatchesTelemetryAndEnforcesSecurityGuards() {
        val context: Context = RuntimeEnvironment.getApplication()
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        val emitter = RecordingEmitter()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)
        val dashToken = bridge.issueHostPluginContext("__dashboard__")

        // 1. ADB Shell (UID 2000) 发送 cc.dicore.caros.SIM_STATE JSON 状态补丁
        val adbReceiver = SimDebugReceiver(
            callingUidProvider = { SimDebugReceiver.ADB_SHELL_UID },
            isRealCarHardwareProvider = { false }
        )
        val patchIntent = Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE).apply {
            putExtra("state", """{"speed":88,"gear":"D","soc":92,"tyreFL":"2.38bar"}""")
        }
        adbReceiver.onReceive(context, patchIntent)

        val afterPatch = JSONObject(bridge.bydTelemetryFor(dashToken))
        assertEquals(88, afterPatch.optInt("speed"))
        assertEquals("D", afterPatch.optString("gear"))
        assertEquals(92, afterPatch.optInt("soc"))
        assertEquals("2.38bar", afterPatch.optString("tyreFL"))

        // 2. 向后兼容 com.xiaodi.caros.SIM_STATE 单键值更新
        val legacyIntent = Intent(SimDebugReceiver.ACTION_LEGACY_XIAODI_SIM_STATE).apply {
            putExtra("key", "acTemp")
            putExtra("value", "20")
        }
        adbReceiver.onReceive(context, legacyIntent)
        assertEquals(20, JSONObject(bridge.bydTelemetryFor(dashToken)).optInt("acTemp"))

        // 3. 第三方未知 UID (如 10999) 伪造广播必须被 100% 拒绝
        val untrustedReceiver = SimDebugReceiver(
            callingUidProvider = { 10_999 },
            isRealCarHardwareProvider = { false }
        )
        untrustedReceiver.onReceive(
            context,
            Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE).putExtra("state", """{"speed":299}""")
        )
        assertEquals(88, JSONObject(bridge.bydTelemetryFor(dashToken)).optInt("speed"))

        // 4. 真车 BYD SDK 在线环境下必须自动忽略仿真广播
        val realCarReceiver = SimDebugReceiver(
            callingUidProvider = { SimDebugReceiver.ADB_SHELL_UID },
            isRealCarHardwareProvider = { true }
        )
        realCarReceiver.onReceive(
            context,
            Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE).putExtra("state", """{"speed":150}""")
        )
        assertEquals(88, JSONObject(bridge.bydTelemetryFor(dashToken)).optInt("speed"))

        // 5. reset 重置恢复默认驻车态
        adbReceiver.onReceive(
            context,
            Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE).putExtra("reset", true)
        )
        val afterReset = JSONObject(bridge.bydTelemetryFor(dashToken))
        assertEquals(0, afterReset.optInt("speed"))
        assertEquals("P", afterReset.optString("gear"))
    }

    @Test
    fun testSystemStatusFlatTopLevelFieldsAndListApps64x64Base64Icon() {
        val context: Context = RuntimeEnvironment.getApplication()
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)
        val emitter = RecordingEmitter()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)
        val settingsToken = bridge.issueHostPluginContext("core-settings-studio")

        // 1. 校验 getSystemStatusFor() 顶层扁平字段与 core-settings-studio 1:1 对齐（无句柄旧入口硬拒绝）
        assertTrue(JSONObject(bridge.getSystemStatus()).optBoolean("forgedCaller", false))
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/cc.dicore.caros.service.MediaNotificationService"
        )
        val sys = JSONObject(bridge.getSystemStatusFor(settingsToken))
        assertTrue("开启通知监听后顶层 notificationEnabled 必须为 true", sys.getBoolean("notificationEnabled"))
        assertTrue(sys.has("notificationBound"))
        assertTrue(sys.has("accessibilityEnabled"))
        assertTrue(sys.has("overlayEnabled"))
        assertTrue(sys.has("writeSettingsEnabled"))
        assertTrue(sys.has("currentHomePkg"))
        assertTrue(sys.has("logCollecting"))
        assertTrue("localIp 必须非空", sys.optString("localIp", "").isNotBlank())
        assertTrue(sys.has("shizukuConnected"))
        assertTrue(sys.has("localAdbReady"))
        assertTrue(sys.has("uid2000Ready"))
        assertEquals("App", sys.optString("privilegeChannel"))
        assertTrue(sys.getBoolean("bydGenericReadReady"))
        assertTrue(sys.getBoolean("bydGenericWriteReady"))
        assertTrue("同时保留嵌套 privilegeCore 兼容", sys.optJSONObject("privilegeCore") != null)

        // 2. 校验 listApps("") 返回带真实 64x64 PNG Base64 Data URL 的 icon 字段
        AppCatalogHelper.clearIconCache()
        val pm = context.packageManager
        val shadowPm = Shadows.shadowOf(pm)
        val demoPkg = "com.kugou.android.auto"
        val appInfo = ApplicationInfo().apply {
            packageName = demoPkg
            name = "酷狗音乐车机版"
        }
        val actInfo = ActivityInfo().apply {
            packageName = demoPkg
            name = "$demoPkg.MainActivity"
            applicationInfo = appInfo
        }
        val resolveInfo = ResolveInfo().apply {
            activityInfo = actInfo
        }
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        shadowPm.addResolveInfoForIntent(launchIntent, resolveInfo)
        shadowPm.setUnbadgedApplicationIcon(demoPkg, ColorDrawable(Color.parseColor("#1677FF")))

        assertTrue(JSONObject(bridge.listApps("kugou")).optBoolean("forgedCaller", false))
        val apps = JSONArray(bridge.listAppsFor(settingsToken, "kugou"))
        assertTrue("listApps 必须能检索到已注册启动应用", apps.length() >= 1)
        val firstApp = apps.getJSONObject(0)
        assertEquals(demoPkg, firstApp.getString("pkg"))
        val iconDataUrl = firstApp.getString("icon")
        assertTrue(
            "应用图标必须为 data:image/png;base64, Data URL",
            iconDataUrl.startsWith("data:image/png;base64,")
        )
        val pngBytes = Base64.decode(iconDataUrl.removePrefix("data:image/png;base64,"), Base64.DEFAULT)
        val decodedBmp = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
        assertEquals(64, decodedBmp.width)
        assertEquals(64, decodedBmp.height)

        // 3. 校验 openSystemPageFor 16 项路由（未绑定 openSystemPage 硬拒绝，持 sys.control 句柄正常放行）且 byd_home/oem_home 绝不自我回环拉起 cc.dicore.caros
        assertFalse("未绑定无句柄 openSystemPage 必须返回 false", bridge.openSystemPage("wifi"))
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        for (page in listOf(
            "wifi", "date", "accessibility", "notification", "overlay",
            "write_settings", "default_home", "reset_home", "adb_settings",
            "running_services", "settings", "vehicle_read_access", "oem_home", "byd_home"
        )) {
            assertTrue("openSystemPageFor('$page') 应成功处理", bridge.openSystemPageFor(settingsToken, page))
        }
        val lastStarted = shadowApp.nextStartedActivity
        if (lastStarted != null) {
            assertNotEquals("原车桌面跳转严禁自我回环至 cc.dicore.caros", context.packageName, lastStarted.`package`)
        }
    }

    @Test
    fun testStudioExecuteOpReturnsTopLevelHotReloadContractDirectly() {
        val context: Context = RuntimeEnvironment.getApplication()
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)

        var simulatedHotReloadResponse = """{"ok":true,"id":"core-music-card"}"""
        var hotReloadCallCount = 0
        val studio = StudioWindow(
            context = context,
            touchController = TouchPassThroughController(),
            networkDelegateProvider = { null },
            hotReloadInvoker = { _, cb ->
                hotReloadCallCount++
                cb(simulatedHotReloadResponse)
            }
        )

        val originalJs = RustCoreBridge.pluginRead("core-music-card", "plugin.js")
        assertTrue(originalJs.isNotBlank())

        // 1. 模拟写入存在语法错误的脚本触发前端自动熔断回滚：顶层必须直接返回 ok=false & rolledBack=true！
        simulatedHotReloadResponse =
            """{"ok":false,"id":"core-music-card","rolledBack":true,"error":"SyntaxError: Unexpected token"}"""
        val saveRollbackRes = studio.executeStudioOp(
            JSONObject()
                .put("op", "save")
                .put("id", "core-music-card")
                .put("file", "plugin.js")
                .put("original", originalJs)
                .put("content", "$originalJs\n// broken edit")
                .toString()
        )
        assertFalse("热重载熔断回滚时顶层 ok 必须为 false", saveRollbackRes.getBoolean("ok"))
        assertTrue("顶层必须直接暴露 rolledBack=true", saveRollbackRes.getBoolean("rolledBack"))
        assertEquals("SyntaxError: Unexpected token", saveRollbackRes.getString("error"))
        assertFalse("严禁嵌套在 hotReload 子字段隐藏顶层失败状态", saveRollbackRes.has("hotReload"))
        assertEquals(1, hotReloadCallCount)

        // 2. 模拟乐观锁版本冲突（original 已过期）：不得触发热重载且直接返回顶层 ok=false
        val staleRes = studio.executeStudioOp(
            JSONObject()
                .put("op", "save")
                .put("id", "core-music-card")
                .put("file", "plugin.js")
                .put("original", "outdated_source")
                .put("content", "new_source")
                .toString()
        )
        assertFalse(staleRes.getBoolean("ok"))
        assertEquals(1, hotReloadCallCount)

        // 3. 模拟 toggle 停用插件：顶层直接返回 {ok:true, skipped:true}
        simulatedHotReloadResponse = """{"ok":true,"id":"core-music-card","skipped":true}"""
        val toggleRes = studio.executeStudioOp(
            JSONObject()
                .put("op", "toggle")
                .put("id", "core-music-card")
                .put("enabled", false)
                .toString()
        )
        assertTrue(toggleRes.getBoolean("ok"))
        assertTrue(toggleRes.getBoolean("skipped"))

        // 4. 模拟回滚与删除自定义插件：顶层直接返回 {ok:true} 与 {ok:true, removed:true}
        simulatedHotReloadResponse = """{"ok":true,"id":"core-music-card"}"""
        val rbRes = studio.executeStudioOp(
            JSONObject().put("op", "rollback").put("id", "core-music-card").toString()
        )
        assertTrue(rbRes.getBoolean("ok"))

        RustCoreBridge.pluginWrite("user-temp-card", "manifest.json", """{"id":"user-temp-card"}""")
        simulatedHotReloadResponse = """{"ok":true,"id":"user-temp-card","removed":true}"""
        val delRes = studio.executeStudioOp(
            JSONObject().put("op", "delete").put("id", "user-temp-card").toString()
        )
        assertTrue(delRes.getBoolean("ok"))
        assertTrue(delRes.getBoolean("removed"))
    }

    @Test
    fun testP1Brg1SetKvNamespaceIsolationAndSystemControlForBridgeGuards() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)
        RustCoreBridge.pluginWrite(
            "tp-zero-card",
            "manifest.json",
            """{"id":"tp-zero-card","name":"零权限卡片","version":"1.0.0","enabled":true,"permissions":[]}"""
        )

        var rebootCalls = 0
        val syncedThemes = mutableListOf<String>()
        val navActions = mutableListOf<String>()
        val emitter = object : HostEventEmitter {
            override fun dispatchEventToJs(type: String, payloadJson: String) {}
            override fun showToast(message: String) {}
            override fun updateMapHoleCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {}
            override fun updateMapPassThrough(enabled: Boolean) {}
            override fun updateImmersiveNavHidden(hidden: Boolean) {}
            override fun performSystemNav(action: String) { navActions.add(action) }
            override fun openStudioWindow() {}
            override fun syncStudioTheme(themeJson: String) { syncedThemes.add(themeJson) }
            override fun rebootHostApp() { rebootCalls++ }
        }
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)

        try {
            val zeroTok = bridge.issueHostPluginContext("tp-zero-card")
            val dashTok = bridge.issueHostPluginContext("__dashboard__")
            val settingsTok = bridge.issueHostPluginContext("core-settings-studio")

            // 1. setKvFor / getKvFor 分层命名空间隔离：0 权限插件仅允许读写 plugin.tp-zero-card.*，严禁读写宿主/核心命名空间或其他插件前缀
            assertTrue(JSONObject(bridge.setKvFor(zeroTok, "plugin.tp-zero-card.city", "深圳")).optBoolean("ok", false))
            assertEquals("fallback", bridge.getKv("plugin.tp-zero-card.city", "fallback"))
            assertEquals("深圳", bridge.getKvFor(zeroTok, "plugin.tp-zero-card.city", ""))

            val blockedHostKeys = listOf(
                "keys.bindings", "linkage.custom_rules", "nav.intercept_oem_home",
                "launcher.boot", "voice.phone_memory", "theme.slot", "ui.force_land",
                "reports.trips", "plugin.other-card.secret", "plugin.tp-zero-card."
            )
            for (k in blockedHostKeys) {
                val denied = JSONObject(bridge.setKvFor(zeroTok, k, "hijack"))
                assertFalse("0 权限插件严禁写入受保护 KV 键: $k", denied.optBoolean("ok", true))
                assertTrue(denied.optBoolean("denied", false))
                assertEquals("sys.control", denied.optString("permission"))
            }

            // dashboardToken 仅允许写桌面 UI 偏好白名单，禁止写 keys.bindings / launcher.boot / voice.phone_memory
            assertTrue(JSONObject(bridge.setKvFor(dashTok, "theme.slot", "3")).optBoolean("ok", false))
            assertTrue(JSONObject(bridge.setKvFor(dashTok, "apps.default.music", "com.kugou.android.auto")).optBoolean("ok", false))
            assertFalse(JSONObject(bridge.setKvFor(dashTok, "keys.bindings", "{}")).optBoolean("ok", true))
            assertFalse(JSONObject(bridge.setKvFor(dashTok, "voice.phone_memory", "[]")).optBoolean("ok", true))
            assertTrue(JSONObject(bridge.setKvFor(settingsTok, "voice.phone_memory", "[]")).optBoolean("ok", false))

            // 2. 系统控制桥接 *For 鉴权：未绑定旧入口与 0 权限句柄全部拒绝
            bridge.rebootApp()
            assertFalse(bridge.rebootAppFor(zeroTok))
            assertFalse(bridge.rebootAppFor(dashTok))
            assertEquals(0, rebootCalls)
            assertTrue(bridge.rebootAppFor(settingsTok))
            assertEquals(1, rebootCalls)

            assertEquals(-1, bridge.setVolume(3, 10))
            assertEquals(-1, bridge.setVolumeFor(zeroTok, 3, 10))
            assertFalse(bridge.musicControlFor(zeroTok, "play_pause"))
            assertFalse(bridge.launchApp("cc.dicore.caros"))
            assertFalse(bridge.launchAppFor(zeroTok, "cc.dicore.caros"))
            assertFalse(bridge.learnButtonFor(zeroTok, true))
            assertFalse(bridge.openSystemPageFor(zeroTok, "wifi"))

            // performSystemNavFor: dashboardToken 仅放行 orientation，拒绝 recent/home
            assertFalse(bridge.performSystemNavFor(zeroTok, "orientation"))
            assertTrue(bridge.performSystemNavFor(dashTok, "orientation"))
            assertFalse(bridge.performSystemNavFor(dashTok, "recent"))
            assertTrue(bridge.performSystemNavFor(settingsTok, "recent"))
            assertEquals(listOf("orientation", "recent"), navActions)

            // pipOpenFor / pipNavigateFor / pipStopFor / setStudioThemeFor
            assertTrue(JSONObject(bridge.pipOpen("baidu")).optBoolean("forgedCaller", false))
            assertTrue(JSONObject(bridge.pipOpenFor(zeroTok, "baidu")).optBoolean("denied", false))
            assertFalse(JSONObject(bridge.pipOpenFor(dashTok, "baidu")).optBoolean("denied", false))
            assertTrue(JSONObject(bridge.pipNavigateFor(zeroTok, "天安门", 0.0, 0.0, "baidu")).optBoolean("denied", false))
            assertTrue(JSONObject(bridge.pipStopFor(zeroTok, "baidu")).optBoolean("denied", false))

            bridge.setStudioTheme("""{"dark":true}""")
            assertFalse(bridge.setStudioThemeFor(zeroTok, """{"dark":true}"""))
            assertFalse("setStudioThemeFor 必须拒绝非合法 JSON 注入负载", bridge.setStudioThemeFor(dashTok, "1);window.PWN=1;//"))
            assertEquals(0, syncedThemes.size)
            assertTrue(bridge.setStudioThemeFor(dashTok, """{"dark":true}"""))
            assertEquals(1, syncedThemes.size)
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testAllManifestComponentsExposePublicZeroArgConstructorAndReflectiveNewInstance() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)

        // 1. 显式断言 SimDebugReceiver 具备 Java public 无参构造器 <init>()V 且可直接由系统反射实例化并处理广播
        val simZeroCtor = SimDebugReceiver::class.java.getDeclaredConstructor()
        assertTrue(
            "SimDebugReceiver 无参构造器必须为 Java public 以供 ActivityManagerService 反射实例化",
            Modifier.isPublic(simZeroCtor.modifiers)
        )
        val defaultSimReceiver = simZeroCtor.newInstance()
        assertNotNull(defaultSimReceiver)
        RustCoreBridge.simApplyCommand("reset", "", "")
        defaultSimReceiver.onReceive(
            context,
            Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE).putExtra("state", """{"speed":66,"gear":"D"}""")
        )
        assertEquals(66, JSONObject(RustCoreBridge.getBydTelemetry()).optInt("speed"))
        RustCoreBridge.simApplyCommand("reset", "", "")

        // 2. 枚举核心清单声明的全部四大组件类，并同步解析 AndroidManifest.xml 交叉校验无任何遗漏
        val expectedComponentBases: Map<String, Class<*>> = linkedMapOf(
            "cc.dicore.caros.MainActivity" to Activity::class.java,
            "cc.dicore.caros.service.BootReceiver" to BroadcastReceiver::class.java,
            "cc.dicore.caros.debug.SimDebugReceiver" to BroadcastReceiver::class.java,
            "cc.dicore.caros.overlay.GlobalBarService" to Service::class.java,
            "cc.dicore.caros.service.CarAccessibilityService" to Service::class.java,
            "cc.dicore.caros.service.MediaNotificationService" to Service::class.java,
            "cc.dicore.caros.lan.ApkInstallFileProvider" to ContentProvider::class.java,
            "rikka.shizuku.ShizukuProvider" to ContentProvider::class.java
        )

        val parsedManifestComponents = parseManifestComponentClasses(context.packageName)
        assertTrue("必须从 AndroidManifest.xml 解析出至少 8 个四大组件声明", parsedManifestComponents.size >= 8)
        for ((tag, fqcn) in parsedManifestComponents) {
            assertTrue(
                "AndroidManifest.xml 中新声明的 <$tag> 组件 $fqcn 必须纳入无参构造器回归清单",
                expectedComponentBases.containsKey(fqcn)
            )
        }

        // 3. 逐一模拟 Android AppComponentFactory 执行 Class.forName(fqcn).getDeclaredConstructor().newInstance()
        for ((fqcn, expectedBase) in expectedComponentBases) {
            val clazz = Class.forName(fqcn)
            assertTrue("Manifest 组件类 $fqcn 必须声明为 public", Modifier.isPublic(clazz.modifiers))
            assertFalse("Manifest 组件类 $fqcn 不得为 abstract", Modifier.isAbstract(clazz.modifiers))
            assertTrue("Manifest 组件类 $fqcn 必须继承自 ${expectedBase.name}", expectedBase.isAssignableFrom(clazz))

            val publicZeroArgCtor = clazz.getConstructor()
            val declaredZeroArgCtor = clazz.getDeclaredConstructor()
            assertTrue("Manifest 组件 $fqcn 的无参构造器必须为 public", Modifier.isPublic(declaredZeroArgCtor.modifiers))
            val instance = declaredZeroArgCtor.newInstance()
            assertNotNull("Manifest 组件 $fqcn 无参反射实例化结果不得为空", instance)
            assertNotNull(publicZeroArgCtor.newInstance())
        }
    }

    /** 解析主清单与 standardLauncher 叠加清单中的全部 activity/service/receiver/provider 组件类名。 */
    private fun parseManifestComponentClasses(packageName: String): List<Pair<String, String>> {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val bases = listOfNotNull(cwd, cwd.parentFile, cwd.parentFile?.parentFile)
        val relCandidates = listOf(
            "src/main/AndroidManifest.xml",
            "app/src/main/AndroidManifest.xml",
            "android-host/app/src/main/AndroidManifest.xml",
            "src/standardLauncher/AndroidManifest.xml",
            "app/src/standardLauncher/AndroidManifest.xml",
            "android-host/app/src/standardLauncher/AndroidManifest.xml"
        )
        val manifestFiles = relCandidates.mapNotNull { rel ->
            bases.map { File(it, rel) }.firstOrNull { it.isFile }
        }.distinctBy { it.canonicalPath }

        val androidNs = "http://schemas.android.com/apk/res/android"
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val discovered = LinkedHashSet<Pair<String, String>>()
        for (mf in manifestFiles) {
            val doc = factory.newDocumentBuilder().parse(mf)
            for (tag in listOf("activity", "service", "receiver", "provider")) {
                val nodes = doc.getElementsByTagName(tag)
                for (i in 0 until nodes.length) {
                    val elem = nodes.item(i) as? org.w3c.dom.Element ?: continue
                    val rawName = elem.getAttributeNS(androidNs, "name")
                        .ifBlank { elem.getAttribute("android:name") }
                        .trim()
                    if (rawName.isEmpty()) continue
                    val fqcn = when {
                        rawName.startsWith(".") -> "$packageName$rawName"
                        "." !in rawName -> "$packageName.$rawName"
                        else -> rawName
                    }
                    discovered.add(tag to fqcn)
                }
            }
        }
        return discovered.toList()
    }
}
