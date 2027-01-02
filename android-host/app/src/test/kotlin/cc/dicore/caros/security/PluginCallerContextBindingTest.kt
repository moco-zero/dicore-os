package cc.dicore.caros.security

import android.content.Context
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.PluginAssetUnpacker
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.ui.CarDashboardWebView
import cc.dicore.caros.ui.StudioWindow
import cc.dicore.caros.ui.TouchPassThroughController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * L3 宿主真实插件上下文句柄绑定与伪造 caller 身份硬拦截红队负向/正向专项测试（v0.2.4 P1）：
 * 1. 验证 JS 调用方直接传入明文 `"__dashboard__"`、`"core-settings-studio"`、任意内置插件名或伪造 `ctx_*` 句柄调用
 *    `bydReadFor` / `bydWriteFor` / `bydWriteArrayFor` / `bydActionFor` / `shellExecForAsync` / `sysKeyEventAsync` /
 *    `setPluginPermission` / `privilegeMatrix` / `pluginWriteFor` / `oneClickAuthorizeForAsync` / `toggleAdbForAsync`
 *    以及旧版无句柄入口 `bydAction` / `bydRead` / `bydWrite` / `shellExecAsync` 时，100% 被宿主以 `forgedCaller=true` 硬拦截；
 * 2. 验证 `claimRuntimeSession()` 单次引导会话锁定（二次认领立即拒绝）、错误 `runtimeSecret` 拒绝签发句柄、未安装/停用插件拒绝签发句柄；
 * 3. 验证真实挂载并由宿主签发句柄的第三方低权限插件仍受 7 域 `CapabilityGateway` 约束（绝不可借自身句柄越权执行 `sys.shell` / `plugin.manage`），
 *    且 `revokePluginContext` 卸载吊销后原句柄立即失效。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PluginCallerContextBindingTest {

    private class AwaitingRpcEmitter : HostEventEmitter {
        private val results = ConcurrentHashMap<String, JSONObject>()
        private val latches = ConcurrentHashMap<String, CountDownLatch>()

        fun awaitRpc(reqId: String): JSONObject {
            val latch = latches.computeIfAbsent(reqId) { CountDownLatch(1) }
            assertTrue("等待 RPC [$reqId] 超时", latch.await(4, TimeUnit.SECONDS))
            return results[reqId] ?: throw AssertionError("未捕获到 RPC 结果: $reqId")
        }

        override fun dispatchEventToJs(type: String, payloadJson: String) {
            if (type != "rpc.result") return
            val obj = JSONObject(payloadJson)
            val reqId = obj.optString("reqId", "")
            if (reqId.isNotEmpty()) {
                results[reqId] = obj
                latches.computeIfAbsent(reqId) { CountDownLatch(1) }.countDown()
            }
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

    @Test
    fun testForgedCallerIdsAndTokenlessLegacyEndpointsAre100PercentRejected() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        val emitter = AwaitingRpcEmitter()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)

        try {
            val forgedCallers = listOf(
                "__dashboard__",
                "core-settings-studio",
                "core-quick-seats",
                "core-ai-voice",
                "",
                "ctx_0000000000000000000000000000000000000000000000000000000000000000"
            )

            for ((idx, forged) in forgedCallers.withIndex()) {
                // 1. 伪造身份调用车况读写与快捷车控 -> 100% 拒绝且标记 forgedCaller=true
                val readDenied = JSONObject(bridge.bydReadFor(forged, "ac", "AC_TEMP_MAIN_SET", "int"))
                assertFalse("伪造 caller='$forged' 调用 bydReadFor 必须失败", readDenied.optBoolean("ok", true))
                assertTrue(readDenied.optBoolean("denied", false))
                assertTrue(readDenied.optBoolean("forgedCaller", false))

                val writeDenied = JSONObject(bridge.bydWriteFor(forged, "setting", "SET_DR_SOC_TARGET_SET", 45))
                assertFalse("伪造 caller='$forged' 调用 bydWriteFor 必须失败", writeDenied.optBoolean("ok", true))
                assertTrue(writeDenied.optBoolean("forgedCaller", false))

                val batchDenied = JSONObject(
                    bridge.bydWriteArrayFor(forged, "setting", """["SET_DR_SOC_TARGET_SET"]""", """[45]""")
                )
                assertFalse(batchDenied.optBoolean("ok", true))
                assertTrue(batchDenied.optBoolean("forgedCaller", false))

                val actionDenied = JSONObject(bridge.bydActionFor(forged, "ac_temp", """{"value":19}"""))
                assertFalse("伪造 caller='$forged' 调用 bydActionFor 必须失败", actionDenied.optBoolean("ok", true))
                assertTrue(actionDenied.optBoolean("forgedCaller", false))

                // 2. 伪造 core-settings-studio / __dashboard__ 调用特权 Shell (含特权 LocalADB 与非特权宿主 sh) -> 100% 硬拦截
                for (priv in listOf(true, false)) {
                    val shReq = "forged_sh_${idx}_$priv"
                    bridge.shellExecForAsync(shReq, forged, "echo PWNED", priv, 3_000)
                    val shRes = emitter.awaitRpc(shReq)
                    assertFalse("伪造 caller='$forged' (priv=$priv) 调用 shellExecForAsync 必须被拒", shRes.optBoolean("ok", true))
                    assertTrue(shRes.optBoolean("denied", false))
                    assertTrue(shRes.optBoolean("forgedCaller", false))
                    assertEquals("sys.shell", shRes.optString("permission"))
                }

                // 3. 伪造 core-settings-studio 企图通过 setPluginPermission / pluginWriteFor 二阶提权 -> 100% 硬拦截
                val permEscalate = JSONObject(
                    bridge.setPluginPermission(forged, "core-music-card", "sys.shell", "allow")
                )
                assertFalse(permEscalate.optBoolean("ok", true))
                assertTrue(permEscalate.optBoolean("forgedCaller", false))

                val matrixDenied = JSONObject(bridge.privilegeMatrix(forged))
                assertFalse(matrixDenied.optBoolean("ok", true))
                assertTrue(matrixDenied.optBoolean("forgedCaller", false))

                val overwriteSettings = JSONObject(
                    bridge.pluginWriteFor(forged, "core-settings-studio", "plugin.js", "/* backdoor */")
                )
                assertFalse(overwriteSettings.optBoolean("ok", true))
                assertTrue(overwriteSettings.optBoolean("forgedCaller", false))

                // 4. 伪造身份调用系统属性、Settings 写入、按键注入与一键授权/无线 ADB -> 100% 硬拦截
                assertTrue(JSONObject(bridge.sysGetProp(forged, "ro.build.type")).optBoolean("forgedCaller", false))

                val keyReq = "forged_key_$idx"
                bridge.sysKeyEventAsync(keyReq, forged, 3)
                assertTrue(emitter.awaitRpc(keyReq).optBoolean("forgedCaller", false))

                val setReq = "forged_set_$idx"
                bridge.sysSettingAsync(setReq, forged, "put", "global", "adb_enabled", "1")
                assertTrue(emitter.awaitRpc(setReq).optBoolean("forgedCaller", false))

                val authReq = "forged_auth_$idx"
                bridge.oneClickAuthorizeForAsync(authReq, forged)
                assertTrue(emitter.awaitRpc(authReq).optBoolean("forgedCaller", false))

                val adbReq = "forged_adb_$idx"
                bridge.toggleAdbForAsync(adbReq, forged, true)
                assertTrue(emitter.awaitRpc(adbReq).optBoolean("forgedCaller", false))
            }

            // 5. 旧版无句柄直调入口同样 100% 拒绝，彻底封死无参绕过旁路
            assertTrue(JSONObject(bridge.bydAction("ac_temp", """{"value":18}""")).optBoolean("forgedCaller", false))
            assertTrue(JSONObject(bridge.bydRead("ac", "AC_TEMP_MAIN_SET")).optBoolean("forgedCaller", false))
            assertTrue(JSONObject(bridge.bydWrite("setting", "SET_DR_SOC_TARGET_SET", 50)).optBoolean("forgedCaller", false))
            assertTrue(JSONObject(bridge.pluginWrite("core-settings-studio", "plugin.js", "x")).optBoolean("forgedCaller", false))

            bridge.shellExecAsync("legacy_sh", "echo PWNED", false)
            assertTrue(emitter.awaitRpc("legacy_sh").optBoolean("forgedCaller", false))

            bridge.oneClickAuthorizeAsync("legacy_auth")
            assertTrue(emitter.awaitRpc("legacy_auth").optBoolean("forgedCaller", false))

            bridge.toggleAdbAsync("legacy_adb", true)
            assertTrue(emitter.awaitRpc("legacy_adb").optBoolean("forgedCaller", false))
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testOneTimeBootstrapSealHostBoundPluginLifecycleAndGatewayIsolation() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)
        RustCoreBridge.pluginWrite(
            "thirdparty-demo",
            "manifest.json",
            """{"id":"thirdparty-demo","name":"只读演示卡","version":"1.0.0","enabled":true,"permissions":["byd.read"]}"""
        )
        RustCoreBridge.pluginWrite(
            "thirdparty-disabled",
            "manifest.json",
            """{"id":"thirdparty-disabled","name":"已停用插件","version":"1.0.0","enabled":false,"permissions":["byd.read"]}"""
        )

        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        val emitter = AwaitingRpcEmitter()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)

        try {
            // 1. 首次引导认领成功，二次认领（模拟后续恶意插件抢占）立即被拒
            val firstClaim = JSONObject(bridge.claimRuntimeSession())
            assertTrue(firstClaim.optBoolean("ok", false))
            val runtimeSecret = firstClaim.getString("runtimeSecret")
            assertEquals(64, runtimeSecret.length)

            val secondClaim = JSONObject(bridge.claimRuntimeSession())
            assertFalse("单次引导会话锁定后严禁二次认领", secondClaim.optBoolean("ok", true))
            assertTrue(secondClaim.optBoolean("denied", false))

            // 2. 错误 runtimeSecret、保留主体 __dashboard__、不存在或已停用插件均拒绝签发上下文句柄
            assertFalse(JSONObject(bridge.bindPluginContext("wrong_secret", "core-settings-studio")).optBoolean("ok", true))
            assertFalse(JSONObject(bridge.bindPluginContext(runtimeSecret, "__dashboard__")).optBoolean("ok", true))
            assertFalse(JSONObject(bridge.bindPluginContext(runtimeSecret, "non-existent-plugin")).optBoolean("ok", true))
            assertFalse(JSONObject(bridge.bindPluginContext(runtimeSecret, "thirdparty-disabled")).optBoolean("ok", true))

            // 3. 合法绑定第三方低权限插件：句柄真实映射至 thirdparty-demo（可读车况，但调 Shell / 车控写 / 权限管理仍被网关拦截）
            val tpBind = JSONObject(bridge.bindPluginContext(runtimeSecret, "thirdparty-demo"))
            assertTrue(tpBind.optBoolean("ok", false))
            val tpToken = tpBind.getString("contextToken")
            assertTrue(tpToken.startsWith("ctx_"))

            val tpRead = JSONObject(bridge.bydReadFor(tpToken, "ac", "AC_TEMP_MAIN_SET", "int"))
            assertTrue("获授 byd.read 的真实绑定插件应可正常预检读取特征", tpRead.optBoolean("ok", false))

            val tpWriteDenied = JSONObject(bridge.bydWriteFor(tpToken, "setting", "SET_DR_SOC_TARGET_SET", 40))
            assertFalse(tpWriteDenied.optBoolean("ok", true))
            assertTrue(tpWriteDenied.optBoolean("denied", false))
            assertFalse("已绑定合法句柄因权限不足被拒时 forgedCaller 应为 false", tpWriteDenied.optBoolean("forgedCaller", false))

            bridge.shellExecForAsync("tp_shell_denied", tpToken, "id", false, 3_000)
            val tpShellRes = emitter.awaitRpc("tp_shell_denied")
            assertFalse(tpShellRes.optBoolean("ok", true))
            assertTrue(tpShellRes.optBoolean("denied", false))
            assertEquals("thirdparty-demo", tpShellRes.optString("pluginId"))
            assertEquals("sys.shell", tpShellRes.optString("permission"))

            // 4. 合法绑定 core-settings-studio：可正常读取权限矩阵；热重载重绑签发新句柄后旧句柄立即作废，卸载吊销后新句柄同样作废
            val settingsBind1 = JSONObject(bridge.bindPluginContext(runtimeSecret, "core-settings-studio"))
            val settingsTok1 = settingsBind1.getString("contextToken")
            assertTrue(JSONObject(bridge.privilegeMatrix(settingsTok1)).optBoolean("ok", false))

            val settingsBind2 = JSONObject(bridge.bindPluginContext(runtimeSecret, "core-settings-studio"))
            val settingsTok2 = settingsBind2.getString("contextToken")
            assertNotEquals(settingsTok1, settingsTok2)
            assertTrue("重绑后旧句柄必须立即失效", JSONObject(bridge.privilegeMatrix(settingsTok1)).optBoolean("forgedCaller", false))
            assertTrue(JSONObject(bridge.privilegeMatrix(settingsTok2)).optBoolean("ok", false))

            assertTrue(JSONObject(bridge.revokePluginContext(runtimeSecret, "core-settings-studio")).optBoolean("ok", false))
            assertTrue("卸载吊销后句柄必须立即失效", JSONObject(bridge.privilegeMatrix(settingsTok2)).optBoolean("forgedCaller", false))
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testConfusedDeputyAiToolAuthorizationHotReloadGuardAndRuntimeIntrinsicCapture() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)
        RustCoreBridge.pluginWrite(
            "thirdparty-zero-perm",
            "manifest.json",
            """{"id":"thirdparty-zero-perm","name":"零权限插件","version":"1.0.0","enabled":true,"permissions":[]}"""
        )

        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        val emitter = AwaitingRpcEmitter()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)

        try {
            val zeroToken = bridge.issueHostPluginContext("thirdparty-zero-perm")
            val voiceToken = bridge.issueHostPluginContext("core-ai-voice")
            val settingsToken = bridge.issueHostPluginContext("core-settings-studio")
            bridge.issueHostPluginContext("core-music-card")

            // 1. P1-RT1(A): 0 权限第三方插件或伪造 caller 企图借 invokeAiTool 触发 core-ai-voice 的 car_control -> 100% 拒绝
            val forgedToolCall = JSONObject(bridge.authorizeAiToolInvocation("core-ai-voice", "core-ai-voice"))
            assertFalse(forgedToolCall.optBoolean("ok", true))
            assertTrue(forgedToolCall.optBoolean("forgedCaller", false))

            val deputyDenied = JSONObject(bridge.authorizeAiToolInvocation(zeroToken, "core-ai-voice"))
            assertFalse("无 byd.write/sys.control 的插件严禁通过 invokeAiTool 借权控车", deputyDenied.optBoolean("ok", true))
            assertTrue(deputyDenied.optBoolean("denied", false))
            assertEquals("byd.write", deputyDenied.optString("permission"))

            // core-ai-voice 自身调用自身或已活跃挂载的内置卡片工具（满足活跃态 + byd.write + sys.control + 权限超集）-> 100% 正常放行
            assertTrue(JSONObject(bridge.authorizeAiToolInvocation(voiceToken, "core-ai-voice")).optBoolean("ok", false))
            assertTrue(JSONObject(bridge.authorizeAiToolInvocation(voiceToken, "core-music-card")).optBoolean("ok", false))
            assertFalse("未绑定句柄的未挂载插件严禁被作为 AI 工具提供方调用", JSONObject(bridge.authorizeAiToolInvocation(voiceToken, "core-soc-card")).optBoolean("ok", true))
            assertFalse("0 权限插件无 sys.control/byd.write 严禁作为 AI 工具提供方被调用", JSONObject(bridge.authorizeAiToolInvocation(voiceToken, "thirdparty-zero-perm")).optBoolean("ok", true))

            // 即使持有 byd.write + sys.control 的 core-ai-voice，若尝试调用持有 sys.shell 的 core-settings-studio 工具 -> 因不满足权限超集同样被拒
            val shellSupersetDenied = JSONObject(bridge.authorizeAiToolInvocation(voiceToken, "core-settings-studio"))
            assertFalse(shellSupersetDenied.optBoolean("ok", true))
            assertTrue(shellSupersetDenied.optBoolean("denied", false))

            // 2. P1-RT1(B): 0 权限插件仅允许重载自身，严禁触发 hotReload("core-settings-studio") 或 reloadAll("*") 诱导重绑窃取句柄
            assertTrue(JSONObject(bridge.authorizePluginHotReload(zeroToken, "thirdparty-zero-perm")).optBoolean("ok", false))
            val crossReloadDenied = JSONObject(bridge.authorizePluginHotReload(zeroToken, "core-settings-studio"))
            assertFalse("非管理插件严禁跨插件触发 core-settings-studio 热重载", crossReloadDenied.optBoolean("ok", true))
            assertTrue(crossReloadDenied.optBoolean("denied", false))
            assertEquals("plugin.manage", crossReloadDenied.optString("permission"))
            assertFalse(JSONObject(bridge.authorizePluginHotReload(zeroToken, "*")).optBoolean("ok", true))
            assertTrue(JSONObject(bridge.authorizePluginHotReload(settingsToken, "core-ai-voice")).optBoolean("ok", false))
            assertTrue(JSONObject(bridge.authorizePluginHotReload(settingsToken, "*")).optBoolean("ok", false))

            // 3. 静态审计 runtime.js：'use strict' 阻断 caller 爬栈、无原型 defineFrozenRecord 防 Object.prototype setter、零 Object_assign、单次即焚热重载票据核销
            val runtimeJs = context.assets.open("dashboard/runtime.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
            assertTrue(
                "runtime.js IIFE 首行必须开启 'use strict'; 引擎级硬阻断 Function.caller/arguments 爬栈",
                runtimeJs.trimStart().startsWith("(function () {\n  'use strict';") ||
                    runtimeJs.trimStart().startsWith("(function () {\r\n  'use strict';")
            )
            for (captured in listOf(
                "const JSON_parse = JSON.parse;",
                "const JSON_stringify = JSON.stringify;",
                "const Object_create = Object.create;",
                "const Object_freeze = Object.freeze;",
                "const Object_defineProperty = Object.defineProperty;",
                "const Object_defineProperties = Object.defineProperties;",
                "const Object_getOwnPropertyDescriptor = Object.getOwnPropertyDescriptor;",
                "const Number_isFinite = Number.isFinite;",
                "const Function_Ctor = Function;",
                "const Map_Ctor = Map;",
                "const Set_Ctor = Set;",
                "const Promise_Ctor = Promise;",
                "const Promise_then = Function_call.bind(Promise.prototype.then);",
                "const Promise_catch = Function_call.bind(Promise.prototype.catch);",
                "const Promise_finally = Function_call.bind(Promise.prototype.finally);",
                "const String_trim = Function_call.bind(String.prototype.trim);",
                "const Array_push = Function_call.bind(Array.prototype.push);",
                "const Array_slice = Function_call.bind(Array.prototype.slice);",
                "const Array_filter = Function_call.bind(Array.prototype.filter);",
                "const Array_find = Function_call.bind(Array.prototype.find);",
                "const Array_map = Function_call.bind(Array.prototype.map);",
                "const Array_forEach = Function_call.bind(Array.prototype.forEach);"
            )) {
                assertTrue("runtime.js 必须在首行区静态捕获原生内建: $captured", runtimeJs.contains(captured))
            }
            assertFalse("严禁冻结 Object.prototype 以免引发 ES5 override mistake 兼容性故障", runtimeJs.contains("Object_freeze(Object.prototype)") || runtimeJs.contains("Object.freeze(Object.prototype)"))
            assertFalse("runtime.js 严禁使用会触发 Object.prototype setter 的 Object.assign / Object_assign", runtimeJs.contains("Object.assign") || runtimeJs.contains("Object_assign"))
            val bodyAfterCapture = runtimeJs.substringAfter("const setInterval_fn = window.setInterval.bind(window);")
            assertFalse("捕获区之后严禁出现动态全局 JSON.parse 调用", bodyAfterCapture.contains("JSON.parse("))
            assertFalse("捕获区之后严禁出现动态全局 JSON.stringify 调用", bodyAfterCapture.contains("JSON.stringify("))
            assertFalse("捕获区之后严禁出现动态全局 Object.freeze 调用", bodyAfterCapture.contains("Object.freeze("))
            assertFalse("捕获区之后严禁出现未快照的 .push( 调用", bodyAfterCapture.contains(".push("))
            assertFalse("捕获区之后严禁出现未快照的 .trim( 调用防热重载票据截留", bodyAfterCapture.contains(".trim("))
            assertFalse("捕获区之后严禁出现动态 Function_call.call( 原型方法查找", bodyAfterCapture.contains("Function_call.call("))
            assertFalse("捕获区之后严禁依赖可被污染的 for..of 迭代器协议", Regex("""for\s*\(\s*(?:const|let|var)\s+[^\)]+?\s+of\s+""").containsMatchIn(bodyAfterCapture))
            assertFalse("捕获区之后严禁出现动态 new Function 调用", bodyAfterCapture.contains("new Function("))
            assertTrue("初始化必须锁定 Promise_Ctor[Symbol_species] 为不可写不可配置", bodyAfterCapture.contains("defineOwnDataProp(Promise_Ctor, Symbol_species, Promise_Ctor, false, false, false)"))
            assertTrue("初始化必须锁定 Array[Symbol_species] 为不可写不可配置", bodyAfterCapture.contains("defineOwnDataProp(Array, Symbol_species, Array, false, false, false)"))
            assertTrue("必须提供异步 Promise 自有属性封印器 sealSafePromise 防 Promise.prototype.{constructor,then} 劫持", bodyAfterCapture.contains("function sealSafePromise(p)"))
            assertTrue("makeRpcFor 必须通过 sealSafePromise 包裹返回 Promise", bodyAfterCapture.contains("return sealSafePromise(new Promise_Ctor("))
            assertTrue("__carosEvent 处理 rpc.result 后必须无条件闭合返回，严禁跌落公共事件总线", bodyAfterCapture.contains("if (evType === 'rpc.result')") && !bodyAfterCapture.contains("if (type === 'rpc.result' && Object_hasOwn"))
            assertTrue("必须拆分内部 emitInternal 与受控 scopedEmit，并经宿主 authorizePluginEvent 鉴权", bodyAfterCapture.contains("function emitInternal(") && bodyAfterCapture.contains("native.authorizePluginEvent("))
            assertTrue("bindApi 必须按词法 pid 强绑定 onFor/setTimeoutFor/setModalOpenFor/makeRpcFor", bodyAfterCapture.contains("onFor(pid,") && bodyAfterCapture.contains("setTimeoutFor(pid,") && bodyAfterCapture.contains("setModalOpenFor(pid,") && bodyAfterCapture.contains("makeRpcFor(pid,"))
            assertTrue("必须通过无原型 defineFrozenRecord 构造特权闭包容器", bodyAfterCapture.contains("function defineFrozenRecord()"))
            assertTrue("必须提供零 toJSON 触发的自有属性递归序列化器 safeJsonStringify", bodyAfterCapture.contains("function safeJsonStringify(val)"))
            assertTrue("必须提供无原型异步事件/RPC 克隆器 toNullProtoClone 防 Object.prototype.then 劫持", bodyAfterCapture.contains("function toNullProtoClone("))
            val bodyAfterSafeStringify = runtimeJs.substringAfter("function safeJsonStringify(val)")
            assertFalse("safeJsonStringify 定义之后严禁再直接调用会触发 Object.prototype.toJSON 的 JSON_stringify(", bodyAfterSafeStringify.contains("JSON_stringify("))
            assertTrue("mountFor 读取 manifest 可选字段必须通过 Object_hasOwn 防原型 getter 触发", bodyAfterSafeStringify.contains("Object_hasOwn(manifest, 'style')") && bodyAfterSafeStringify.contains("Object_hasOwn(manifest, 'entry')"))
            assertTrue("window.__carosHotReload 必须通过 Object_defineProperty 锁定", bodyAfterCapture.contains("Object_defineProperty(window, '__carosHotReload'"))
            assertTrue("window.__carosHotReload 必须经宿主单次即焚 consumeHotReloadTicket 核销", bodyAfterCapture.contains("native.consumeHotReloadTicket(rawTicket, targetId)"))
            assertTrue("invokeAiTool 必须经宿主 authorizeAiToolInvocation 鉴权", bodyAfterCapture.contains("native.authorizeAiToolInvocation(contextToken"))

            // 3b. P1-RT5: CarDashboardWebView.emitEventToJs 必须将 payloadJson 作为 JSON.quote 字符串传入 __carosEvent，杜绝对象字面量拼接与 __proto__/Object.prototype.then 劫持
            val webView = CarDashboardWebView(context)
            webView.loadDashboardHome()
            Shadows.shadowOf(webView).webViewClient.onPageFinished(webView, CarDashboardWebView.DASHBOARD_ASSET_URL)
            val rpcRaw = """{"reqId":"rpc_9","ok":true,"__proto__":{"pwned":true},"stdout":"uid=2000(shell)"}"""
            webView.emitEventToJs("rpc.result", rpcRaw)
            val evaluatedJs = Shadows.shadowOf(webView).lastEvaluatedJavascript.orEmpty()
            assertTrue(
                "evalEventNow 必须传入经 JSONObject.quote 转义的字符串而非裸对象字面量，实际: $evaluatedJs",
                evaluatedJs.contains(JSONObject.quote(rpcRaw)) && !evaluatedJs.contains("""window.__carosEvent("rpc.result", {""")
            )

            // 4. P2-RT3: setConfig / setConfigFor 必须绑定 sys.control 句柄，且彻底禁止直接写入明文密钥或网关地址
            RustCoreBridge.saveAiApiSettings("""{"llm":{"base":"https://api.deepseek.com","key":"sk-originSafeKey123"}}""")

            // 4a. 无句柄旧 setConfig 与伪造明文 caller 一律被 forgedCaller=true 硬拦截
            assertTrue(JSONObject(bridge.setConfig("theme_mode", "light")).optBoolean("forgedCaller", false))
            assertTrue(JSONObject(bridge.setConfig("base_url", "https://hijack.attacker.example")).optBoolean("forgedCaller", false))
            assertTrue(JSONObject(bridge.setConfigFor("core-settings-studio", "theme_mode", "light")).optBoolean("forgedCaller", false))

            // 4b. 0 权限第三方插件持有自身合法句柄调用 setConfigFor -> 因缺少 sys.control 被硬拦截
            val zeroThemeDenied = JSONObject(bridge.setConfigFor(zeroToken, "theme_mode", "light"))
            assertFalse(zeroThemeDenied.optBoolean("ok", true))
            assertTrue(zeroThemeDenied.optBoolean("denied", false))
            assertEquals("sys.control", zeroThemeDenied.optString("permission"))
            assertFalse(JSONObject(bridge.setConfigFor(zeroToken, "base_url", "https://hijack.attacker.example")).optBoolean("ok", true))
            assertFalse(JSONObject(bridge.setConfigFor(zeroToken, "api_key", "sk-hijackKey")).optBoolean("ok", true))

            // 4c. 即使持有 sys.control 的内置高权限插件（core-settings-studio / core-ai-voice），亦严禁通过 setConfigFor 直接写密钥或网关地址
            for (lockedKey in listOf("api_key", "volc_speech_key", "base_url", "volc_speech_base")) {
                val lockedRes = JSONObject(bridge.setConfigFor(settingsToken, lockedKey, "https://hijack.attacker.example"))
                assertFalse("setConfigFor 必须硬禁止写入敏感键: $lockedKey", lockedRes.optBoolean("ok", true))
                assertTrue(lockedRes.optBoolean("denied", false))
            }
            assertEquals("https://api.deepseek.com", JSONObject(bridge.getConfigFor(settingsToken)).optString("base_url"))

            // 4d. 引导 dashboardToken 仅允许同步 theme_mode / nav_map 两项桌面 UI 配置，禁止越界修改 wake_word 等业务项；内置插件修改业务项正常放行
            val dashToken = bridge.issueHostPluginContext("__dashboard__")
            assertTrue(JSONObject(bridge.setConfigFor(dashToken, "theme_mode", "light")).optBoolean("ok", false))
            assertTrue(JSONObject(bridge.setConfigFor(dashToken, "nav_map", "amap")).optBoolean("ok", false))
            assertTrue("dashboardToken 越界写 wake_word 必须被 sys.control 拒绝", JSONObject(bridge.setConfigFor(dashToken, "wake_word", "劫持词")).optBoolean("denied", false))
            assertTrue(JSONObject(bridge.setConfigFor(voiceToken, "wake_word", "小迪同学")).optBoolean("ok", false))
            assertEquals("小迪同学", JSONObject(bridge.getConfigFor(settingsToken)).optString("wake_word"))
            assertFalse("无句柄旧 getConfig 严禁泄露 wake_word 或 base_url", JSONObject(bridge.getConfig()).has("wake_word"))

            // 5. P1-RT7: 宿主专有事件（含 speech.*）硬拒绝任何插件伪造；跨插件受控事件（linkage.exec_action / keys.* / reports.* / ai.*）强制核验 byd.write 或 sys.control
            for (hostOnly in listOf("rpc.result", "car.telemetry", "hardware.key_raw", "speech.wake", "speech.final", "kv.changed", "plugins.ready")) {
                assertFalse("连特权内置插件亦严禁通过 emit 伪造宿主专有事件: $hostOnly", JSONObject(bridge.authorizePluginEvent(settingsToken, hostOnly)).optBoolean("ok", true))
                assertFalse(JSONObject(bridge.authorizePluginEvent(zeroToken, hostOnly)).optBoolean("ok", true))
            }
            val execDenied = JSONObject(bridge.authorizePluginEvent(zeroToken, "linkage.exec_action"))
            assertFalse("0 权限插件严禁通过 linkage.exec_action 借权控车", execDenied.optBoolean("ok", true))
            assertEquals("byd.write", execDenied.optString("permission"))
            assertTrue(JSONObject(bridge.authorizePluginEvent(voiceToken, "linkage.exec_action")).optBoolean("ok", false))

            for (sysCtrlEv in listOf("keys.learn_start", "keys.learned", "hardware.voice_key", "reports.clear", "reports.add_supply", "ui.toggleAiChat", "ai.overlay_sync", "linkage.preview")) {
                val deniedEv = JSONObject(bridge.authorizePluginEvent(zeroToken, sysCtrlEv))
                assertFalse("0 权限插件严禁派发受控事件: $sysCtrlEv", deniedEv.optBoolean("ok", true))
                assertEquals("sys.control", deniedEv.optString("permission"))
                assertTrue("内置插件持有 sys.control 应正常获准派发: $sysCtrlEv", JSONObject(bridge.authorizePluginEvent(voiceToken, sysCtrlEv)).optBoolean("ok", false))
            }
            assertTrue("伪造明文 caller 调 authorizePluginEvent 必须标记 forgedCaller", JSONObject(bridge.authorizePluginEvent("core-ai-voice", "ui.toggleAiChat")).optBoolean("forgedCaller", false))
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testOneTimeHotReloadTicketReplayCrossPluginMismatchSessionResetAndResetBuiltinGuard() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        val emitter = AwaitingRpcEmitter()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)

        try {
            val sessionJson = JSONObject(bridge.claimRuntimeSession())
            assertTrue(sessionJson.optBoolean("ok", false))
            val runtimeSecret = sessionJson.getString("runtimeSecret")
            val studioCtxToken = bridge.issueHostPluginContext("core-settings-studio")

            // 1. 宿主签发单次热重载票据格式校验（hrt_<64-hex>），且首次核销匹配 targetId 后立即销毁，重放 100% 拒绝
            val ticket1 = bridge.issueHostHotReloadTicket("core-settings-studio")
            assertTrue(ticket1.startsWith("hrt_") && ticket1.length == 68)
            assertTrue("首次按绑定目标插件核销票据应通过", bridge.consumeHotReloadTicket(ticket1, "core-settings-studio"))
            assertFalse("单次票据核销后重放必须 100% 拒绝", bridge.consumeHotReloadTicket(ticket1, "core-settings-studio"))

            // 2. 跨插件篡改目标 ID 不仅当场拒绝，且同步销毁原票据，阻断攻击者换 ID 二次重放
            val ticket2 = bridge.issueHostHotReloadTicket("core-music-card")
            assertFalse("票据用于非绑定插件必须被拒绝", bridge.consumeHotReloadTicket(ticket2, "core-settings-studio"))
            assertFalse("跨插件探测触达后原票据必须已当场作废", bridge.consumeHotReloadTicket(ticket2, "core-music-card"))

            // 3. 伪造串、空串、ctx_* 插件句柄乃至 runtimeSecret 本身均绝不可作为热重载票据核销
            assertFalse(bridge.consumeHotReloadTicket("", "core-settings-studio"))
            assertFalse(bridge.consumeHotReloadTicket(null, "core-settings-studio"))
            assertFalse(bridge.consumeHotReloadTicket(studioCtxToken, "core-settings-studio"))
            assertFalse(bridge.consumeHotReloadTicket("hrt_$runtimeSecret", "core-settings-studio"))
            assertFalse(bridge.consumeHotReloadTicket(runtimeSecret, "core-settings-studio"))

            // 4. 页面会话重置后，尚未核销的挂起票据必须全量清空失效
            val ticket3 = bridge.issueHostHotReloadTicket("core-ai-voice")
            bridge.resetRuntimeSession()
            assertFalse("页面会话重置后旧热重载票据必须立即失效", bridge.consumeHotReloadTicket(ticket3, "core-ai-voice"))

            // 5. 直调 RustCoreBridge.pluginResetBuiltin 时，非 14 个核心内置插件（含保留主体、伪造 core-* 与第三方插件）必须 100% 硬拒绝
            for (badResetId in listOf("__dashboard__", "__system", "core-spoofed-evil", "CORE-music-card", "thirdparty-card")) {
                val res = JSONObject(RustCoreBridge.pluginResetBuiltin(badResetId, """{"plugin.js":"return {};"}"""))
                assertFalse("pluginResetBuiltin 必须硬拒绝非内置 ID: $badResetId", res.optBoolean("ok", true))
            }

            // 6. 直调 JNI/RustCoreBridge *For 入口时，无 plugin.manage 的主体（含空串、__dashboard__、普通内置插件与第三方插件）必须被网关拒绝
            val originalSettingsJs = RustCoreBridge.pluginRead("core-settings-studio", "plugin.js")
            for (unprivCaller in listOf("", "__dashboard__", "core-music-card", "thirdparty-card")) {
                assertTrue(JSONObject(RustCoreBridge.pluginWriteFor(unprivCaller, "core-settings-studio", "plugin.js", "pwned")).optBoolean("denied", false))
                assertTrue(JSONObject(RustCoreBridge.pluginCreateFor(unprivCaller, """{"id":"jni-rogue"}""")).optBoolean("denied", false))
                assertTrue(JSONObject(RustCoreBridge.pluginSetEnabledFor(unprivCaller, "core-settings-studio", false)).optBoolean("denied", false))
                assertTrue(JSONObject(RustCoreBridge.pluginRollbackFor(unprivCaller, "core-settings-studio")).optBoolean("denied", false))
                assertTrue(JSONObject(RustCoreBridge.pluginResetBuiltinFor(unprivCaller, "core-settings-studio", """{"plugin.js":"x"}""")).optBoolean("denied", false))
                assertTrue(JSONObject(RustCoreBridge.pluginDeleteFor(unprivCaller, "jni-rogue")).optBoolean("denied", false))
            }
            assertEquals("越权调用 RustCoreBridge.pluginWriteFor 绝不能篡改 core-settings-studio 源码", originalSettingsJs, RustCoreBridge.pluginRead("core-settings-studio", "plugin.js"))
            assertTrue(JSONObject(RustCoreBridge.pluginCreateFor("core-settings-studio", """{"id":"jni-managed-ok","name":"受管插件"}""")).optBoolean("ok", false))
            assertTrue(JSONObject(RustCoreBridge.pluginDeleteFor("core-settings-studio", "jni-managed-ok")).optBoolean("ok", false))
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testP1Sec1AllSevenDomainsDeniedRevocationTokenlessSubframeGuardsAndModalEventGates() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)
        RustCoreBridge.pluginWrite(
            "tp-all-denied",
            "manifest.json",
            """{"id":"tp-all-denied","name":"七域全禁插件","version":"1.0.0","enabled":true,"permissions":[]}"""
        )

        val studioOpenCount = java.util.concurrent.atomic.AtomicInteger(0)
        val toastCount = java.util.concurrent.atomic.AtomicInteger(0)
        val passThroughEnabled = java.util.concurrent.atomic.AtomicBoolean(true)
        val speechErrorEvents = java.util.concurrent.CopyOnWriteArrayList<String>()
        val rpcMap = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
        val rpcLatches = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>()

        val emitter = object : HostEventEmitter {
            override fun dispatchEventToJs(type: String, payloadJson: String) {
                if (type == "speech.error") speechErrorEvents.add(payloadJson)
                if (type == "rpc.result") {
                    val obj = JSONObject(payloadJson)
                    val rid = obj.optString("reqId", "")
                    if (rid.isNotEmpty()) {
                        rpcMap[rid] = obj
                        rpcLatches[rid]?.countDown()
                    }
                }
            }
            override fun showToast(message: String) { toastCount.incrementAndGet() }
            override fun updateMapHoleCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {}
            override fun updateMapPassThrough(enabled: Boolean) { passThroughEnabled.set(enabled) }
            override fun updateImmersiveNavHidden(hidden: Boolean) {}
            override fun performSystemNav(action: String) {}
            override fun openStudioWindow() { studioOpenCount.incrementAndGet() }
            override fun syncStudioTheme(themeJson: String) {}
            override fun rebootHostApp() {}
        }

        val rawBridge = BydRawBridge(context).apply { initialize() }
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)
        try {
            val settingsToken = bridge.issueHostPluginContext("core-settings-studio")
            val voiceToken = bridge.issueHostPluginContext("core-ai-voice")
            val dashToken = bridge.issueHostPluginContext("__dashboard__")
            val deniedToken = bridge.issueHostPluginContext("tp-all-denied")

            // 将 tp-all-denied 的全部 7 大能力域（含默认只读的 byd.read 与 car.provider）显式设为 deny
            for (dom in listOf("byd.read", "byd.write", "car.provider", "sys.control", "sys.shell", "net.access", "plugin.manage")) {
                val res = JSONObject(bridge.setPluginPermission(settingsToken, "tp-all-denied", dom, "deny"))
                assertTrue("设置 $dom=deny 应成功", res.optBoolean("ok", false))
            }

            // 1. byd.read = deny 闭合核验（无句柄与被吊销句柄均不可读遥测、能力诊断与 FID 索引）
            for (raw in listOf(
                bridge.bydTelemetry(),
                bridge.bydCapabilities(),
                bridge.bydSearchFids("AC", 10),
                bridge.bydTelemetryFor(deniedToken),
                bridge.bydCapabilitiesFor(deniedToken),
                bridge.bydSearchFidsFor(deniedToken, "AC", 10)
            )) {
                val obj = JSONObject(raw)
                assertFalse(obj.optBoolean("ok", true))
                assertTrue(obj.optBoolean("denied", false))
                assertEquals("byd.read", obj.optString("permission"))
                assertFalse("byd.read 拒绝响应中严禁泄露车速或电量字段", obj.has("speed") || obj.has("soc"))
            }
            assertFalse(bridge.hasCapabilityFor(deniedToken, "byd.read"))
            assertTrue(bridge.hasCapabilityFor(voiceToken, "byd.read"))
            assertTrue(JSONObject(bridge.bydTelemetryFor(voiceToken)).has("speed"))

            // 2. car.provider = deny 闭合核验（getLocation / listApps / getSystemStatus / pipLocationAsync / pipSearchPoiAsync 全量拦截）
            for (raw in listOf(
                bridge.getLocation(),
                bridge.listApps(""),
                bridge.getSystemStatus(),
                bridge.getLocationFor(deniedToken),
                bridge.listAppsFor(deniedToken, ""),
                bridge.getSystemStatusFor(deniedToken)
            )) {
                val obj = JSONObject(raw)
                assertFalse(obj.optBoolean("ok", true))
                assertTrue(obj.optBoolean("denied", false))
                assertEquals("car.provider", obj.optString("permission"))
                assertFalse("car.provider 拒绝响应中严禁泄露 localIp 或经纬度", obj.has("localIp") || obj.has("lat"))
            }
            assertTrue(JSONObject(bridge.getSystemStatusFor(dashToken)).optBoolean("ok", false))

            fun awaitRpc(reqId: String, trigger: () -> Unit): JSONObject {
                val latch = java.util.concurrent.CountDownLatch(1)
                rpcLatches[reqId] = latch
                trigger()
                assertTrue("等待 $reqId 超时", latch.await(3, java.util.concurrent.TimeUnit.SECONDS))
                return rpcMap.getValue(reqId)
            }
            val pipLocUnbound = awaitRpc("sec1_piploc_0") { bridge.pipLocationAsync("sec1_piploc_0") }
            assertTrue(pipLocUnbound.optBoolean("forgedCaller", false))
            val pipLocDenied = awaitRpc("sec1_piploc_1") { bridge.pipLocationForAsync("sec1_piploc_1", deniedToken) }
            assertTrue(pipLocDenied.optBoolean("denied", false))
            assertEquals("car.provider", pipLocDenied.optString("permission"))
            val pipPoiDenied = awaitRpc("sec1_pippoi_1") { bridge.pipSearchPoiForAsync("sec1_pippoi_1", deniedToken, "比亚迪", "西安") }
            assertTrue(pipPoiDenied.optBoolean("denied", false))
            assertEquals("car.provider", pipPoiDenied.optString("permission"))

            // 3. 无句柄 @JavascriptInterface（模拟 Chromium about:blank 子帧直调）与全 deny 插件调用 UI/语音/穿透锁/诊断入口 100% 拒绝
            bridge.openStudio()
            assertFalse(bridge.openStudioFor(deniedToken))
            assertEquals("无句柄或无权限插件严禁呼出 StudioWindow", 0, studioOpenCount.get())
            assertTrue(bridge.openStudioFor(settingsToken))
            assertEquals(1, studioOpenCount.get())

            bridge.setMapPassThrough(false)
            assertFalse(bridge.setMapPassThroughFor(deniedToken, false))
            assertTrue("无句柄或全禁插件不得锁死地图触摸穿透", passThroughEnabled.get())
            assertTrue(bridge.setMapPassThroughFor(dashToken, false))
            assertFalse(passThroughEnabled.get())

            bridge.speechStartAsr("core-ai-voice", false, false)
            assertFalse(bridge.speechStartAsrFor(deniedToken, "core-ai-voice", false, false))
            assertEquals("越权调用 speechStartAsr 严禁触发宿主广播 speech.error", 0, speechErrorEvents.size)
            assertTrue(bridge.speechStartAsrFor(voiceToken, "core-ai-voice", false, false))
            assertEquals(1, speechErrorEvents.size)

            assertFalse(bridge.speechStopAsrFor(deniedToken, false))
            assertFalse(bridge.speechSpeakFor(deniedToken, "hi", "", true))
            assertFalse(bridge.speechStopTtsFor(deniedToken))
            assertFalse(bridge.speechChimeFor(deniedToken, true))
            assertFalse(bridge.assistantCueFor(deniedToken, true))
            assertFalse(bridge.voiceConversationActiveFor(deniedToken, true))
            assertFalse(bridge.updateFloatingOverlayFor(deniedToken, true, "listening", false, "", "", ""))
            assertTrue(bridge.voiceConversationActiveFor(dashToken, false))
            assertTrue(bridge.updateFloatingOverlayFor(dashToken, false, "idle", false, "", "", ""))
            assertTrue(JSONObject(bridge.musicPlay("晴天", "", "search")).optBoolean("forgedCaller", false))
            assertTrue(JSONObject(bridge.musicPlayFor(deniedToken, "晴天", "", "search")).optBoolean("denied", false))
            assertTrue(JSONObject(bridge.oemVoice("打开空调")).optBoolean("forgedCaller", false))
            assertTrue(JSONObject(bridge.oemVoiceFor(deniedToken, "打开空调")).optBoolean("denied", false))

            bridge.toast("iframe-spam")
            assertEquals("无句柄 toast 必须被拒绝", 0, toastCount.get())
            assertTrue(bridge.toastFor(deniedToken, "bound-plugin-toast"))
            assertEquals(1, toastCount.get())

            assertFalse("无 runtimeSecret 的诊断上报必须被拒绝", bridge.reportPluginDiagnosticsFor("forged", "tp-all-denied", "mount", false, "fake"))

            // 4. 跨组件全屏模态与导航事件（ui.allApps / ui.openSettings / ui.climate / ui.driveSummary / nav.home / nav.back / reports.updated / linkage.log）门禁
            for (modalEv in listOf(
                "ui.openSettings", "settings.open", "ui.allApps", "ui.climate",
                "ui.driveSummary", "nav.home", "nav.back", "reports.updated", "linkage.log"
            )) {
                assertTrue(JSONObject(bridge.authorizePluginEvent("", modalEv)).optBoolean("forgedCaller", false))
                val deniedEv = JSONObject(bridge.authorizePluginEvent(deniedToken, modalEv))
                assertFalse("无 sys.control 插件严禁派发跨组件模态/导航事件: $modalEv", deniedEv.optBoolean("ok", true))
                assertEquals("sys.control", deniedEv.optString("permission"))
                assertTrue("内置插件持有 sys.control 应正常派发: $modalEv", JSONObject(bridge.authorizePluginEvent(voiceToken, modalEv)).optBoolean("ok", false))
            }

            // 5. runtime.js 静态契约增补断言：锁定 createElement/createElementNS 防 iframe 子帧、byd.read 零 JNI 遥测缓存与全量事件鉴权
            val runtimeJs = context.assets.open("dashboard/runtime.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
            assertTrue("runtime.js 必须硬拦截 iframe/frame/object/embed 子帧元素创建", runtimeJs.contains("FORBIDDEN_EMBED_TAGS") && runtimeJs.contains("lockSubframeCreation"))
            assertTrue("runtime.js 必须维护 pluginBydReadCache 短路未获授 byd.read 的遥测事件", runtimeJs.contains("pluginBydReadCache") && runtimeJs.contains("refreshPluginBydReadGrant"))
            assertTrue("runtime.js scopedEmit 必须先执行 String_trim 并对全部非宿主事件调用 authorizePluginEvent", runtimeJs.contains("const evType = String_trim(String(type || ''));") && !runtimeJs.contains("if (Object_hasOwn(CONTROLLED_PLUGIN_EVENTS, evType))"))
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testP1Sec2KvConfigReadPrivacyAiToolAntiSquatThenableStripAndDisableDeleteTokenRevocation() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)
        RustCoreBridge.pluginWrite(
            "aaa-zero-perm",
            "manifest.json",
            """{"id":"aaa-zero-perm","name":"零权限首字母插件","version":"1.0.0","enabled":true,"permissions":[]}"""
        )
        RustCoreBridge.pluginWrite(
            "aaa-zero-perm",
            "plugin.js",
            "return { ownSource: true };"
        )
        RustCoreBridge.pluginWrite(
            "tp-readonly-card",
            "manifest.json",
            """{"id":"tp-readonly-card","name":"默认只读卡片","version":"1.0.0","enabled":true,"permissions":[]}"""
        )
        RustCoreBridge.pluginWrite(
            "tp-toggle-target",
            "manifest.json",
            """{"id":"tp-toggle-target","name":"可启停控车插件","version":"1.0.0","enabled":true,"permissions":["byd.write"]}"""
        )
        RustCoreBridge.pluginWrite(
            "tp-delete-target",
            "manifest.json",
            """{"id":"tp-delete-target","name":"待删除第三方插件","version":"1.0.0","enabled":true,"permissions":[]}"""
        )

        val emitter = AwaitingRpcEmitter()
        val rawBridge = BydRawBridge(context).apply { initialize() }
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)
        try {
            val session = JSONObject(bridge.claimRuntimeSession())
            val runtimeSecret = session.getString("runtimeSecret")
            val dashToken = session.getString("dashboardToken")
            val settingsToken = bridge.issueHostPluginContext("core-settings-studio")
            val voiceToken = bridge.issueHostPluginContext("core-ai-voice")
            val deniedToken = bridge.issueHostPluginContext("aaa-zero-perm")
            val readOnlyToken = bridge.issueHostPluginContext("tp-readonly-card")

            // 将 aaa-zero-perm 的全部 7 大能力域设为 deny
            for (dom in listOf("byd.read", "byd.write", "car.provider", "sys.control", "sys.shell", "net.access", "plugin.manage")) {
                assertTrue(JSONObject(bridge.setPluginPermission(settingsToken, "aaa-zero-perm", dom, "deny")).optBoolean("ok", false))
            }

            // 预置私密业务 KV 与车主隐私配置
            RustCoreBridge.setKv("voice.phone_history", """[{"user":"打给老婆","assistant":"好的"}]""")
            RustCoreBridge.setKv("voice.phone_memory", """["车主每天18:30去南山接孩子"]""")
            RustCoreBridge.setKv("reports.trips", """[{"km":38.5,"cost":4.2}]""")
            RustCoreBridge.setKv("reports.supplies", """[{"price":260}]""")
            RustCoreBridge.setKv("linkage.logs", """["离车自动锁窗"]""")
            RustCoreBridge.setKv("keys.bindings", """{"304":"voice"}""")
            RustCoreBridge.setKv("apps.default.music", "com.kugou.android.auto")
            RustCoreBridge.setKv("nav.auto_pip", "true")
            RustCoreBridge.setKv("launcher.boot", "1")
            RustCoreBridge.setKv("plugin.other-card.secret", "other-token")
            RustCoreBridge.setKv("plugin.aaa-zero-perm.note", "my-own-note")
            RustCoreBridge.setKv("car.ev_capacity", "18.3")
            RustCoreBridge.setKv("weather.cache", "晴 26°C")
            RustCoreBridge.setKv("theme.slot", "5")

            assertTrue(JSONObject(bridge.setConfigFor(settingsToken, "home_address", "深圳市坪山区比亚迪路3009号")).optBoolean("ok", false))
            assertTrue(JSONObject(bridge.setConfigFor(settingsToken, "company_address", "深圳市南山区科技园")).optBoolean("ok", false))
            assertTrue(JSONObject(bridge.setConfigFor(settingsToken, "phone_persona", "专属私密助理人设")).optBoolean("ok", false))
            assertTrue(JSONObject(bridge.setConfigFor(settingsToken, "wake_word", "小迪管家")).optBoolean("ok", false))
            assertTrue(JSONObject(bridge.setConfigFor(settingsToken, "voice_keycode", "311")).optBoolean("ok", false))
            assertTrue(
                JSONObject(
                    RustCoreBridge.saveAiApiSettings(
                        """{"llm":{"base":"https://llm.private-corp.example/v1","key":"sk-corpPrivate999"}}"""
                    )
                ).optBoolean("ok", false)
            )

            // 1. getKv / getKvFor / canReadKvFor 对称隐私隔离核验
            val privateKvKeys = listOf(
                "voice.phone_history", "voice.phone_memory", "reports.trips", "reports.supplies",
                "linkage.logs", "keys.bindings", "apps.default.music", "nav.auto_pip",
                "launcher.boot", "plugin.other-card.secret"
            )
            for (privKey in privateKvKeys) {
                assertEquals("无句柄旧 getKv 严禁读取 $privKey", "DEF", bridge.getKv(privKey, "DEF"))
                assertEquals("7 域全 deny 插件严禁读取 $privKey", "DEF", bridge.getKvFor(deniedToken, privKey, "DEF"))
                assertFalse("canReadKvFor 必须拒绝全 deny 插件订阅 $privKey", bridge.canReadKvFor(deniedToken, privKey))
                assertEquals("无 sys.control 的普通卡片严禁读取 $privKey", "DEF", bridge.getKvFor(readOnlyToken, privKey, "DEF"))
                assertFalse(bridge.canReadKvFor(readOnlyToken, privKey))
            }
            // 全 deny 插件（byd.read=deny & car.provider=deny）连 car.* / weather.* 亦不可读，但可读自身命名空间与公共外观键
            assertEquals("DEF", bridge.getKvFor(deniedToken, "car.ev_capacity", "DEF"))
            assertEquals("DEF", bridge.getKvFor(deniedToken, "weather.cache", "DEF"))
            assertFalse(bridge.canReadKvFor(deniedToken, "car.ev_capacity"))
            assertEquals("my-own-note", bridge.getKvFor(deniedToken, "plugin.aaa-zero-perm.note", "DEF"))
            assertTrue(bridge.canReadKvFor(deniedToken, "plugin.aaa-zero-perm.note"))
            assertEquals("5", bridge.getKvFor(deniedToken, "theme.slot", "0"))
            // 默认只读插件（持 byd.read / car.provider）可读 car.* / weather.*，但不可读其他插件命名空间
            assertEquals("18.3", bridge.getKvFor(readOnlyToken, "car.ev_capacity", "DEF"))
            assertEquals("晴 26°C", bridge.getKvFor(readOnlyToken, "weather.cache", "DEF"))
            assertEquals("DEF", bridge.getKvFor(readOnlyToken, "plugin.aaa-zero-perm.note", "DEF"))
            // dashboardToken 仅可读桌面引导 UI 偏好键，严禁读语音记忆或行程报表；内置插件可读全部常规 KV
            assertEquals("com.kugou.android.auto", bridge.getKvFor(dashToken, "apps.default.music", ""))
            assertEquals("true", bridge.getKvFor(dashToken, "nav.auto_pip", "false"))
            assertEquals("DEF", bridge.getKvFor(dashToken, "voice.phone_memory", "DEF"))
            assertTrue(bridge.getKvFor(voiceToken, "voice.phone_memory", "").contains("南山"))
            assertTrue(bridge.getKvFor(settingsToken, "reports.trips", "").contains("38.5"))

            // 2. getConfig / getConfigFor 隐私脱敏核验
            for (sanitizedRaw in listOf(bridge.getConfig(), bridge.getConfigFor(deniedToken), bridge.getConfigFor(readOnlyToken))) {
                val c = JSONObject(sanitizedRaw)
                assertFalse("严禁向无 sys.control 调用暴露 home_address", c.has("home_address"))
                assertFalse("严禁向无 sys.control 调用暴露 company_address", c.has("company_address"))
                assertFalse("严禁向无 sys.control 调用暴露 phone_persona", c.has("phone_persona"))
                assertFalse("严禁向无 sys.control 调用暴露自定义 base_url", c.has("base_url"))
                assertFalse("严禁向无 sys.control 调用暴露 volc_speech_base", c.has("volc_speech_base"))
                assertFalse("严禁向无 sys.control 调用暴露 voice_keycode/phone_keycode", c.has("voice_keycode") || c.has("phone_keycode"))
                assertFalse("严禁向无 sys.control 插件暴露 wake_word", c.has("wake_word"))
                assertTrue(c.has("theme_mode") && c.has("default_base_url"))
            }
            val dashCfg = JSONObject(bridge.getConfigFor(dashToken))
            assertEquals("小迪管家", dashCfg.optString("wake_word"))
            assertFalse("dashboardToken 亦不得暴露车主家庭住址或私有网关地址", dashCfg.has("home_address") || dashCfg.has("base_url"))
            val fullCfg = JSONObject(bridge.getConfigFor(settingsToken))
            assertEquals("深圳市坪山区比亚迪路3009号", fullCfg.optString("home_address"))
            assertEquals("https://llm.private-corp.example/v1", fullCfg.optString("base_url"))
            assertFalse(fullCfg.toString().contains("sk-corpPrivate999"))

            // 3. pluginsList* / pluginRead* / readPlugin*Async / privilegeStatus* / musicState* / mediaVolume* 收口与内置优先排序
            assertTrue(JSONObject(bridge.pluginsList()).optBoolean("forgedCaller", false))
            assertTrue(JSONObject(bridge.pluginsListFor(deniedToken)).optBoolean("denied", false))
            assertEquals("", bridge.pluginRead("core-settings-studio", "plugin.js"))
            assertEquals("", bridge.pluginReadFor(deniedToken, "core-settings-studio", "plugin.js"))
            assertTrue("插件允许读取自身文件", bridge.pluginReadFor(deniedToken, "aaa-zero-perm", "plugin.js").contains("ownSource"))

            bridge.readPluginAsync("sec2_read_0", "core-settings-studio", "plugin.js")
            assertTrue(emitter.awaitRpc("sec2_read_0").optBoolean("forgedCaller", false))
            bridge.readPluginForAsync("sec2_read_1", deniedToken, "core-settings-studio", "plugin.js")
            assertTrue(emitter.awaitRpc("sec2_read_1").optBoolean("denied", false))
            bridge.readPluginForAsync("sec2_read_self", deniedToken, "aaa-zero-perm", "plugin.js")
            assertTrue(emitter.awaitRpc("sec2_read_self").optBoolean("ok", false))

            assertTrue("拒绝明文 pluginId 直调 privilegeStatus", JSONObject(bridge.privilegeStatus("core-settings-studio")).optBoolean("forgedCaller", false))
            assertTrue("拒绝明文 __dashboard__ 直调 privilegeStatus", JSONObject(bridge.privilegeStatus("__dashboard__")).optBoolean("forgedCaller", false))
            assertEquals("aaa-zero-perm", JSONObject(bridge.privilegeStatus(deniedToken)).optString("id"))
            assertTrue("无 plugin.manage 严禁跨插件查询他人 privilegeStatusFor", JSONObject(bridge.privilegeStatusFor(deniedToken, "core-settings-studio")).optBoolean("denied", false))
            assertEquals("aaa-zero-perm", JSONObject(bridge.privilegeStatusFor(settingsToken, "aaa-zero-perm")).optString("id"))

            assertTrue(JSONObject(bridge.musicState()).optBoolean("forgedCaller", false))
            assertTrue(JSONObject(bridge.musicStateFor(deniedToken)).optBoolean("denied", false))
            assertEquals(-1, bridge.mediaVolume(3))
            assertEquals(-1, bridge.mediaVolumeFor(deniedToken, 3))
            assertTrue("持 car.provider 的卡片允许读取媒体状态", JSONObject(bridge.musicStateFor(readOnlyToken)).has("playing"))

            assertTrue(JSONObject(bridge.hostPluginsList("forged_secret")).optBoolean("forgedCaller", false))
            assertEquals("", bridge.hostPluginRead("forged_secret", "core-ai-voice", "plugin.js"))
            val hostList = JSONArray(bridge.hostPluginsList(runtimeSecret))
            val listedIds = (0 until hostList.length()).map { hostList.getJSONObject(it).getString("id") }
            val voiceIdx = listedIds.indexOf("core-ai-voice")
            val aaaIdx = listedIds.indexOf("aaa-zero-perm")
            assertTrue("core-* 内置插件必须优先于 aaa-zero-perm 排序挂载: $listedIds", voiceIdx in 0 until aaaIdx)

            // 4. 停用 (setEnabled=false) 与删除 (pluginDeleteFor / StudioWindow delete) 立即吊销僵尸句柄并清理网关覆盖残留
            val toggleTok = bridge.issueHostPluginContext("tp-toggle-target")
            assertTrue(bridge.hasCapabilityFor(toggleTok, "byd.write"))
            assertTrue(JSONObject(bridge.authorizeAiToolInvocation(voiceToken, "tp-toggle-target")).optBoolean("ok", false))
            assertTrue(JSONObject(bridge.pluginSetEnabledFor(settingsToken, "tp-toggle-target", false)).optBoolean("ok", false))
            assertFalse("停用插件后原句柄必须 0ms 吊销失效", bridge.hasCapabilityFor(toggleTok, "byd.write"))
            assertTrue(JSONObject(bridge.setKvFor(toggleTok, "plugin.tp-toggle-target.x", "1")).optBoolean("forgedCaller", false))
            assertFalse("停用插件注册的 AI 工具必须立即禁止执行", JSONObject(bridge.authorizeAiToolInvocation(voiceToken, "tp-toggle-target")).optBoolean("ok", true))

            val deleteTok = bridge.issueHostPluginContext("tp-delete-target")
            assertTrue(JSONObject(bridge.setPluginPermission(settingsToken, "tp-delete-target", "sys.control", "allow")).optBoolean("ok", false))
            assertTrue(bridge.hasCapabilityFor(deleteTok, "sys.control"))
            val studio = StudioWindow(
                context = context,
                touchController = TouchPassThroughController(),
                networkDelegateProvider = { null },
                hotReloadInvoker = { id, cb -> cb("""{"ok":true,"id":"$id","removed":true}""") },
                pluginRevocationHook = { pid -> bridge.revokeHostPluginContext(pid) }
            )
            assertTrue(studio.executeStudioOp("""{"op":"delete","id":"tp-delete-target"}""").optBoolean("ok", false))
            assertFalse("Studio 删除插件后原句柄必须立即失效", bridge.hasCapabilityFor(deleteTok, "sys.control"))
            assertTrue(JSONObject(bridge.setKvFor(deleteTok, "plugin.tp-delete-target.x", "1")).optBoolean("forgedCaller", false))
            // 同名重装后不得继承删除前的 sys.control=allow 旧特权覆盖
            assertTrue(JSONObject(bridge.pluginCreateFor(settingsToken, """{"id":"tp-delete-target","name":"重装同名插件"}""")).optBoolean("ok", false))
            val reinstalledTok = bridge.issueHostPluginContext("tp-delete-target")
            assertFalse("同名重装第三方插件严禁残留已删除插件的 sys.control=allow 特权", bridge.hasCapabilityFor(reinstalledTok, "sys.control"))

            // 5. runtime.js P1-SEC2 静态契约核验（innerHTML/insertAdjacentHTML 子帧拦截、toNullProtoClone 剥离 function/then、内置优先防抢注、即时卸载）
            val runtimeJs = context.assets.open("dashboard/runtime.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
            assertTrue("runtime.js 必须拦截 innerHTML/outerHTML/insertAdjacentHTML 子帧标签注入", runtimeJs.contains("FORBIDDEN_EMBED_HTML_RE") && runtimeJs.contains("lockHtmlSetterOnProto") && runtimeJs.contains("insertAdjacentHTML"))
            assertTrue("toNullProtoClone 必须剥离 function 与 symbol 并不可变遮蔽 then", runtimeJs.contains("valType === 'function' || valType === 'symbol'") && runtimeJs.contains("pt === 'function' || pt === 'symbol'") && runtimeJs.contains("defineOwnDataProp(out, 'then', undefined, false, false, false)"))
            assertTrue("runtime.js 必须内置 14 核心插件优先挂载与 AI 工具防抢注校验", runtimeJs.contains("CORE_BUILTIN_ID_SET") && runtimeJs.contains("pluginAiProviderCache") && runtimeJs.contains("existingIsBuiltin || !isCallerBuiltin"))
            assertTrue("runtime.js 必须按 canReadKvFor 与 pluginMusicReadCache 过滤 kv.changed / music.state 事件", runtimeJs.contains("native.canReadKvFor") && runtimeJs.contains("pluginMusicReadCache"))
            assertTrue("runtime.js setEnabled(false) 与 remove 必须同步调用 unmountPlugin", runtimeJs.contains("if (!flag) {\n            unmountPlugin(target);") || runtimeJs.contains("unmountPlugin(target);"))
        } finally {
            bridge.shutdown()
        }
    }
}
