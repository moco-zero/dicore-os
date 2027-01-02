package cc.dicore.caros.shizuku

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.provider.Settings
import cc.dicore.caros.MainActivity
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.SystemMediaDelegate
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BridgeOperatingMode
import cc.dicore.caros.hardware.BydRawBridge
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * L3 Android 宿主单元测试（v0.2.6 提交 1：Shizuku 13.x Binder 特权引擎、双擎 `UID 2000` 互备、`car.telemetry` 顶层状态与 `vehicle_read_access` 四态闭环专项）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ShizukuPrivilegeDualEngineTest {

    private class CapturingEmitter : HostEventEmitter {
        val events = mutableListOf<Pair<String, JSONObject>>()
        val toasts = mutableListOf<String>()
        override fun dispatchEventToJs(type: String, payloadJson: String) {
            events.add(type to JSONObject(payloadJson))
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
        Uid2000PrivilegeEngine.resetForTest()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = ctx.filesDir.absolutePath)
    }

    @After
    fun tearDown() {
        Uid2000PrivilegeEngine.resetForTest()
    }

    @Test
    fun testShizukuFourStateTelemetryInjectionAndVehicleReadAccessClosedLoop() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val shadowApp = Shadows.shadowOf(app)
        val shadowPm = Shadows.shadowOf(context.packageManager)
        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }

        var managerInstalled = false
        var binderAlive = false
        var granted = false
        var requestPermCount = 0
        var simulateBinderDeadOnExec = false
        val executedShizukuCmds = mutableListOf<String>()

        ShizukuPrivilegeClient.syncWorkerForTest = true
        ShizukuPrivilegeClient.overrideBackendForTest(object : ShizukuPrivilegeClient.Backend {
            override fun isManagerInstalled(context: Context): Boolean = managerInstalled
            override fun pingBinder(): Boolean = binderAlive
            override fun checkSelfPermission(): Int =
                if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            override fun requestPermission(requestCode: Int) {
                requestPermCount++
            }
            override fun execRemoteShell(cmd: String, timeoutMs: Int): JSONObject {
                executedShizukuCmds.add(cmd)
                if (simulateBinderDeadOnExec) {
                    return JSONObject()
                        .put("ok", false)
                        .put("mode", "shizuku")
                        .put("binderDead", true)
                        .put("exitCode", -1)
                        .put("error", "binder died")
                }
                return JSONObject()
                    .put("ok", true)
                    .put("mode", "shizuku")
                    .put("channel", "Shizuku")
                    .put("exitCode", 0)
                    .put("output", "AUTH_DONE")
            }
        })

        // 注册 Shizuku 管理器启动 Intent 以便测试打开管理器分支
        registerShizukuManagerApp(shadowPm)

        var adbPortOpen = false
        val executedAdbCmds = mutableListOf<Pair<String, Boolean>>()
        val realBridge = BydRawBridge(context, autoServiceProvider = { Any() }).apply { initialize() }
        assertEquals(BridgeOperatingMode.BYD_HARDWARE_REFLECTION, realBridge.operatingMode)

        val emitter = CapturingEmitter()
        val delegate = SystemMediaDelegate(
            context = context,
            bydRawBridge = realBridge,
            pipHostProvider = { null },
            emitter = emitter,
            localAdbProber = { adbPortOpen },
            adbIdentityChecker = { true },
            localAdbAuthVerifier = { """{"ok":false,"verified":false,"error":"adb.key_not_trusted"}""" },
            localAdbExecutor = { cmd, _, allowEnroll ->
                executedAdbCmds.add(cmd to allowEnroll)
                """{"ok":true,"mode":"local_adb","exitCode":0,"output":"AUTH_DONE"}"""
            }
        )

        // 0. 未安装 Shizuku 且 5555 端口关闭 -> shizukuState="未连接"，点击 vehicle_read_access 跳开发者选项
        val tel0 = JSONObject(delegate.enrichTelemetryJson(RustCoreBridge.getBydTelemetry(), allowBlockingProbe = true))
        assertFalse(tel0.getBoolean("shizukuActive"))
        assertFalse(tel0.getBoolean("shizukuWritable"))
        assertEquals("未连接", tel0.getString("shizukuState"))
        assertTrue(delegate.openSystemPage("vehicle_read_access"))
        val devIntent = shadowApp.nextStartedActivity
        assertNotNull(devIntent)
        assertEquals(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, devIntent.action)

        // ④ 未安装 Shizuku 但无线 ADB 5555 在线未配对 -> 点击 vehicle_read_access 立即发起 allowEnroll=true 本机配对授权
        adbPortOpen = true
        emitter.events.clear()
        assertTrue(delegate.openSystemPage("vehicle_read_access"))
        assertEquals(1, executedAdbCmds.size)
        assertTrue("未安装 Shizuku 且无线 ADB 在线时点连接读取必须传 allowEnroll=true 配对", executedAdbCmds.single().second)
        val statusAfterAdb = JSONObject(delegate.getSystemStatusJson())
        assertTrue(statusAfterAdb.getBoolean("uid2000Ready"))
        assertEquals("LocalADB", statusAfterAdb.getString("privilegeChannel"))
        val telAdbReady = JSONObject(delegate.enrichTelemetryJson(RustCoreBridge.getBydTelemetry(), allowBlockingProbe = false))
        assertTrue("LocalADB 授信后 shizukuActive 必须置 true 驱动前端显示车辆读写控制已就绪", telAdbReady.getBoolean("shizukuActive"))
        assertTrue(telAdbReady.getBoolean("shizukuWritable"))
        assertEquals("已授权", telAdbReady.getString("shizukuState"))
        assertEquals("Shizuku", telAdbReady.getString("controlChannel"))

        // 重置无线 ADB 离线，切换至车主实车 Shizuku 13.5 场景
        adbPortOpen = false
        assertFalse(JSONObject(delegate.getSystemStatusJson()).getBoolean("uid2000Ready"))

        // ③ 已安装 Shizuku 但尚未启动服务 -> shizukuState="服务未连接"（前端按钮“打开管理器”），点击拉起 moe.shizuku.privileged.api
        managerInstalled = true
        binderAlive = false
        granted = false
        val telInstalledDead = JSONObject(delegate.enrichTelemetryJson(RustCoreBridge.getBydTelemetry(), allowBlockingProbe = false))
        assertFalse(telInstalledDead.getBoolean("shizukuActive"))
        assertEquals("服务未连接", telInstalledDead.getString("shizukuState"))
        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }
        assertTrue(delegate.openSystemPage("vehicle_read_access"))
        val managerLaunch = shadowApp.nextStartedActivity
        assertNotNull("Shizuku 已安装未运行时点打开管理器必须直接拉起 Shizuku 管理器", managerLaunch)
        assertEquals(ShizukuPrivilegeClient.SHIZUKU_MANAGER_PACKAGE, managerLaunch.component?.packageName)

        // ① Shizuku 13.5 (adb) 服务已运行但“已授权 0 个应用” -> shizukuState="等待授权"（前端按钮“申请授权”），点击立即调 requestAuthorization
        binderAlive = true
        granted = false
        val statusRunningUnauth = JSONObject(delegate.getSystemStatusJson())
        assertTrue(statusRunningUnauth.getBoolean("shizukuRunning"))
        assertFalse(statusRunningUnauth.getBoolean("shizukuConnected"))
        assertFalse(statusRunningUnauth.getBoolean("uid2000Ready"))
        val telWaitingAuth = JSONObject(delegate.enrichTelemetryJson(RustCoreBridge.getBydTelemetry(), allowBlockingProbe = false))
        assertFalse(telWaitingAuth.getBoolean("shizukuActive"))
        assertFalse(telWaitingAuth.getBoolean("shizukuWritable"))
        assertEquals("等待授权", telWaitingAuth.getString("shizukuState"))

        assertTrue(delegate.openSystemPage("vehicle_read_access"))
        assertEquals("点申请授权必须触发 Shizuku 原生授权框请求", 1, requestPermCount)

        // 模拟车主在弹窗点「允许」触发 OnRequestPermissionResultListener -> 自动执行一键自授权脚本并广播刷新
        val actController = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        try {
            val activity = actController.get()
            activity.layer1DashboardWeb.markPageLoadedForTest()
            val evalBeforeGrant = activity.layer1DashboardWeb.jsEvaluateCallCount

            var grantCallbackNotified = false
            ShizukuPrivilegeClient.addAuthorizationGrantedListener { grantCallbackNotified = true }
            granted = true
            ShizukuPrivilegeClient.simulatePermissionResultForTest(
                grantResult = PackageManager.PERMISSION_GRANTED
            )
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

            assertTrue("授权回调必须自动触发一次 getOneClickAuthorizeScript 自授权脚本", executedShizukuCmds.isNotEmpty())
            assertTrue(executedShizukuCmds.first().contains("SYSTEM_ALERT_WINDOW"))
            assertFalse(
                "连接 Shizuku 时严禁静默修改 enabled_accessibility_services 或 accessibility_enabled 偷开无障碍",
                executedShizukuCmds.any {
                    it.contains("enabled_accessibility_services") ||
                        it.contains("accessibility_enabled") ||
                        it.contains("set-home-activity") ||
                        it.contains("add-role-holder")
                }
            )
            assertTrue("必须通知待恢复的授权订阅者", grantCallbackNotified)
            assertTrue(
                "授权通过后必须向活跃桌面广播 host.resumed 与最新 car.telemetry",
                activity.layer1DashboardWeb.jsEvaluateCallCount >= evalBeforeGrant + 2
            )

            // 验证 CarOSNativeBridge.bydTelemetryFor 输出已包含 Shizuku 读写就绪字段
            val bridge = CarOSNativeBridge(context, realBridge, { null }, emitter)
            try {
                val setTok = bridge.issueHostPluginContext("core-settings-studio")
                val bridgeTel = JSONObject(bridge.bydTelemetryFor(setTok))
                assertTrue(bridgeTel.getBoolean("shizukuActive"))
                assertTrue(bridgeTel.getBoolean("shizukuWritable"))
                assertEquals("已授权", bridgeTel.getString("shizukuState"))
                assertEquals("Shizuku", bridgeTel.getString("controlChannel"))

                val sysStatus = JSONObject(bridge.getSystemStatusFor(setTok))
                assertTrue(sysStatus.getBoolean("shizukuConnected"))
                assertTrue(sysStatus.getBoolean("uid2000Ready"))
                assertEquals("Shizuku", sysStatus.getString("privilegeChannel"))
            } finally {
                bridge.shutdown()
            }
        } finally {
            actController.pause().stop().destroy()
        }

        // ② Shizuku 已授权态下点击 vehicle_read_access -> 刷新自授权并提示已连接就绪
        emitter.toasts.clear()
        val cmdCountBeforeRefresh = executedShizukuCmds.size
        assertTrue(delegate.openSystemPage("vehicle_read_access"))
        assertTrue(emitter.toasts.contains("Shizuku (UID 2000) 已连接就绪"))
        assertEquals(cmdCountBeforeRefresh + 1, executedShizukuCmds.size)

        // 双擎优先级与热备测试：Shizuku 与 LocalADB 同时在线时优先走 Shizuku；若 Shizuku 执行途中 binderDead 则无缝热切至 LocalADB
        adbPortOpen = true
        executedAdbCmds.clear()
        executedShizukuCmds.clear()
        delegate.shellExecFor("req_sz_first", "core-settings-studio", "id", usePrivileged = true, timeoutMs = 4_000)
        assertEquals(1, executedShizukuCmds.size)
        assertEquals("Shizuku 正常时不得重复调用 LocalADB", 0, executedAdbCmds.size)
        assertEquals("shizuku", emitter.events.last().second.getJSONObject("data").getString("mode"))

        simulateBinderDeadOnExec = true
        delegate.shellExecFor("req_failover_adb", "core-settings-studio", "id", usePrivileged = true, timeoutMs = 4_000)
        assertEquals("Shizuku binderDead 且无线 ADB 在线时必须无缝故障转移至 LocalADB", 1, executedAdbCmds.size)
        assertEquals("local_adb", emitter.events.last().second.getJSONObject("data").getString("mode"))
    }

    @Suppress("DEPRECATION")
    private fun registerShizukuManagerApp(shadowPm: org.robolectric.shadows.ShadowPackageManager) {
        val pkg = ShizukuPrivilegeClient.SHIZUKU_MANAGER_PACKAGE
        val actCls = "$pkg.MainActivity"
        val appInfo = ApplicationInfo().apply {
            packageName = pkg
            name = "Shizuku"
            nonLocalizedLabel = "Shizuku"
        }
        val actInfo = ActivityInfo().apply {
            packageName = pkg
            name = actCls
            applicationInfo = appInfo
            enabled = true
            exported = true
        }
        val pkgInfo = PackageInfo().apply {
            packageName = pkg
            versionName = "13.5.4.r1049"
            applicationInfo = appInfo
            activities = arrayOf(actInfo)
        }
        shadowPm.installPackage(pkgInfo)
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
        val ri = ResolveInfo().apply {
            activityInfo = actInfo
            nonLocalizedLabel = "Shizuku"
        }
        shadowPm.addResolveInfoForIntent(launchIntent, ri)
    }
}
