package cc.dicore.caros.bridge

import android.content.Context
import android.content.Intent
import cc.dicore.caros.debug.SimDebugReceiver
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.ui.HoleRect
import cc.dicore.caros.ui.TouchPassThroughController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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

        // 1. getConfig / setConfig 密钥脱敏校验
        bridge.setConfig("api_key", "sk-testSecretKeyShouldNotLeak")
        val cfgText = bridge.getConfig()
        val cfg = JSONObject(cfgText)
        assertEquals("https://api.deepseek.com", cfg.optString("base_url"))
        assertTrue(cfg.optBoolean("api_key_set"))
        assertFalse("getConfig 严禁回传明文 API Key", cfgText.contains("sk-testSecretKeyShouldNotLeak"))

        // 2. getKv / setKv 默认主题与横屏策略校验
        assertEquals("5", bridge.getKv("theme.slot", "0"))
        assertEquals("true", bridge.getKv("ui.force_land", "false"))
        bridge.setKv("theme.slot", "9")
        assertEquals("9", bridge.getKv("theme.slot", "5"))

        // 3. bydTelemetry 45+ 标准字段与胎压单位契约校验
        val tel = JSONObject(bridge.bydTelemetry())
        assertEquals(0, tel.optInt("speed", -1))
        assertEquals("P", tel.optString("gear"))
        assertEquals("2.15bar", tel.optString("tyreFL"))
        assertEquals("face", tel.optString("acWindMode"))
        assertTrue("标准遥测字段数必须 >= 45", tel.length() >= 45)

        // 4. pluginsList 解包全部 14 个原版 core-* 内置插件与品牌白名单校验
        val pluginsArr = JSONArray(bridge.pluginsList())
        assertEquals("必须完整解包全部 14 个核心内置插件", 14, pluginsArr.length())
        val unpackedIds = (0 until pluginsArr.length())
            .map { pluginsArr.getJSONObject(it).getString("id") }
            .toSet()
        assertEquals(PluginAssetUnpacker.CORE_BUILTIN_IDS.toSet(), unpackedIds)

        val settingsJs = bridge.pluginRead("core-settings-studio", "plugin.js")
        assertTrue(settingsJs.contains("DiCore / 迪核 CarOS"))
        assertTrue(settingsJs.contains("cc.dicore.caros"))

        val steeringJs = bridge.pluginRead("core-steering-keys", "plugin.js")
        assertTrue(steeringJs.contains("api.launchApp('cc.dicore.caros')"))

        // 5. setMapHoleRect CSS 像素转物理像素与 setMapPassThrough(false) 防穿透锁
        bridge.setMapHoleRect(16f, 40f, 616f, 440f)
        assertEquals(HoleRect(28, 70, 1078, 770), emitter.touchController.mapHoleRectPx)
        assertTrue(emitter.touchController.shouldPassThroughToMap(400f, 300f, isMapDisplaying = true))

        bridge.setMapPassThrough(false)
        assertFalse(emitter.touchController.shouldPassThroughToMap(400f, 300f, isMapDisplaying = true))
    }

    @Test
    fun testSimDebugReceiverPatchesTelemetryAndEnforcesSecurityGuards() {
        val context: Context = RuntimeEnvironment.getApplication()
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        val emitter = RecordingEmitter()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)

        // 1. ADB Shell (UID 2000) 发送 cc.dicore.caros.SIM_STATE JSON 状态补丁
        val adbReceiver = SimDebugReceiver(
            callingUidProvider = { SimDebugReceiver.ADB_SHELL_UID },
            isRealCarHardwareProvider = { false }
        )
        val patchIntent = Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE).apply {
            putExtra("state", """{"speed":88,"gear":"D","soc":92,"tyreFL":"2.38bar"}""")
        }
        adbReceiver.onReceive(context, patchIntent)

        val afterPatch = JSONObject(bridge.bydTelemetry())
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
        assertEquals(20, JSONObject(bridge.bydTelemetry()).optInt("acTemp"))

        // 3. 第三方未知 UID (如 10999) 伪造广播必须被 100% 拒绝
        val untrustedReceiver = SimDebugReceiver(
            callingUidProvider = { 10_999 },
            isRealCarHardwareProvider = { false }
        )
        untrustedReceiver.onReceive(
            context,
            Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE).putExtra("state", """{"speed":299}""")
        )
        assertEquals(88, JSONObject(bridge.bydTelemetry()).optInt("speed"))

        // 4. 真车 BYD SDK 在线环境下必须自动忽略仿真广播
        val realCarReceiver = SimDebugReceiver(
            callingUidProvider = { SimDebugReceiver.ADB_SHELL_UID },
            isRealCarHardwareProvider = { true }
        )
        realCarReceiver.onReceive(
            context,
            Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE).putExtra("state", """{"speed":150}""")
        )
        assertEquals(88, JSONObject(bridge.bydTelemetry()).optInt("speed"))

        // 5. reset 重置恢复默认驻车态
        adbReceiver.onReceive(
            context,
            Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE).putExtra("reset", true)
        )
        val afterReset = JSONObject(bridge.bydTelemetry())
        assertEquals(0, afterReset.optInt("speed"))
        assertEquals("P", afterReset.optString("gear"))
    }
}
