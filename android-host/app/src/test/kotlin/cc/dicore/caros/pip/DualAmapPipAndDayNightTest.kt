package cc.dicore.caros.pip

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.view.Display
import android.view.Surface
import cc.dicore.caros.bridge.AppCatalogHelper
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.ui.HoleRect
import cc.dicore.caros.ui.TouchPassThroughController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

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
        RustCoreBridge.initKernel(useMockSource = true, filesDir = ctx.filesDir.absolutePath)
        AppCatalogHelper.clearIconCache()
        MapDayNightSyncHelper.resetForTest()
    }

    @After
    fun tearDown() {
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

    @Suppress("DEPRECATION")
    private fun registerMapApp(
        shadowPm: org.robolectric.shadows.ShadowPackageManager,
        pkg: String,
        actName: String,
        label: String,
        isSystemApp: Boolean,
        hasLauncherCategory: Boolean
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
}
