package cc.dicore.caros.hardware

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.graphics.SurfaceTexture
import android.view.Surface
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.pip.ManagedVirtualDisplay
import cc.dicore.caros.pip.PipCompatibilityPolicy
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.pip.PipRenderMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * L3 Android 宿主组件单元测试：非比亚迪环境反射安全降级与 API 24~34 导航画中画跨代无崩溃测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BydFallbackAndPipDegradeTest {

    @Test
    fun testStandardAndroidWithoutBydClassesFallsBackToRustMockZeroCrash() {
        val context: Context = RuntimeEnvironment.getApplication()
        // 标准 JVM / Robolectric 环境中不存在 android.hardware.bydauto.BYDAutoDeviceManager
        val bridge = BydRawBridge(context)
        val mode = bridge.initialize()

        assertEquals(
            "缺失 bydauto 隐藏类时必须平滑降级至 Rust MockVehicleEngine",
            BridgeOperatingMode.RUST_MOCK_FALLBACK,
            mode
        )
        assertTrue(bridge.lastFallbackReason.contains("ClassNotFoundException"))

        // 连续执行特征轮询不得抛任何异常，并能正常返回有效 JSON 信封
        val tickJson = bridge.pollFeatureOrTickMock(deviceType = 1, featureCode = 0x10010001, deltaMs = 60L)
        assertTrue(tickJson.contains("\"ok\":true"))
    }

    @Test
    fun testSecurityExceptionOnReflectionDegradesGracefully() {
        val context: Context = RuntimeEnvironment.getApplication()
        val bridge = BydRawBridge(context) { _ ->
            throw SecurityException("缺少比亚迪系统平台签名 BYDAUTO_COMMON")
        }

        val mode = bridge.initialize()
        assertEquals(BridgeOperatingMode.RUST_MOCK_FALLBACK, mode)
        assertTrue(bridge.lastFallbackReason.contains("SecurityException"))

        // 验证 FFI 受控 Panic 自检桩在宿主桥接侧同样返回隔离后的结构化错误 JSON
        val isolated = RustCoreBridge.simulatePanicForTest(true)
        assertTrue(isolated.contains("FFI_PANIC_ISOLATED"))
    }

    @Test
    fun testPipPolicyAndHostAcrossApi24To34WithoutCrash() {
        val context: Context = RuntimeEnvironment.getApplication()

        // Android 7.0 / 7.1 (API 24~25, DiLink 2.0) 必须自动降级为一键全屏拉起地图模式
        for (legacySdk in listOf(24, 25)) {
            assertEquals(
                PipRenderMode.FULLSCREEN_INTENT_FALLBACK,
                PipCompatibilityPolicy.resolveMode(legacySdk)
            )
            val legacyHost = PipDisplayHost(context, sdkInt = legacySdk)
            assertEquals(PipRenderMode.FULLSCREEN_INTENT_FALLBACK, legacyHost.activeMode)
            legacyHost.releaseVirtualDisplay()
        }

        // Android 8.0 ~ 14 (API 26~34, DiLink 3.0/4.0/5.0) 默认启用 VirtualDisplay 嵌入画中画，
        // 当传入空/无效 Surface 时同样优雅回退不崩溃
        for (modernSdk in 26..34) {
            assertEquals(
                PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED,
                PipCompatibilityPolicy.resolveMode(modernSdk)
            )
        }
        val modernHost = PipDisplayHost(context, sdkInt = 30)
        assertEquals(PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED, modernHost.activeMode)
        assertEquals(
            PipRenderMode.FULLSCREEN_INTENT_FALLBACK,
            modernHost.bindVirtualDisplaySafe(surface = null, widthPx = 1080, heightPx = 720)
        )
        modernHost.releaseVirtualDisplay()

        // 地图包名选择优先级：高德车机版优先于百度车机版
        assertEquals(
            PipCompatibilityPolicy.AMAP_AUTO_PACKAGE,
            PipCompatibilityPolicy.selectPreferredMapPackage(
                setOf("com.baidu.naviauto", "com.autonavi.amapauto")
            )
        )
    }

    @Test
    fun testPipVirtualDisplayCreatedOnDemandOnlyAndReleasedOnStopAndReparkShortCircuit() {
        val context: Context = RuntimeEnvironment.getApplication()
        var activeFakeDisplays = 0
        val host = PipDisplayHost(
            context = context,
            sdkInt = 30,
            virtualDisplayFactory = { _, _, _, _, _ ->
                activeFakeDisplays++
                object : ManagedVirtualDisplay {
                    override val displayId: Int = 7
                    override fun resize(widthPx: Int, heightPx: Int, densityDpi: Int) {}
                    override fun release() {
                        activeFakeDisplays--
                    }
                }
            },
            surfaceValidityChecker = { true }
        )

        val tex = SurfaceTexture(0)
        val surface = Surface(tex)
        try {
            // 1. 冷启动与 Surface 就绪时，未请求导航前严禁提前创建常驻 60fps VirtualDisplay
            assertFalse(host.hasActiveVirtualDisplay())
            assertEquals(0, host.virtualDisplayCreateCount)
            host.attachReadySurface(surface, widthPx = 1200, heightPx = 720)
            assertFalse("仅 Surface 就绪但未打开地图时必须保持 0 VirtualDisplay", host.hasActiveVirtualDisplay())
            assertEquals(0, host.virtualDisplayCreateCount)

            // 2. 目标地图应用未安装时，openAppInPip 必须直接失败且仍保持 0 VirtualDisplay 创建
            val missingRes = host.openAppInPip("com.uninstalled.navi.auto")
            assertFalse(missingRes.optBoolean("ok", true))
            assertFalse(host.hasActiveVirtualDisplay())
            assertEquals(0, host.virtualDisplayCreateCount)

            // 3. 注册已安装高德车机版后调用 openMapByType("amap") -> 按需精确创建 1 个 VirtualDisplay
            val amapPkg = PipCompatibilityPolicy.AMAP_AUTO_PACKAGE
            val shadowPm = Shadows.shadowOf(context.packageManager)
            val appInfo = ApplicationInfo().apply {
                packageName = amapPkg
                name = "高德地图车机版"
            }
            val actInfo = ActivityInfo().apply {
                packageName = amapPkg
                name = "$amapPkg.MainMapActivity"
                applicationInfo = appInfo
            }
            @Suppress("DEPRECATION")
            shadowPm.addResolveInfoForIntent(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setPackage(amapPkg),
                ResolveInfo().apply { activityInfo = actInfo }
            )

            val openRes = host.openMapByType("amap")
            assertTrue("已安装地图请求画中画时应按需创建虚拟屏并成功拉起", openRes.optBoolean("ok", false))
            assertEquals(7, openRes.optInt("displayId"))
            assertTrue(host.hasActiveVirtualDisplay())
            assertTrue(host.isDisplayingMap())
            assertEquals(1, host.virtualDisplayCreateCount)
            assertEquals(1, activeFakeDisplays)

            // 4. 调用 stopNavigation (pipStop) 后必须立即销毁并释放底层 VirtualDisplay，归零后台 60fps 合成开销
            val stopRes = host.stopNavigation("amap")
            assertTrue(stopRes.optBoolean("ok", false))
            assertTrue(stopRes.optBoolean("released", false))
            assertFalse("pipStop 后必须立即释放 VirtualDisplay", host.hasActiveVirtualDisplay())
            assertFalse(host.isDisplayingMap())
            assertEquals(1, host.virtualDisplayReleaseCount)
            assertEquals(0, activeFakeDisplays)

            // 5. 验证 JVM 镜像侧行驶产生 tripKm > 0 后重新挂回 P 挡同样恢复零推送短路
            RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
            assertNotNull(RustCoreBridge.pollTelemetryIfChanged(force = false))
            RustCoreBridge.simApplyCommand("patch", """{"gear":"D","speed":62,"tripKm":5.3,"tripSeconds":120}""", "")
            assertNotNull("行驶中必须正常推送增量遥测", RustCoreBridge.pollTelemetryIfChanged(force = false))

            // 停车挂回 P 挡：当帧推送一次到达快照，随后即使 tripKm=5.3 且 tripSeconds 递增也必须短路返回 null
            RustCoreBridge.simApplyCommand("patch", """{"gear":"P","speed":0,"tripSeconds":125}""", "")
            val reparkArrival = RustCoreBridge.pollTelemetryIfChanged(force = false)
            assertNotNull("挂回 P 挡首帧必须推送到达态", reparkArrival)
            assertEquals("P", JSONObject(reparkArrival!!.telemetryJson).optString("gear"))

            RustCoreBridge.simApplyCommand("patch", """{"tripSeconds":190}""", "")
            assertNull(
                "行驶后挂回 P 挡静止等待期间，tripSeconds 秒跳必须恢复 null 零推送短路",
                RustCoreBridge.pollTelemetryIfChanged(force = false)
            )
        } finally {
            host.releaseVirtualDisplay()
            surface.release()
            tex.release()
        }
    }
}
