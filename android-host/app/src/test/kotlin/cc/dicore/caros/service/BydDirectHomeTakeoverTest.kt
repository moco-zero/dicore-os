package cc.dicore.caros.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import cc.dicore.caros.MainActivity
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.SystemMediaDelegate
import cc.dicore.caros.bridge.SystemPageRouter
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import cc.dicore.caros.ui.StudioWindow
import cc.dicore.caros.ui.TouchPassThroughController
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

/**
 * L3 Android 宿主组件单元测试（v0.2.2 宋PLUS DM-i 免拦截直装专项）：
 * 1. `bydDirect` 模式下设置页「设为默认桌面 / 撤销默认桌面」与无障碍状态的零改前端联动测试；
 * 2. `CarAccessibilityService` 原车桌面窗口拦截、瞬态弹窗过滤、12 秒临时放行、离开立即清零与开机 180s 自启补偿测试；
 * 3. `StudioWindow` 深色/浅色主题首次 `loadUrl` 前 WebView 底色预置防闪白测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BydDirectHomeTakeoverTest {

    private class CapturingEmitter : HostEventEmitter {
        val events = mutableListOf<Pair<String, String>>()
        val toasts = mutableListOf<String>()
        override fun dispatchEventToJs(type: String, payloadJson: String) {
            events.add(type to payloadJson)
        }
        override fun showToast(message: String) {
            toasts.add(message)
        }
        override fun updateMapHoleCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {}
        override fun updateMapPassThrough(enabled: Boolean) {}
        override fun updateImmersiveNavHidden(hidden: Boolean) {}
        override fun performSystemNav(action: String) {}
        override fun openStudioWindow() {}
        override fun syncStudioTheme(themeJson: String) {}
        override fun rebootHostApp() {}
    }

    @Before
    fun setUp() {
        val ctx = RuntimeEnvironment.getApplication()
        ShizukuPrivilegeClient.resetForTest()
        Uid2000PrivilegeEngine.resetForTest()
        BootFlagStore.resetForTest(ctx)
        CarAccessibilityService.resetStateForTest()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = ctx.filesDir.absolutePath)
        Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
    }

    @After
    fun tearDown() {
        val ctx = RuntimeEnvironment.getApplication()
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(false)
        ShizukuPrivilegeClient.resetForTest()
        Uid2000PrivilegeEngine.resetForTest()
        BootFlagStore.resetForTest(ctx)
        CarAccessibilityService.resetStateForTest()
    }

    @Test
    fun testBydDirectDefaultHomeToggleAndZeroFrontendChangeLinkage() {
        val context: Context = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        while (shadowApp.nextStartedActivity != null) { /* 清空历史启动队列 */ }

        val rawBridge = BydRawBridge(context).apply { initialize() }
        val emitter = CapturingEmitter()
        val delegate = SystemMediaDelegate(
            context = context,
            bydRawBridge = rawBridge,
            pipHostProvider = { null },
            emitter = emitter,
            isBydDirectProvider = { true }
        )

        // 1. 初始未开启无障碍且未开启接管时，isDefaultLauncher 必须为 false
        val initStatus = JSONObject(delegate.getSystemStatusJson())
        assertFalse(initStatus.getBoolean("accessibilityEnabled"))
        assertFalse(initStatus.getBoolean("isDefaultLauncher"))

        // 2. 无障碍未开启时点击「设为默认桌面」：写入 nav.intercept_oem_home=true 并自动跳转无障碍设置页提示用户开启
        assertTrue(SystemPageRouter.openSystemPage(context, "default_home", emitter, isBydDirect = true))
        assertEquals("true", RustCoreBridge.getKv("nav.intercept_oem_home", "false"))
        assertTrue(emitter.toasts.any { it.contains("直装版：请开启「迪核无障碍服务」以接管原车主页键") })
        val accSettingsIntent = shadowApp.nextStartedActivity
        assertNotNull("无障碍未开启时必须自动拉起无障碍设置页", accSettingsIntent)
        assertFalse(
            "无障碍未启用前 isDefaultLauncher 仍须保持 false",
            JSONObject(delegate.getSystemStatusJson()).getBoolean("isDefaultLauncher")
        )

        // 3. 用户开启迪核无障碍服务后，getSystemStatusJson() 立即映射 isDefaultLauncher=true
        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "${context.packageName}/cc.dicore.caros.service.CarAccessibilityService"
        )
        val activeStatus = JSONObject(delegate.getSystemStatusJson())
        assertTrue(activeStatus.getBoolean("accessibilityEnabled"))
        assertTrue("无障碍开启且接管激活后 isDefaultLauncher 必须为 true", activeStatus.getBoolean("isDefaultLauncher"))

        // 4. 无障碍已开启但悬浮窗尚未开启时点击「设为默认桌面」：自动跳转悬浮窗授权页提示消除 5 秒切换延迟
        emitter.events.clear()
        emitter.toasts.clear()
        while (shadowApp.nextStartedActivity != null) { /* 清空历史启动队列 */ }
        assertTrue(SystemPageRouter.openSystemPage(context, "default_home", emitter, isBydDirect = true))
        assertTrue(emitter.toasts.any { it.contains("开启悬浮窗可消除按主页键 5 秒切换延迟") })
        val overlayIntent = shadowApp.nextStartedActivity
        assertNotNull("无障碍已开启但缺悬浮窗时应引导开启悬浮窗", overlayIntent)
        assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, overlayIntent.action)
        assertFalse(JSONObject(delegate.getSystemStatusJson()).getBoolean("homeZeroDelayReady"))

        // 4b. 悬浮窗一并开启后：homeZeroDelayReady 为 true，再次点击直接确认 0 延迟接管就绪
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        emitter.events.clear()
        emitter.toasts.clear()
        assertTrue(JSONObject(delegate.getSystemStatusJson()).getBoolean("homeZeroDelayReady"))
        assertTrue(SystemPageRouter.openSystemPage(context, "default_home", emitter, isBydDirect = true))
        assertTrue(emitter.toasts.contains("已开启车机主页键无障碍秒级接管"))
        assertTrue(emitter.events.any { it.first == "host.resumed" })

        // 5. 点击「撤销默认桌面」：写入 nav.intercept_oem_home=false、推送 host.resumed 并恢复「未设为默认桌面」
        emitter.events.clear()
        emitter.toasts.clear()
        assertTrue(SystemPageRouter.openSystemPage(context, "reset_home", emitter, isBydDirect = true))
        assertEquals("false", RustCoreBridge.getKv("nav.intercept_oem_home", "true"))
        assertTrue(emitter.toasts.contains("已关闭原车主页键接管"))
        assertTrue(emitter.events.any { it.first == "host.resumed" })
        assertFalse(
            "撤销接管后 isDefaultLauncher 必须立即变为 false",
            JSONObject(delegate.getSystemStatusJson()).getBoolean("isDefaultLauncher")
        )
    }

    @Test
    fun testAccessibilityOemHomeInterception12sAllowWindowAndBootAutoLaunch() {
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        while (shadowApp.nextStartedActivity != null) { /* 清空历史启动队列 */ }

        var fakeClockMs = 5_000L
        CarAccessibilityService.clockMsProvider = { fakeClockMs }
        CarAccessibilityService.elapsedRealtimeProvider = { 45_000L } // 处于开机 180 秒窗口内
        CarAccessibilityService.directModeOverrideForTest = true
        RustCoreBridge.setKv("launcher.boot", "true")
        RustCoreBridge.setKv("nav.intercept_oem_home", "true")

        val controller = Robolectric.buildService(CarAccessibilityService::class.java).create()
        val service = controller.get()

        try {
            // 1. 验证开机 < 180s 且 launcher.boot == true 时无障碍连接自动唤醒 MainActivity
            service.onServiceConnected()
            val bootLaunch = shadowApp.nextStartedActivity
            assertNotNull("开机 180 秒内无障碍服务连接后必须自动唤醒迪核桌面", bootLaunch)
            assertEquals(MainActivity::class.java.name, bootLaunch.component?.className)

            // 模拟当前处于迪核桌面
            CarAccessibilityService.notifyHostResumed("cc.dicore.caros")

            // 2. 瞬态覆盖层（SystemUI / 输入法 / 语音浮层）与原车桌面内 Dialog 子窗口严禁误拦截
            service.onAccessibilityEvent(windowEvent("com.android.systemui", "com.android.systemui.statusbar.StatusBar"))
            service.onAccessibilityEvent(windowEvent("com.iflytek.inputmethod", "com.iflytek.ImeService"))
            service.onAccessibilityEvent(windowEvent("com.byd.launcher", "com.byd.launcher.WidgetPopupDialog", fullScreen = true))
            assertNull("瞬态覆盖层与弹窗严禁误拉起 MainActivity", shadowApp.nextStartedActivity)

            // 3. SystemUI 按下主页键拉起比亚迪原车桌面 com.byd.launcher -> 毫秒级拦截并拉回 MainActivity
            fakeClockMs += 600L
            service.onAccessibilityEvent(windowEvent("com.byd.launcher", "com.byd.launcher.Launcher", fullScreen = true))
            val intercepted = shadowApp.nextStartedActivity
            assertNotNull("检测到进入比亚迪原车桌面时必须立即无障碍拉回迪核", intercepted)
            assertEquals(MainActivity::class.java.name, intercepted.component?.className)
            assertTrue(intercepted.getBooleanExtra(CarAccessibilityService.EXTRA_FROM_HOME_INTERCEPT, false))
            assertTrue((intercepted.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT) != 0)
            assertTrue((intercepted.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0)

            // 模拟已回到迪核桌面
            CarAccessibilityService.notifyHostResumed("cc.dicore.caros")

            // 4. 用户主动点击「返回原车桌面」开启 12 秒放行窗口：窗口期内进入原车桌面必须放行
            CarAccessibilityService.allowOemHomeTemporarily(12_000L)
            assertTrue(CarAccessibilityService.isOemHomeTemporarilyAllowed())
            fakeClockMs += 2_000L
            service.onAccessibilityEvent(windowEvent("com.android.launcher3", "com.android.launcher3.Launcher", fullScreen = true))
            assertNull("12 秒主动放行窗口期内不得抢回原车桌面焦点", shadowApp.nextStartedActivity)

            // 5. 从原车桌面打开酷狗音乐（离开原车桌面）：虽然仅过去 3 秒，必须立即将 allowOemHomeUntilMs 归零！
            fakeClockMs += 1_000L
            service.onAccessibilityEvent(windowEvent("com.kugou.android.auto", "com.kugou.MainActivity", fullScreen = true))
            assertFalse("离开原车桌面进入其他应用后必须立即清零 12 秒放行窗口", CarAccessibilityService.isOemHomeTemporarilyAllowed())

            // 6. 此时再次按下车机 Home 键回到 com.android.launcher3 -> 无需等待剩余 9 秒，立即秒级回迪核！
            fakeClockMs += 500L
            service.onAccessibilityEvent(windowEvent("com.android.launcher3", "com.android.launcher3.Launcher", fullScreen = true))
            val reIntercepted = shadowApp.nextStartedActivity
            assertNotNull("离开原车桌面后再次按 Home 键必须立刻拉回迪核", reIntercepted)
            assertEquals(MainActivity::class.java.name, reIntercepted.component?.className)
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun testStudioWindowPreloadsDarkAndLightBackgroundBeforeFirstLoadUrl() {
        val context: Context = RuntimeEnvironment.getApplication()
        val studio = StudioWindow(
            context = context,
            touchController = TouchPassThroughController(),
            networkDelegateProvider = { null },
            hotReloadInvoker = { _, cb -> cb("""{"ok":true}""") }
        )

        // 注入深色主题 JSON 后首次呼出 StudioWindow，预置底色必须为深色 #0C1118
        studio.updateThemeJson("""{"id":5,"name":"极夜深空","dark":true}""")
        studio.showStudio()
        assertEquals(StudioWindow.DARK_PRELOAD_BG_COLOR, studio.lastPreloadedWebViewBgColor)

        // 切换浅色主题后底色同步更新为浅色 #ECEFFF
        studio.updateThemeJson("""{"id":5,"name":"北欧森林","dark":false}""")
        assertEquals(StudioWindow.LIGHT_PRELOAD_BG_COLOR, studio.lastPreloadedWebViewBgColor)
    }

    @Test
    fun testP2Boot1BootReceiverNeverResetsActiveRealCarKernelAndReadsDiskKvReadOnly() {
        val context: Context = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        while (shadowApp.nextStartedActivity != null) { /* 清空历史启动队列 */ }

        val kvFile = java.io.File(context.filesDir, "kv_store.json")
        kvFile.parentFile?.mkdirs()
        kvFile.writeText("""{"launcher.boot":"true"}""", Charsets.UTF_8)

        // 1. 模拟无障碍服务已率先拉起 MainActivity，且微内核正处于真车模式（useMockSource = false, bydSdk = true, 300 项反射 FID）
        val actController = Robolectric.buildActivity(MainActivity::class.java).create().resume()
        try {
            assertTrue(MainActivity.hasActiveInstance())
            RustCoreBridge.initKernel(useMockSource = false, filesDir = context.filesDir.absolutePath)
            RustCoreBridge.loadReflectedFids("""{"SPEED_AUTO_SPEED":268500993,"AC_TEMP_MAIN":501219331}""")
            RustCoreBridge.applyRealSignalsPatch("""{"speed":68,"gear":"D","totalKm":12000.0}""")
            RustCoreBridge.applyRealSignalsPatch("""{"speed":68,"gear":"D","totalKm":12005.6}""")
            assertTrue("真车模式下 bydSdk 应为 true", JSONObject(RustCoreBridge.getBydTelemetry()).optBoolean("bydSdk", false))
            assertEquals(5.6, JSONObject(RustCoreBridge.getBydTelemetry()).optDouble("tripKm", 0.0), 0.01)

            while (shadowApp.nextStartedActivity != null) { /* 清空创建期事件 */ }

            // 此时延迟送达 ACTION_BOOT_COMPLETED -> BootReceiver 必须立即短路，严禁调 initKernel(useMockSource = true) 重置真车内核或行程基线！
            BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            val telAfterBoot = JSONObject(RustCoreBridge.getBydTelemetry())
            assertTrue("BootReceiver 严禁把运行中的真车微内核重置回 bydSdk=false", telAfterBoot.optBoolean("bydSdk", false))
            assertEquals("BootReceiver 严禁清空真车会话行程基线", 5.6, telAfterBoot.optDouble("tripKm", 0.0), 0.01)
            assertEquals(2, telAfterBoot.optInt("featureCount"))
            assertNull("MainActivity 已活跃时 BootReceiver 不得重复 startActivity", shadowApp.nextStartedActivity)
        } finally {
            actController.pause().stop().destroy()
        }

        // 2. 当 MainActivity 尚未启动时收到 ACTION_BOOT_COMPLETED：只读检查 kv_store.json 拉起 MainActivity，且依然绝不重置底层微内核状态
        assertFalse(MainActivity.hasActiveInstance())
        RustCoreBridge.initKernel(useMockSource = false, filesDir = context.filesDir.absolutePath)
        kvFile.writeText("""{"launcher.boot":"true"}""", Charsets.UTF_8)
        assertTrue(JSONObject(RustCoreBridge.getBydTelemetry()).optBoolean("bydSdk", false))

        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        val launched = shadowApp.nextStartedActivity
        assertNotNull("MainActivity 未启动且磁盘 launcher.boot=true 时应自动拉起桌面", launched)
        assertEquals(MainActivity::class.java.name, launched.component?.className)
        assertTrue("未活跃自启路径同样严禁调用 initKernel(useMockSource=true)", JSONObject(RustCoreBridge.getBydTelemetry()).optBoolean("bydSdk", false))
    }

    @Test
    fun testV025DynamicOemResolverConsecutiveHomeNonFullscreenAndUid2000AutoGrant() {
        val context: Context = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        val shadowPm = Shadows.shadowOf(context.packageManager)
        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }

        // 1. 验证 MainActivity excludeFromRecents=false 保留最近任务栈卡片
        val mainComp = android.content.ComponentName(context, MainActivity::class.java)
        val actInfo = context.packageManager.getActivityInfo(mainComp, 0)
        assertEquals(
            "MainActivity 必须设置 excludeFromRecents=false 以保留最近任务卡片防后台回收",
            0,
            actInfo.flags and android.content.pm.ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS
        )

        // 2. 动态注册第三方 OEM 桌面与 FallbackHome，验证 OemLauncherResolver 精准识别与排除
        val customOemHomeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val customResolveInfo = android.content.pm.ResolveInfo().apply {
            activityInfo = android.content.pm.ActivityInfo().apply {
                packageName = "com.dilink.custom.home"
                name = "com.dilink.custom.home.SplitDockQuickstepActivity"
            }
        }
        val settingsFallbackInfo = android.content.pm.ResolveInfo().apply {
            activityInfo = android.content.pm.ActivityInfo().apply {
                packageName = "com.android.settings"
                name = "com.android.settings.FallbackHome"
            }
        }
        shadowPm.addResolveInfoForIntent(customOemHomeIntent, customResolveInfo)
        shadowPm.addResolveInfoForIntent(customOemHomeIntent, settingsFallbackInfo)
        OemLauncherResolver.invalidateCache()

        assertTrue(OemLauncherResolver.isOemLauncherPackage(context, "com.byd.carlauncher"))
        assertTrue(OemLauncherResolver.isOemLauncherPackage(context, "com.byd.dilink.launcher.pad"))
        assertTrue(OemLauncherResolver.isOemLauncherPackage(context, "com.dilink.custom.home"))
        assertFalse(OemLauncherResolver.isOemLauncherPackage(context, "cc.dicore.caros"))
        assertFalse(OemLauncherResolver.isOemLauncherPackage(context, "com.android.settings"))

        // 3. 验证 isFullScreen=false + 非标准类名 + 连续处于同一原车桌面 (pkg == prev) 均能 0 延迟拉回，不再永久卡死
        var fakeClockMs = 20_000L
        CarAccessibilityService.clockMsProvider = { fakeClockMs }
        CarAccessibilityService.elapsedRealtimeProvider = { 500_000L }
        // 同时验证 standardLauncher 在 DiLink 4.0 锁死 ROLE_HOME（非系统默认桌面）下同样支持无障碍秒级接管
        CarAccessibilityService.directModeOverrideForTest = false
        RustCoreBridge.setKv("nav.intercept_oem_home", "true")

        val svcController = Robolectric.buildService(CarAccessibilityService::class.java).create()
        val service = svcController.get()
        try {
            service.onServiceConnected()
            // 第 1 次按 Home 键：isFullScreen = false，定制类名 SplitDockQuickstepActivity
            fakeClockMs += 600L
            service.onAccessibilityEvent(
                windowEvent("com.dilink.custom.home", "com.dilink.custom.home.SplitDockQuickstepActivity", fullScreen = false)
            )
            assertNotNull("非全屏 DiLink 分屏常驻底栏原车桌面必须被立即拦截拉回", shadowApp.nextStartedActivity)

            // 第 2 次连续在相同原车桌面包下再次触发窗口事件 (pkg == prev)：防抖过后依然必须拦截，绝不卡死在原车桌面
            fakeClockMs += 600L
            service.onAccessibilityEvent(
                windowEvent("com.dilink.custom.home", "com.dilink.custom.home.SplitDockQuickstepActivity", fullScreen = false)
            )
            assertNotNull("连续命中同一原车桌面包 (pkg == prev) 时防抖过后必须再次拉回迪核", shadowApp.nextStartedActivity)

            // 验证常规 startActivity 抛异常时自动触发 UID 2000 兜底协助唤醒
            var uid2000FallbackTriggered = false
            CarAccessibilityService.activityStarterOverrideForTest = { throw SecurityException("simulated ROM block") }
            CarAccessibilityService.uid2000AssistFallbackForTest = { fromHome ->
                uid2000FallbackTriggered = fromHome
            }
            fakeClockMs += 600L
            service.onAccessibilityEvent(
                windowEvent("com.byd.carlauncher", "com.byd.carlauncher.QuickstepLauncher", fullScreen = false)
            )
            assertTrue("常规拉起受阻时必须自动触发 UID 2000 异步协助唤醒", uid2000FallbackTriggered)
        } finally {
            service.onDestroy()
        }

        // 4. 验证无线 ADB uid2000Ready=true 时点击 default_home 自动静默执行一键自授权脚本
        val rawBridge = BydRawBridge(context).apply { initialize() }
        val emitter = CapturingEmitter()
        val executedAdbCmds = mutableListOf<String>()
        val adbDelegate = SystemMediaDelegate(
            context = context,
            bydRawBridge = rawBridge,
            pipHostProvider = { null },
            emitter = emitter,
            isBydDirectProvider = { true },
            localAdbProber = { true },
            adbIdentityChecker = { true },
            localAdbAuthVerifier = { """{"ok":true,"verified":true}""" },
            localAdbExecutor = { cmd, _, _ ->
                executedAdbCmds.add(cmd)
                """{"ok":true,"mode":"local_adb","exitCode":0,"output":"AUTH_DONE"}"""
            }
        )
        assertTrue(adbDelegate.openSystemPage("default_home"))
        assertTrue("UID 2000 就绪时点设为默认桌面应自动下发幂等自授权脚本", executedAdbCmds.isNotEmpty())
        assertTrue(executedAdbCmds.first().contains("SYSTEM_ALERT_WINDOW"))
        assertTrue(emitter.toasts.any { it.contains("0 延迟默认桌面已激活") })
    }

    @Test
    fun testP1Bg1AndHome1OneStepAccessibilityTakeoverFullscreenRaceAndBackgroundKeepAlive() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val shadowApp = Shadows.shadowOf(app)
        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }

        // 1. 验证 bydDirect 初始默认 nav.intercept_oem_home = "true"：无障碍未开启前 isDefaultLauncher 仍为 false，
        //    一旦开启无障碍（无需二次点击 default_home）即刻激活主页键接管！
        val rawBridge = BydRawBridge(context).apply { initialize() }
        val emitter = CapturingEmitter()
        val delegate = SystemMediaDelegate(
            context = context,
            bydRawBridge = rawBridge,
            pipHostProvider = { null },
            emitter = emitter,
            isBydDirectProvider = { true }
        )
        assertEquals("true", RustCoreBridge.getKv("nav.intercept_oem_home", "false"))
        assertFalse(JSONObject(delegate.getSystemStatusJson()).getBoolean("isDefaultLauncher"))

        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "${context.packageName}/cc.dicore.caros.service.CarAccessibilityService"
        )
        assertTrue(
            "bydDirect 开启无障碍服务后必须一步激活默认桌面接管，无需二次点击",
            JSONObject(delegate.getSystemStatusJson()).getBoolean("isDefaultLauncher")
        )

        // 2. 验证常规全屏态下即使 MainActivity.isCurrentlyResumed() 尚未收到 onPause（如打开设置面板时按底栏 Home 键），
        //    也不得漏拦原车桌面；仅在分屏多窗模式下跳过重拉起
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        var simulatedMusicVol = 12
        val spokenAlerts = mutableListOf<String>()

        var fakeClockMs = 30_000L
        CarAccessibilityService.clockMsProvider = { fakeClockMs }
        CarAccessibilityService.elapsedRealtimeProvider = { 600_000L }
        CarAccessibilityService.directModeOverrideForTest = true

        val actController = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = actController.get()
        val svcController = Robolectric.buildService(CarAccessibilityService::class.java).create()
        val service = svcController.get()
        val capsuleService = Robolectric.buildService(cc.dicore.caros.overlay.GlobalBarService::class.java).create().get()
        try {
            service.onServiceConnected()
            while (shadowApp.nextStartedActivity != null) { /* 清空启动期队列 */ }

            assertTrue(MainActivity.isCurrentlyResumed())
            MainActivity.multiWindowOverrideForTest = false
            fakeClockMs += 600L
            service.onAccessibilityEvent(
                windowEvent("com.byd.launcher", "com.byd.launcher.Launcher", fullScreen = false)
            )
            assertNotNull(
                "常规全屏态下即便 onPause 晚到数毫秒 (currentlyResumed=true)，命中原车桌面也必须 450ms 防抖拉回",
                shadowApp.nextStartedActivity
            )

            // 分屏多窗共存态 (isInMultiWindowMode = true && currentlyResumed = true) -> 跳过重拉起防自激循环
            while (shadowApp.nextStartedActivity != null) { /* 清空队列 */ }
            MainActivity.multiWindowOverrideForTest = true
            fakeClockMs += 600L
            service.onAccessibilityEvent(
                windowEvent("com.byd.launcher", "com.byd.launcher.Launcher", fullScreen = false)
            )
            assertNull("分屏多窗模式下宿主已前台可见时不得重复拉起", shadowApp.nextStartedActivity)
            MainActivity.multiWindowOverrideForTest = null

            // 3. 验证退至后台 (onStop，如挂 R 挡弹 360 影像或切进全屏高德) 保持 1500ms 零 WebView 开销原生遥测保活
            var rawGear = 1 // 1 -> P, 2 -> R, 3 -> N, 4 -> D ("PRND"[v - 1])
            var rawSpeed = 0f
            var rawLowBeam = 0
            var rawWindowOpen = 0
            val realCarStubBridge = BydRawBridge(
                appContext = context,
                autoServiceProvider = {
                    object {
                        @Suppress("unused")
                        fun getIntArray(@Suppress("UNUSED_PARAMETER") dev: Int, keys: IntArray): IntArray =
                            IntArray(keys.size) { idx ->
                                when (keys[idx]) {
                                    0x10020001 -> rawGear        // GEARBOX_AUTO_MODE_TYPE
                                    0x43100010 -> rawLowBeam     // LIGHT_LOW_BEAM_LIGHT
                                    0x10050021 -> rawWindowOpen  // BODYWORK_WINDOW_LEFT_FRONT_PERCENT
                                    0x10050022, 0x10050023, 0x10050024 -> 0 // 其余三扇车窗关严 (0%)
                                    else -> 65535
                                }
                            }

                        @Suppress("unused")
                        fun getFloatArray(@Suppress("UNUSED_PARAMETER") dev: Int, keys: IntArray): FloatArray =
                            FloatArray(keys.size) { idx ->
                                if (keys[idx] == 0x10010001) rawSpeed else Float.NaN
                            }
                    }
                }
            ).apply { initialize() }

            activity.replaceBydRawBridgeForTesting(realCarStubBridge, autoScheduleWorker = false)
            activity.cabinLinkageCoordinator = cc.dicore.caros.hardware.CabinLinkageCoordinator(
                context = context,
                emitter = activity,
                seatActionExecutor = { _, _ -> true },
                musicVolumeGetter = { simulatedMusicVol },
                musicVolumeSetter = { v -> simulatedMusicVol = v; v },
                ttsSpeakerOverride = { msg -> spokenAlerts.add(msg) }
            )
            activity.layer1DashboardWeb.markPageLoadedForTest()
            activity.executeSingleTelemetryPollTick()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

            // 模拟挂 R 挡瞬间原车弹出 com.byd.avc 360 全景影像导致 MainActivity 进入 onPause -> onStop
            while (shadowApp.nextStartedService != null) { /* 清空历史服务请求 */ }
            actController.pause().stop()
            val bgServiceIntent = shadowApp.nextStartedService
            assertNotNull("onStop 切后台必须触发 GlobalBarService 启动请求", bgServiceIntent)
            capsuleService.onStartCommand(bgServiceIntent, 0, 1)
            assertFalse(MainActivity.isCurrentlyResumed())
            assertTrue("存在悬浮胶囊与倒车降音消费方时退后台必须保持 1500ms 保活采样", activity.isBackgroundKeepAliveActive)
            assertTrue(activity.isTelemetryLoopRunningForTest())
            assertEquals(1500L, activity.currentTelemetryPollIntervalMs)
            assertTrue(cc.dicore.caros.overlay.GlobalBarService.isCapsuleShowing())

            val jsEvalBeforeBackgroundPoll = activity.layer1DashboardWeb.jsEvaluateCallCount

            // 后台 360 影像下车辆切入 R 挡 (rawGear=2)、车速 8 km/h、开启近光灯
            rawGear = 2 // R
            rawSpeed = 8.0f
            rawLowBeam = 1
            shadowApp.clearBroadcastIntents()
            activity.executeSingleTelemetryPollTick()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

            assertEquals("后台挂 R 挡必须正常压低音乐音量至 3", 3, simulatedMusicVol)
            val capsuleSummary = cc.dicore.caros.overlay.GlobalBarService.activeCapsuleViewForTest()?.currentSummaryText().orEmpty()
            assertTrue("后台悬浮返回胶囊车速挡位必须实时更新: $capsuleSummary", capsuleSummary.contains("8km/h R"))
            assertTrue(
                "后台开启近光灯必须向高德发送夜间广播",
                shadowApp.broadcastIntents.any {
                    it.action == cc.dicore.caros.pip.MapDayNightSyncHelper.ACTION_AUTONAVI_STANDARD_BROADCAST &&
                        it.getIntExtra("EXTRA_DAY_NIGHT_MODE", 0) == 2
                }
            )
            assertEquals(
                "后台 !currentlyResumed 期间严禁向 WebView 发起任何 evaluateJavascript 调用",
                jsEvalBeforeBackgroundPoll,
                activity.layer1DashboardWeb.jsEvaluateCallCount
            )

            // 倒车完成切回 P 挡且左前窗未关 (rawWindowOpen = 35%) -> 后台恢复音乐音量 12，依然 0 WebView 开销
            rawGear = 1 // P
            rawSpeed = 0.0f
            rawWindowOpen = 35
            activity.executeSingleTelemetryPollTick()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals("离开 R 挡后后台必须恢复原音乐音量 12", 12, simulatedMusicVol)

            // 模拟后台 onStop 期间快传导入备份/安装插件及异步 RPC 完成返回：后台 jsEvaluateCallCount 仍严格 0 增长，回到 onResume 精确对账补发
            activity.dispatchEventToJs("rpc.result", """{"reqId":"rpc_bg_1","ok":true}""")
            activity.dispatchEventToJs("plugins.changed", """{"id":"lan-demo","action":"installed"}""")
            activity.dispatchEventToJs("reports.updated", "{}")
            assertEquals(
                "后台挂起 rpc.result / plugins.changed / reports.updated 期间 WebView 必须保持 0 次 evaluateJavascript",
                jsEvalBeforeBackgroundPoll,
                activity.layer1DashboardWeb.jsEvaluateCallCount
            )

            // 4. 车机熄火触发 ACTION_SCREEN_OFF (STR 休眠) -> 先触发 P 挡未关窗兜底语音告警与刷盘，随即彻底停止后台遥测归零功耗
            context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertFalse("ACTION_SCREEN_OFF 后必须彻底停止后台遥测轮询归零功耗", activity.isTelemetryLoopRunningForTest())
            assertTrue(
                "STR 熄屏前若 P 挡车窗未关严必须触发语音提醒",
                spokenAlerts.contains(cc.dicore.caros.hardware.CabinLinkageCoordinator.UNCLOSED_WINDOW_ALERT_MESSAGE)
            )

            // 亮屏唤醒 ACTION_SCREEN_ON -> 按后台状态恢复 1500ms 保活；随后回到前台 onStart -> onResume 恢复 500ms 并补发挂起事件 + pip.visibility 对账
            context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(activity.isTelemetryLoopRunningForTest())
            assertEquals(1500L, activity.currentTelemetryPollIntervalMs)

            actController.start().resume()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(500L, activity.currentTelemetryPollIntervalMs)
            // 至少补发：rpc.result(1) + plugins.changed(1) + reports.updated(1) + pip.visibility(1) + car.telemetry/peripherals(2) + host.resumed(1) + music.state(1) >= 8 次
            val reconciledJsCalls = activity.layer1DashboardWeb.jsEvaluateCallCount - jsEvalBeforeBackgroundPoll
            assertTrue(
                "回到前台 onResume 后必须完整对账补发挂起 RPC、插件/报表通知、pip.visibility 与全量遥测，实际补发=$reconciledJsCalls",
                reconciledJsCalls >= 8
            )
        } finally {
            capsuleService.onDestroy()
            service.onDestroy()
            actController.pause().stop().destroy()
        }
    }

    @Test
    fun testV026FourWayBootDirectBootDeStorageAntiPreemptStrWakeupAndRoleHomeLock() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val shadowApp = Shadows.shadowOf(app)
        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }

        // 1. 清单硬校验：BootReceiver 必须为 exported=true 且 directBootAware=true
        @Suppress("DEPRECATION")
        val receiverInfo = context.packageManager.getReceiverInfo(
            ComponentName(context, BootReceiver::class.java),
            PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE
        )
        assertTrue("BootReceiver 必须设置 android:exported=\"true\" 才能接收系统开机广播", receiverInfo.exported)
        assertTrue("BootReceiver 必须设置 android:directBootAware=\"true\" 以支持 FBE 解锁前自启", receiverInfo.directBootAware)

        // 2. DE 区同步双写防断电丢失与 FBE 解锁前读取校验
        val rawBridge = BydRawBridge(context).apply { initialize() }
        val emitter = CapturingEmitter()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)
        try {
            val settingsTok = bridge.issueHostPluginContext("core-settings-studio")
            assertTrue(JSONObject(bridge.setKvFor(settingsTok, "launcher.boot", "true")).optBoolean("ok"))

            // 模拟车主勾选后 200ms 内立即断电熄火（CE 区 kv_store.json 尚未落盘且内存重置）
            runCatching { File(context.filesDir, "kv_store.json").delete() }
            RustCoreBridge.setKv("launcher.boot", "false")
            assertTrue(
                "DE 区 commit() 双写后，即便 CE 区未落盘或 FBE 未解锁，BootFlagStore 也必须返回 true",
                BootFlagStore.isBootAutoLaunchEnabled(context)
            )
        } finally {
            bridge.shutdown()
        }

        // 3. 验证 LOCKED_BOOT_COMPLETED / QUICKBOOT_POWERON / MY_PACKAGE_REPLACED 全量唤醒，
        //    以及 UID 2000 standardLauncher 开机重申 ROLE_HOME + 3s 防原车 CarHome 晚启动反盖复检
        val executedUid2000Cmds = mutableListOf<String>()
        ShizukuPrivilegeClient.syncWorkerForTest = true
        ShizukuPrivilegeClient.overrideBackendForTest(object : ShizukuPrivilegeClient.Backend {
            override fun isManagerInstalled(context: Context): Boolean = true
            override fun pingBinder(): Boolean = true
            override fun checkSelfPermission(): Int = PackageManager.PERMISSION_GRANTED
            override fun requestPermission(requestCode: Int) {}
            override fun execRemoteShell(cmd: String, timeoutMs: Int): JSONObject {
                executedUid2000Cmds.add(cmd)
                return JSONObject()
                    .put("ok", true)
                    .put("exitCode", 0)
                    .put("output", "AUTH_DONE")
                    .put("channel", "Shizuku")
            }
        })

        for (bootAct in listOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED
        )) {
            BootReceiver.cancelPendingChecksForTest()
            BootReceiver.directModeOverrideForTest = false // standardLauncher 模式
            while (shadowApp.nextStartedActivity != null) { /* 清空队列 */ }
            executedUid2000Cmds.clear()

            BootReceiver().onReceive(context, Intent(bootAct))
            assertNotNull("广播 [$bootAct] 到达时必须立即唤醒 MainActivity", shadowApp.nextStartedActivity)
            assertTrue(
                "standardLauncher 开机在 UID 2000 下必须重申 set-home-activity 与 ROLE_HOME 防看门狗重置",
                executedUid2000Cmds.any {
                    it.contains("cmd package set-home-activity cc.dicore.caros/.MainActivity") &&
                        it.contains("cmd role add-role-holder android.app.role.HOME cc.dicore.caros") &&
                        it.contains("am start --activity-reorder-to-front --activity-single-top -n cc.dicore.caros/.MainActivity")
                }
            )
        }

        // 模拟开机 2s 时比亚迪原车 CarHome 晚启动反盖住了尚未前台稳定的桌面 (!MainActivity.isCurrentlyResumed())，
        // 推进主线程时钟至 3.1s -> 3s 延迟防抢屏复检必须再次将迪核桌面拉回顶层！
        while (shadowApp.nextStartedActivity != null) { /* 清空首轮启动 */ }
        executedUid2000Cmds.clear()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3_100))
        assertNotNull("开机后 3s 原车 CarHome 反盖时，延迟复检必须重新将迪核置顶", shadowApp.nextStartedActivity)
        BootReceiver.cancelPendingChecksForTest()

        // 4. 验证 standardLauncher 点击「设为默认桌面」通过 UID 2000 一并锁定 ROLE_HOME 与比亚迪后台保活白名单
        executedUid2000Cmds.clear()
        val stdDelegate = SystemMediaDelegate(
            context = context,
            bydRawBridge = rawBridge,
            pipHostProvider = { null },
            emitter = emitter,
            isBydDirectProvider = { false }
        )
        assertTrue(stdDelegate.openSystemPage("default_home"))
        assertTrue(
            executedUid2000Cmds.any {
                it.contains("cmd deviceidle whitelist +cc.dicore.caros") &&
                    it.contains("appops set cc.dicore.caros RUN_IN_BACKGROUND allow") &&
                    it.contains("cmd package set-home-activity cc.dicore.caros/.MainActivity") &&
                    it.contains("cmd role add-role-holder android.app.role.HOME cc.dicore.caros")
            }
        )

        // 5. 验证比亚迪 STR 浅休眠（内核运行时间 24 小时 = 86,400,000ms >> 180s）无障碍连接与 ACTION_SCREEN_ON 点火亮屏 0 延迟自启
        while (shadowApp.nextStartedActivity != null) { /* 清空队列 */ }
        var fakeClockMs = 90_000L
        CarAccessibilityService.clockMsProvider = { fakeClockMs }
        CarAccessibilityService.elapsedRealtimeProvider = { 86_400_000L } // 模拟 STR 休眠 24 小时未重启内核

        val svcCtrl = Robolectric.buildService(CarAccessibilityService::class.java).create()
        val service = svcCtrl.get()
        try {
            service.onServiceConnected()
            assertNotNull(
                "移除 <180s 假死限制后，即便内核 elapsedRealtime 已达 24 小时，服务首次连接且宿主未在前台时也必须唤醒迪核",
                shadowApp.nextStartedActivity
            )

            // 模拟车主临时回原车桌面后熄火进入 STR 休眠，次日点火触发 ACTION_SCREEN_ON 亮屏
            CarAccessibilityService.allowOemHomeTemporarily(12_000L)
            fakeClockMs += 1_000L
            service.onAccessibilityEvent(windowEvent("com.byd.launcher", "com.byd.launcher.Launcher", fullScreen = true))
            while (shadowApp.nextStartedActivity != null) { /* 清空队列 */ }

            // 次日上车点火（已过 12s 临时窗口），系统广播 ACTION_SCREEN_ON -> 0 延迟切回迪核桌面！
            fakeClockMs += 30_000L
            context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val strWakeIntent = shadowApp.nextStartedActivity
            assertNotNull("STR 浅休眠点火亮屏 (ACTION_SCREEN_ON) 且顶层为原车桌面时必须 0 延迟切回迪核", strWakeIntent)
            assertEquals(MainActivity::class.java.name, strWakeIntent.component?.className)
        } finally {
            service.onDestroy()
        }
    }

    @Suppress("DEPRECATION")
    private fun windowEvent(pkg: String, cls: String, fullScreen: Boolean = false): AccessibilityEvent =
        AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = pkg
            className = cls
            isFullScreen = fullScreen
        }
}
