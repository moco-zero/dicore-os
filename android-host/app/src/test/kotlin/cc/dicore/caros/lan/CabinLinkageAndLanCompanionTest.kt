package cc.dicore.caros.lan

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.StrictMode
import android.provider.OpenableColumns
import android.provider.Settings
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.hardware.CabinLinkageCoordinator
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * L3 Android 宿主单元测试（v0.2.5 宋PLUS DM-i 座舱智能舒适联动包与手机扫码局域网快传备份专项）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CabinLinkageAndLanCompanionTest {

    private class CapturingEmitter : HostEventEmitter {
        val events = mutableListOf<Pair<String, String>>()
        val toasts = mutableListOf<String>()
        override fun dispatchEventToJs(type: String, payloadJson: String) {
            events.add(type to payloadJson)
        }
        override fun showToast(message: String) {
            toasts.add(message)
        }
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
        ShizukuPrivilegeClient.resetForTest()
        Uid2000PrivilegeEngine.resetForTest()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = ctx.filesDir.absolutePath)
    }

    @After
    fun tearDown() {
        val ctx = RuntimeEnvironment.getApplication()
        ShizukuPrivilegeClient.resetForTest()
        Uid2000PrivilegeEngine.resetForTest()
        runCatching { File(ctx.filesDir, "plugins/lan-demo-card").deleteRecursively() }
    }

    @Test
    fun testSongPlusDmISeasonalSeatReverseVolumeDuckAndParkWindowAlert() {
        val context: Context = RuntimeEnvironment.getApplication()
        val emitter = CapturingEmitter()
        val seatCommands = mutableListOf<Pair<String, Int>>()
        val spokenAlerts = mutableListOf<String>()
        var simulatedMusicVol = 11
        var fakeClockMs = 1_000L

        RustCoreBridge.setKv("linkage.seasonal_seat_auto", "true")
        RustCoreBridge.setKv("linkage.r_gear_duck_vol", "true")
        RustCoreBridge.setKv("linkage.p_window_alert", "true")

        // 1. 冬季上车冷启动 (innerTemp=6℃ <= 10℃) -> 自动开启主驾座椅加热 2 挡，满 15 分钟自动降为 1 挡
        val winterCoord = CabinLinkageCoordinator(
            context = context,
            emitter = emitter,
            seatActionExecutor = { act, lv ->
                seatCommands.add(act to lv)
                true
            },
            musicVolumeGetter = { simulatedMusicVol },
            musicVolumeSetter = { v -> simulatedMusicVol = v; v },
            ttsSpeakerOverride = { msg -> spokenAlerts.add(msg) }
        ).apply {
            clockMsProvider = { fakeClockMs }
        }

        winterCoord.onTelemetryUpdated(
            """{"bydSdk":true,"controlAccess":{"setting":true},"innerTemp":6,"driverSeatHeat":0,"gear":"P","belt":true,"windows":[0,0,0,0]}"""
        )
        assertEquals(listOf("driver_seat_heat" to 2), seatCommands)

        fakeClockMs += 2_000L
        winterCoord.onTelemetryUpdated(
            """{"bydSdk":true,"controlAccess":{"setting":true},"innerTemp":7,"driverSeatHeat":2,"gear":"D","belt":true,"windows":[0,0,0,0]}"""
        )
        fakeClockMs += CabinLinkageCoordinator.SEAT_STEP_DOWN_DURATION_MS
        winterCoord.onTelemetryUpdated(
            """{"bydSdk":true,"controlAccess":{"setting":true},"innerTemp":16,"driverSeatHeat":2,"gear":"D","belt":true,"windows":[0,0,0,0]}"""
        )
        assertEquals(listOf("driver_seat_heat" to 2, "driver_seat_heat" to 1), seatCommands)

        // 2. 夏季高温 (innerTemp=33℃ >= 30℃) 开启通风 2 挡后车主手动调到 1 挡 -> 立即退出自动接管
        seatCommands.clear()
        val summerCoord = CabinLinkageCoordinator(
            context = context,
            emitter = emitter,
            seatActionExecutor = { act, lv ->
                seatCommands.add(act to lv)
                true
            },
            musicVolumeGetter = { simulatedMusicVol },
            musicVolumeSetter = { v -> simulatedMusicVol = v; v },
            ttsSpeakerOverride = { msg -> spokenAlerts.add(msg) }
        ).apply {
            clockMsProvider = { fakeClockMs }
        }
        summerCoord.onTelemetryUpdated(
            """{"bydSdk":true,"controlAccess":{"setting":true},"innerTemp":33,"driverSeatVent":0,"gear":"D","belt":true}"""
        )
        assertEquals(listOf("driver_seat_vent" to 2), seatCommands)
        fakeClockMs += 1_000L
        summerCoord.onTelemetryUpdated(
            """{"bydSdk":true,"controlAccess":{"setting":true},"innerTemp":32,"driverSeatVent":2,"gear":"D","belt":true}"""
        )
        // 模拟车主手动按成 3 挡
        fakeClockMs += 1_500L
        summerCoord.onTelemetryUpdated(
            """{"bydSdk":true,"controlAccess":{"setting":true},"innerTemp":31,"driverSeatVent":3,"gear":"D","belt":true}"""
        )
        assertTrue("人工调挡后必须立即退出自动温控接管", summerCoord.isSeatManualOverridden())
        fakeClockMs += CabinLinkageCoordinator.SEAT_STEP_DOWN_DURATION_MS + 5_000L
        summerCoord.onTelemetryUpdated(
            """{"bydSdk":true,"controlAccess":{"setting":true},"innerTemp":26,"driverSeatVent":3,"gear":"D","belt":true}"""
        )
        assertEquals("退出接管后满 15 分钟不得强行改回 1 挡", 1, seatCommands.size)

        // 3. 挂 R 挡倒车自动压低音乐音量至 min(11, 3) = 3，切回 P 挡恢复 11
        simulatedMusicVol = 11
        winterCoord.onTelemetryUpdated("""{"gear":"R","belt":true,"windows":[0,25,0,0]}""")
        assertEquals(3, simulatedMusicVol)
        winterCoord.onTelemetryUpdated("""{"gear":"P","belt":true,"windows":[0,25,0,0]}""")
        assertEquals(11, simulatedMusicVol)

        // 4. 挂 P 挡主驾解开安全带 (true -> false) 且右前窗开度 25% > 0 -> 立即 Toast + TTS 语音提醒，且写入 linkage.logs
        fakeClockMs += 2_000L
        winterCoord.onTelemetryUpdated("""{"gear":"P","belt":false,"windows":[0,25,0,0]}""")
        assertTrue(emitter.toasts.contains(CabinLinkageCoordinator.UNCLOSED_WINDOW_ALERT_MESSAGE))
        assertEquals(listOf(CabinLinkageCoordinator.UNCLOSED_WINDOW_ALERT_MESSAGE), spokenAlerts)
        val logs = JSONArray(RustCoreBridge.getKv("linkage.logs", "[]"))
        assertTrue(logs.length() >= 3)

        winterCoord.release()
        summerCoord.release()
    }

    @Test
    fun testQrSvgGeneratorAndLanCompanionTokenAuthPushBackupZipApkTimeoutAndZeroPermIsolation() {
        val context: Context = RuntimeEnvironment.getApplication()
        val emitter = CapturingEmitter()

        // 1. 验证纯 Kotlin QrSvgGenerator 输出合规矢量 SVG（体积 < 8KB 且具备 ISO/IEC 18004 三角定位图案）
        val sampleUrl = "http://192.168.43.1:54321/s/0123456789abcdef0123456789abcdef"
        val matrix = QrSvgGenerator.encodeToMatrix(sampleUrl)
        assertTrue(matrix.size >= 29)
        // 左上、右上、左下 7x7 Finder 外框顶角与中心 (3,3) 必为深色模块
        val n = matrix.size
        assertTrue(matrix[0][0] && matrix[3][3] && matrix[6][6])
        assertTrue(matrix[0][n - 1] && matrix[3][n - 4] && matrix[6][n - 7])
        assertTrue(matrix[n - 1][0] && matrix[n - 4][3] && matrix[n - 7][6])
        val svg = QrSvgGenerator.generateSvg(sampleUrl)
        assertTrue(svg.startsWith("<svg") && svg.endsWith("</svg>"))
        assertTrue("纯矢量二维码 SVG 必须 < 8KB", svg.toByteArray(Charsets.UTF_8).size < 8 * 1024)

        // 2. 验证 LanCompanionServer 默认完全关闭（0 监听端口），按需开启后携带 128-bit Token 鉴权
        var confirmedApkFile: File? = null
        var fakeClockMs = 50_000L
        val server = LanCompanionServer(
            context = context,
            emitter = emitter,
            idleTimeoutMs = 600_000L,
            bindHostOverrideForTest = "127.0.0.1",
            apkConfirmHookForTest = { f -> confirmedApkFile = f }
        ).apply {
            clockMsProvider = { fakeClockMs }
        }
        assertFalse("默认状态必须 0 监听端口完全关闭", server.isRunning())

        try {
            val started = server.startSession()
            assertTrue(started.optBoolean("ok"))
            assertTrue(server.isRunning())
            val sessionUrl = started.getString("url")
            val port = started.getInt("port")
            assertTrue(started.getString("qrSvg").contains("<svg"))

            // 错误或缺失 Token 访问一律返回 HTTP 403 Forbidden
            val wrongConn = (URL("http://127.0.0.1:$port/s/deadbeef00000000deadbeef00000000").openConnection() as HttpURLConnection)
            assertEquals(403, wrongConn.responseCode)
            wrongConn.disconnect()

            val rootConn = (URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection)
            assertEquals(403, rootConn.responseCode)
            rootConn.disconnect()

            // 合法 Token 访问返回响应式中文一站式 H5 页
            val pageConn = (URL(sessionUrl).openConnection() as HttpURLConnection)
            assertEquals(200, pageConn.responseCode)
            val html = pageConn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue(html.contains("宋PLUS DM-i 手机快传助手"))
            pageConn.disconnect()

            // ① 手机推送 API 密钥与家庭/公司地址到车机
            val pushPayload = JSONObject()
                .put("llmBase", "https://api.deepseek.com")
                .put("llmKey", "sk-lanPushedOfficialKey2025")
                .put("llmModel", "deepseek-flash")
                .put("homeAddress", "西安市曲江新区芙蓉南路")
                .put("companyAddress", "西安市高新区比亚迪大道")
                .toString()
            val (pushCode, pushBody) = httpPostBytes("$sessionUrl/api/push-config", "application/json", pushPayload.toByteArray(Charsets.UTF_8))
            assertEquals(200, pushCode)
            assertTrue(JSONObject(pushBody).optBoolean("ok"))
            val updatedCfg = JSONObject(RustCoreBridge.getConfig())
            assertTrue(updatedCfg.optBoolean("api_key_set"))
            assertEquals("西安市曲江新区芙蓉南路", updatedCfg.optString("home_address"))
            assertEquals("西安市高新区比亚迪大道", updatedCfg.optString("company_address"))

            // ② 导出桌面备份 JSON（确认含方控绑定与主题、且零明文 API 密钥泄露），修改后再导入恢复
            RustCoreBridge.setKv("theme.slot", "8")
            RustCoreBridge.setKv("keys.bindings", """{"singleMode":"open_climate"}""")
            val expConn = (URL("$sessionUrl/api/backup-export").openConnection() as HttpURLConnection)
            assertEquals(200, expConn.responseCode)
            val backupText = expConn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            expConn.disconnect()
            assertFalse("备份 JSON 严禁包含任何明文 API Key", backupText.contains("sk-lanPushedOfficialKey2025"))
            val backupObj = JSONObject(backupText)
            assertEquals("8", backupObj.getJSONObject("kv_store").getString("theme.slot"))
            assertEquals("""{"singleMode":"open_climate"}""", backupObj.getJSONObject("kv_store").getString("keys.bindings"))

            RustCoreBridge.setKv("theme.slot", "1")
            val (impCode, impBody) = httpPostBytes("$sessionUrl/api/backup-import", "application/json", backupText.toByteArray(Charsets.UTF_8))
            assertEquals(200, impCode)
            assertTrue(JSONObject(impBody).optBoolean("ok"))
            assertEquals("8", RustCoreBridge.getKv("theme.slot", ""))

            // ③ 手机直传 .zip 插件包（安全落盘且默认 enabled = false）与 .apk 安装包（流式落盘触发车机端确认）
            val zipBytes = buildValidPluginZipBytes("lan-demo-card")
            val (zipCode, zipResp) = httpPostBytes(
                "$sessionUrl/api/upload-plugin",
                "application/octet-stream",
                zipBytes,
                mapOf("X-File-Name" to "lan-demo-card.zip")
            )
            assertEquals(200, zipCode)
            val zipJson = JSONObject(zipResp)
            assertTrue(zipJson.optBoolean("ok"))
            assertFalse("上传新插件必须默认处于 enabled=false 安全停用态", zipJson.getJSONObject("manifest").optBoolean("enabled", true))

            val fakeApkBytes = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zos ->
                    zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                    zos.write("fake-apk-payload".toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
            }.toByteArray()
            val (apkCode, apkResp) = httpPostBytes(
                "$sessionUrl/api/upload-apk",
                "application/octet-stream",
                fakeApkBytes,
                mapOf("X-File-Name" to "amapauto8_coexist.apk")
            )
            assertEquals(200, apkCode)
            assertTrue(JSONObject(apkResp).optBoolean("ok"))
            assertNotNull("APK 流式落盘完成后必须触发车机端安装确认弹窗", confirmedApkFile)
            assertTrue(confirmedApkFile!!.isFile && confirmedApkFile!!.length() == fakeApkBytes.size.toLong())

            // ④ 空闲满 10 分钟自动销毁并关闭端口
            fakeClockMs += 605_000L
            assertTrue(server.checkIdleTimeoutAndCloseIfExpired())
            assertFalse("空闲超时后必须立即关闭 ServerSocket", server.isRunning())
        } finally {
            server.stopSession()
        }

        // 3. 验证 0 权限第三方插件与未绑定调用 100% 无法触碰 lanCompanionControl
        val rawBridge = BydRawBridge(context).apply { initialize() }
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)
        try {
            RustCoreBridge.pluginCreate("""{"id":"ext-zero-lan","name":"ZeroLan","slot":"extra-cards"}""")
            val setTok = bridge.issueHostPluginContext("core-settings-studio")
            for (dom in listOf("byd.read", "byd.write", "car.provider", "sys.control", "sys.shell", "net.access", "plugin.manage")) {
                bridge.setPluginPermission(setTok, "ext-zero-lan", dom, "deny")
            }
            val zeroTok = bridge.issueHostPluginContext("ext-zero-lan")
            assertTrue(JSONObject(bridge.lanCompanionControl("start")).optBoolean("denied"))
            assertTrue(JSONObject(bridge.lanCompanionControlFor(zeroTok, "start")).optBoolean("denied"))
            assertTrue(JSONObject(bridge.lanCompanionControlFor(zeroTok, "status")).optBoolean("denied"))
            assertFalse(bridge.lanCompanionServer.isRunning())
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testP1Lan1ApkInstallFileProviderPathTraversalGuardAnd5GCellularNicExclusion() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val shadowApp = Shadows.shadowOf(app)
        while (shadowApp.nextStartedActivity != null) { /* 清空历史启动队列 */ }
        val emitter = CapturingEmitter()

        // 1. 注册 ApkInstallFileProvider，验证合法 APK 读取、元数据查询与路径穿越拦截
        Robolectric.setupContentProvider(ApkInstallFileProvider::class.java, ApkInstallFileProvider.authorityFor(context))
        val downloadDir = ApkInstallFileProvider.resolvePreferredApkDownloadDir(context)
        downloadDir.mkdirs()
        val apkBytes = "PK\u0003\u0004fake-amap-coexist-apk".toByteArray(Charsets.UTF_8)
        val validApk = File(downloadDir, "amap_v81_coexist.apk").apply {
            writeBytes(apkBytes)
        }
        // 在受控目录外放一份敏感文件，验证 ../ 与编码绕过均无法越界读取
        val secretOutside = File(context.filesDir, "kv_store.json").apply {
            writeText("""{"secret":"must_never_leak"}""", Charsets.UTF_8)
        }
        assertTrue(secretOutside.isFile)
        val nonApkInside = File(downloadDir, "notes.txt").apply {
            writeText("not-an-apk", Charsets.UTF_8)
        }

        val validUri = ApkInstallFileProvider.buildUriForApkFile(context, validApk)
        assertEquals("content://${context.packageName}.fileprovider/apk/amap_v81_coexist.apk", validUri.toString())
        assertEquals(ApkInstallFileProvider.APK_MIME_TYPE, context.contentResolver.getType(validUri))

        context.contentResolver.query(validUri, null, null, null, null).use { cursor ->
            assertNotNull(cursor)
            assertTrue(cursor!!.moveToFirst())
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            assertEquals("amap_v81_coexist.apk", cursor.getString(nameIdx))
            assertEquals(apkBytes.size.toLong(), cursor.getLong(sizeIdx))
        }
        context.contentResolver.openFileDescriptor(validUri, "r").use { pfd ->
            assertNotNull(pfd)
            val readBack = FileInputStream(pfd!!.fileDescriptor).readBytes()
            assertArrayEquals(apkBytes, readBack)
        }

        // 验证写模式、../ 路径穿越、URL 编码 %2e%2e 穿越与非 .apk 后缀一律抛出 SecurityException
        val maliciousUris = listOf(
            Uri.parse("content://${context.packageName}.fileprovider/apk/..%2Fkv_store.json"),
            Uri.parse("content://${context.packageName}.fileprovider/apk/..%2F..%2Fkv_store.json"),
            Uri.parse("content://${context.packageName}.fileprovider/apk/../kv_store.json"),
            Uri.parse("content://${context.packageName}.fileprovider/apk/${nonApkInside.name}")
        )
        for (badUri in maliciousUris) {
            try {
                context.contentResolver.openFileDescriptor(badUri, "r")?.close()
                fail("路径穿越或非 .apk URI 必须被硬拒绝: $badUri")
            } catch (_: SecurityException) {
                // 符合预期
            }
        }
        try {
            context.contentResolver.openFileDescriptor(validUri, "w")?.close()
            fail("写模式打开 APK 必须抛出 SecurityException")
        } catch (_: SecurityException) {
            // 符合预期
        }

        // 2. 开启 StrictMode.detectFileUriExposure 验证 launchSystemPackageInstaller 零 FileUriExposedException
        val oldVmPolicy = StrictMode.getVmPolicy()
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectFileUriExposure()
                .penaltyDeath()
                .build()
        )
        try {
            val server = LanCompanionServer(
                context = context,
                emitter = emitter,
                bindHostOverrideForTest = "127.0.0.1"
            )
            // 2a. 未授予「允许安装未知应用」权限时：引导跳转 ACTION_MANAGE_UNKNOWN_APP_SOURCES
            server.canRequestPackageInstallsChecker = { false }
            assertFalse(server.launchSystemPackageInstaller(context, validApk))
            val manageIntent = shadowApp.nextStartedActivity
            assertNotNull(manageIntent)
            assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, manageIntent.action)
            assertEquals("package:${context.packageName}", manageIntent.dataString)

            // 2b. 已授予权限时：必须使用 content:// FileProvider URI + FLAG_GRANT_READ_URI_PERMISSION 拉起系统安装器
            server.canRequestPackageInstallsChecker = { true }
            assertTrue(server.launchSystemPackageInstaller(context, validApk))
            val installIntent = shadowApp.nextStartedActivity
            assertNotNull(installIntent)
            assertEquals(Intent.ACTION_VIEW, installIntent.action)
            assertEquals(validUri, installIntent.data)
            assertEquals(ApkInstallFileProvider.APK_MIME_TYPE, installIntent.type)
            assertTrue((installIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
            assertTrue((installIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        } finally {
            StrictMode.setVmPolicy(oldVmPolicy)
        }

        // 3. 验证宋PLUS DM-i 高通 5G 蜂窝专网卡 rmnet_data0 (10.x) 防抢占与 ap0 > wlan0 局域网优选评分
        val candidatesHotspotAnd5G = listOf(
            LanCompanionServer.LanNicCandidate("rmnet_data0", "10.118.42.9"),
            LanCompanionServer.LanNicCandidate("r_rmnet_data1", "10.220.1.8"),
            LanCompanionServer.LanNicCandidate("ccmni0", "10.45.9.3"),
            LanCompanionServer.LanNicCandidate("tun0", "192.168.250.2"),
            LanCompanionServer.LanNicCandidate("wlan0", "192.168.1.108"),
            LanCompanionServer.LanNicCandidate("ap0", "192.168.43.1")
        )
        assertEquals(
            "开启车载热点时 ap0 必须优于 wlan0 并彻底排除排在前面的 rmnet_data0",
            "192.168.43.1",
            LanCompanionServer.selectPreferredLanIpv4(candidatesHotspotAnd5G)
        )

        val candidatesIphoneHotspotAnd5G = listOf(
            LanCompanionServer.LanNicCandidate("rmnet_data0", "10.118.42.9"),
            LanCompanionServer.LanNicCandidate("v4-rmnet_data0", "192.0.0.4"),
            LanCompanionServer.LanNicCandidate("wlan0", "172.20.10.5")
        )
        assertEquals(
            "车机连接手机 iPhone 热点 (172.20.10.x) 时必须排除 rmnet_data0 选中 wlan0",
            "172.20.10.5",
            LanCompanionServer.selectPreferredLanIpv4(candidatesIphoneHotspotAnd5G)
        )

        val onlyCellularAndLoopback = listOf(
            LanCompanionServer.LanNicCandidate("lo", "127.0.0.1", isLoopback = true),
            LanCompanionServer.LanNicCandidate("rmnet_data0", "10.118.42.9"),
            LanCompanionServer.LanNicCandidate("tun0", "10.8.0.2")
        )
        assertNull(
            "仅存在 5G 蜂窝专网与 VPN 隧道时必须返回 null 提示车主连接局域网热点，绝不生成死链二维码",
            LanCompanionServer.selectPreferredLanIpv4(onlyCellularAndLoopback)
        )
    }

    @Test
    fun testP1Lan2AutoResumeInstallAfterUnknownSourceGrantBackgroundDeferredDialogAndPhoneRetrigger() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val shadowApp = Shadows.shadowOf(app)
        while (shadowApp.nextStartedActivity != null) { /* 清空历史启动队列 */ }
        val emitter = CapturingEmitter()

        Robolectric.setupContentProvider(ApkInstallFileProvider::class.java, ApkInstallFileProvider.authorityFor(context))
        val actController = Robolectric.buildActivity(cc.dicore.caros.MainActivity::class.java).create().start().resume()
        val activity = actController.get()
        val server = LanCompanionServer(
            context = context,
            emitter = emitter,
            bindHostOverrideForTest = "127.0.0.1"
        )

        try {
            val started = server.startSession()
            assertTrue(started.optBoolean("ok"))
            val sessionUrl = started.getString("url")

            // 校验 H5 页已包含「在车机端重新唤起安装弹窗」按钮
            val h5Conn = (URL(sessionUrl).openConnection() as HttpURLConnection)
            val h5Html = h5Conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            h5Conn.disconnect()
            assertTrue(h5Html.contains("btnRetriggerApk"))
            assertTrue(h5Html.contains("在车机端重新唤起安装弹窗"))

            // 未上传任何 APK 前调用 /api/retrigger-apk 应返回 400
            val (emptyRetriggerCode, _) = httpPostBytes("$sessionUrl/api/retrigger-apk", "application/json", ByteArray(0))
            assertEquals(400, emptyRetriggerCode)

            // 1. 后台收包补弹窗闭环：模拟车主点击「后台保持」切去汽水音乐 (onPause -> onStop) 期间 200MB 高德共存版上传完成
            actController.pause().stop()
            assertFalse(cc.dicore.caros.MainActivity.isCurrentlyResumed())

            val fakeApkBytes = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zos ->
                    zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                    zos.write("fake-coexist-amap-apk".toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
            }.toByteArray()

            val (bgUploadCode, bgUploadResp) = httpPostBytes(
                "$sessionUrl/api/upload-apk",
                "application/octet-stream",
                fakeApkBytes,
                mapOf("X-File-Name" to "amap_coexist_bg.apk")
            )
            assertEquals(200, bgUploadCode)
            assertTrue(JSONObject(bgUploadResp).optBoolean("ok"))
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

            assertEquals("后台 Stopped 状态严禁盲弹易丢失的 AlertDialog", 0, server.shownInstallDialogCountForTest)
            assertTrue("后台收包必须记入 deferredPromptApk 挂起队列", server.hasDeferredPromptApkForTest())

            // 车主切回迪核桌面 (onStart -> onResume) -> onHostResumed 自动补弹安装确认对话框！
            actController.start().resume()
            assertTrue(server.onHostResumed(activity))
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals("回到前台后必须立即自动补弹安装确认对话框", 1, server.shownInstallDialogCountForTest)
            assertFalse(server.hasDeferredPromptApkForTest())

            // 2. 手机端点击「在车机端重新唤起安装弹窗」(/api/retrigger-apk) -> 车机立即再次弹出确认对话框
            val (retriggerCode, retriggerBody) = httpPostBytes("$sessionUrl/api/retrigger-apk", "application/json", ByteArray(0))
            assertEquals(200, retriggerCode)
            assertTrue(JSONObject(retriggerBody).optBoolean("ok"))
            assertFalse(JSONObject(retriggerBody).optBoolean("deferred"))
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(2, server.shownInstallDialogCountForTest)

            // 3. 首次未授予未知来源安装权限跳设置页 -> 授权返回 onHostResumed 免重传一步续调 content:// 系统安装器
            val uploadedApk = File(ApkInstallFileProvider.resolvePreferredApkDownloadDir(context), "amap_coexist_bg.apk")
            assertTrue(uploadedApk.isFile)
            while (shadowApp.nextStartedActivity != null) { /* 清空历史启动队列 */ }

            var allowUnknownInstalls = false
            server.canRequestPackageInstallsChecker = { allowUnknownInstalls }
            assertFalse(server.launchSystemPackageInstaller(activity, uploadedApk))
            assertTrue("跳转未知来源授权页前必须记录 pendingInstallAfterPermApk", server.hasPendingInstallAfterPermForTest())
            val settingsIntent = shadowApp.nextStartedActivity
            assertNotNull(settingsIntent)
            assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, settingsIntent.action)

            // 模拟用户在系统设置中开启开关后返回迪核桌面触发 onHostResumed
            allowUnknownInstalls = true
            assertTrue("未知来源授权返回迪核后必须自动续调系统安装器", server.onHostResumed(activity))
            assertFalse("自动续装后必须清空 pendingInstallAfterPermApk", server.hasPendingInstallAfterPermForTest())
            val autoResumedInstallIntent = shadowApp.nextStartedActivity
            assertNotNull(autoResumedInstallIntent)
            assertEquals(Intent.ACTION_VIEW, autoResumedInstallIntent.action)
            assertEquals(ApkInstallFileProvider.buildUriForApkFile(context, uploadedApk), autoResumedInstallIntent.data)
            assertTrue((autoResumedInstallIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        } finally {
            server.stopSession()
            actController.pause().stop().destroy()
        }
    }

    @Test
    fun testV026LanCompanionUid2000PrivilegedPmInstallAndSelfUpgradeToStandardLauncher() {
        val context: Context = RuntimeEnvironment.getApplication()
        val emitter = CapturingEmitter()
        val executedUid2000Cmds = mutableListOf<String>()

        ShizukuPrivilegeClient.syncWorkerForTest = true
        ShizukuPrivilegeClient.overrideBackendForTest(object : ShizukuPrivilegeClient.Backend {
            override fun isManagerInstalled(context: Context): Boolean = true
            override fun pingBinder(): Boolean = true
            override fun checkSelfPermission(): Int = PackageManager.PERMISSION_GRANTED
            override fun requestPermission(requestCode: Int) {}
            override fun execRemoteShell(cmd: String, timeoutMs: Int): JSONObject {
                executedUid2000Cmds.add(cmd)
                val out = if (cmd.contains("SELF_UPGRADE_DISPATCHED")) "SELF_UPGRADE_DISPATCHED" else "Success"
                return JSONObject()
                    .put("ok", true)
                    .put("exitCode", 0)
                    .put("output", out)
                    .put("channel", "Shizuku")
            }
        })

        val server = LanCompanionServer(
            context = context,
            emitter = emitter,
            bindHostOverrideForTest = "127.0.0.1",
            apkConfirmHookForTest = { /* 免起弹窗直接测 HTTP 特权静默安装 API */ }
        )

        try {
            val started = server.startSession()
            assertTrue(started.optBoolean("ok"))
            val sessionUrl = started.getString("url")

            // 1. 校验 H5 页包含 UID 2000 特权免拦截静默安装按钮，且备份版本号已升至 0.2.6
            val h5Conn = (URL(sessionUrl).openConnection() as HttpURLConnection)
            val h5Html = h5Conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            h5Conn.disconnect()
            assertTrue(h5Html.contains("btnPrivilegeInstallApk"))
            assertTrue(h5Html.contains("UID 2000 特权免拦截静默安装"))

            val expConn = (URL("$sessionUrl/api/backup-export").openConnection() as HttpURLConnection)
            val backupObj = JSONObject(expConn.inputStream.bufferedReader(Charsets.UTF_8).readText())
            expConn.disconnect()
            assertEquals("0.2.6", backupObj.optString("versionName"))

            val fakeApkBytes = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zos ->
                    zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                    zos.write("fake-apk-binary".toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
            }.toByteArray()

            // 2. 第三方 APK（如高德共存版）上传 + UID 2000 pm install -r -d 免拦截静默安装
            server.archivePackageResolverForTest = { "com.autonavi.amapauto8" }
            val (upCode1, upBody1) = httpPostBytes(
                "$sessionUrl/api/upload-apk",
                "application/octet-stream",
                fakeApkBytes,
                mapOf("X-File-Name" to "amap_v81_coexist.apk")
            )
            assertEquals(200, upCode1)
            val upJson1 = JSONObject(upBody1)
            assertTrue(upJson1.optBoolean("ok"))
            assertTrue("Shizuku 已授权时上传响应必须标记 uid2000Ready=true", upJson1.optBoolean("uid2000Ready"))

            val (instCode1, instBody1) = httpPostBytes("$sessionUrl/api/install-apk-privileged", "application/json", ByteArray(0))
            assertEquals(200, instCode1)
            val instJson1 = JSONObject(instBody1)
            assertTrue(instJson1.optBoolean("ok"))
            assertTrue(instJson1.optBoolean("privileged"))
            assertFalse(instJson1.optBoolean("selfUpgrade"))
            assertEquals("Shizuku", instJson1.optString("channel"))
            assertTrue(
                "必须将 APK 中转至 /data/local/tmp/dicore_upload.apk 后执行 pm install -r -d",
                executedUid2000Cmds.any {
                    it.contains("/data/local/tmp/dicore_upload.apk") && it.contains("pm install -r -d")
                }
            )

            // 3. 车主上传 cc.dicore.caros-v0.2.6-standard-launcher-release.apk 从直装版免拦截覆盖直升真系统级默认桌面
            executedUid2000Cmds.clear()
            server.archivePackageResolverForTest = { "cc.dicore.caros" }
            val (upCode2, _) = httpPostBytes(
                "$sessionUrl/api/upload-apk",
                "application/octet-stream",
                fakeApkBytes,
                mapOf("X-File-Name" to "cc.dicore.caros-v0.2.6-standard-launcher-release.apk")
            )
            assertEquals(200, upCode2)

            val (instCode2, instBody2) = httpPostBytes("$sessionUrl/api/install-apk-privileged", "application/json", ByteArray(0))
            assertEquals(200, instCode2)
            val instJson2 = JSONObject(instBody2)
            assertTrue(instJson2.optBoolean("ok"))
            assertTrue(instJson2.optBoolean("privileged"))
            assertTrue("检测到自身包名时必须走脱离当前进程的 nohup 自升级通道", instJson2.optBoolean("selfUpgrade"))
            assertTrue(
                "自升级命令必须包含 nohup pm install -r -d + set-home-activity + ROLE_HOME 锁定 + am start 重启闭环",
                executedUid2000Cmds.any {
                    it.contains("nohup sh -c") &&
                        it.contains("pm install -r -d") &&
                        it.contains("cmd package set-home-activity cc.dicore.caros/.MainActivity") &&
                        it.contains("cmd role add-role-holder android.app.role.HOME cc.dicore.caros") &&
                        it.contains("am start -n cc.dicore.caros/.MainActivity")
                }
            )
        } finally {
            server.stopSession()
        }
    }

    private fun buildValidPluginZipBytes(pluginId: String): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(
                """{"id":"$pluginId","name":"局域网测试卡片","version":"1.0.0","slot":"extra-cards","entry":"plugin.js"}"""
                    .toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("plugin.js"))
            zos.write("ctx.el.textContent = 'LAN OK'; return {};".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun httpPostBytes(
        urlStr: String,
        contentType: String,
        body: ByteArray,
        headers: Map<String, String> = emptyMap()
    ): Pair<Int, String> {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(body.size)
        conn.setRequestProperty("Content-Type", contentType)
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        conn.outputStream.use { it.write(body) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to text
    }
}
