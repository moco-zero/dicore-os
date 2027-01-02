package cc.dicore.caros.security

import android.content.Context
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.PluginAssetUnpacker
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.ui.CarDashboardWebView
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

            // 1. P1-RT1(A): 0 权限第三方插件或伪造 caller 企图借 invokeAiTool 触发 core-ai-voice 的 car_control -> 100% 拒绝
            val forgedToolCall = JSONObject(bridge.authorizeAiToolInvocation("core-ai-voice", "core-ai-voice"))
            assertFalse(forgedToolCall.optBoolean("ok", true))
            assertTrue(forgedToolCall.optBoolean("forgedCaller", false))

            val deputyDenied = JSONObject(bridge.authorizeAiToolInvocation(zeroToken, "core-ai-voice"))
            assertFalse("无 byd.write/sys.control 的插件严禁通过 invokeAiTool 借权控车", deputyDenied.optBoolean("ok", true))
            assertTrue(deputyDenied.optBoolean("denied", false))
            assertEquals("byd.write", deputyDenied.optString("permission"))

            // core-ai-voice 自身调用自身或普通卡片工具（满足 byd.write + sys.control + 权限超集）-> 100% 正常放行
            assertTrue(JSONObject(bridge.authorizeAiToolInvocation(voiceToken, "core-ai-voice")).optBoolean("ok", false))
            assertTrue(JSONObject(bridge.authorizeAiToolInvocation(voiceToken, "core-music-card")).optBoolean("ok", false))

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
            assertEquals("https://api.deepseek.com", JSONObject(bridge.getConfig()).optString("base_url"))

            // 4d. 引导 dashboardToken 仅允许同步 theme_mode / nav_map 两项桌面 UI 配置，禁止越界修改 wake_word 等业务项；内置插件修改业务项正常放行
            val dashToken = bridge.issueHostPluginContext("__dashboard__")
            assertTrue(JSONObject(bridge.setConfigFor(dashToken, "theme_mode", "light")).optBoolean("ok", false))
            assertTrue(JSONObject(bridge.setConfigFor(dashToken, "nav_map", "amap")).optBoolean("ok", false))
            assertTrue("dashboardToken 越界写 wake_word 必须被 sys.control 拒绝", JSONObject(bridge.setConfigFor(dashToken, "wake_word", "劫持词")).optBoolean("denied", false))
            assertTrue(JSONObject(bridge.setConfigFor(voiceToken, "wake_word", "小迪同学")).optBoolean("ok", false))
            assertEquals("小迪同学", JSONObject(bridge.getConfig()).optString("wake_word"))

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
}
