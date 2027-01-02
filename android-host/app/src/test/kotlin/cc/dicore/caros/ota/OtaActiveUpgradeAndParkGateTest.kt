package cc.dicore.caros.ota

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Looper
import android.provider.Settings
import cc.dicore.caros.MainActivity
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.PluginAssetUnpacker
import cc.dicore.caros.debug.SimDebugReceiver
import cc.dicore.caros.ffi.JvmOtaFallback
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.lan.ApkInstallFileProvider
import cc.dicore.caros.service.BootFlagStore
import cc.dicore.caros.service.BootReceiver
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * L3 Android 宿主主动在线升级（OTA）全链路单元测试：
 * 1. 纯手动主动触发（零开机联网）、`core-settings-studio` 专属桥接鉴权与 `getSystemStatusFor` 版本底座字段；
 * 2. `SimDebugReceiver` 模拟源注入（真车与非 `-sim` 正式版硬阻断）+ 本地 `127.0.0.1` 真实 TLS `X.509` 证书 DER `SHA-256` 固定握手；
 * 3. `Ed25519` 清单验签、`HTTP Range` (`206 Partial Content`) `.part` 断点续传、流式 `SHA-256` 核验与防降级拦截；
 * 4. 行车 `D / R / N` 挡与 `speed > 0.1 km/h` 驻车安全门禁锁死 -> `car.telemetry` 挂回 `P` 挡秒级自动解锁；
 * 5. `ApkUpgradeExecutor` 同源签名证书 `SHA-256` 指纹校验、非 `UID 2000` 拦截 `CATEGORY_HOME`、轨道 A 未知来源续装与轨道 B `pm install -r`（严禁 `-d` 与默认桌面锁定）；
 * 6. `BootFlagStore` 3 分钟一次性自唤醒标记 + `BootReceiver` `ACTION_MY_PACKAGE_REPLACED` 在 `launcher.boot == false` 下无条件拉回桌面与升级成功 Toast。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class OtaActiveUpgradeAndParkGateTest {

    private class CapturingEmitter : HostEventEmitter {
        val events = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        val toasts = CopyOnWriteArrayList<String>()
        private val rpcLatches = java.util.concurrent.ConcurrentHashMap<String, CountDownLatch>()

        fun prepareRpcWait(reqId: String): CountDownLatch =
            CountDownLatch(1).also { rpcLatches[reqId] = it }

        override fun dispatchEventToJs(type: String, payloadJson: String) {
            val obj = JSONObject(payloadJson)
            events.add(type to obj)
            if (type == "rpc.result") {
                val rid = obj.optString("reqId", "")
                if (rid.isNotEmpty()) {
                    rpcLatches.remove(rid)?.countDown()
                }
            }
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
        ShizukuPrivilegeClient.syncWorkerForTest = true
        Uid2000PrivilegeEngine.resetForTest()
        BootFlagStore.resetForTest(ctx)
        SimLoopbackPinnedTls.loopbackPortOverrideForTest = null
        SimDebugReceiver.versionNameProviderForTest = { "0.2.8-sim" }
        RustCoreBridge.initKernel(useMockSource = true, filesDir = ctx.filesDir.absolutePath)
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(ctx)
        runCatching { File(ctx.filesDir, "ota").deleteRecursively() }
    }

    @After
    fun tearDown() {
        val ctx = RuntimeEnvironment.getApplication()
        SimLoopbackPinnedTls.loopbackPortOverrideForTest = null
        SimDebugReceiver.versionNameProviderForTest = { cc.dicore.caros.BuildConfig.VERSION_NAME }
        JvmOtaFallback.resetForTest()
        ShizukuPrivilegeClient.resetForTest()
        Uid2000PrivilegeEngine.resetForTest()
        BootFlagStore.resetForTest(ctx)
        BootReceiver.cancelPendingChecksForTest()
        runCatching { File(ctx.filesDir, "ota").deleteRecursively() }
    }

    @Test
    fun testBridgeOtaAccessGuardManualOnlyAndSystemStatusVersionFields() {
        val context: Context = RuntimeEnvironment.getApplication()
        val rawBridge = BydRawBridge(context).apply { initialize() }
        val emitter = CapturingEmitter()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, emitter)
        try {
            RustCoreBridge.pluginCreate("""{"id":"ext-net-card","name":"NetCard","slot":"extra-cards","permissions":["net.access"]}""")
            val settingsTok = bridge.issueHostPluginContext("core-settings-studio")
            val dashTok = bridge.issueHostPluginContext("__dashboard__")
            val thirdTok = bridge.issueHostPluginContext("ext-net-card")

            // 1. getSystemStatusFor 必须包含 versionName / versionCode / rustKernelReady
            val sys = JSONObject(bridge.getSystemStatusFor(settingsTok))
            assertTrue(sys.optString("versionName").isNotBlank())
            assertTrue(sys.optInt("versionCode") >= 200)
            assertTrue(sys.optBoolean("rustKernelReady", false))

            // 2. 初始状态必须为 idle（0 自动联网、0 打扰）
            val initOta = JSONObject(bridge.otaGetStatusFor(settingsTok))
            assertTrue(initOta.optBoolean("ok"))
            assertEquals("idle", initOta.optString("phase"))
            assertEquals(0L, initOta.optLong("lastCheckedAtMs"))

            // 3. 未绑定句柄、__dashboard__ 与第三方插件调用 OTA 接口一律硬拦截
            for (badTok in listOf("", "core-settings-studio", dashTok, thirdTok)) {
                assertTrue(JSONObject(bridge.otaGetStatusFor(badTok)).optBoolean("denied"))
                assertTrue(JSONObject(bridge.otaCancelDownloadFor(badTok)).optBoolean("denied"))
                assertTrue(JSONObject(bridge.otaInstallNowFor(badTok)).optBoolean("denied"))
                assertTrue(JSONObject(bridge.otaSetCustomUrlFor(badTok, "https://github.com/a.json")).optBoolean("denied"))
            }

            // 4. 自定义源地址校验：拒绝明文 http:// 与内网 SSRF IP，放行公网 https:// 并支持空串恢复默认源
            assertFalse(JSONObject(bridge.otaSetCustomUrlFor(settingsTok, "http://example.com/latest.json")).optBoolean("ok"))
            assertFalse(JSONObject(bridge.otaSetCustomUrlFor(settingsTok, "https://192.168.1.9:8443/latest.json")).optBoolean("ok"))
            val savedCustom = JSONObject(bridge.otaSetCustomUrlFor(settingsTok, "https://ota.example.org/dicore/latest.json"))
            assertTrue(savedCustom.optBoolean("ok"))
            assertEquals("https://ota.example.org/dicore/latest.json", savedCustom.optString("effectiveUrl"))

            val resetDefault = JSONObject(bridge.otaSetCustomUrlFor(settingsTok, ""))
            assertTrue(resetDefault.optBoolean("ok"))
            assertEquals(OtaUpgradeCoordinator.DEFAULT_MANIFEST_URL, resetDefault.optString("effectiveUrl"))
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testSimLoopbackTlsPinningHttpRangeResumeParkGearGateAndDualTrackUpgrade() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val shadowApp = Shadows.shadowOf(app)
        val shadowPm = Shadows.shadowOf(context.packageManager)
        while (shadowApp.nextStartedActivity != null) { /* 清空历史队列 */ }
        Robolectric.setupContentProvider(ApkInstallFileProvider::class.java, ApkInstallFileProvider.authorityFor(context))

        // 1. 生成单测内存 Ed25519 升级签发密钥对与真实自签名 X.509 TLS 服务器证书
        val edKp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val rawEdPub32 = edKp.public.encoded.takeLast(32).toByteArray()
        JvmOtaFallback.pubkeyHexOverrideForTest = toHex(rawEdPub32)

        val (tlsCert, tlsPrivKey) = generateInMemorySelfSignedRsaCert()
        val tlsCertSha256Hex = toHex(MessageDigest.getInstance("SHA-256").digest(tlsCert.encoded))

        // 2. 构造两份模拟 APK（bydDirect 无 HOME 类别，standardLauncher 含 HOME 类别）及不同证书签名对照
        val officialSignerBytes = "dicore-same-release-cert-der".toByteArray(Charsets.UTF_8)
        val rogueSignerBytes = "rogue-repackaged-cert-der".toByteArray(Charsets.UTF_8)
        val officialCertSha256 = MessageDigest.getInstance("SHA-256").digest(officialSignerBytes)
        val rogueCertSha256 = MessageDigest.getInstance("SHA-256").digest(rogueSignerBytes)
        val archiveRegistry = LinkedHashMap<String, Triple<String, Long, ByteArray>>()

        installSelfPackageInShadowPm(shadowPm, context.packageName, 208L, "0.2.8-sim", officialSignerBytes)

        val bydDirectApkBytes = buildSyntheticApkZipBytes(includeHomeCategory = false, payloadSize = 96 * 1024)
        val stdLauncherApkBytes = buildSyntheticApkZipBytes(includeHomeCategory = true, payloadSize = 98 * 1024)
        val bydDirectSha256 = toHex(MessageDigest.getInstance("SHA-256").digest(bydDirectApkBytes))
        val stdLauncherSha256 = toHex(MessageDigest.getInstance("SHA-256").digest(stdLauncherApkBytes))

        val rangeRequestHits = AtomicInteger(0)
        val tlsServer = LocalPinnedHttpsOtaServer(
            cert = tlsCert,
            privateKey = tlsPrivKey,
            bydApkBytes = bydDirectApkBytes,
            stdApkBytes = stdLauncherApkBytes,
            onRange206Served = { rangeRequestHits.incrementAndGet() }
        )
        tlsServer.start()
        SimLoopbackPinnedTls.loopbackPortOverrideForTest = tlsServer.port

        try {
            val feedUrl = "https://127.0.0.1:${tlsServer.port}/latest.json"
            val bydUrl = "https://127.0.0.1:${tlsServer.port}/apks/cc.dicore.caros-v0.2.9-sim-byd-direct.apk"
            val stdUrl = "https://127.0.0.1:${tlsServer.port}/apks/cc.dicore.caros-v0.2.9-sim-standard-launcher.apk"
            tlsServer.manifestJson = buildSignedManifestJson(
                edPrivKey = edKp.private,
                versionCode = 209,
                versionName = "0.2.9-sim",
                bydSize = bydDirectApkBytes.size.toLong(),
                bydSha256 = bydDirectSha256,
                bydUrl = bydUrl,
                stdSize = stdLauncherApkBytes.size.toLong(),
                stdSha256 = stdLauncherSha256,
                stdUrl = stdUrl
            )

            // 3. 验证 SimDebugReceiver 注入保护：真车硬件在线或非 -sim 正式版时 100% 拒绝注入
            SimDebugReceiver(
                callingUidProvider = { SimDebugReceiver.ADB_SHELL_UID },
                isRealCarHardwareProvider = { true }
            ).onReceive(
                context,
                Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE)
                    .putExtra("ota_sim_feed_url", feedUrl)
                    .putExtra("ota_sim_cert_sha256", tlsCertSha256Hex)
            )
            assertEquals("", RustCoreBridge.getKv(OtaHttpsDownloader.KV_CUSTOM_MANIFEST_URL, ""))

            SimDebugReceiver.versionNameProviderForTest = { "0.2.8" } // 正式版无 -sim 后缀
            SimDebugReceiver(
                callingUidProvider = { SimDebugReceiver.ADB_SHELL_UID },
                isRealCarHardwareProvider = { false }
            ).onReceive(
                context,
                Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE)
                    .putExtra("ota_sim_feed_url", feedUrl)
                    .putExtra("ota_sim_cert_sha256", tlsCertSha256Hex)
            )
            assertEquals("", RustCoreBridge.getKv(OtaHttpsDownloader.KV_CUSTOM_MANIFEST_URL, ""))

            // 恢复 0.2.8-sim 模拟版后正常写入 KV
            SimDebugReceiver.versionNameProviderForTest = { "0.2.8-sim" }
            SimDebugReceiver(
                callingUidProvider = { SimDebugReceiver.ADB_SHELL_UID },
                isRealCarHardwareProvider = { false }
            ).onReceive(
                context,
                Intent(SimDebugReceiver.ACTION_DICORE_SIM_STATE)
                    .putExtra("ota_sim_feed_url", feedUrl)
                    .putExtra("ota_sim_cert_sha256", "0".repeat(64)) // 先故意注入错误证书指纹
            )
            assertEquals(feedUrl, RustCoreBridge.getKv(OtaHttpsDownloader.KV_CUSTOM_MANIFEST_URL, ""))

            val emitter = CapturingEmitter()
            var simulatedUid2000Ready = false
            val executor = ApkUpgradeExecutor(context, emitter).apply {
                currentVersionCodeProviderForTest = { 208L }
                selfCertSha256ProviderForTest = { officialCertSha256 }
                archiveInspectorOverrideForTest = { file ->
                    archiveRegistry[file.canonicalPath]?.let { (pkg, verCode, certSha) ->
                        ApkUpgradeExecutor.ArchiveApkMeta(
                            packageName = pkg,
                            versionCode = verCode,
                            versionName = "0.2.9-sim",
                            certSha256Bytes = certSha,
                            hasHomeCategory = ApkUpgradeExecutor.detectHomeCategoryInApk(file)
                        )
                    }
                }
            }
            val downloader = OtaHttpsDownloader(
                isSimBuildProvider = { true },
                isRealBydHardwareProvider = { false }
            )
            val coordinator = OtaUpgradeCoordinator(
                context = context,
                emitter = emitter,
                apkUpgradeExecutor = executor,
                downloader = downloader,
                isBydDirectProvider = { true },
                currentVersionCodeProvider = { 208 },
                currentVersionNameProvider = { "0.2.8-sim" },
                uid2000ReadyProvider = { simulatedUid2000Ready }
            )

            // 4. 错误 TLS 证书指纹握手必须立即失败并落入 error 态（真实后台线程执行，零主线程阻塞）
            val badCertLatch = emitter.prepareRpcWait("chk_bad_cert")
            coordinator.checkUpdateAsync("chk_bad_cert")
            assertTrue(badCertLatch.await(5, TimeUnit.SECONDS))
            assertEquals("error", coordinator.getStatusJson().optString("phase"))

            // 注入正确 X.509 DER SHA-256 指纹后，真实 TLS 回环握手 + Ed25519 验签通过 -> update_available
            RustCoreBridge.setKv(OtaHttpsDownloader.KV_SIM_LOOPBACK_CERT_SHA256, tlsCertSha256Hex)
            val okCheckLatch = emitter.prepareRpcWait("chk_ok")
            coordinator.checkUpdateAsync("chk_ok")
            assertTrue(okCheckLatch.await(5, TimeUnit.SECONDS))
            val availSnap = coordinator.getStatusJson()
            assertEquals(
                "checkUpdate 失败详情=$availSnap | srvErr=${tlsServer.lastServerError}",
                "update_available",
                availSnap.optString("phase")
            )
            assertEquals("0.2.9-sim", availSnap.optString("latestVersionName"))
            assertEquals("bydDirect", availSnap.optString("selectedVariant"))

            // 5. 预置前半段 .part 断点文件 + 处于 D 挡 42 km/h 行驶态 -> 触发 HTTP Range 206 续传，校验通过后自动锁入 waiting_park_gear
            val otaDir = File(context.filesDir, "ota").apply { mkdirs() }
            val bydPartFile = File(otaDir, "cc.dicore.caros-v0.2.9-sim-byd-direct.apk.part")
            val partialOffset = (bydDirectApkBytes.size / 2).coerceAtLeast(16)
            bydPartFile.writeBytes(bydDirectApkBytes.copyOfRange(0, partialOffset))
            val bydTargetFile = File(otaDir, "cc.dicore.caros-v0.2.9-sim-byd-direct.apk")
            archiveRegistry[bydTargetFile.canonicalPath] = Triple("cc.dicore.caros", 209L, officialCertSha256)

            RustCoreBridge.simApplyCommand("patch", """{"gear":"D","speed":42}""", "")
            val rangeDlLatch = emitter.prepareRpcWait("dl_range_resume")
            coordinator.startDownloadAsync("dl_range_resume", preferStandardLauncher = true)
            assertTrue(rangeDlLatch.await(8, TimeUnit.SECONDS))
            assertEquals("必须命中 HTTP Range 206 断点续传", 1, rangeRequestHits.get())
            assertFalse("续传合并完成后 .part 临时文件必须已清理提升", bydPartFile.exists())
            assertTrue(bydTargetFile.isFile)
            assertEquals("无 UID 2000 时必须锁定下载 bydDirect", "bydDirect", coordinator.getStatusJson().optString("selectedVariant"))
            assertEquals("D 挡行驶中下载校验完成必须进入 waiting_park_gear 锁死态", "waiting_park_gear", coordinator.getStatusJson().optString("phase"))

            // D 挡强点 installNow 必须被硬拦截
            val blockedInD = coordinator.installNow()
            assertFalse(blockedInD.optBoolean("ok"))
            assertTrue(blockedInD.optBoolean("waitingParkGear"))
            assertNull(shadowApp.nextStartedActivity)

            // R 挡 / N 挡即使车速为 0 也继续保持 waiting_park_gear
            for (nonPark in listOf("R", "N")) {
                val tel = RustCoreBridge.simApplyCommand("patch", """{"gear":"$nonPark","speed":0}""", "")
                coordinator.onTelemetryUpdated(tel)
                assertEquals("waiting_park_gear", coordinator.getStatusJson().optString("phase"))
            }

            // 挂回 P 挡且车速 0 -> 秒级自动解锁为 ready_to_install 并推送 ota.state！
            val pTel = RustCoreBridge.simApplyCommand("patch", """{"gear":"P","speed":0}""", "")
            coordinator.onTelemetryUpdated(pTel)
            assertEquals("ready_to_install", coordinator.getStatusJson().optString("phase"))
            assertTrue(emitter.events.any { it.first == "ota.state" && it.second.optString("phase") == "ready_to_install" })

            // 6. 校验签名证书不一致硬拦截（模拟 APK 被异源重打包证书签名）
            archiveRegistry[bydTargetFile.canonicalPath] = Triple("cc.dicore.caros", 209L, rogueCertSha256)
            val certMismatchRes = coordinator.installNow()
            assertFalse(certMismatchRes.optBoolean("ok"))
            assertEquals(ApkUpgradeExecutor.CERT_MISMATCH_ERROR, certMismatchRes.optString("error"))

            // 校验非 UID 2000 模式下硬拦截含 CATEGORY_HOME 的 standardLauncher 包
            val fakeHomeFile = File(otaDir, "cc.dicore.caros-home-test.apk").apply { writeBytes(stdLauncherApkBytes) }
            archiveRegistry[fakeHomeFile.canonicalPath] = Triple("cc.dicore.caros", 209L, officialCertSha256)
            assertTrue(
                "非 UID 2000 模式必须硬拦截包含 CATEGORY_HOME 的安装包",
                executor.validateApkForInstall(fakeHomeFile, isOtaMode = true, requireNoHomeCategory = true).isFailure
            )

            // 恢复同源证书，测试轨道 A（无特权：首次跳未知来源设置页 -> onHostResumed 自动续调 content:// 系统安装器）
            archiveRegistry[bydTargetFile.canonicalPath] = Triple("cc.dicore.caros", 209L, officialCertSha256)
            var allowUnknownSources = false
            executor.canRequestPackageInstallsChecker = { allowUnknownSources }
            val trackAPermStep = coordinator.installNow()
            assertTrue(trackAPermStep.optBoolean("ok"))
            assertTrue(trackAPermStep.optBoolean("awaitingUnknownSourcesPermission"))
            val permIntent = shadowApp.nextStartedActivity
            assertNotNull(permIntent)
            assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, permIntent.action)

            allowUnknownSources = true
            assertTrue("未知来源授权返回后 onHostResumed 必须自动续调系统安装器", coordinator.onHostResumed(context))
            val viewInstallIntent = shadowApp.nextStartedActivity
            assertNotNull(viewInstallIntent)
            assertEquals(Intent.ACTION_VIEW, viewInstallIntent.action)
            assertEquals(ApkInstallFileProvider.buildUriForApkFile(context, bydTargetFile), viewInstallIntent.data)

            // 7. 测试轨道 B（UID 2000 已就绪 + 勾选切换为 standardLauncher 版）：验证 pm install -r 零 -d、零默认桌面锁死
            BootFlagStore.resetForTest(context)
            val executedUid2000Cmds = CopyOnWriteArrayList<String>()
            val uid2000InstallLatch = CountDownLatch(1)
            simulatedUid2000Ready = true
            ShizukuPrivilegeClient.overrideBackendForTest(object : ShizukuPrivilegeClient.Backend {
                override fun isManagerInstalled(context: Context): Boolean = true
                override fun pingBinder(): Boolean = true
                override fun checkSelfPermission(): Int = PackageManager.PERMISSION_GRANTED
                override fun requestPermission(requestCode: Int) {}
                override fun execRemoteShell(cmd: String, timeoutMs: Int): JSONObject {
                    executedUid2000Cmds.add(cmd)
                    uid2000InstallLatch.countDown()
                    return JSONObject()
                        .put("ok", true)
                        .put("exitCode", 0)
                        .put("output", "SELF_UPGRADE_DISPATCHED")
                        .put("channel", "Shizuku")
                }
            })

            val stdTargetFile = File(otaDir, "cc.dicore.caros-v0.2.9-sim-standard-launcher.apk")
            archiveRegistry[stdTargetFile.canonicalPath] = Triple("cc.dicore.caros", 209L, officialCertSha256)
            val privChkLatch = emitter.prepareRpcWait("chk_priv")
            coordinator.checkUpdateAsync("chk_priv")
            assertTrue(privChkLatch.await(5, TimeUnit.SECONDS))
            val stdDlLatch = emitter.prepareRpcWait("dl_std")
            coordinator.startDownloadAsync("dl_std", preferStandardLauncher = true)
            assertTrue(stdDlLatch.await(8, TimeUnit.SECONDS))
            assertEquals("standardLauncher", coordinator.getStatusJson().optString("selectedVariant"))
            assertEquals("ready_to_install", coordinator.getStatusJson().optString("phase"))

            val trackBRes = coordinator.installNow()
            assertTrue(trackBRes.optBoolean("ok"))
            assertEquals("uid2000", trackBRes.optString("track"))
            assertTrue(uid2000InstallLatch.await(5, TimeUnit.SECONDS))
            assertEquals(1, executedUid2000Cmds.size)
            val dispatchedCmd = executedUid2000Cmds.single()
            assertTrue(dispatchedCmd.contains("nohup sh -c"))
            assertTrue(dispatchedCmd.contains("pm install -r \"${ApkUpgradeExecutor.OTA_STAGE_APK_PATH}\""))
            assertFalse("OTA 路径严禁携带 -d 降级参数", dispatchedCmd.contains("pm install -r -d"))
            assertFalse("严禁执行 set-home-activity 静默锁死默认桌面", dispatchedCmd.contains("set-home-activity"))
            assertFalse("严禁执行 add-role-holder 静默锁死默认桌面", dispatchedCmd.contains("add-role-holder"))

            // 8. 验证 BootReceiver 收到 ACTION_MY_PACKAGE_REPLACED 时一次性自唤醒（即使 launcher.boot == false 且曾停留在原车桌面）与 Toast
            BootFlagStore.setBootAutoLaunchEnabled(context, false, explicit = true)
            BootFlagStore.setUserStayingOnOemHome(context, true)
            while (shadowApp.nextStartedActivity != null) { /* 清空启动队列 */ }
            ShadowToast.reset()

            BootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val relaunched = shadowApp.nextStartedActivity
            assertNotNull("命中一次性 OTA 升级标记时即使 launcher.boot=false 也必须无条件拉回迪核桌面", relaunched)
            assertEquals(MainActivity::class.java.name, relaunched.component?.className)
            assertEquals("🎉 已成功升级至 v0.2.9-sim", ShadowToast.getTextOfLatestToast())

            // 一次性消费后再次收到 ACTION_MY_PACKAGE_REPLACED（launcher.boot=false）不得重复唤醒
            while (shadowApp.nextStartedActivity != null) { /* 清空队列 */ }
            BootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            assertNull("一次性升级自唤醒标记消费后不得重复触发", shadowApp.nextStartedActivity)

            // 超过 3 分钟 TTL 有效期后标记自动作废
            var fakeNow = 1_000_000L
            BootFlagStore.clockEpochMsProvider = { fakeNow }
            BootFlagStore.markPendingOtaRelaunch(context, "0.2.10-sim")
            fakeNow += BootFlagStore.PENDING_OTA_RELAUNCH_TTL_MS + 1_000L
            assertNull("超过 3 分钟有效期的残留升级标记必须自动失效", BootFlagStore.consumePendingOtaRelaunch(context))

            coordinator.shutdown()
        } finally {
            tlsServer.close()
        }
    }

    @Suppress("DEPRECATION")
    private fun installSelfPackageInShadowPm(
        shadowPm: org.robolectric.shadows.ShadowPackageManager,
        pkgName: String,
        verCode: Long,
        verName: String,
        certBytes: ByteArray
    ) {
        val info = PackageInfo().apply {
            packageName = pkgName
            versionCode = verCode.toInt()
            longVersionCode = verCode
            versionName = verName
            signatures = arrayOf(Signature(certBytes))
        }
        shadowPm.installPackage(info)
    }

    private fun buildSyntheticApkZipBytes(includeHomeCategory: Boolean, payloadSize: Int): ByteArray {
        val manifestText = if (includeHomeCategory) {
            "<manifest package=\"cc.dicore.caros\"><category android:name=\"android.intent.category.HOME\"/></manifest>"
        } else {
            "<manifest package=\"cc.dicore.caros\"><category android:name=\"android.intent.category.LAUNCHER\"/></manifest>"
        }
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(manifestText.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write(ByteArray(payloadSize) { idx -> (idx and 0x7F).toByte() })
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun buildSignedManifestJson(
        edPrivKey: PrivateKey,
        versionCode: Int,
        versionName: String,
        bydSize: Long,
        bydSha256: String,
        bydUrl: String,
        stdSize: Long,
        stdSha256: String,
        stdUrl: String
    ): String {
        val minCompat = 200
        val publishedAt = "2027-01-02T23:00:00+08:00"
        val bydFile = "cc.dicore.caros-v$versionName-byd-direct.apk"
        val stdFile = "cc.dicore.caros-v$versionName-standard-launcher.apk"
        val changelog = listOf(
            "新增设置页左侧栏「关于」页面与纯手动主动在线升级闭环",
            "新增 Rust dicore-ota 独立模块（Ed25519 清单验签、防降级与 P 挡驻车安全联锁）",
            "打通无特权直装免拦截覆盖与 UID 2000 零弹窗静默升级双通道"
        )
        val canonical = buildString {
            append("dicore-ota-v1\n")
            append(versionCode).append('\n')
            append(versionName).append('\n')
            append(minCompat).append('\n')
            append(publishedAt).append('\n')
            append(bydFile).append('\n')
            append(bydSize).append('\n')
            append(bydSha256.lowercase(Locale.ROOT)).append('\n')
            append(stdFile).append('\n')
            append(stdSize).append('\n')
            append(stdSha256.lowercase(Locale.ROOT)).append('\n')
            append(changelog.joinToString("\n"))
        }
        val signer = java.security.Signature.getInstance("Ed25519")
        signer.initSign(edPrivKey)
        signer.update(canonical.toByteArray(Charsets.UTF_8))
        val sigHex = toHex(signer.sign())

        return JSONObject()
            .put("schemaVersion", 1)
            .put("versionCode", versionCode)
            .put("versionName", versionName)
            .put("minCompatibleCode", minCompat)
            .put("publishedAt", publishedAt)
            .put("changelog", JSONArray(changelog))
            .put(
                "packages",
                JSONObject()
                    .put(
                        "bydDirect",
                        JSONObject()
                            .put("fileName", bydFile)
                            .put("size", bydSize)
                            .put("sha256", bydSha256)
                            .put("urls", JSONArray(listOf(bydUrl)))
                    )
                    .put(
                        "standardLauncher",
                        JSONObject()
                            .put("fileName", stdFile)
                            .put("size", stdSize)
                            .put("sha256", stdSha256)
                            .put("urls", JSONArray(listOf(stdUrl)))
                    )
            )
            .put("signatureEd25519", sigHex)
            .toString()
    }

    /** 轻量本地 `SSLServerSocket` HTTPS 测试服务器（完整支持 `HTTP Range: bytes=<start>-` `206 Partial Content` 断点续传）。 */
    private class LocalPinnedHttpsOtaServer(
        cert: X509Certificate,
        privateKey: PrivateKey,
        private val bydApkBytes: ByteArray,
        private val stdApkBytes: ByteArray,
        private val onRange206Served: () -> Unit
    ) {
        private val serverSocket: SSLServerSocket
        val port: Int

        @Volatile
        var manifestJson: String = "{}"

        @Volatile
        var lastServerError: String = ""

        init {
            val ks = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("sim", privateKey, "sim".toCharArray(), arrayOf(cert))
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(ks, "sim".toCharArray())
            }
            val sslCtx = SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, SecureRandom())
            }
            serverSocket = sslCtx.serverSocketFactory.createServerSocket(
                0,
                16,
                InetAddress.getByName("127.0.0.1")
            ) as SSLServerSocket
            port = serverSocket.localPort
        }

        fun start() {
            Thread({
                while (!serverSocket.isClosed) {
                    val client = try {
                        serverSocket.accept() as SSLSocket
                    } catch (_: Throwable) {
                        break
                    }
                    Thread({
                        client.use { sock ->
                            try {
                                sock.soTimeout = 8_000
                                sock.startHandshake()
                                val rawIn = BufferedInputStream(sock.inputStream)
                                val out = sock.outputStream
                                val reqLine = readLineAscii(rawIn) ?: return@use
                                val path = reqLine.split(' ').getOrNull(1)?.substringBefore('?').orEmpty()
                                var rangeStart = 0
                                var hasRange = false
                                while (true) {
                                    val h = readLineAscii(rawIn) ?: break
                                    if (h.isEmpty()) break
                                    if (h.lowercase(Locale.ROOT).startsWith("range:")) {
                                        val m = Regex("bytes=(\\d+)-").find(h)
                                        if (m != null) {
                                            rangeStart = m.groupValues[1].toInt()
                                            hasRange = true
                                        }
                                    }
                                }
                                when {
                                    path == "/latest.json" -> {
                                        val bytes = manifestJson.toByteArray(Charsets.UTF_8)
                                        out.write(
                                            ("HTTP/1.1 200 OK\r\n" +
                                                "Content-Type: application/json; charset=utf-8\r\n" +
                                                "Content-Length: ${bytes.size}\r\n" +
                                                "Connection: close\r\n\r\n").toByteArray()
                                        )
                                        out.write(bytes)
                                    }
                                    path.endsWith("-byd-direct.apk") || path.endsWith("-standard-launcher.apk") -> {
                                        val full = if (path.endsWith("-standard-launcher.apk")) stdApkBytes else bydApkBytes
                                        if (hasRange && rangeStart in 1 until full.size) {
                                            onRange206Served()
                                            val slice = full.copyOfRange(rangeStart, full.size)
                                            out.write(
                                                ("HTTP/1.1 206 Partial Content\r\n" +
                                                    "Content-Type: application/vnd.android.package-archive\r\n" +
                                                    "Content-Range: bytes $rangeStart-${full.size - 1}/${full.size}\r\n" +
                                                    "Content-Length: ${slice.size}\r\n" +
                                                    "Connection: close\r\n\r\n").toByteArray()
                                            )
                                            out.write(slice)
                                        } else {
                                            out.write(
                                                ("HTTP/1.1 200 OK\r\n" +
                                                    "Content-Type: application/vnd.android.package-archive\r\n" +
                                                    "Content-Length: ${full.size}\r\n" +
                                                    "Connection: close\r\n\r\n").toByteArray()
                                            )
                                            out.write(full)
                                        }
                                    }
                                    else -> {
                                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                    }
                                }
                                out.flush()
                                // 等待客户端读完响应主动关闭，避免 Windows 回环 TLS 1.3 提前 close 触发 EOF
                                runCatching {
                                    sock.soTimeout = 400
                                    while (rawIn.read() >= 0) { /* drain until client FIN */ }
                                }
                            } catch (t: Throwable) {
                                lastServerError = "${t.javaClass.simpleName}: ${t.message}"
                            }
                        }
                    }, "test-ota-https-client").apply { isDaemon = true; start() }
                }
            }, "test-ota-https-accept").apply { isDaemon = true; start() }
        }

        fun close() {
            runCatching { serverSocket.close() }
        }

        private fun readLineAscii(input: InputStream): String? {
            val baos = ByteArrayOutputStream(128)
            while (baos.size() < 4096) {
                val b = input.read()
                if (b < 0) return if (baos.size() == 0) null else baos.toString("UTF-8").trimEnd('\r')
                if (b == '\n'.code) return baos.toString("UTF-8").trimEnd('\r')
                baos.write(b)
            }
            return baos.toString("UTF-8").trimEnd('\r')
        }
    }

    /** 纯标准 JCA 内存编码自签名 X.509 v3 RSA-2048 证书（零磁盘私钥文件、零 `sun.*` 内部包依赖）。 */
    private fun generateInMemorySelfSignedRsaCert(): Pair<X509Certificate, PrivateKey> {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        // OID 1.2.840.113549.1.1.11 (sha256WithRSAEncryption) + NULL
        val sha256RsaAlgId = derTag(
            0x30,
            derTag(0x06, byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0b)) +
                byteArrayOf(0x05, 0x00)
        )
        // Name: RDN CN (2.5.4.3) = "127.0.0.1"
        val cnAttr = derTag(
            0x30,
            derTag(0x06, byteArrayOf(0x55, 0x04, 0x03)) +
                derTag(0x0c, "127.0.0.1".toByteArray(Charsets.UTF_8))
        )
        val x500Name = derTag(0x30, derTag(0x31, cnAttr))
        val validity = derTag(
            0x30,
            derTag(0x17, "250101000000Z".toByteArray(Charsets.US_ASCII)) +
                derTag(0x17, "350101000000Z".toByteArray(Charsets.US_ASCII))
        )
        val versionV3 = derTag(0xa0, derTag(0x02, byteArrayOf(0x02)))
        val serial = derTag(0x02, byteArrayOf(0x01))
        val tbs = derTag(
            0x30,
            versionV3 + serial + sha256RsaAlgId + x500Name + validity + x500Name + kp.public.encoded
        )
        val sig = java.security.Signature.getInstance("SHA256withRSA").run {
            initSign(kp.private)
            update(tbs)
            sign()
        }
        val sigBitString = derTag(0x03, byteArrayOf(0x00) + sig)
        val certDer = derTag(0x30, tbs + sha256RsaAlgId + sigBitString)
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        return cert to kp.private
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val len = content.size
        val lenBytes = when {
            len < 128 -> byteArrayOf(len.toByte())
            len < 256 -> byteArrayOf(0x81.toByte(), len.toByte())
            else -> byteArrayOf(0x82.toByte(), ((len ushr 8) and 0xFF).toByte(), (len and 0xFF).toByte())
        }
        return byteArrayOf(tag.toByte()) + lenBytes + content
    }

    private fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }
}
