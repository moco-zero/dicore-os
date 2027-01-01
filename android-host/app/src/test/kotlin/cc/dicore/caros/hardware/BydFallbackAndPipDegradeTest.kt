package cc.dicore.caros.hardware

import android.content.Context
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.pip.PipCompatibilityPolicy
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.pip.PipRenderMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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
}
