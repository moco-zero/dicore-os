package cc.dicore.caros.adb

import android.content.Context
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.SystemMediaDelegate
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BridgeOperatingMode
import cc.dicore.caros.hardware.BydRawBridge
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [SystemMediaDelegate] 本机 ADB `localAdbReady` 与 `uid2000Ready` 鉴权态拆分及 `toggleWirelessAdb` 配对参数 L3 单元测试。
 *
 * 覆盖契约：
 * 1. `ro.adb.secure=1` 实车 `5555` 端口监听但尚无 `AndroidKeyStore` 密钥身份时，`localAdbReady = true`、`uid2000Ready = false`、`privilegeChannel = "App"`；
 * 2. 已有密钥身份但 `execLocalAdb` 返回 `adb.key_not_trusted` / `adb.enroll_rejected` / `adb.keystore_*` 时，`uid2000Ready` 立即置假，且不被普通 `IO_FAILURE` 误清零；
 * 3. 用户完成配对并执行特权命令成功（或已通过 `CMD_AUTH` 执行返回非零 Shell 退出码）后，`uid2000Ready` 立即恢复为 `true`；
 * 4. `toggleWirelessAdb` 与 `oneClickAuthorize` 交互入口均传入 `allowEnroll = true`，而插件后台 `shellExecFor` 保持 `allowEnroll = false`。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class AdbPrivilegeReadinessAndEnrollTest {

    private lateinit var context: Context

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

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
    }

    @Test
    fun testPortReachableWithoutKeyStoreIdentityDoesNotReportUid2000Ready() {
        // 构造真车反射模式 BydRawBridge，检验 bydGenericReadReady / bydGenericWriteReady 不会因端口监听而假阳
        val realModeBridge = BydRawBridge(
            appContext = context,
            autoServiceProvider = { Any() }
        ).apply { initialize() }
        assertEquals(BridgeOperatingMode.BYD_HARDWARE_REFLECTION, realModeBridge.operatingMode)

        val emitter = CapturingEmitter()
        val delegate = SystemMediaDelegate(
            context = context,
            bydRawBridge = realModeBridge,
            pipHostProvider = { null },
            emitter = emitter,
            isBydDirectProvider = { false },
            localAdbProber = { true },
            adbIdentityChecker = { false }
        )

        val status = JSONObject(delegate.getSystemStatusJson())
        assertTrue("5555 端口连通时 localAdbReady 应为 true", status.getBoolean("localAdbReady"))
        assertEquals("5555", status.getString("adbTcpPort"))
        assertFalse("缺少 KeyStore RSA 身份时 uid2000Ready 必须为 false", status.getBoolean("uid2000Ready"))
        assertEquals("App", status.getString("privilegeChannel"))
        assertFalse(status.getBoolean("bydGenericReadReady"))
        assertFalse(status.getBoolean("bydGenericWriteReady"))

        val privCore = JSONObject(delegate.buildPrivilegeCoreJson())
        assertTrue(privCore.getBoolean("localAdbReady"))
        assertFalse(privCore.getBoolean("uid2000Ready"))
        assertEquals("App", privCore.getString("channel"))
    }

    @Test
    fun testColdStartWithUntrustedKeyInKeyStoreAndPairingCancelEofNeverReportFalsePositive() {
        val rawBridge = BydRawBridge(context, autoServiceProvider = { Any() }).apply { initialize() }
        val emitter = CapturingEmitter()

        var portOpen = true
        var hasIdentity = true
        var adbdTrustsKey = false
        var verifyCallCount = 0

        val coldStartDelegate = SystemMediaDelegate(
            context = context,
            bydRawBridge = rawBridge,
            pipHostProvider = { null },
            emitter = emitter,
            localAdbProber = { portOpen },
            adbIdentityChecker = { hasIdentity },
            localAdbAuthVerifier = {
                verifyCallCount++
                if (adbdTrustsKey) {
                    """{"ok":true,"mode":"local_adb","verified":true}"""
                } else {
                    """{"ok":false,"mode":"local_adb","verified":false,"error_code":"PERMISSION_DENIED","error":"权限拒绝: 插件 'local_adb' 缺少所需能力域 'adb.key_not_trusted'"}"""
                }
            }
        )

        // 1. 冷启动或车机重启后：KeyStore 虽已有旧密钥 (hasIdentity=true) 且 5555 端口开放，但 adbd 未信任该密钥 -> 绝不乐观假阳
        val firstStatus = JSONObject(coldStartDelegate.getSystemStatusJson())
        assertTrue(firstStatus.getBoolean("localAdbReady"))
        assertFalse("冷启动未授信密钥严禁乐观误报 uid2000Ready=true", firstStatus.getBoolean("uid2000Ready"))
        assertEquals("App", firstStatus.getString("privilegeChannel"))
        assertEquals(1, verifyCallCount)

        // 2. REJECTED 状态已缓存，连续轮询状态页不会高频重复发起 TCP 握手
        val secondStatus = JSONObject(coldStartDelegate.getSystemStatusJson())
        assertFalse(secondStatus.getBoolean("uid2000Ready"))
        assertEquals(1, verifyCallCount)

        // 3. 当 adbd 重启（端口短暂离线 portOpen=false 再恢复 portOpen=true）时，状态机重置回 UNKNOWN 并重新完成零弹窗握手核验
        portOpen = false
        val offlineStatus = JSONObject(coldStartDelegate.getSystemStatusJson())
        assertFalse(offlineStatus.getBoolean("localAdbReady"))
        assertFalse(offlineStatus.getBoolean("uid2000Ready"))

        portOpen = true
        adbdTrustsKey = true
        val recoveredStatus = JSONObject(coldStartDelegate.getSystemStatusJson())
        assertTrue(recoveredStatus.getBoolean("localAdbReady"))
        assertTrue("adbd 恢复且零弹窗握手返回 CMD_CNXN 后 uid2000Ready 应置为 true", recoveredStatus.getBoolean("uid2000Ready"))
        assertEquals("LocalADB", recoveredStatus.getString("privilegeChannel"))
        assertEquals(2, verifyCallCount)

        // 4. 首次配对弹窗用户点击“取消/拒绝”导致 adbd EOF：即使 signDigestInfo 已将 hasIdentity 置为 true，
        //    无论是归一层返回 adb.enroll_rejected 还是底层异常返回 IO_FAILURE，status.uid2000Ready 一律保持 false
        var freshHasIdentity = false
        var simulateRawEofIoFailure = false
        val cancelDelegate = SystemMediaDelegate(
            context = context,
            bydRawBridge = rawBridge,
            pipHostProvider = { null },
            emitter = emitter,
            localAdbProber = { true },
            adbIdentityChecker = { freshHasIdentity },
            localAdbExecutor = { _, _, allowEnroll ->
                if (allowEnroll) freshHasIdentity = true // 模拟交互配对阶段已生成 KeyStore 密钥
                if (simulateRawEofIoFailure) {
                    """{"ok":false,"mode":"local_adb","exitCode":-1,"error_code":"IO_FAILURE","error":"unexpected EOF from adbd"}"""
                } else {
                    """{"ok":false,"mode":"local_adb","exitCode":-1,"error_code":"PERMISSION_DENIED","error":"权限拒绝: 插件 'local_adb' 缺少所需能力域 'adb.enroll_rejected'"}"""
                }
            },
            localAdbAuthVerifier = {
                """{"ok":false,"mode":"local_adb","verified":false,"error_code":"PERMISSION_DENIED","error":"adb.key_not_trusted"}"""
            }
        )

        cancelDelegate.oneClickAuthorize("req_cancel_normalized")
        val cancelData1 = emitter.events.last().second.getJSONObject("data")
        assertTrue(freshHasIdentity)
        assertFalse("弹窗点取消 (adb.enroll_rejected) 后 uid2000Ready 严禁反向翻转为 true", cancelData1.getJSONObject("status").getBoolean("uid2000Ready"))

        freshHasIdentity = false
        simulateRawEofIoFailure = true
        val rawEofDelegate = SystemMediaDelegate(
            context = context,
            bydRawBridge = rawBridge,
            pipHostProvider = { null },
            emitter = emitter,
            localAdbProber = { true },
            adbIdentityChecker = { freshHasIdentity },
            localAdbExecutor = { _, _, allowEnroll ->
                if (allowEnroll) freshHasIdentity = true
                """{"ok":false,"mode":"local_adb","exitCode":-1,"error_code":"IO_FAILURE","error":"unexpected EOF"}"""
            },
            localAdbAuthVerifier = {
                """{"ok":false,"mode":"local_adb","verified":false,"error_code":"PERMISSION_DENIED","error":"adb.key_not_trusted"}"""
            }
        )
        rawEofDelegate.oneClickAuthorize("req_cancel_raw_io")
        val cancelData2 = emitter.events.last().second.getJSONObject("data")
        assertFalse("纵使异常返回 IO_FAILURE，未经握手确认的密钥也严禁误报 uid2000Ready=true", cancelData2.getJSONObject("status").getBoolean("uid2000Ready"))
    }

    @Test
    fun testAdbAuthRejectionsFlipUid2000FalseAndAuthenticatedExecRestoresTrue() {
        val rawBridge = BydRawBridge(context, autoServiceProvider = { Any() }).apply { initialize() }
        val emitter = CapturingEmitter()

        var hasIdentity = true
        var adbdTrusted = true
        var nextExecJson = """{"ok":true,"mode":"local_adb","exitCode":0,"output":"AUTH_DONE"}"""
        val recordedCalls = mutableListOf<Triple<String, Int, Boolean>>()

        val delegate = SystemMediaDelegate(
            context = context,
            bydRawBridge = rawBridge,
            pipHostProvider = { null },
            emitter = emitter,
            localAdbProber = { true },
            adbIdentityChecker = { hasIdentity },
            localAdbExecutor = { cmd, timeoutMs, allowEnroll ->
                recordedCalls.add(Triple(cmd, timeoutMs, allowEnroll))
                nextExecJson
            },
            localAdbAuthVerifier = {
                if (adbdTrusted) {
                    """{"ok":true,"mode":"local_adb","verified":true}"""
                } else {
                    """{"ok":false,"mode":"local_adb","verified":false,"error_code":"PERMISSION_DENIED","error":"adb.key_not_trusted"}"""
                }
            }
        )

        // 1. 端口可达 + 已持有持久化 KeyStore 身份 + 零弹窗握手核验通过 -> uid2000Ready 为 true
        val initial = JSONObject(delegate.getSystemStatusJson())
        assertTrue(initial.getBoolean("localAdbReady"))
        assertTrue(initial.getBoolean("uid2000Ready"))
        assertEquals("LocalADB", initial.getString("privilegeChannel"))

        // 2. 使用具备 sys.shell 权限的 core-settings-studio 模拟后台静默执行遭遇 ro.adb.secure=1 密钥未授信 (adb.key_not_trusted)
        adbdTrusted = false
        nextExecJson = JSONObject()
            .put("ok", false)
            .put("mode", "local_adb")
            .put("exitCode", -1)
            .put("error_code", "PERMISSION_DENIED")
            .put("error", "权限拒绝: 插件 'local_adb' 缺少所需能力域 'adb.key_not_trusted'")
            .put("output", "")
            .toString()
        delegate.shellExecFor("req_untrusted", "core-settings-studio", "id", usePrivileged = true, timeoutMs = 4_000)
        assertFalse("插件静默特权执行不得开启 allowEnroll", recordedCalls.last().third)

        val afterUntrusted = JSONObject(delegate.getSystemStatusJson())
        assertTrue("端口依旧在线 localAdbReady=true", afterUntrusted.getBoolean("localAdbReady"))
        assertFalse("密钥未信任后 uid2000Ready 必须翻转为 false", afterUntrusted.getBoolean("uid2000Ready"))
        assertEquals("App", afterUntrusted.getString("privilegeChannel"))

        // 3. 用户点击一键自授权但在车机弹窗点拒绝 (adb.enroll_rejected) -> uid2000Ready 维持 false
        nextExecJson = JSONObject()
            .put("ok", false)
            .put("mode", "local_adb")
            .put("exitCode", -1)
            .put("error_code", "PERMISSION_DENIED")
            .put("error", "权限拒绝: 插件 'local_adb' 缺少所需能力域 'adb.enroll_rejected'")
            .put("output", "")
            .toString()
        delegate.oneClickAuthorize("req_enroll_denied")
        assertTrue("oneClickAuthorize 必须携带 allowEnroll=true", recordedCalls.last().third)
        val deniedPayload = emitter.events.last().second.getJSONObject("data")
        assertFalse(deniedPayload.getJSONObject("status").getBoolean("uid2000Ready"))

        // 4. KeyStore 签名失败 (adb.keystore_sign_failed) 及随后普通网络超时 (IO_FAILURE) 均不得误恢复 uid2000Ready
        nextExecJson = JSONObject()
            .put("ok", false)
            .put("mode", "local_adb")
            .put("exitCode", -1)
            .put("error_code", "PERMISSION_DENIED")
            .put("error", "权限拒绝: 插件 'local_adb' 缺少所需能力域 'adb.keystore_sign_failed'")
            .toString()
        delegate.oneClickAuthorize("req_ks_fail")
        assertFalse(JSONObject(delegate.getSystemStatusJson()).getBoolean("uid2000Ready"))

        nextExecJson = JSONObject()
            .put("ok", false)
            .put("mode", "local_adb")
            .put("exitCode", -1)
            .put("error_code", "IO_FAILURE")
            .put("error", "连接本机 adbd 超时")
            .toString()
        delegate.shellExecFor("req_io_err", "core-settings-studio", "id", usePrivileged = true, timeoutMs = 3_000)
        assertFalse("IO_FAILURE 不得清除前序鉴权拒绝状态", JSONObject(delegate.getSystemStatusJson()).getBoolean("uid2000Ready"))

        // 5. 用户重新点击授权并在车机确认信任 -> 握手与脚本执行成功，uid2000Ready 立即恢复为 true
        hasIdentity = true
        adbdTrusted = true
        nextExecJson = JSONObject()
            .put("ok", true)
            .put("mode", "local_adb")
            .put("exitCode", 0)
            .put("output", "AUTH_DONE")
            .toString()
        delegate.oneClickAuthorize("req_auth_ok")
        val okData = emitter.events.last().second.getJSONObject("data")
        assertTrue(okData.getBoolean("ok"))
        assertTrue("授权成功后内嵌 status.uid2000Ready 必须立即为 true", okData.getJSONObject("status").getBoolean("uid2000Ready"))
        assertEquals("LocalADB", okData.getJSONObject("status").getString("privilegeChannel"))

        // 6. 已通过 CMD_AUTH 握手后若普通 Shell 命令返回非零业务退出码 (如 grep 未命中 exitCode=1)，uid2000Ready 保持 true
        nextExecJson = JSONObject()
            .put("ok", false)
            .put("mode", "local_adb")
            .put("exitCode", 1)
            .put("output", "")
            .put("error", "本机 ADB 命令返回非零退出码 (1)")
            .toString()
        delegate.shellExecFor("req_grep_miss", "core-settings-studio", "grep -q nope /dev/null", usePrivileged = true, timeoutMs = 3_000)
        assertTrue("已完成鉴权的非零业务退出码不应误判为鉴权拒绝", JSONObject(delegate.getSystemStatusJson()).getBoolean("uid2000Ready"))
    }

    @Test
    fun testToggleWirelessAdbInteractiveEntryPassesAllowEnrollTrue() {
        val rawBridge = BydRawBridge(context).apply { initialize() }
        val emitter = CapturingEmitter()
        var hasIdentity = false
        val enrollFlags = mutableListOf<Boolean>()

        val delegate = SystemMediaDelegate(
            context = context,
            bydRawBridge = rawBridge,
            pipHostProvider = { null },
            emitter = emitter,
            localAdbProber = { true },
            adbIdentityChecker = { hasIdentity },
            localAdbExecutor = { _, _, allowEnroll ->
                enrollFlags.add(allowEnroll)
                // 模拟首次交互触发 KeyStore 生成密钥并由用户在弹窗点允许
                if (allowEnroll) {
                    hasIdentity = true
                    """{"ok":true,"mode":"local_adb","exitCode":0,"output":"ADB_ON"}"""
                } else {
                    """{"ok":false,"mode":"local_adb","exitCode":-1,"error_code":"PERMISSION_DENIED","error":"adb.key_not_trusted"}"""
                }
            },
            localAdbAuthVerifier = {
                if (hasIdentity) {
                    """{"ok":true,"mode":"local_adb","verified":true}"""
                } else {
                    """{"ok":false,"mode":"local_adb","verified":false,"error_code":"PERMISSION_DENIED","error":"adb.keystore_identity"}"""
                }
            }
        )

        // 首次配对前 uid2000Ready 为 false
        assertFalse(JSONObject(delegate.getSystemStatusJson()).getBoolean("uid2000Ready"))

        // 用户主动点击开启无线 ADB -> 必须传 allowEnroll = true 触发首次配对并成功置真 uid2000Ready
        delegate.toggleWirelessAdb("req_toggle_on", enable = true)
        assertEquals(listOf(true), enrollFlags)
        val resp = emitter.events.last().second
        assertTrue(resp.getBoolean("ok"))
        val data = resp.getJSONObject("data")
        assertEquals("5555", data.getString("port"))
        assertTrue(data.getJSONObject("status").getBoolean("localAdbReady"))
        assertTrue(data.getJSONObject("status").getBoolean("uid2000Ready"))

        // 关闭无线 ADB 同样走交互式 allowEnroll = true
        delegate.toggleWirelessAdb("req_toggle_off", enable = false)
        assertEquals(listOf(true, true), enrollFlags)
    }
}
