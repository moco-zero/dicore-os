package cc.dicore.caros.pip

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.view.Display
import android.view.Surface
import cc.dicore.caros.adb.AndroidKeyStoreAdbSigner
import cc.dicore.caros.bridge.AppCatalogHelper
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import cc.dicore.caros.ui.HoleRect
import cc.dicore.caros.ui.TouchPassThroughController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.security.KeyPairGenerator

/**
 * L3 Android 宿主单元测试（v0.2.5 宋PLUS DM-i 双高德识别直投、全屏回嵌与大灯昼夜广播专项）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DualAmapPipAndDayNightTest {

    private class NoopEmitter : HostEventEmitter {
        override fun dispatchEventToJs(type: String, payloadJson: String) {}
        override fun showToast(message: String) {}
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
        AndroidKeyStoreAdbSigner.testKeyPairOverride = null
        AndroidKeyStoreAdbSigner.testKeyPairGeneratorHook = null
        Uid2000PrivilegeEngine.resetForTest()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = ctx.filesDir.absolutePath)
        AppCatalogHelper.clearIconCache()
        MapDayNightSyncHelper.resetForTest()
    }

    @After
    fun tearDown() {
        AndroidKeyStoreAdbSigner.testKeyPairOverride = null
        AndroidKeyStoreAdbSigner.testKeyPairGeneratorHook = null
        Uid2000PrivilegeEngine.resetForTest()
        AppCatalogHelper.clearIconCache()
        MapDayNightSyncHelper.resetForTest()
    }

    @Test
    fun testDualAmapDistinctionNonLauncherOemFallbackDirectPipAndFullscreenReembed() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val shadowPm = Shadows.shadowOf(context.packageManager)
        val shadowApp = Shadows.shadowOf(app)
        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }

        // 1. 注册原车预装高德（FLAG_SYSTEM，无 CATEGORY_LAUNCHER，仅声明 CAR_MODE 主入口）
        registerMapApp(
            shadowPm = shadowPm,
            pkg = "com.autonavi.amapauto",
            actName = "com.autonavi.auto.remote.fill.UsbFillActivity",
            label = "高德地图",
            isSystemApp = true,
            hasLauncherCategory = false
        )
        // 2. 注册车主自装高德车机共存版（非系统分区，标准 LAUNCHER 入口）
        registerMapApp(
            shadowPm = shadowPm,
            pkg = "com.autonavi.amapauto8",
            actName = "com.autonavi.auto.MainMapActivity",
            label = "高德地图",
            isSystemApp = false,
            hasLauncherCategory = true
        )
        // 3. 注册移动版高德与百度车机版
        registerMapApp(
            shadowPm = shadowPm,
            pkg = "com.autonavi.minimap",
            actName = "com.autonavi.map.activity.NewMapActivity",
            label = "高德地图",
            isSystemApp = false,
            hasLauncherCategory = true
        )
        registerMapApp(
            shadowPm = shadowPm,
            pkg = "com.baidu.naviauto",
            actName = "com.baidu.naviauto.NaviAutoActivity",
            label = "百度地图",
            isSystemApp = true,
            hasLauncherCategory = true
        )

        // 验证无 LAUNCHER 的原车高德也可通过 resolveLaunchIntent 解析出 ComponentName
        val oemIntent = MapPackageCatalog.resolveLaunchIntent(context.packageManager, "com.autonavi.amapauto")
        assertNotNull("无 CATEGORY_LAUNCHER 的原车高德必须能解析主入口 Intent", oemIntent)
        assertEquals("com.autonavi.amapauto", oemIntent?.component?.packageName)

        // 验证 listInstalledAppsJson 正确附加 mapType 并区分双高德与移动版显示名
        val appsArr = JSONArray(AppCatalogHelper.listInstalledAppsJson(context, ""))
        val byPkg = mutableMapOf<String, JSONObject>()
        for (i in 0 until appsArr.length()) {
            val obj = appsArr.getJSONObject(i)
            byPkg[obj.getString("pkg")] = obj
        }
        assertTrue("原车预装无 LAUNCHER 高德必须出现在应用目录中", byPkg.containsKey("com.autonavi.amapauto"))
        assertEquals("amap", byPkg["com.autonavi.amapauto"]?.optString("mapType"))
        assertEquals("amap", byPkg["com.autonavi.amapauto8"]?.optString("mapType"))
        assertEquals("amap", byPkg["com.autonavi.minimap"]?.optString("mapType"))
        assertEquals("baidu", byPkg["com.baidu.naviauto"]?.optString("mapType"))
        assertTrue(byPkg["com.autonavi.amapauto"]!!.getString("name").contains("原车自带 · amapauto"))
        assertTrue(byPkg["com.autonavi.amapauto8"]!!.getString("name").contains("自装共存版 · amapauto8"))
        assertTrue(byPkg["com.autonavi.minimap"]!!.getString("name").contains("移动版 · minimap"))

        // 4. 创建带虚拟屏桩的 PipDisplayHost：验证未设 apps.default.nav 时选 amap 自动优选自装共存版 amapauto8
        var fakeDisplayId = 7
        val pipHost = PipDisplayHost(
            context = context,
            sdkInt = 29,
            virtualDisplayFactory = { _, _, _, _, _ ->
                object : ManagedVirtualDisplay {
                    override val displayId: Int = fakeDisplayId
                    override fun resize(widthPx: Int, heightPx: Int, densityDpi: Int) {}
                    override fun release() {}
                }
            },
            surfaceValidityChecker = { true }
        )
        val stubSurface = Surface(android.graphics.SurfaceTexture(0))
        pipHost.attachReadySurface(stubSurface, 1200, 720)

        val autoAmapRes = pipHost.openMapByType("amap")
        assertTrue(autoAmapRes.optBoolean("ok"))
        assertEquals("com.autonavi.amapauto8", autoAmapRes.optString("pkg"))
        assertEquals("com.autonavi.amapauto8", RustCoreBridge.getKv("apps.default.nav", ""))

        // 用户手动将 apps.default.nav 切换为原车高德 com.autonavi.amapauto -> openMapByType("amap") 必须直投原车高德
        RustCoreBridge.setKv("apps.default.nav", "com.autonavi.amapauto")
        val oemAmapRes = pipHost.openMapByType("amap")
        assertTrue(oemAmapRes.optBoolean("ok"))
        assertEquals("com.autonavi.amapauto", oemAmapRes.optString("pkg"))
        assertEquals("com.autonavi.amapauto", pipHost.currentActiveMapPackage())

        // 用户手动切换为移动版高德 minimap 并发起导航 -> 必须走 amapuri://route/plan 协议
        RustCoreBridge.setKv("apps.default.nav", "com.autonavi.minimap")
        val minimapNavRes = pipHost.navigateTo("西安北站", 34.376, 108.938, "amap")
        assertTrue(minimapNavRes.optBoolean("ok"))
        assertEquals("com.autonavi.minimap", minimapNavRes.optString("pkg"))
        assertTrue(minimapNavRes.optString("uri").startsWith("amapuri://route/plan/"))

        // 5. 画中画一键全屏与回到桌面自动回嵌验证
        pipHost.openAppInPip("com.autonavi.amapauto8")
        assertFalse(pipHost.expandedToFullscreen)
        val expandRes = pipHost.expandActiveMapFullscreen()
        assertTrue(expandRes.optBoolean("ok"))
        assertEquals(Display.DEFAULT_DISPLAY, expandRes.optInt("displayId", -1))
        assertEquals("com.autonavi.amapauto8", expandRes.optString("pkg"))
        assertTrue(pipHost.expandedToFullscreen)

        // 模拟从全屏高德返回桌面 MainActivity.onResume 触发 reembedFromFullscreenIfNeeded
        assertTrue("从全屏返回桌面必须自动将地图重新投回画中画虚拟屏", pipHost.reembedFromFullscreenIfNeeded())
        assertFalse(pipHost.expandedToFullscreen)
        assertTrue(pipHost.isDisplayingMap())
        assertEquals("com.autonavi.amapauto8", pipHost.currentActiveMapPackage())

        // 6. 验证画中画右上角「全屏 ↗」按钮区域在 TouchPassThroughController 中不穿透给底层地图
        val touchCtrl = TouchPassThroughController()
        touchCtrl.updateMapHoleRect(20, 56, 1080, 776)
        touchCtrl.updatePipOverlayActionRectFromCss(480f, 34f, 534f, 66f, density = 2.0f) // px: [960,1068) x [68,132)
        assertTrue("地图中心正常穿透", touchCtrl.shouldPassThroughToMap(500f, 400f, isMapDisplaying = true))
        assertFalse("右上角全屏按钮区域严禁穿透，须留给 WebView 响应点击", touchCtrl.shouldPassThroughToMap(1000f, 95f, isMapDisplaying = true))
        assertEquals(HoleRect(960, 68, 1068, 132), touchCtrl.pipOverlayActionRectPx)
    }

    @Test
    fun testHeadlightAndThemeDayNightBroadcastAndZeroPermSandboxIsolation() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val shadowPm = Shadows.shadowOf(context.packageManager)
        val shadowApp = Shadows.shadowOf(app)

        registerMapApp(
            shadowPm = shadowPm,
            pkg = "com.autonavi.amapauto",
            actName = "com.autonavi.auto.MainMapActivity",
            label = "高德地图",
            isSystemApp = true,
            hasLauncherCategory = false
        )
        registerMapApp(
            shadowPm = shadowPm,
            pkg = "com.autonavi.amapauto8",
            actName = "com.autonavi.auto.MainMapActivity",
            label = "高德地图共存版",
            isSystemApp = false,
            hasLauncherCategory = true
        )
        shadowApp.clearBroadcastIntents()

        // 1. 进隧道近光灯开启 (lowBeam: true) -> 向双高德均派发 EXTRA_DAY_NIGHT_MODE = 2 (黑夜)
        val sentNight = MapDayNightSyncHelper.onTelemetryUpdated(context, """{"speed":60,"lowBeam":true}""")
        assertEquals(2, sentNight)
        val nightBroadcasts = shadowApp.broadcastIntents.filter {
            it.action == MapDayNightSyncHelper.ACTION_AUTONAVI_STANDARD_BROADCAST
        }
        assertEquals(2, nightBroadcasts.size)
        assertTrue(nightBroadcasts.all {
            it.getIntExtra("KEY_TYPE", 0) == 10048 &&
                it.getIntExtra("EXTRA_DAY_NIGHT_MODE", 0) == 2
        })
        assertEquals(
            setOf("com.autonavi.amapauto", "com.autonavi.amapauto8"),
            nightBroadcasts.mapNotNull { it.`package` }.toSet()
        )

        // 连续相同 lowBeam=true 遥测帧幂等短路（0 重复广播）
        shadowApp.clearBroadcastIntents()
        assertEquals(0, MapDayNightSyncHelper.onTelemetryUpdated(context, """{"speed":62,"lowBeam":true}"""))

        // 出隧道近光灯关闭 (lowBeam: false) -> 派发 EXTRA_DAY_NIGHT_MODE = 1 (白昼)
        assertEquals(2, MapDayNightSyncHelper.onTelemetryUpdated(context, """{"speed":65,"lowBeam":false}"""))
        val dayBroadcasts = shadowApp.broadcastIntents.filter {
            it.action == MapDayNightSyncHelper.ACTION_AUTONAVI_STANDARD_BROADCAST
        }
        assertTrue(dayBroadcasts.all { it.getIntExtra("EXTRA_DAY_NIGHT_MODE", 0) == 1 })

        // 2. 验证 0 权限插件与无句柄调用无法越权触发 pipExpandFullscreen / setPipActionRect
        val rawBridge = BydRawBridge(context).apply { initialize() }
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, NoopEmitter())
        try {
            RustCoreBridge.pluginCreate("""{"id":"ext-zero-pip","name":"ZeroPip","slot":"extra-cards"}""")
            val coreTok = bridge.issueHostPluginContext("core-settings-studio")
            for (dom in listOf("byd.read", "byd.write", "car.provider", "sys.control", "sys.shell", "net.access", "plugin.manage")) {
                bridge.setPluginPermission(coreTok, "ext-zero-pip", dom, "deny")
            }
            val zeroTok = bridge.issueHostPluginContext("ext-zero-pip")
            assertFalse(JSONObject(bridge.pipExpandFullscreen()).optBoolean("ok", true))
            assertTrue(JSONObject(bridge.pipExpandFullscreenFor(zeroTok)).optBoolean("denied", false))
            assertFalse(bridge.setPipActionRectFor(zeroTok, 10f, 10f, 80f, 40f))
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testP1Map1RepackagedAmapBroadcast10038ReleaseBeforeFullscreenClearTaskReembedAndViewModeLock() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val shadowPm = Shadows.shadowOf(context.packageManager)
        val shadowApp = Shadows.shadowOf(app)
        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }

        // 1. 注册车友群/酷安深度改包名且移除了 androidauto:// Scheme 过滤器的高德共存版
        val customCoexistPkg = "cn.coolapk.songplus.gdmap_v81"
        registerMapApp(
            shadowPm = shadowPm,
            pkg = customCoexistPkg,
            actName = "com.autonavi.auto.MainMapActivity",
            label = "高德地图共存版",
            isSystemApp = false,
            hasLauncherCategory = true
        )
        registerMapApp(
            shadowPm = shadowPm,
            pkg = "com.amap.auto.lite",
            actName = "com.autonavi.auto.MainMapActivity",
            label = "高德车机版",
            isSystemApp = false,
            hasLauncherCategory = true
        )

        assertEquals("amap", MapPackageCatalog.classifyMapType(customCoexistPkg, "高德地图共存版"))
        assertEquals("amap", MapPackageCatalog.classifyMapType("com.amap.auto.lite"))
        assertEquals("baidu", MapPackageCatalog.classifyMapType("cn.carclub.baidunavi_car"))

        val appsArr = JSONArray(AppCatalogHelper.listInstalledAppsJson(context, ""))
        val customEntry = (0 until appsArr.length())
            .map { appsArr.getJSONObject(it) }
            .firstOrNull { it.getString("pkg") == customCoexistPkg }
        assertNotNull("第三方改包名高德共存版必须被识别进应用列表", customEntry)
        assertEquals("amap", customEntry!!.optString("mapType"))
        assertTrue(customEntry.getString("name").contains("自装共存版 · gdmap_v81"))

        // 2. 创建虚拟屏宿主，验证无 Scheme 过滤器的改包高德共存版导航自动回退至画中画 + 600ms KEY_TYPE=10038 路线广播
        var nextDisplayId = 11
        val pipHost = PipDisplayHost(
            context = context,
            sdkInt = 29,
            virtualDisplayFactory = { _, _, _, _, _ ->
                val assignedId = nextDisplayId++
                object : ManagedVirtualDisplay {
                    override val displayId: Int = assignedId
                    override fun resize(widthPx: Int, heightPx: Int, densityDpi: Int) {}
                    override fun release() {}
                }
            },
            surfaceValidityChecker = { true }
        )
        pipHost.attachReadySurface(Surface(android.graphics.SurfaceTexture(0)), 1200, 720)

        var uid2000MovedComp: android.content.ComponentName? = null
        var uid2000MovedDisplayId = -1
        pipHost.uid2000DisplayStarterForTest = { comp, dispId ->
            uid2000MovedComp = comp
            uid2000MovedDisplayId = dispId
        }

        RustCoreBridge.setKv("apps.default.nav", customCoexistPkg)
        shadowApp.clearBroadcastIntents()
        val navRes = pipHost.navigateTo("西安钟楼", 34.2594, 108.9470, "amap")
        assertTrue(navRes.optBoolean("ok"))
        assertEquals(customCoexistPkg, navRes.optString("pkg"))
        assertEquals("autonavi_broadcast_10038", navRes.optString("method"))

        org.robolectric.shadows.ShadowLooper.idleMainLooper(650, java.util.concurrent.TimeUnit.MILLISECONDS)
        val routeBroadcast = shadowApp.broadcastIntents.firstOrNull {
            it.action == MapDayNightSyncHelper.ACTION_AUTONAVI_STANDARD_BROADCAST &&
                it.getIntExtra("KEY_TYPE", 0) == PipDisplayHost.KEY_TYPE_AUTONAVI_ROUTE_PLAN
        }
        assertNotNull("无 Scheme 过滤器时必须在 600ms 后定向派发高德 KEY_TYPE=10038 路线规划广播", routeBroadcast)
        assertEquals(customCoexistPkg, routeBroadcast!!.`package`)
        assertEquals("西安钟楼", routeBroadcast.getStringExtra("EXTRA_DNAME"))
        assertEquals(34.2594, routeBroadcast.getDoubleExtra("EXTRA_DLAT", 0.0), 0.0001)
        assertEquals(108.9470, routeBroadcast.getDoubleExtra("EXTRA_DLON", 0.0), 0.0001)
        assertEquals(0, routeBroadcast.getIntExtra("EXTRA_DEV", -1))
        assertEquals(0, routeBroadcast.getIntExtra("EXTRA_M", -1))

        // 3. 验证点击「全屏 ↗」前先调用 releaseVirtualDisplay 解绑虚拟屏 singleTask 栈，回嵌时带 CLEAR_TOP | CLEAR_TASK 与 UID 2000 协同
        assertTrue(pipHost.hasActiveVirtualDisplay())
        val releaseBefore = pipHost.virtualDisplayReleaseCount
        while (shadowApp.nextStartedActivity != null) { /* 清空历史启动项 */ }

        val expandRes = pipHost.expandActiveMapFullscreen()
        assertTrue(expandRes.optBoolean("ok"))
        assertTrue(expandRes.optBoolean("virtualDisplayReleasedFirst"))
        assertFalse("全屏展开后旧虚拟屏必须已释放解绑", pipHost.hasActiveVirtualDisplay())
        assertEquals(releaseBefore + 1, pipHost.virtualDisplayReleaseCount)
        assertNotNull(shadowApp.nextStartedActivity)

        assertTrue(pipHost.reembedFromFullscreenIfNeeded())
        assertFalse("reembedFromFullscreenIfNeeded 执行后 expandedToFullscreen 必须清零绝不重入", pipHost.expandedToFullscreen)
        assertFalse("二次连续调用必须立即返回 false", pipHost.reembedFromFullscreenIfNeeded())
        val reembedIntent = shadowApp.nextStartedActivity
        assertNotNull(reembedIntent)
        assertTrue("回嵌 Intent 必须附加 FLAG_ACTIVITY_CLEAR_TOP", (reembedIntent!!.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0)
        assertTrue("回嵌 Intent 必须附加 FLAG_ACTIVITY_CLEAR_TASK 防主屏任务栈反跳", (reembedIntent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK) != 0)
        assertEquals(customCoexistPkg, uid2000MovedComp?.packageName)
        assertTrue(uid2000MovedDisplayId >= 11)

        // 4. 验证用户显式锁定 ui.view_mode = "white" 或 "black" 时，大灯 lowBeam 变化不会强行覆盖高德日夜模式
        MapDayNightSyncHelper.resetForTest()
        shadowApp.clearBroadcastIntents()
        RustCoreBridge.setKv("ui.view_mode", "white")
        assertEquals("锁定浅色模式时开大灯不得自动广播黑夜模式", 0, MapDayNightSyncHelper.onTelemetryUpdated(context, """{"lowBeam":true}"""))
        RustCoreBridge.setKv("ui.view_mode", "black")
        assertEquals("锁定深色模式时关大灯不得自动广播白昼模式", 0, MapDayNightSyncHelper.onTelemetryUpdated(context, """{"lowBeam":false}"""))

        // 切回大灯联动 "light_link" 后立即恢复跟随 lowBeam
        RustCoreBridge.setKv("ui.view_mode", "light_link")
        assertTrue(MapDayNightSyncHelper.onTelemetryUpdated(context, """{"lowBeam":true}""") >= 2)
    }

    @Test
    fun testP0Pip1SurfaceDestroyedBeforeOnResumeAndRecreatedNextFrameReembedAndNormalResume() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val shadowPm = Shadows.shadowOf(context.packageManager)
        val shadowApp = Shadows.shadowOf(app)
        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }

        registerMapApp(
            shadowPm = shadowPm,
            pkg = "com.autonavi.amapauto8",
            actName = "com.autonavi.auto.MainMapActivity",
            label = "高德地图共存版",
            isSystemApp = false,
            hasLauncherCategory = true
        )

        var nextDisplayId = 21
        val visibilityChanges = mutableListOf<Boolean>()
        val pipHost = PipDisplayHost(
            context = context,
            sdkInt = 29,
            virtualDisplayFactory = { _, _, _, _, _ ->
                val assignedId = nextDisplayId++
                object : ManagedVirtualDisplay {
                    override val displayId: Int = assignedId
                    override fun resize(widthPx: Int, heightPx: Int, densityDpi: Int) {}
                    override fun release() {}
                }
            },
            surfaceValidityChecker = { true }
        ).apply {
            onVisibilityChanged = { visible -> visibilityChanges.add(visible) }
        }

        fun makeStubHolder(surface: Surface): android.view.SurfaceHolder =
            java.lang.reflect.Proxy.newProxyInstance(
                android.view.SurfaceHolder::class.java.classLoader,
                arrayOf(android.view.SurfaceHolder::class.java)
            ) { _, method, _ ->
                when (method.name) {
                    "getSurface" -> surface
                    "isCreating" -> false
                    else -> null
                }
            } as android.view.SurfaceHolder

        val surface1 = Surface(android.graphics.SurfaceTexture(1))
        val holder1 = makeStubHolder(surface1)

        // 0. 冷启动 Surface 尚未创建前调用 navigateTo：必须挂起 pending=true 而严禁无 displayId 全屏跳出桌面
        RustCoreBridge.setKv("apps.default.nav", "com.autonavi.amapauto8")
        val earlyNav = pipHost.navigateTo("大雁塔", 34.218, 108.964, "amap")
        assertFalse(earlyNav.optBoolean("ok", true))
        assertTrue("Surface 未创建时 navigateTo 必须挂起 pending=true", earlyNav.optBoolean("pending", false))
        assertEquals("Surface 未创建前严禁误走全屏 startActivity 跳出桌面", null, shadowApp.nextStartedActivity)

        // 下一帧 surfaceCreated 到来 -> 自动创建虚拟屏 (displayId=21) 并完成挂起导航投射
        pipHost.surfaceCreated(holder1)
        assertTrue(pipHost.isDisplayingMap())
        assertEquals("com.autonavi.amapauto8", pipHost.currentActiveMapPackage())
        assertNotNull("surfaceCreated 后必须自动将挂起导航投射至新虚拟屏", shadowApp.nextStartedActivity)

        // ==================== 帧序测试 A：全屏展开 -> surfaceDestroyed -> onResume (availableSurface==null) -> surfaceCreated ====================
        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }
        val expandRes = pipHost.expandActiveMapFullscreen()
        assertTrue(expandRes.optBoolean("ok"))
        assertTrue(pipHost.expandedToFullscreen)
        assertNotNull(shadowApp.nextStartedActivity)

        // MainActivity 退至 onStop，SurfaceView 必触发 surfaceDestroyed（置 availableSurface = null）
        pipHost.surfaceDestroyed(holder1)
        assertFalse(pipHost.hasActiveVirtualDisplay())
        assertFalse(pipHost.isDisplayingMap())

        // 用户从全屏地图返回桌面：Android 先同步执行 MainActivity.onResume -> reembedFromFullscreenIfNeeded（此时 availableSurface 仍为 null！）
        var uid2000MovedDisplayId = -1
        pipHost.uid2000DisplayStarterForTest = { _, dispId -> uid2000MovedDisplayId = dispId }
        while (shadowApp.nextStartedActivity != null) { /* 清空全屏启动记录 */ }
        assertFalse("Surface 尚未重建时 reembedFromFullscreenIfNeeded 返回 false 但必须挂起回嵌请求", pipHost.reembedFromFullscreenIfNeeded())
        assertFalse(pipHost.expandedToFullscreen)
        assertEquals(null, shadowApp.nextStartedActivity)

        // 下一渲染帧回调 surfaceCreated(holder2) -> 必须在新 VirtualDisplay (displayId=22) 上以 CLEAR_TOP | CLEAR_TASK 完成回嵌！
        val surface2 = Surface(android.graphics.SurfaceTexture(2))
        val holder2 = makeStubHolder(surface2)
        pipHost.surfaceCreated(holder2)

        assertTrue("surfaceCreated 后全屏回嵌必须自动恢复 isDisplayingMap=true", pipHost.isDisplayingMap())
        assertTrue(pipHost.hasActiveVirtualDisplay())
        val reembeddedIntent = shadowApp.nextStartedActivity
        assertNotNull("surfaceCreated 后必须向新虚拟屏发起地图回嵌 startActivity", reembeddedIntent)
        assertEquals("com.autonavi.amapauto8", reembeddedIntent!!.component?.packageName)
        assertTrue((reembeddedIntent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0)
        assertTrue((reembeddedIntent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK) != 0)
        assertEquals(22, uid2000MovedDisplayId)
        assertEquals(true, visibilityChanges.lastOrNull())

        // ==================== 帧序测试 B：常规画中画 -> 切汽水音乐触发 surfaceDestroyed -> 回桌面 surfaceCreated 自动续投 ====================
        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }
        pipHost.surfaceDestroyed(holder2)
        assertFalse("退后台 surfaceDestroyed 必须释放旧 VirtualDisplay 并置 displayingMap=false", pipHost.isDisplayingMap())
        assertFalse(pipHost.hasActiveVirtualDisplay())

        val surface3 = Surface(android.graphics.SurfaceTexture(3))
        val holder3 = makeStubHolder(surface3)
        pipHost.surfaceCreated(holder3)

        assertTrue("从汽水音乐回桌面 surfaceCreated 重建新 displayId 后必须自动续投活跃地图", pipHost.isDisplayingMap())
        val resumedPipIntent = shadowApp.nextStartedActivity
        assertNotNull("回桌面重建新 VirtualDisplay 后必须将 activePackage 重新投射至新 displayId", resumedPipIntent)
        assertEquals("com.autonavi.amapauto8", resumedPipIntent!!.component?.packageName)
        assertEquals(true, visibilityChanges.lastOrNull())

        surface1.release()
        surface2.release()
        surface3.release()
    }

    @Suppress("DEPRECATION")
    private fun registerMapApp(
        shadowPm: org.robolectric.shadows.ShadowPackageManager,
        pkg: String,
        actName: String,
        label: String,
        isSystemApp: Boolean,
        hasLauncherCategory: Boolean,
        versionName: String? = null
    ) {
        val appInfo = ApplicationInfo().apply {
            packageName = pkg
            name = label
            nonLocalizedLabel = label
            flags = if (isSystemApp) ApplicationInfo.FLAG_SYSTEM else 0
        }
        val actInfo = ActivityInfo().apply {
            packageName = pkg
            name = actName
            applicationInfo = appInfo
            enabled = true
            exported = true
            nonLocalizedLabel = label
        }
        val pkgInfo = PackageInfo().apply {
            packageName = pkg
            this.versionName = versionName
            applicationInfo = appInfo
            activities = arrayOf(actInfo)
        }
        shadowPm.installPackage(pkgInfo)

        val mainIntent = Intent(Intent.ACTION_MAIN).setPackage(pkg).apply {
            if (hasLauncherCategory) {
                addCategory(Intent.CATEGORY_LAUNCHER)
            } else {
                addCategory(Intent.CATEGORY_CAR_MODE)
            }
        }
        val ri = ResolveInfo().apply {
            activityInfo = actInfo
            nonLocalizedLabel = label
        }
        shadowPm.addResolveInfoForIntent(mainIntent, ri)
        val globalCatIntent = Intent(Intent.ACTION_MAIN).apply {
            if (hasLauncherCategory) addCategory(Intent.CATEGORY_LAUNCHER)
            else addCategory(Intent.CATEGORY_CAR_MODE)
        }
        shadowPm.addResolveInfoForIntent(globalCatIntent, ri)
    }

    @Test
    fun testV026DeepActivityFingerprintUid2000DirectDisplayShizukuSelfHealAndFullscreenDegrade() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val shadowPm = Shadows.shadowOf(context.packageManager)
        val shadowApp = Shadows.shadowOf(app)
        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }

        // 0. 验证默认 nav_map 已改为 "amap"；若车上仅装有原车百度 com.baidu.mapauto，自动回退已安装的百度包
        assertEquals("amap", JSONObject(RustCoreBridge.getConfig()).getString("nav_map"))
        registerMapApp(
            shadowPm = shadowPm,
            pkg = "com.baidu.mapauto",
            actName = "com.baidu.mapauto.MapAutoActivity",
            label = "百度地图",
            isSystemApp = true,
            hasLauncherCategory = true,
            versionName = "5.4.0"
        )

        val pipHost = PipDisplayHost(
            context = context,
            sdkInt = 29,
            virtualDisplayFactory = { _, _, _, _, _ ->
                object : ManagedVirtualDisplay {
                    override val displayId: Int = 15
                    override fun resize(widthPx: Int, heightPx: Int, densityDpi: Int) {}
                    override fun release() {}
                }
            },
            surfaceValidityChecker = { true }
        )
        val surface = Surface(android.graphics.SurfaceTexture(9))
        pipHost.attachReadySurface(surface, 1200, 720)
        val toasts = mutableListOf<String>()
        pipHost.toastNotifier = { msg -> toasts.add(msg) }

        assertEquals(
            "车上无高德仅装有原车百度时，openMapByType(\"amap\") 必须自动回退已安装的 com.baidu.mapauto",
            "com.baidu.mapauto",
            pipHost.resolvePreferredPackageForType("amap")
        )

        // 1. 注册「改包名 + 改标题（无高德/地图后缀）」的魔改高德巡航版 + 简写标题「高德 8.1」
        RustCoreBridge.setKv("apps.default.nav", "")
        registerMapApp(
            shadowPm = shadowPm,
            pkg = "cn.carclub.cruise_mod_81",
            actName = "com.autonavi.auto.MainMapActivity",
            label = "巡航车机版",
            isSystemApp = false,
            hasLauncherCategory = true,
            versionName = "8.1.0"
        )
        registerMapApp(
            shadowPm = shadowPm,
            pkg = "cn.carclub.gd81_lite",
            actName = "cn.carclub.gd81_lite.EntryActivity",
            label = "高德 8.1",
            isSystemApp = false,
            hasLauncherCategory = true,
            versionName = "8.1.2"
        )
        // 为 cruise_mod_81 注册 androidauto:// URI 响应以测试 UID 2000 导航 URI 直投
        val schemeProbe = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("androidauto://navi?sourceApplication=DiCore&poiname=${Uri.encode("比亚迪总部")}&lat=22.688&lon=114.342&dev=0&style=2")
        ).setPackage("cn.carclub.cruise_mod_81")
        shadowPm.addResolveInfoForIntent(
            schemeProbe,
            ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = "cn.carclub.cruise_mod_81"
                    name = "com.autonavi.auto.MainMapActivity"
                    enabled = true
                    exported = true
                }
            }
        )

        assertEquals(
            "包名与标题均不含高德关键词的魔改包必须通过内部 Activity 指纹识别为 amap",
            "amap",
            MapPackageCatalog.classifyInstalledPackage(context.packageManager, "cn.carclub.cruise_mod_81", "巡航车机版")
        )
        assertEquals("amap", MapPackageCatalog.classifyMapType("cn.carclub.gd81_lite", "高德 8.1"))
        assertEquals("baidu", MapPackageCatalog.classifyMapType("com.baidu.mapauto", "百度地图"))

        val appsArr = JSONArray(AppCatalogHelper.listInstalledAppsJson(context, ""))
        val cruiseObj = (0 until appsArr.length())
            .map { appsArr.getJSONObject(it) }
            .firstOrNull { it.getString("pkg") == "cn.carclub.cruise_mod_81" }
        assertNotNull("内部指纹识别的魔改高德必须出现在 listApps 中", cruiseObj)
        assertEquals("amap", cruiseObj!!.getString("mapType"))
        assertEquals("8.1.0", cruiseObj.getString("versionName"))
        assertFalse(cruiseObj.getBoolean("isSystemApp"))
        assertTrue(
            "区分标题必须附带版本号 v8.1.0: ${cruiseObj.getString("name")}",
            cruiseObj.getString("name").contains("v8.1.0")
        )

        // 2. Shell 白名单防注入校验
        assertEquals(null, PipDisplayHost.buildSafeUid2000MainLaunchCommand(15, "bad;rm -rf /", null, false))
        assertEquals(
            null,
            PipDisplayHost.buildSafeUid2000UriNavigateCommand(15, "com.autonavi.amapauto", "javascript:alert(1)")
        )
        assertEquals(
            null,
            PipDisplayHost.buildSafeUid2000UriNavigateCommand(15, "com.autonavi.amapauto", "androidauto://navi\nid")
        )

        // 3. 模拟实车 Android 10 普通应用 u0a157 调用 setLaunchDisplayId(15) 必抛 Permission Denial SecurityException
        val fullscreenLaunchedIntents = mutableListOf<Intent>()
        pipHost.displayActivityStarterForTest = { intent, options ->
            if (options != null) {
                throw SecurityException(
                    "Permission Denial: starting Intent { pkg=${intent.`package` ?: intent.component?.packageName} } " +
                        "from ProcessRecord{cc.dicore.caros/u0a157} with launchDisplayId=15"
                )
            } else {
                fullscreenLaunchedIntents.add(intent)
            }
        }

        // 3a. 无 Shizuku 且无 LocalADB 时：释放空虚拟屏并自动优雅降级为全屏启动，绝不报错卡死
        val fallbackRes = pipHost.openAppInPip("cn.carclub.cruise_mod_81")
        assertTrue(fallbackRes.optBoolean("ok"))
        assertTrue("无特权遭遇 Permission Denial 时必须自动优雅降级全屏启动", fallbackRes.optBoolean("fallbackFullscreen"))
        assertFalse("全屏降级后必须释放空虚拟屏", pipHost.hasActiveVirtualDisplay())
        assertEquals(1, fullscreenLaunchedIntents.size)
        assertEquals("cn.carclub.cruise_mod_81", fullscreenLaunchedIntents.single().component?.packageName)
        assertTrue(toasts.any { it.contains("未开启 Shizuku/ADB 画中画特权") })

        // 3b. Shizuku 13.5 正在运行但尚未授权时：自动弹授权框，车主点击允许后立即走路径 A (am start --display 15) 投射进画中画！
        var shizukuGranted = false
        var shizukuAuthRequested = 0
        val executedUid2000Cmds = mutableListOf<String>()
        ShizukuPrivilegeClient.syncWorkerForTest = true
        ShizukuPrivilegeClient.overrideBackendForTest(object : ShizukuPrivilegeClient.Backend {
            override fun isManagerInstalled(context: Context): Boolean = true
            override fun pingBinder(): Boolean = true
            override fun checkSelfPermission(): Int =
                if (shizukuGranted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            override fun requestPermission(requestCode: Int) {
                shizukuAuthRequested++
            }
            override fun execRemoteShell(cmd: String, timeoutMs: Int): JSONObject {
                executedUid2000Cmds.add(cmd)
                return JSONObject()
                    .put("ok", true)
                    .put("mode", "shizuku")
                    .put("channel", "Shizuku")
                    .put("exitCode", 0)
                    .put("output", "Starting: Intent { ... }")
            }
        })

        val awaitingRes = pipHost.openAppInPip("cn.carclub.cruise_mod_81")
        assertFalse(awaitingRes.optBoolean("ok", true))
        assertTrue(awaitingRes.optBoolean("awaitingShizukuAuth", false))
        assertEquals(1, shizukuAuthRequested)
        assertEquals("cn.carclub.cruise_mod_81", pipHost.pendingLaunchAfterPrivilegePkg)

        // 车主点击「允许」授权 -> 自动回调路径 A 执行 am start --display 15 嵌入画中画！
        shizukuGranted = true
        ShizukuPrivilegeClient.simulatePermissionResultForTest(grantResult = PackageManager.PERMISSION_GRANTED)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        assertTrue("授权通过后必须自动将挂起的高德投射进画中画虚拟屏", pipHost.isDisplayingMap())
        assertEquals("cn.carclub.cruise_mod_81", pipHost.currentActiveMapPackage())
        assertTrue(
            "必须通过 UID 2000 执行 am start --display 15 跨屏直投: $executedUid2000Cmds",
            executedUid2000Cmds.any {
                it.contains("am start --display 15") &&
                    it.contains("-n cn.carclub.cruise_mod_81/com.autonavi.auto.MainMapActivity")
            }
        )

        // 3c. 验证 UID 2000 就绪时 navigateTo 同样优先走 am start --display 15 -a VIEW 直投导航 URI，彻底绕过 Permission Denial
        executedUid2000Cmds.clear()
        RustCoreBridge.setKv("apps.default.nav", "cn.carclub.cruise_mod_81")
        val uidNavRes = pipHost.navigateTo("比亚迪总部", 22.688, 114.342, "amap")
        assertTrue(uidNavRes.optBoolean("ok"))
        assertTrue(uidNavRes.optBoolean("uid2000Direct"))
        assertEquals("Shizuku", uidNavRes.optString("channel"))
        assertTrue(
            executedUid2000Cmds.any {
                it.startsWith("am start --display 15") &&
                    it.contains("-a android.intent.action.VIEW") &&
                    it.contains("-p cn.carclub.cruise_mod_81")
            }
        )

        // 4. 验证画中画左下角「🗺️ 选择高德/地图」第二悬浮按钮区域同样不穿透给底层地图
        val touchCtrl = TouchPassThroughController()
        touchCtrl.updateMapHoleRect(20, 56, 1080, 776)
        touchCtrl.updatePipSecondaryActionRectFromCss(16f, 340f, 152f, 374f, density = 2.0f) // px: [32,304) x [680,748)
        assertFalse(
            "左下角选地图按钮区域严禁穿透给底层地图，须留给 WebView 打开选包浮层",
            touchCtrl.shouldPassThroughToMap(120f, 700f, isMapDisplaying = true)
        )
        assertTrue("地图中心正常穿透", touchCtrl.shouldPassThroughToMap(520f, 400f, isMapDisplaying = true))

        surface.release()
    }

    @Test
    fun testP0PipColdStartLocalAdbWorkerHandshakeAndUnprivilegedAutoPipNeverKicksUserOutOfDesktop() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val shadowPm = Shadows.shadowOf(context.packageManager)
        val shadowApp = Shadows.shadowOf(app)
        while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }

        val amapPkg = "com.autonavi.amapauto8"
        registerMapApp(
            shadowPm = shadowPm,
            pkg = amapPkg,
            actName = "com.autonavi.auto.MainMapActivity",
            label = "高德地图共存版",
            isSystemApp = false,
            hasLauncherCategory = true,
            versionName = "8.1.0"
        )
        RustCoreBridge.setKv("apps.default.nav", amapPkg)

        val pipHost = PipDisplayHost(
            context = context,
            sdkInt = 29,
            virtualDisplayFactory = { _, _, _, _, _ ->
                object : ManagedVirtualDisplay {
                    override val displayId: Int = 18
                    override fun resize(widthPx: Int, heightPx: Int, densityDpi: Int) {}
                    override fun release() {}
                }
            },
            surfaceValidityChecker = { true }
        )
        val surface = Surface(android.graphics.SurfaceTexture(18))
        pipHost.attachReadySurface(surface, 1200, 720)

        var adbProbeCount = 0
        var adbVerifyCount = 0
        val workerThreadsSeen = java.util.concurrent.CopyOnWriteArrayList<String>()
        val executedAdbCmds = java.util.concurrent.CopyOnWriteArrayList<String>()
        val blockWorkerLatch = java.util.concurrent.CountDownLatch(1)
        val workerDoneLatch = java.util.concurrent.CountDownLatch(1)
        Uid2000PrivilegeEngine.localAdbProberForTest = {
            adbProbeCount++
            workerThreadsSeen.add(Thread.currentThread().name)
            true
        }
        Uid2000PrivilegeEngine.localAdbAuthVerifierForTest = {
            adbVerifyCount++
            workerThreadsSeen.add(Thread.currentThread().name)
            """{"ok":true,"mode":"local_adb","verified":true}"""
        }
        Uid2000PrivilegeEngine.localAdbExecutorForTest = { cmd, _, _ ->
            blockWorkerLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)
            executedAdbCmds.add(cmd)
            workerDoneLatch.countDown()
            """{"ok":true,"mode":"local_adb","exitCode":0,"output":"Starting: Intent { ... }"}"""
        }

        // 模拟 Android 10 普通应用 u0a157 调用 setLaunchDisplayId(18) 必抛 Permission Denial SecurityException
        val fullscreenLaunched = mutableListOf<Intent>()
        pipHost.displayActivityStarterForTest = { intent, options ->
            if (options != null) {
                throw SecurityException("Permission Denial: launchDisplayId=18 not permitted for u0a157")
            } else {
                fullscreenLaunched.add(intent)
                context.startActivity(intent)
            }
        }

        try {
            // ==================== 场景 0：出厂默认关闭 nav.auto_pip，且点击高德一律走干净标准全屏 startActivity 解耦画中画 ====================
            assertEquals("false", RustCoreBridge.getKv("nav.auto_pip", "true"))
            val rawBridge = BydRawBridge(context).apply { initialize() }
            val bridge = CarOSNativeBridge(context, rawBridge, { pipHost }, NoopEmitter())
            try {
                val dashTok = bridge.issueHostPluginContext("__dashboard__")
                val bootBridgeRes = JSONObject(bridge.pipOpenFor(dashTok, "amap"))
                assertFalse("nav.auto_pip 默认为 false 时开机 3s 自动调用必须安全返回 false", bootBridgeRes.optBoolean("ok", true))
                assertTrue(bootBridgeRes.optBoolean("autoPipDisabled", false))
                assertEquals("nav.auto_pip 关闭时开机绝不得创建任何 VirtualDisplay", 0, pipHost.virtualDisplayCreateCount)

                // 用户在应用抽屉或桌面点击高德地图 -> launchApp 一律走干净标准全屏 startActivity，绝不劫持进 pipHost
                assertTrue(AppCatalogHelper.launchApp(context, pipHost, amapPkg))
                assertEquals("应用抽屉点击高德严禁创建画中画 VirtualDisplay", 0, pipHost.virtualDisplayCreateCount)
                val fullStarted = shadowApp.nextStartedActivity
                assertNotNull("点击高德必须直接走标准全屏 startActivity", fullStarted)
                assertEquals(amapPkg, fullStarted.component?.packageName)
            } finally {
                bridge.shutdown()
            }
            while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }

            // ==================== 场景 1 ([P0-PIP-COLD-2])：首装未授权且从未配对本机 ADB，调用 openMapByType ====================
            AndroidKeyStoreAdbSigner.testKeyPairOverride = null
            assertFalse(AndroidKeyStoreAdbSigner.hasExistingIdentity())
            assertFalse(Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = false))

            val bootAutoRes = pipHost.openMapByType("amap")
            assertFalse("首装未授权 openMapByType 不得误报成功", bootAutoRes.optBoolean("ok", true))
            assertTrue("必须标记 privilegeRequired=true 引导连接 Shizuku", bootAutoRes.optBoolean("privilegeRequired", false))
            assertEquals("连接 Shizuku 后即可在桌面内嵌高德画中画", bootAutoRes.optString("error"))
            assertEquals("未配对 KeyStore 时主线程必须 0ms 短路，0 次后台 TCP 探测", 0, adbProbeCount)
            assertFalse("失败后必须立即释放空虚拟屏", pipHost.hasActiveVirtualDisplay())
            assertFalse(pipHost.isDisplayingMap())
            assertTrue("openMapByType 严禁全屏拉起高德将车主踢出迪核桌面", fullscreenLaunched.isEmpty())
            assertNull("ShadowApplication 必须 0 次前台 Activity 跳转", shadowApp.nextStartedActivity)

            // 验证用户显式点击选包面板「画中画启动」(openAppInPip 默认 allowFullscreenFallbackOnDenial=true) 仍优雅降级全屏打开高德
            val explicitRes = pipHost.openAppInPip(amapPkg)
            assertTrue(explicitRes.optBoolean("ok", false))
            assertTrue("用户显式点击启动无特权时应优雅降级全屏打开高德", explicitRes.optBoolean("fallbackFullscreen", false))
            assertEquals(1, fullscreenLaunched.size)
            assertNotNull(shadowApp.nextStartedActivity)
            while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }
            fullscreenLaunched.clear()

            // ==================== 场景 2：纯异步非阻塞 UID 2000 投射（严禁 future.get 阻塞调用线程） ====================
            AndroidKeyStoreAdbSigner.testKeyPairOverride = KeyPairGenerator.getInstance("RSA").apply {
                initialize(2048)
            }.generateKeyPair()
            Uid2000PrivilegeEngine.updateSyncedLocalAdbVerified(false)
            assertTrue(AndroidKeyStoreAdbSigner.hasExistingIdentity())

            // 此时 blockWorkerLatch 尚未释放：若 openMapByType 内部仍存在 future.get 同步阻塞，此处将卡满 2s！
            val coldAdbAutoRes = pipHost.openMapByType("amap")
            assertTrue("openMapByType 必须零等待立即返回而不被后台 UID 2000 命令阻塞: $coldAdbAutoRes", coldAdbAutoRes.optBoolean("ok", false))
            assertTrue(coldAdbAutoRes.optBoolean("uid2000Direct", false))
            assertEquals("LocalADB", coldAdbAutoRes.optString("channel"))
            assertEquals(18, coldAdbAutoRes.optInt("displayId"))
            assertTrue("返回瞬间后台命令仍在锁上挂起，证明调用线程 0 future.get 阻塞", executedAdbCmds.isEmpty())

            // 放行后台工作线程完成握手与 am start --display 18
            blockWorkerLatch.countDown()
            assertTrue("后台工作线程应在异步执行器上完成命令下发", workerDoneLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))

            assertTrue(pipHost.isDisplayingMap())
            assertEquals(amapPkg, pipHost.currentActiveMapPackage())
            assertTrue("必须在后台工作线程发起握手核验", adbVerifyCount >= 1)
            assertTrue(
                "TCP 探测与鉴权握手严禁在 main 主线程执行: $workerThreadsSeen",
                workerThreadsSeen.isNotEmpty() && workerThreadsSeen.all { it != "main" }
            )
            assertTrue(
                "必须执行 am start --display 18 跨屏直投高德: $executedAdbCmds",
                executedAdbCmds.any { it.contains("am start --display 18") && it.contains(amapPkg) }
            )
            assertTrue("走 UID 2000 直投成功时主屏必须 0 次全屏降级跳转", fullscreenLaunched.isEmpty())
            assertNull(shadowApp.nextStartedActivity)
        } finally {
            blockWorkerLatch.countDown()
            surface.release()
        }
    }
}
