package cc.dicore.caros.security

import android.content.Context
import android.content.Intent
import android.os.Process
import android.provider.Settings
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.SysProviderDelegate
import cc.dicore.caros.debug.SimDebugReceiver
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.ui.StudioWindow
import cc.dicore.caros.ui.TouchPassThroughController
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * L3 风险与测试边界契约回归测试（P3 专项）：
 * 1. 验证 `AndroidManifest.xml` 对 `SimDebugReceiver` 强制绑定 `android.permission.DUMP` 系统级权限，
 *    同时验证 Android 14+ `sentFromUid` 异步广播真实发送方校验与真车硬件锁边界；
 * 2. 验证 `SysProviderDelegate` (`sysSettingAsync` / `sysQueryProviderAsync`) 的 `car.provider` / `sys.control` 鉴权、
 *    `get` 真实读取（兼容 `runtime.js` 传入空串 `value=""`）以及 `put` 只读沙箱占位不篡改系统设置；
 * 3. 验证 `StudioWindow.StudioBridge` (`run` / `steer` / `cancel` / `listen`) 占位项的确定性错误与 `placeholder=true` 回执契约。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class P3RiskBoundaryContractTest {

    private class CapturingEmitter : HostEventEmitter {
        val events = mutableListOf<Pair<String, JSONObject>>()
        override fun dispatchEventToJs(type: String, payloadJson: String) {
            events.add(type to JSONObject(payloadJson))
        }
        override fun showToast(message: String) {}
        override fun updateMapHoleCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {}
        override fun updateMapPassThrough(enabled: Boolean) {}
        override fun updateImmersiveNavHidden(hidden: Boolean) {}
        override fun performSystemNav(action: String) {}
        override fun openStudioWindow() {}
        override fun syncStudioTheme(themeJson: String) {}
        override fun rebootHostApp() {}
    }

    private fun resolveRepoOrHostFile(candidatesFromCwd: List<String>): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val parent = cwd.parentFile ?: cwd
        val grandParent = parent.parentFile ?: parent
        for (rel in candidatesFromCwd) {
            for (base in listOf(cwd, parent, grandParent)) {
                val f = File(base, rel)
                if (f.isFile) return f
            }
        }
        throw AssertionError("未定位到目标文件: $candidatesFromCwd (cwd=${cwd.absolutePath})")
    }

    @Test
    fun testSimDebugReceiverManifestDumpGuardAndSentFromUidAsyncBoundary() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)

        // 1. 静态校验 AndroidManifest.xml 为 SimDebugReceiver 声明了 android.permission.DUMP 系统权限（Android 7~13 异步广播权威防线）
        val manifestText = resolveRepoOrHostFile(
            listOf(
                "src/main/AndroidManifest.xml",
                "app/src/main/AndroidManifest.xml",
                "android-host/app/src/main/AndroidManifest.xml"
            )
        ).readText(Charsets.UTF_8)
        assertTrue(manifestText.contains("""android:name=".debug.SimDebugReceiver""""))
        assertTrue(manifestText.contains("""android:permission="android.permission.DUMP""""))

        // 校验风险登记册文档已入库并完整登记 P3-1 / P3-2 / P3-3
        val riskDoc = resolveRepoOrHostFile(listOf("docs/RISK_AND_TEST_BOUNDARIES.md")).readText(Charsets.UTF_8)
        assertTrue(riskDoc.contains("P3-1"))
        assertTrue(riskDoc.contains("P3-2"))
        assertTrue(riskDoc.contains("P3-3"))

        // 2. 模拟异步广播中 Binder.getCallingUid() 返回宿主自身 Process.myUid()，但 Android 14+ getSentFromUid() 检出不可信第三方 UID (10345) -> 必须硬拦截
        RustCoreBridge.simApplyCommand("reset", "", "")
        val spoofedAsyncReceiver = SimDebugReceiver(
            callingUidProvider = { Process.myUid() },
            isRealCarHardwareProvider = { false },
            sentFromUidProvider = { 10_345 }
        )
        spoofedAsyncReceiver.onReceive(
            context,
            Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE).putExtra("state", """{"speed":199,"gear":"D"}""")
        )
        assertEquals(
            "Android 14+ sentFromUid 检出第三方非特权应用异步广播时必须硬拦截",
            0,
            JSONObject(RustCoreBridge.getBydTelemetry()).optInt("speed")
        )

        // 3. 当 sentFromUid 为 ADB Shell (UID 2000) 时正常放行更新仿真车速
        val legitimateAsyncAdbReceiver = SimDebugReceiver(
            callingUidProvider = { Process.myUid() },
            isRealCarHardwareProvider = { false },
            sentFromUidProvider = { SimDebugReceiver.ADB_SHELL_UID }
        )
        legitimateAsyncAdbReceiver.onReceive(
            context,
            Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE).putExtra("state", """{"speed":76,"gear":"D"}""")
        )
        assertEquals(76, JSONObject(RustCoreBridge.getBydTelemetry()).optInt("speed"))
    }

    @Test
    fun testSysProviderDelegateReadAccuracyAndReadonlyPlaceholderBoundaries() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        Settings.System.putString(context.contentResolver, "screen_brightness", "168")

        val emitter = CapturingEmitter()
        val delegate = SysProviderDelegate(context, emitter)

        // 1. op="get" 即使收到前端 runtime.js 传入的空串 value=""，也必须返回真实 Settings 值 "168" 而非空串
        delegate.handleSysSetting(
            reqId = "get_bright",
            pluginId = "__dashboard__",
            op = "get",
            ns = "system",
            key = "screen_brightness",
            value = ""
        )
        val getResp = emitter.events.last { it.second.optString("reqId") == "get_bright" }.second
        assertTrue(getResp.optBoolean("ok", false))
        assertEquals("168", getResp.optJSONObject("data")?.optString("value"))
        assertFalse(getResp.optJSONObject("data")?.optBoolean("placeholder", true) ?: true)

        // 2. `__dashboard__` 或无 sys.control 的第三方插件调用 op="put" -> 必须被 CapabilityGateway 拒绝
        delegate.handleSysSetting(
            reqId = "put_denied",
            pluginId = "__dashboard__",
            op = "put",
            ns = "system",
            key = "screen_brightness",
            value = "255"
        )
        val deniedPut = emitter.events.last { it.second.optString("reqId") == "put_denied" }.second
        assertFalse(deniedPut.optBoolean("ok", true))
        assertTrue(deniedPut.optBoolean("denied", false))

        // 3. 持有 sys.control 的内置插件调用 op="put" -> 返回显式标注 placeholder=true, persisted=false 的只读占位回包，且绝不篡改真实系统设置
        delegate.handleSysSetting(
            reqId = "put_placeholder",
            pluginId = "core-settings-studio",
            op = "put",
            ns = "system",
            key = "screen_brightness",
            value = "255"
        )
        val putResp = emitter.events.last { it.second.optString("reqId") == "put_placeholder" }.second
        assertTrue(putResp.optBoolean("ok", false))
        assertTrue(putResp.optJSONObject("data")?.optBoolean("placeholder", false) == true)
        assertFalse(putResp.optJSONObject("data")?.optBoolean("persisted", true) ?: true)
        assertEquals(
            "只读占位模式下严禁篡改真实 Settings.System 值",
            "168",
            Settings.System.getString(context.contentResolver, "screen_brightness")
        )

        // 4. queryProvider 需通过 car.provider 鉴权并显式标注 placeholder=true 与空 rows
        delegate.queryProvider("qp_ok", "__dashboard__", "content://com.byd.provider/vehicle")
        val qpResp = emitter.events.last { it.second.optString("reqId") == "qp_ok" }.second
        assertTrue(qpResp.optBoolean("ok", false))
        assertTrue(qpResp.optJSONObject("data")?.optBoolean("placeholder", false) == true)
        assertEquals(0, qpResp.optJSONObject("data")?.optJSONArray("rows")?.length())
    }

    @Test
    fun testStudioBridgeAiRunCancelSteerAndListenPlaceholderBoundaries() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)

        val lastStudioMsg = AtomicReference<Pair<String, JSONObject>?>(null)
        var msgLatch = CountDownLatch(1)

        val studio = StudioWindow(
            context = context,
            touchController = TouchPassThroughController(),
            networkDelegateProvider = { null },
            hotReloadInvoker = { _, cb -> cb("""{"ok":true}""") }
        ).apply {
            studioJsObserverForTest = { type, payloadJson ->
                lastStudioMsg.set(type to JSONObject(payloadJson))
                msgLatch.countDown()
            }
        }

        try {
            val bridge = studio.StudioBridge()

            // 1. 默认官方 DeepSeek 地址未配置 Studio API Key 时调用 run() -> 必须回传 studio.error
            bridge.run("task_no_key", "优化卡片圆角", "[]")
            assertTrue(msgLatch.await(3, TimeUnit.SECONDS))
            val errPair = lastStudioMsg.get()
            assertNotNull(errPair)
            assertEquals("studio.error", errPair!!.first)
            assertEquals("task_no_key", errPair.second.optString("reqId"))

            // 2. cancel() 与 steer() 状态翻转边界
            assertTrue(bridge.steer("task_1", "继续"))
            bridge.cancel()
            assertFalse("调用 cancel() 后 steer() 必须返回 false", bridge.steer("task_1", "继续"))

            // 3. listen() 语音占位边界：返回 false 并即时推送 speech.error
            msgLatch = CountDownLatch(1)
            assertFalse(bridge.listen())
            assertTrue(msgLatch.await(2, TimeUnit.SECONDS))
            assertEquals("speech.error", lastStudioMsg.get()?.first)
        } finally {
            studio.releaseResources()
        }
    }
}
