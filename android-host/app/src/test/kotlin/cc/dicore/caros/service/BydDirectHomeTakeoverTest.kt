package cc.dicore.caros.service

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import cc.dicore.caros.MainActivity
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.SystemMediaDelegate
import cc.dicore.caros.bridge.SystemPageRouter
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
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
        CarAccessibilityService.resetStateForTest()
        val ctx = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = ctx.filesDir.absolutePath)
        Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
    }

    @After
    fun tearDown() {
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(false)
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

    @Suppress("DEPRECATION")
    private fun windowEvent(pkg: String, cls: String, fullScreen: Boolean = false): AccessibilityEvent =
        AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = pkg
            className = cls
            isFullScreen = fullScreen
        }
}
