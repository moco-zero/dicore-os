package cc.dicore.caros.security

import android.app.Notification
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.provider.Settings
import cc.dicore.caros.bridge.AppCatalogHelper
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.NetworkAiDelegate
import cc.dicore.caros.bridge.PluginAssetUnpacker
import cc.dicore.caros.bridge.SystemMediaDelegate
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydAutoPoller
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.hardware.BydSignalDecoder
import cc.dicore.caros.service.MediaNotificationService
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
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * L3 Android 宿主安全与零抖动性能单元测试（v0.2.3 SSRF 防护、ZIP 有界流/解包标记、底盘批量写防火墙、媒体通知过滤去重与轮询节流专项）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class BridgeSsrfZipAndMediaHardeningTest {

    private class CapturingRpcEmitter : HostEventEmitter {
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

    @Test
    fun testNetworkHttpFetchBlocksLoopbackAdbAndPrivateLanSsrf() {
        val emitter = CapturingRpcEmitter()
        val delegate = NetworkAiDelegate(
            emitter = emitter,
            dnsResolver = { host ->
                when (host) {
                    "rebind.attacker.example" -> arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 43, 1)))
                    else -> InetAddress.getAllByName(host)
                }
            }
        )

        val ssrfTargets = listOf(
            "http://127.0.0.1:5555/json",
            "http://localhost:8080/v1/models",
            "http://192.168.1.1/router_admin",
            "http://10.0.0.12/internal",
            "http://172.16.10.5/secret",
            "http://169.254.169.254/latest/meta-data",
            "http://0.0.0.0:5555/",
            "http://[::1]:5555/",
            "https://rebind.attacker.example/hook"
        )

        for ((idx, url) in ssrfTargets.withIndex()) {
            val reqId = "ssrf_$idx"
            delegate.httpFetch(reqId, url, "GET", "", "")
            val rpc = emitter.events.lastOrNull { it.first == "rpc.result" && it.second.optString("reqId") == reqId }?.second
            assertNotNull("SSRF 请求必须返回拦截响应: $url", rpc)
            assertFalse("SSRF 请求必须被硬拦截 (ok=false): $url", rpc!!.optBoolean("ok", true))
            assertTrue("错误消息必须指明安全拦截: $url", rpc.optString("error").isNotBlank())
        }
    }

    @Test
    fun testZipBoundedStreamBlocksMemoryBombVersionMarkerShortCircuitsAndBatchWriteFirewall() {
        val context: Context = RuntimeEnvironment.getApplication()
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()

        // 1. 首次解包写入 VERSION_CODE 标记文件，二次冷启动 0ms 直接短路返回 0
        val markerFile = File(File(context.filesDir, "plugins"), PluginAssetUnpacker.BUILTIN_UNPACKED_MARKER)
        markerFile.delete()
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context, currentVersionCode = 203)
        assertTrue("解包完成后必须生成 .builtin_unpacked_vc 版本标记", markerFile.isFile)
        assertEquals("203", markerFile.readText(Charsets.UTF_8).trim())
        assertEquals("同版本二次冷启动必须 0ms 短路返回 0", 0, PluginAssetUnpacker.ensureAllBuiltinsExtracted(context, currentVersionCode = 203))

        // 2. 构造单文件 > 512 KB 的恶意 ZIP 流，验证有界流立即中止且绝不成功落盘
        val oversizedZipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write("""{"id":"evil-bomb","entry":"plugin.js"}""".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("plugin.js"))
                zos.write(ByteArray(600 * 1024) { 'A'.code.toByte() })
                zos.closeEntry()
            }
            baos.toByteArray()
        }
        val bombRes = PluginAssetUnpacker.installZipFromStream(ByteArrayInputStream(oversizedZipBytes))
        assertFalse("超 512KB 单文件 ZIP 炸弹必须被立即中止", bombRes.optBoolean("ok", true))
        assertTrue(bombRes.optString("error").contains("512KB"))

        // 3. 验证 CarOSNativeBridge.bydWriteArrayFor 必须先通过宿主上下文绑定再逐项走底盘禁写特征码硬防火墙
        val emitter = CapturingRpcEmitter()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)
        val dashToken = bridge.issueHostPluginContext("__dashboard__")
        val firewallRes = JSONObject(
            bridge.bydWriteArrayFor(dashToken, "auto", """["0x90010001"]""", """[1]""")
        )
        assertFalse("批量写包含底盘制动扭矩禁写特征码时必须被硬拦截", firewallRes.optBoolean("ok", true))
        assertTrue(firewallRes.optString("error").contains("安全防火墙"))
        bridge.shutdown()
        assertTrue(bridge.isIoShutdown())

        // 4. 验证 AppCatalogHelper 图标缓存 96 项上限保护
        AppCatalogHelper.clearIconCache()
        val drawable = ColorDrawable(0xFF1677FF.toInt())
        for (i in 1..110) {
            AppCatalogHelper.renderDrawableToBase64Png("cc.dicore.mockapp.$i", drawable)
        }
        assertTrue(
            "应用图标缓存必须严格受限于 <= 96 项",
            AppCatalogHelper.cachedIconCount() <= AppCatalogHelper.MAX_ICON_CACHE_ENTRIES
        )
    }

    @Test
    fun testMediaNotificationPreciseFilteringAndIdempotentDeduplication() {
        val context: Context = RuntimeEnvironment.getApplication()
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        MediaNotificationService.resetDedupStateForTest()
        val service = MediaNotificationService()

        fun buildNotification(
            category: String? = null,
            template: String? = null,
            withMediaSession: Boolean = false
        ): Notification = Notification().apply {
            this.category = category
            this.extras = Bundle().apply {
                putCharSequence(Notification.EXTRA_TITLE, "前方 300 米右转")
                if (template != null) putString(Notification.EXTRA_TEMPLATE, template)
                if (withMediaSession) putBinder(Notification.EXTRA_MEDIA_SESSION, android.os.Binder())
            }
        }

        // 1. 硬拦截高德车机导航、百度导航、系统下载、自身宿主与普通聊天通知
        assertFalse(service.isEligibleMediaNotification("cc.dicore.caros", buildNotification(category = Notification.CATEGORY_TRANSPORT)))
        assertFalse(service.isEligibleMediaNotification("com.autonavi.amapauto", buildNotification(category = Notification.CATEGORY_NAVIGATION)))
        assertFalse(service.isEligibleMediaNotification("com.baidu.naviauto", buildNotification(category = Notification.CATEGORY_TRANSPORT)))
        assertFalse(service.isEligibleMediaNotification("com.android.providers.downloads", buildNotification()))
        assertFalse(service.isEligibleMediaNotification("com.android.systemui", buildNotification()))
        assertFalse(service.isEligibleMediaNotification("com.tencent.mm", buildNotification()))

        // 2. 精准放行携带 MediaSession、CATEGORY_TRANSPORT、MediaStyle 或车载音乐白名单包名（如酷狗车机版）的通知
        assertTrue(service.isEligibleMediaNotification("com.unknown.player", buildNotification(withMediaSession = true)))
        assertTrue(service.isEligibleMediaNotification("com.unknown.player", buildNotification(category = Notification.CATEGORY_TRANSPORT)))
        assertTrue(service.isEligibleMediaNotification("com.unknown.player", buildNotification(template = "android.app.Notification\$MediaStyle")))
        assertTrue(service.isEligibleMediaNotification("com.kugou.android.auto", buildNotification()))
        assertTrue(service.isEligibleMediaNotification("com.ximalaya.ting.android.car", buildNotification()))

        // 3. 相同 (pkg, title, artist, lyric) 幂等去重短路校验
        assertTrue(service.syncTrackToKernelAndFrontend("com.kugou.android.auto", "一路向北", "周杰伦", "[00:10.00]后视镜里的世界"))
        assertEquals(1, MediaNotificationService.syncedBroadcastCount)
        assertFalse(
            "完全相同的曲目与歌词重复通知必须幂等短路",
            service.syncTrackToKernelAndFrontend("com.kugou.android.auto", "一路向北", "周杰伦", "[00:10.00]后视镜里的世界")
        )
        assertEquals(1, MediaNotificationService.syncedBroadcastCount)

        // 歌词推进到下一句时正常放行更新
        assertTrue(service.syncTrackToKernelAndFrontend("com.kugou.android.auto", "一路向北", "周杰伦", "[00:15.00]越来越远的道别"))
        assertEquals(2, MediaNotificationService.syncedBroadcastCount)
    }

    @Test
    fun testBydAutoPollerPrecompiledBatches15sEnvThrottleAndParkedTelemetryShortCircuit() {
        val context: Context = RuntimeEnvironment.getApplication()
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)

        val fids = LinkedHashMap<String, Int>()
        BydSignalDecoder.populateFallbackFeaturesIfEmpty(fids)
        val poller = BydAutoPoller(context, fids)
        assertTrue("构造期必须预编译有效采样分组批次", poller.precompiledActiveBatchCount() >= 10)

        // 15 秒窗口内连续采样 3 次，底层系统服务 Binder 环境刷新仅执行 1 次；超过 15 秒后刷新第 2 次
        poller.pollBatchSignals(autoService = null, elapsedMs = 1_000L)
        poller.pollBatchSignals(autoService = null, elapsedMs = 5_500L)
        poller.pollBatchSignals(autoService = null, elapsedMs = 15_999L)
        assertEquals(1, poller.envBinderSampleCount)

        poller.pollBatchSignals(autoService = null, elapsedMs = 16_005L)
        assertEquals(2, poller.envBinderSampleCount)

        // 验证 JVM 镜像侧 P 挡驻车增量轮询短路与变档唤醒
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        assertNotNull(RustCoreBridge.pollTelemetryIfChanged(force = false))
        assertNull("P 挡静止无变化时二次轮询必须返回 null 短路", RustCoreBridge.pollTelemetryIfChanged(force = false))
        RustCoreBridge.simApplyCommand("patch", """{"gear":"D","speed":36}""", "")
        val woke = RustCoreBridge.pollTelemetryIfChanged(force = false)
        assertNotNull("挂 D 挡起步后增量轮询必须立即产出新帧", woke)
        assertEquals(36, JSONObject(woke!!.telemetryJson).optInt("speed"))
    }

    @Test
    fun testDashboardExplicitTrustedCapabilityContractAndZeroStringBypass() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        val emitter = CapturingRpcEmitter()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)

        try {
            val dashboardToken = bridge.issueHostPluginContext("__dashboard__")
            val settingsToken = bridge.issueHostPluginContext("core-settings-studio")
            val widgetToken = bridge.issueHostPluginContext("thirdparty-widget")

            // 1. 验证 `__dashboard__` 显式受信主体仅获授最小四域，绝不默认持有 sys.control / sys.shell / plugin.manage
            val status = JSONObject(bridge.privilegeStatus(dashboardToken))
            assertTrue(status.optBoolean("ok", false))
            val grantedSet = buildSet {
                val arr = status.optJSONArray("granted")
                if (arr != null) {
                    for (i in 0 until arr.length()) add(arr.getString(i))
                }
            }
            assertEquals(setOf("byd.read", "byd.write", "car.provider", "net.access"), grantedSet)

            assertFalse(JSONObject(RustCoreBridge.checkPluginDomain("__dashboard__", "sys.control")).optBoolean("ok", true))
            assertFalse(JSONObject(RustCoreBridge.checkPluginDomain("__dashboard__", "sys.shell")).optBoolean("ok", true))
            assertTrue(JSONObject(bridge.privilegeMatrix(dashboardToken)).optBoolean("denied", false))

            // 2. 验证宿主签发的 `__dashboard__` 句柄普通车控写入放行、底盘危险 FID 硬拦截，而明文伪造 "__dashboard__" 一律拦截
            assertTrue(JSONObject(bridge.bydWriteFor("__dashboard__", "setting", "SET_DR_SOC_TARGET_SET", 40)).optBoolean("forgedCaller", false))
            val normalWrite = JSONObject(bridge.bydWriteFor(dashboardToken, "setting", "SET_DR_SOC_TARGET_SET", 40))
            assertTrue(normalWrite.optBoolean("ok", false))
            val batchNormal = JSONObject(bridge.bydWriteArrayFor(dashboardToken, "setting", """["SET_DR_SOC_TARGET_SET"]""", """[45]"""))
            assertTrue(batchNormal.optBoolean("ok", false))
            val blockedChassis = JSONObject(bridge.bydWriteFor(dashboardToken, "adas", "0x90010001", 1))
            assertFalse(blockedChassis.optBoolean("ok", true))
            assertTrue(blockedChassis.optString("error").contains("安全防火墙"))

            // 3. 验证空主体 `""` 与未声明 `byd.write` 的第三方插件均被拦截
            assertTrue(JSONObject(bridge.bydActionFor("", "ac_temp", """{"value":20}""")).optBoolean("denied", false))
            assertTrue(JSONObject(bridge.bydWriteFor("", "setting", "SET_DR_SOC_TARGET_SET", 40)).optBoolean("denied", false))
            assertTrue(JSONObject(bridge.bydWriteFor(widgetToken, "setting", "SET_DR_SOC_TARGET_SET", 40)).optBoolean("denied", false))

            // 4. P1-BRG1: 权限矩阵硬拒绝对 `__dashboard__`、`__*` 保留主体或空主体设置覆盖，并禁止将 core-settings-studio 的 plugin.manage 设为 deny 自锁；普通内置插件吊销 byd.write 后立即阻断
            assertFalse(JSONObject(bridge.setPluginPermission(settingsToken, "__dashboard__", "byd.write", "deny")).optBoolean("ok", true))
            assertFalse(JSONObject(bridge.setPluginPermission(settingsToken, "__host", "byd.write", "deny")).optBoolean("ok", true))
            assertFalse(JSONObject(bridge.setPluginPermission(settingsToken, "", "byd.write", "deny")).optBoolean("ok", true))
            assertFalse(JSONObject(bridge.setPluginPermission(settingsToken, "core-settings-studio", "plugin.manage", "deny")).optBoolean("ok", true))

            val seatsToken = bridge.issueHostPluginContext("core-quick-seats")
            val revokeRes = JSONObject(bridge.setPluginPermission(settingsToken, "core-quick-seats", "byd.write", "deny"))
            assertTrue(revokeRes.optBoolean("ok", false))
            assertFalse(revokeRes.optBoolean("granted", true))
            assertTrue(JSONObject(bridge.bydActionFor(seatsToken, "ac_temp", """{"value":22}""")).optBoolean("denied", false))
            assertTrue(JSONObject(bridge.bydWriteFor(seatsToken, "setting", "SET_DR_SOC_TARGET_SET", 50)).optBoolean("denied", false))
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testSystemMediaDelegateBlocksUnprivilegedShellBypassAndRefusesPrivilegedDowngrade() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        val emitter = CapturingRpcEmitter()
        val sysDelegate = SystemMediaDelegate(context, rawBridge, { null }, emitter)

        // 1. 空主体、`__dashboard__`、非设置内置插件与第三方插件调用 shellExecFor（含 usePrivileged=false 非特权模式）一律被 sys.shell 网关硬拦截
        val unauthorizedCallers = listOf("", "   ", "__dashboard__", "core-music-card", "thirdparty-shell-bypass")
        for ((idx, caller) in unauthorizedCallers.withIndex()) {
            for (privFlag in listOf(false, true)) {
                val reqId = "deny_sh_${idx}_$privFlag"
                sysDelegate.shellExecFor(reqId, caller, "cat files/core_config.json", usePrivileged = privFlag, timeoutMs = 3_000)
                val resp = emitter.events.lastOrNull { it.first == "rpc.result" && it.second.optString("reqId") == reqId }?.second
                assertNotNull("越权 Shell 请求必须收到拒绝回包: caller=$caller, priv=$privFlag", resp)
                assertFalse(resp!!.optBoolean("ok", true))
                assertTrue("越权 Shell 必须标记 denied=true: caller=$caller, priv=$privFlag", resp.optBoolean("denied", false))
            }
        }

        // 2. 当本机无线 ADB (127.0.0.1:5555) 未就绪时，特权调用（oneClickAuthorize / toggleWirelessAdb / usePrivileged=true）
        // 严禁静默降级至宿主自身 UID 的 ProcessBuilder("sh", "-c", ...)，必须诚实返回 ok=false 与 exitCode=-1
        sysDelegate.oneClickAuthorize("auth_no_adb")
        val authResp = emitter.events.lastOrNull { it.first == "rpc.result" && it.second.optString("reqId") == "auth_no_adb" }?.second
        assertNotNull(authResp)
        assertFalse("LocalADB 未在线时一键自授权严禁伪报成功", authResp!!.optBoolean("ok", true))
        assertEquals("local_adb", authResp.optJSONObject("data")?.optString("mode"))
        assertEquals(-1, authResp.optJSONObject("data")?.optInt("exitCode", 0))

        sysDelegate.shellExecFor("priv_no_downgrade", "core-settings-studio", "id", usePrivileged = true, timeoutMs = 3_000)
        val privResp = emitter.events.lastOrNull { it.first == "rpc.result" && it.second.optString("reqId") == "priv_no_downgrade" }?.second
        assertNotNull(privResp)
        assertFalse("特权 Shell 在 LocalADB 离线时严禁降级为非特权 sh 执行", privResp!!.optBoolean("ok", true))
        assertEquals("local_adb", privResp.optJSONObject("data")?.optString("mode"))
    }

    @Test
    fun testPluginZipAndBridgeBlockReservedDashboardSubjectAndCorePrefixSquatting() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, CapturingRpcEmitter())

        try {
            val settingsToken = bridge.issueHostPluginContext("core-settings-studio")
            val forbiddenSquatIds = listOf(
                "__dashboard__",
                "__studio_root",
                "core-settings-studio",
                "core-fake-card",
                "CORE-Hijack-Voice"
            )

            for (badId in forbiddenSquatIds) {
                // 1. ZIP 流安装抢注 __dashboard__ / __* / core-* -> 100% 拒绝
                val zipBytes = ByteArrayOutputStream().use { baos ->
                    ZipOutputStream(baos).use { zos ->
                        zos.putNextEntry(ZipEntry("manifest.json"))
                        zos.write("""{"id":"$badId","name":"抢注包","entry":"plugin.js"}""".toByteArray(Charsets.UTF_8))
                        zos.closeEntry()
                        zos.putNextEntry(ZipEntry("plugin.js"))
                        zos.write("return {};".toByteArray(Charsets.UTF_8))
                        zos.closeEntry()
                    }
                    baos.toByteArray()
                }
                val zipRes = PluginAssetUnpacker.installZipFromStream(ByteArrayInputStream(zipBytes))
                assertFalse("ZIP 安装必须硬拦截抢注 ID: $badId", zipRes.optBoolean("ok", true))

                // 2. pluginCreateFor 抢注 __dashboard__ / __* / core-* -> 100% 拒绝
                val createRes = JSONObject(
                    bridge.pluginCreateFor(settingsToken, """{"id":"$badId","name":"抢注创建"}""")
                )
                assertFalse("pluginCreateFor 必须硬拦截抢注 ID: $badId", createRes.optBoolean("ok", true))
            }

            // 3. pluginWriteFor 写入 __dashboard__ / __* 或非白名单伪造 core-* -> 100% 拒绝
            for (badWriteId in listOf("__dashboard__", "__internal", "core-fake-card", "CORE-settings-studio")) {
                val writeRes = JSONObject(
                    bridge.pluginWriteFor(settingsToken, badWriteId, "plugin.js", "return {};")
                )
                assertFalse("pluginWriteFor 必须硬拦截保留或伪造核心前缀写入: $badWriteId", writeRes.optBoolean("ok", true))
            }
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testP2Pm1PluginsListAuthoritativeBuiltinFlagFlatFilenameGuardAndStudioKeyStateFallback() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)

        // 1. 第三方插件伪造 "builtin": true 企图隐藏 Studio 删除按钮 -> pluginsList() 必须权威覆盖为 builtin=false；
        //    内置插件编辑 manifest.json 误写 "builtin": false -> pluginsList() 必须权威恢复为 builtin=true
        assertTrue(
            JSONObject(
                RustCoreBridge.pluginWrite(
                    "tp-zombie-attempt",
                    "manifest.json",
                    """{"id":"tp-zombie-attempt","name":"伪装内置卡","builtin":true,"bundledBuiltin":true}"""
                )
            ).optBoolean("ok", false)
        )
        assertTrue(
            JSONObject(
                RustCoreBridge.pluginWrite(
                    "tp-zombie-attempt",
                    "plugin.js",
                    "return {};"
                )
            ).optBoolean("ok", false)
        )
        val originalMusicManifest = RustCoreBridge.pluginRead("core-music-card", "manifest.json")
        try {
            assertTrue(
                JSONObject(
                    RustCoreBridge.pluginWrite(
                        "core-music-card",
                        "manifest.json",
                        """{"id":"core-music-card","name":"音乐","builtin":false,"bundledBuiltin":false}"""
                    )
                ).optBoolean("ok", false)
            )
            val arr = org.json.JSONArray(RustCoreBridge.pluginsList())
            var tpFound: JSONObject? = null
            var coreFound: JSONObject? = null
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                if (item.optString("id") == "tp-zombie-attempt") tpFound = item
                if (item.optString("id") == "core-music-card") coreFound = item
            }
            assertNotNull(tpFound)
            assertFalse("第三方插件 builtin 必须被强制覆盖为 false", tpFound!!.optBoolean("builtin", true))
            assertFalse(tpFound.optBoolean("bundledBuiltin", true))

            assertNotNull(coreFound)
            assertTrue("核心内置插件 builtin 必须被强制覆盖为 true", coreFound!!.optBoolean("builtin", false))
            assertTrue(coreFound.optBoolean("bundledBuiltin", false))
        } finally {
            if (originalMusicManifest.isNotEmpty()) {
                RustCoreBridge.pluginWrite("core-music-card", "manifest.json", originalMusicManifest)
            }
            RustCoreBridge.pluginDelete("tp-zombie-attempt")
        }

        // 2. 平坦文件名防穿越校验：拒绝空名、"."、".."、"/"、"\"
        val traversalNames = listOf("", "   ", ".", "..", "../escape.js", "..\\escape.js", "sub/a.js", "sub\\a.js")
        for (badFile in traversalNames) {
            val wRes = JSONObject(RustCoreBridge.pluginWrite("tp-flat-check", badFile, "pwned"))
            assertFalse("pluginWrite 必须拒绝非法文件名: '$badFile'", wRes.optBoolean("ok", true))
            assertEquals("pluginRead 必须拒绝非法文件名: '$badFile'", "", RustCoreBridge.pluginRead("core-music-card", badFile))
        }
        assertFalse(File(context.filesDir, "plugins/escape.js").exists())

        val badUnpack = JSONObject(
            RustCoreBridge.ensureBuiltinUnpacked(
                "tp-unpack-check",
                """{"manifest.json":"{\"id\":\"tp-unpack-check\"}","sub\\evil.js":"x"}"""
            )
        )
        assertFalse("ensureBuiltinUnpacked 必须拒绝带反斜杠子目录的非法文件名", badUnpack.optBoolean("ok", true))

        // 3. studioKeyState 无原生库回退默认值必须对齐 valid=true，杜绝空密钥误报红字
        val keyState = JSONObject(RustCoreBridge.studioKeyState(""))
        assertTrue("空密钥回退状态 valid 必须为 true", keyState.optBoolean("valid", false))
    }

    @Test
    fun testP2Boot1ZipFreshInstallZeroBackupSnapshotsNoOverwriteAndStrictFlatEntryValidation() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)
        val pluginsRoot = File(context.filesDir, "plugins")
        RustCoreBridge.pluginDelete("tp-fresh-zip")

        fun buildZip(entries: List<Pair<String, String>>): ByteArray = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                for ((name, body) in entries) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(body.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
            }
            baos.toByteArray()
        }

        // 1. 全新 ZIP 插件安装（先写脚本/样式、最后一步原子写 manifest.json）-> backupCount 必须为 0（零残缺半截快照）
        val validZip = buildZip(
            listOf(
                "manifest.json" to """{"id":"tp-fresh-zip","name":"全新ZIP卡","entry":"plugin.js","style":"style.css"}""",
                "plugin.js" to "return { mount(ctx) {} };",
                "style.css" to ".card { color: #fff; }"
            )
        )
        val installRes = PluginAssetUnpacker.installZipFromStream(ByteArrayInputStream(validZip), pluginsRoot)
        assertTrue("合法全新 ZIP 插件安装应成功: $installRes", installRes.optBoolean("ok", false))

        val listArr = org.json.JSONArray(RustCoreBridge.pluginsList())
        var installedEntry: JSONObject? = null
        for (i in 0 until listArr.length()) {
            val obj = listArr.getJSONObject(i)
            if (obj.optString("id") == "tp-fresh-zip") installedEntry = obj
        }
        assertNotNull(installedEntry)
        assertEquals("全新 ZIP 安装插件绝不能产生残缺 .backups 快照 (backupCount 必须为 0)", 0, installedEntry!!.optInt("backupCount", -1))
        assertFalse("ZIP 新装插件默认必须处于未启用态等待用户审核", installedEntry.optBoolean("enabled", true))

        // 2. 重复安装同名已存在插件目录 -> 必须硬拦截，严禁静默覆盖既有插件
        val duplicateRes = PluginAssetUnpacker.installZipFromStream(ByteArrayInputStream(validZip), pluginsRoot)
        assertFalse("同名插件已存在时 ZIP 安装必须硬拒绝覆盖", duplicateRes.optBoolean("ok", true))

        // 3. 含 .tmp / 多级嵌套子目录 / 非法 entry 的恶意 ZIP -> 内存预检直接拒绝且磁盘零半成品目录残留
        for ((idx, badEntries) in listOf(
            listOf("manifest.json" to """{"id":"tp-bad-tmp","entry":"plugin.js"}""", "plugin.js" to "return {};", "evil.js.tmp" to "x"),
            listOf("pkg/sub/plugin.js" to "return {};", "pkg/manifest.json" to """{"id":"tp-bad-nested","entry":"plugin.js"}"""),
            listOf("manifest.json" to """{"id":"tp-bad-entry","entry":"../plugin.js"}""", "plugin.js" to "return {};")
        ).withIndex()) {
            val badRes = PluginAssetUnpacker.installZipFromStream(ByteArrayInputStream(buildZip(badEntries)), pluginsRoot)
            assertFalse("恶意 ZIP 样本 #$idx 必须被拒绝", badRes.optBoolean("ok", true))
        }
        assertFalse(File(pluginsRoot, "tp-bad-nested").exists())
        assertFalse(File(pluginsRoot, "tp-bad-entry").exists())
        RustCoreBridge.pluginDelete("tp-fresh-zip")
    }
}
