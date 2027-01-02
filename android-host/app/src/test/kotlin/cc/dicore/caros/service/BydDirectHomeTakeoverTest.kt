package cc.dicore.caros.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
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
 * L3 Android 宿主组件单元测试（v0.2.7-sim 回归布丁 UI / 手机桌面体验专项）：
 * 1. 默认 `nav.intercept_oem_home = false`、`launcher.boot = false`，空字符串写入不误判为 `true`；
 * 2. `CarAccessibilityService.onAccessibilityEvent` 彻底移除见原车桌面就 0ms 强拉回迪核的劫持逻辑，回原车桌面永久安静停留、随时可卸载；
 * 3. 点击「设为默认桌面」仅调起系统原生默认桌面设置页，绝不后台执行 `set-home-activity` / `add-role-holder` 静默锁死，连接 Shizuku 绝不偷开无障碍；
 * 4. `BootReceiver` 监听 `ACTION_SCREEN_ON` 仅在 `launcher.boot == true` 且当前 `cc.dicore.caros` 已是系统默认 `HOME` 且车主未停留在原车桌面时唤醒。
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
    fun testDefaultHomeOpensNativeSystemSettingsZeroSilentLockAndBootFlagEmptyStringFix() {
        val context: Context = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        val shadowPm = Shadows.shadowOf(context.packageManager)
        while (shadowApp.nextStartedActivity != null) { /* 清空历史启动队列 */ }

        // 1. 出厂默认 nav.intercept_oem_home 与 launcher.boot 必须严格为 false，且空字符串写入绝不误判为 true
        assertEquals("false", RustCoreBridge.getKv("nav.intercept_oem_home", "true"))
        assertEquals("false", RustCoreBridge.getKv("launcher.boot", "true"))
        assertFalse(BootFlagStore.isInterceptOemHomeEnabled(context))
        assertFalse(BootFlagStore.isBootAutoLaunchEnabled(context))

        BootFlagStore.syncFromKvWrite(context, "nav.intercept_oem_home", "")
        assertFalse("空字符串写入 nav.intercept_oem_home 严禁误判为 true", BootFlagStore.isInterceptOemHomeEnabled(context))
        BootFlagStore.syncFromKvWrite(context, "nav.intercept_oem_home", "0")
        assertFalse(BootFlagStore.isInterceptOemHomeEnabled(context))
        BootFlagStore.syncFromKvWrite(context, "nav.intercept_oem_home", "true")
        assertTrue(BootFlagStore.isInterceptOemHomeEnabled(context))
        BootFlagStore.syncFromKvWrite(context, "nav.intercept_oem_home", "false")
        assertFalse(BootFlagStore.isInterceptOemHomeEnabled(context))

        // 2. 即便 Shizuku UID 2000 已连接授权，点击「设为默认桌面」也仅允许调起系统原生 ACTION_HOME_SETTINGS，严禁执行任何静默 Shell 锁死命令
        val executedUid2000Cmds = mutableListOf<String>()
        ShizukuPrivilegeClient.syncWorkerForTest = true
        ShizukuPrivilegeClient.overrideBackendForTest(object : ShizukuPrivilegeClient.Backend {
            override fun isManagerInstalled(context: Context): Boolean = true
            override fun pingBinder(): Boolean = true
            override fun checkSelfPermission(): Int = PackageManager.PERMISSION_GRANTED
            override fun requestPermission(requestCode: Int) {}
            override fun execRemoteShell(cmd: String, timeoutMs: Int): JSONObject {
                executedUid2000Cmds.add(cmd)
                return JSONObject().put("ok", true).put("exitCode", 0).put("channel", "Shizuku")
            }
        })

        val rawBridge = BydRawBridge(context).apply { initialize() }
        val emitter = CapturingEmitter()
        for (directMode in listOf(true, false)) {
            while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }
            executedUid2000Cmds.clear()
            val delegate = SystemMediaDelegate(
                context = context,
                bydRawBridge = rawBridge,
                pipHostProvider = { null },
                emitter = emitter,
                isBydDirectProvider = { directMode }
            )
            assertTrue(delegate.openSystemPage("default_home"))
            assertTrue("点击设为默认桌面严禁在后台执行任何 UID 2000 静默锁定命令", executedUid2000Cmds.isEmpty())
            assertFalse("点击设为默认桌面不得静默开启无障碍主页劫持", BootFlagStore.isInterceptOemHomeEnabled(context))
            val homeSettingsIntent = shadowApp.nextStartedActivity
            assertNotNull("点击设为默认桌面必须调起系统原生默认桌面设置页", homeSettingsIntent)
            assertEquals(Settings.ACTION_HOME_SETTINGS, homeSettingsIntent.action)
        }

        // 3. 点击「返回原车桌面」（byd_home / oem_home）：直接显式启动比亚迪原车桌面 Activity 并标记停留状态
        val bydHomeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage("com.byd.launcher")
        val bydHomeRi = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.byd.launcher"
                name = "com.byd.launcher.Launcher"
            }
        }
        shadowPm.addResolveInfoForIntent(bydHomeIntent, bydHomeRi)
        OemLauncherResolver.invalidateCache()

        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }
        assertTrue(SystemPageRouter.openSystemPage(context, "byd_home", emitter))
        val oemLaunch = shadowApp.nextStartedActivity
        assertNotNull("点击返回原车桌面必须直接启动原车桌面 Activity", oemLaunch)
        assertEquals("com.byd.launcher", oemLaunch.component?.packageName)
        assertTrue("返回原车桌面后必须记录车主停留原车桌面状态防 STR 亮屏反抢", BootFlagStore.isUserStayingOnOemHome(context))
    }

    @Test
    fun testAccessibilityNeverHijacksOemLauncherAllowsPermanentStayAndUninstall() {
        val context: Context = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        val shadowPm = Shadows.shadowOf(context.packageManager)
        while (shadowApp.nextStartedActivity != null) { /* 清空历史启动队列 */ }

        // 动态注册第三方定制 OEM 桌面与比亚迪原车桌面
        val customOemHomeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        shadowPm.addResolveInfoForIntent(
            customOemHomeIntent,
            ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = "com.dilink.custom.home"
                    name = "com.dilink.custom.home.SplitDockQuickstepActivity"
                }
            }
        )
        OemLauncherResolver.invalidateCache()
        OemLauncherResolver.selfDefaultHomeOverrideForTest = false

        val controller = Robolectric.buildService(CarAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            service.onServiceConnected()
            assertNull("非系统默认 HOME 时无障碍连接严禁抢屏启动 MainActivity", shadowApp.nextStartedActivity)

            // 即使将 nav.intercept_oem_home 写入 true，进入任何原车桌面或系统卸载确认框也严禁自动跳回迪核！
            RustCoreBridge.setKv("nav.intercept_oem_home", "true")
            BootFlagStore.setInterceptOemHomeEnabled(context, true, explicit = true)

            for ((pkg, cls) in listOf(
                "com.byd.launcher" to "com.byd.launcher.Launcher",
                "com.byd.carlauncher" to "com.byd.carlauncher.QuickstepLauncher",
                "com.dilink.custom.home" to "com.dilink.custom.home.SplitDockQuickstepActivity",
                "com.android.launcher3" to "com.android.launcher3.Launcher",
                "com.android.packageinstaller" to "com.android.packageinstaller.UninstallerActivity"
            )) {
                service.onAccessibilityEvent(windowEvent(pkg, cls, fullScreen = true))
                assertNull("车主进入 [$pkg] 时无障碍服务必须 100% 静默放行，绝不反跳回迪核", shadowApp.nextStartedActivity)
            }
            assertEquals("com.android.packageinstaller", CarAccessibilityService.currentForegroundWindowPackage())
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

        val kvFile = File(context.filesDir, "kv_store.json")
        kvFile.parentFile?.mkdirs()
        kvFile.writeText("""{"launcher.boot":"true"}""", Charsets.UTF_8)

        // 1. 模拟 MainActivity 已在前台，且微内核正处于真车模式（useMockSource = false, bydSdk = true）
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
    fun testBackgroundTelemetryKeepAliveRGearDuckingAndStrScreenOffPowerZeroing() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val shadowApp = Shadows.shadowOf(app)
        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }

        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        OemLauncherResolver.selfDefaultHomeOverrideForTest = false
        var simulatedMusicVol = 12
        val spokenAlerts = mutableListOf<String>()

        val actController = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = actController.get()
        val capsuleService = Robolectric.buildService(cc.dicore.caros.overlay.GlobalBarService::class.java).create().get()
        try {
            var rawGear = 1 // 1 -> P, 2 -> R, 3 -> N, 4 -> D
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
                                    0x10050022, 0x10050023, 0x10050024 -> 0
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
            Shadows.shadowOf(Looper.getMainLooper()).idle()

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

            rawGear = 2 // R
            rawSpeed = 8.0f
            rawLowBeam = 1
            shadowApp.clearBroadcastIntents()
            activity.executeSingleTelemetryPollTick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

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

            rawGear = 1 // P
            rawSpeed = 0.0f
            rawWindowOpen = 35
            activity.executeSingleTelemetryPollTick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("离开 R 挡后后台必须恢复原音乐音量 12", 12, simulatedMusicVol)

            activity.dispatchEventToJs("rpc.result", """{"reqId":"rpc_bg_1","ok":true}""")
            activity.dispatchEventToJs("plugins.changed", """{"id":"lan-demo","action":"installed"}""")
            activity.dispatchEventToJs("reports.updated", "{}")
            assertEquals(
                "后台挂起 rpc.result / plugins.changed / reports.updated 期间 WebView 必须保持 0 次 evaluateJavascript",
                jsEvalBeforeBackgroundPoll,
                activity.layer1DashboardWeb.jsEvaluateCallCount
            )

            // 车机熄火触发 ACTION_SCREEN_OFF (STR 休眠) -> 先触发 P 挡未关窗兜底语音告警与异步刷盘，随即彻底停止后台遥测归零功耗
            context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse("ACTION_SCREEN_OFF 后必须彻底停止后台遥测轮询归零功耗", activity.isTelemetryLoopRunningForTest())
            assertTrue(
                "STR 熄屏前若 P 挡车窗未关严必须触发语音提醒",
                spokenAlerts.contains(cc.dicore.caros.hardware.CabinLinkageCoordinator.UNCLOSED_WINDOW_ALERT_MESSAGE)
            )

            // 亮屏唤醒 ACTION_SCREEN_ON（默认 launcher.boot=false 不抢屏）-> 按后台状态恢复 1500ms 保活
            context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.isTelemetryLoopRunningForTest())
            assertEquals(1500L, activity.currentTelemetryPollIntervalMs)

            actController.start().resume()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(500L, activity.currentTelemetryPollIntervalMs)
            val reconciledJsCalls = activity.layer1DashboardWeb.jsEvaluateCallCount - jsEvalBeforeBackgroundPoll
            assertTrue(
                "回到前台 onResume 后必须完整对账补发挂起 RPC、插件/报表通知、pip.visibility 与全量遥测，实际补发=$reconciledJsCalls",
                reconciledJsCalls >= 8
            )
        } finally {
            capsuleService.onDestroy()
            actController.pause().stop().destroy()
        }
    }

    @Test
    fun testBootReceiverZeroRoleHomeLockAndStrScreenOnStrictDefaultHomeGuard() {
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
        assertTrue("BootReceiver 必须设置 android:exported=\"true\"", receiverInfo.exported)
        assertTrue("BootReceiver 必须设置 android:directBootAware=\"true\"", receiverInfo.directBootAware)

        // 2. DE 区同步双写防断电丢失校验（开启 launcher.boot = true）
        val rawBridge = BydRawBridge(context).apply { initialize() }
        val emitter = CapturingEmitter()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)
        try {
            val settingsTok = bridge.issueHostPluginContext("core-settings-studio")
            assertTrue(JSONObject(bridge.setKvFor(settingsTok, "launcher.boot", "true")).optBoolean("ok"))

            runCatching { File(context.filesDir, "kv_store.json").delete() }
            RustCoreBridge.setKv("launcher.boot", "false")
            assertTrue(
                "DE 区 commit() 双写后，即便 CE 区未落盘或 FBE 未解锁，BootFlagStore 也必须返回 true",
                BootFlagStore.isBootAutoLaunchEnabled(context)
            )
        } finally {
            bridge.shutdown()
        }

        // 3. 验证冷启动广播唤醒 MainActivity 时，即使 Shizuku UID 2000 已授权也严禁执行 set-home-activity 或 add-role-holder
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
                    .put("output", "OK")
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
            while (shadowApp.nextStartedActivity != null) { /* 清空队列 */ }
            executedUid2000Cmds.clear()

            BootReceiver().onReceive(context, Intent(bootAct))
            assertNotNull("开启 launcher.boot=true 时开机广播 [$bootAct] 应正常唤醒 MainActivity", shadowApp.nextStartedActivity)
            assertFalse(
                "BootReceiver 严禁执行 set-home-activity 或 add-role-holder 静默篡改锁定默认桌面",
                executedUid2000Cmds.any {
                    it.contains("set-home-activity") ||
                        it.contains("add-role-holder") ||
                        it.contains("android.app.role.HOME")
                }
            )
        }
        BootReceiver.cancelPendingChecksForTest()

        // 4. 验证 ACTION_SCREEN_ON（STR 亮屏唤醒）严格守卫：
        //    场景 A：launcher.boot == true，但迪核尚未被设为系统默认 HOME 桌面 -> 绝不抢屏唤醒！
        while (shadowApp.nextStartedActivity != null) { /* 清空队列 */ }
        OemLauncherResolver.selfDefaultHomeOverrideForTest = false
        BootFlagStore.setUserStayingOnOemHome(context, false)
        BootReceiver().onReceive(context, Intent(Intent.ACTION_SCREEN_ON))
        assertNull("迪核不是系统默认 HOME 桌面时，STR 亮屏严禁强抢桌面", shadowApp.nextStartedActivity)

        //    场景 B：迪核已是系统默认 HOME 且 launcher.boot == true，但车主熄火前主动点击了「返回原车桌面」停留在原车桌面 -> 绝不趁亮屏强抢桌面！
        OemLauncherResolver.selfDefaultHomeOverrideForTest = true
        BootFlagStore.setUserStayingOnOemHome(context, true)
        BootReceiver().onReceive(context, Intent(Intent.ACTION_SCREEN_ON))
        assertNull("车主主动停留在原车桌面期间，STR 亮屏严禁趁机强抢回迪核", shadowApp.nextStartedActivity)

        //    场景 C：迪核已是系统默认 HOME 且未停留原车桌面，但 launcher.boot == false -> 不唤醒
        BootFlagStore.setBootAutoLaunchEnabled(context, false, explicit = true)
        BootFlagStore.setUserStayingOnOemHome(context, false)
        BootReceiver().onReceive(context, Intent(Intent.ACTION_SCREEN_ON))
        assertNull("launcher.boot == false 时 STR 亮屏不自动拉起", shadowApp.nextStartedActivity)

        //    场景 D：launcher.boot == true 且迪核已是系统默认 HOME 且车主未停留在原车桌面 -> 正常干净唤醒 MainActivity（零 ROLE_HOME 锁定）
        executedUid2000Cmds.clear()
        BootFlagStore.setBootAutoLaunchEnabled(context, true, explicit = true)
        OemLauncherResolver.selfDefaultHomeOverrideForTest = true
        BootFlagStore.setUserStayingOnOemHome(context, false)
        BootReceiver().onReceive(context, Intent(Intent.ACTION_SCREEN_ON))
        val strWakeIntent = shadowApp.nextStartedActivity
        assertNotNull("满足 launcher.boot=true 且已是默认 HOME 且未停留原车桌面时，STR 亮屏应正常唤醒迪核", strWakeIntent)
        assertEquals(MainActivity::class.java.name, strWakeIntent.component?.className)
        assertFalse(
            executedUid2000Cmds.any { it.contains("set-home-activity") || it.contains("add-role-holder") }
        )
    }

    @Suppress("DEPRECATION")
    private fun windowEvent(pkg: String, cls: String, fullScreen: Boolean = false): AccessibilityEvent =
        AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = pkg
            className = cls
            isFullScreen = fullScreen
        }
}
