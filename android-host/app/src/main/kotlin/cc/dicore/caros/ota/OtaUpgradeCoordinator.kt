package cc.dicore.caros.ota

import android.content.Context
import cc.dicore.caros.BuildConfig
import cc.dicore.caros.MainActivity
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.SafePublicHttpsTransport
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 纯手动主动在线升级（OTA）状态协调器。
 *
 * 100% 遵守纯手动触发原则：开机或打开设置页时绝不自动发起任何网络请求；
 * 仅在车主点击「关于 -> 检查更新」时请求 `latest.json`，并通过 [HostEventEmitter] 实时向前端推送 `ota.state` 事件。
 */
class OtaUpgradeCoordinator(
    private val context: Context,
    private val emitter: HostEventEmitter,
    val apkUpgradeExecutor: ApkUpgradeExecutor = ApkUpgradeExecutor(context, emitter),
    private val downloader: OtaHttpsDownloader = OtaHttpsDownloader(),
    private val isBydDirectProvider: () -> Boolean = { BuildConfig.BYD_DIRECT_INSTALL },
    private val currentVersionCodeProvider: () -> Int = { BuildConfig.VERSION_CODE },
    private val currentVersionNameProvider: () -> String = { BuildConfig.VERSION_NAME },
    private val uid2000ReadyProvider: (allowBlockingProbe: Boolean) -> Boolean = { allowProbe ->
        Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = allowProbe) ||
            ShizukuPrivilegeClient.isAuthorized()
    }
) {

    companion object {
        /** 官方默认 GitHub Releases `latest.json` 分发源地址。 */
        const val DEFAULT_MANIFEST_URL =
            "https://github.com/moco-zero/dicore-os/releases/latest/download/latest.json"
    }

    private val lock = Any()
    private val otaWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dicore-ota-worker").apply { isDaemon = true }
    }

    private var phase: String = "idle"
    private var lastCheckedAtMs: Long = 0L
    private var lastManifestRawJson: String = ""
    private var lastEvaluationObj: JSONObject? = null
    private var selectedVariant: String = "bydDirect"
    private var preferStandardLauncherFlag: Boolean = false
    private var downloadedBytes: Long = 0L
    private var totalBytes: Long = 0L
    private var verifiedApkFile: File? = null
    private var lastError: String = ""
    private var activeCancelSignal: AtomicBoolean? = null

    /** 释放后台单线程下载器并取消任何进行中的传输任务（由 `CarOSNativeBridge.shutdown()` 调用）。 */
    fun shutdown() {
        cancelDownload()
        runCatching { otaWorker.shutdownNow() }
    }

    /** 读取当前完整 OTA 状态快照 JSON（零网络请求）。 */
    fun getStatusJson(): JSONObject = synchronized(lock) {
        buildStatusSnapshotLocked()
    }

    /** 宿主 `MainActivity.onResume` 回到前台时检查是否需要续装刚授予未知来源安装权限的 OTA 包。 */
    fun onHostResumed(activityContext: Context? = MainActivity.getActiveActivity()): Boolean =
        apkUpgradeExecutor.resumePendingSystemInstallIfPermitted(activityContext)

    /**
     * 实时响应 `car.telemetry` 车况更新：当升级包已通过三重校验处于待安装态（`waiting_park_gear` / `ready_to_install`）时，
     * 挂入 `D/R/N` 挡秒级加锁，挂回 `P` 挡且 `speed == 0` 秒级自动解锁并推送 `ota.state`。
     */
    fun onTelemetryUpdated(telemetryJson: String) {
        val toPush = synchronized(lock) {
            if (verifiedApkFile == null || (phase != "waiting_park_gear" && phase != "ready_to_install")) {
                return
            }
            val (gear, speed) = parseGearAndSpeed(telemetryJson)
            val gate = JSONObject(RustCoreBridge.otaEvaluateParkGate(gear, speed))
            val nextPhase = if (gate.optBoolean("allowed", false)) "ready_to_install" else "waiting_park_gear"
            if (nextPhase == phase) return
            phase = nextPhase
            buildStatusSnapshotLocked(parkGateOverride = gate)
        }
        emitter.dispatchEventToJs("ota.state", toPush.toString())
    }

    /** 保存或清除（传空串恢复默认源）自定义升级清单 `latest.json` 地址。 */
    fun setCustomManifestUrl(rawUrl: String): JSONObject {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            RustCoreBridge.setKv(OtaHttpsDownloader.KV_CUSTOM_MANIFEST_URL, "")
            val snap = synchronized(lock) { buildStatusSnapshotLocked() }
            emitter.dispatchEventToJs("ota.state", snap.toString())
            return JSONObject()
                .put("ok", true)
                .put("customUrl", "")
                .put("effectiveUrl", DEFAULT_MANIFEST_URL)
                .put("status", snap)
        }

        val validationErr = validateCustomManifestUrlSyntax(trimmed)
        if (validationErr != null) {
            return JSONObject().put("ok", false).put("error", validationErr)
        }

        RustCoreBridge.setKv(OtaHttpsDownloader.KV_CUSTOM_MANIFEST_URL, trimmed)
        val snap = synchronized(lock) { buildStatusSnapshotLocked() }
        emitter.dispatchEventToJs("ota.state", snap.toString())
        return JSONObject()
            .put("ok", true)
            .put("customUrl", trimmed)
            .put("effectiveUrl", trimmed)
            .put("status", snap)
    }

    /** 手动发起升级清单检查与 Ed25519 验签（后台线程执行，实时推送 `ota.state` 并回调 `rpc.result`）。 */
    fun checkUpdateAsync(reqId: String) {
        val checkingSnap = synchronized(lock) {
            activeCancelSignal?.set(true)
            activeCancelSignal = null
            phase = "checking"
            lastError = ""
            verifiedApkFile = null
            downloadedBytes = 0L
            buildStatusSnapshotLocked()
        }
        emitter.dispatchEventToJs("ota.state", checkingSnap.toString())

        val task = Runnable {
            val url = resolveEffectiveManifestUrl()
            val customHost = resolveCustomAllowedHost()
            val fetchRes = downloader.fetchManifestJson(url, customHost)
            when (fetchRes) {
                is OtaHttpsDownloader.DownloadResult.Cancelled -> {
                    val snap = synchronized(lock) {
                        phase = "idle"
                        buildStatusSnapshotLocked()
                    }
                    emitter.dispatchEventToJs("ota.state", snap.toString())
                    emitter.dispatchRpcResult(reqId, ok = false, data = snap, error = "已取消检查更新")
                }
                is OtaHttpsDownloader.DownloadResult.Failure -> {
                    val snap = failAndBuildSnapshot(fetchRes.reason)
                    emitter.dispatchEventToJs("ota.state", snap.toString())
                    emitter.dispatchRpcResult(reqId, ok = false, data = snap, error = fetchRes.reason)
                }
                is OtaHttpsDownloader.DownloadResult.Success -> {
                    val uid2000 = uid2000ReadyProvider(true)
                    val evalStr = RustCoreBridge.otaVerifyAndEvaluateManifest(
                        manifestJson = fetchRes.value,
                        currentVersionCode = currentVersionCodeProvider(),
                        currentIsBydDirect = isBydDirectProvider(),
                        uid2000Ready = uid2000,
                        preferStandardLauncher = synchronized(lock) { preferStandardLauncherFlag }
                    )
                    val evalObj = runCatching { JSONObject(evalStr) }.getOrElse {
                        JSONObject().put("ok", false).put("error", "清单评估响应解析异常")
                    }
                    if (!evalObj.optBoolean("ok", false)) {
                        val err = evalObj.optString("error", "升级清单校验未通过")
                        val snap = failAndBuildSnapshot(err)
                        emitter.dispatchEventToJs("ota.state", snap.toString())
                        emitter.dispatchRpcResult(reqId, ok = false, data = snap, error = err)
                    } else {
                        val snap = synchronized(lock) {
                            lastCheckedAtMs = System.currentTimeMillis()
                            lastManifestRawJson = fetchRes.value
                            lastEvaluationObj = evalObj
                            selectedVariant = evalObj.optString("selectedVariant", "bydDirect")
                            val selPkg = evalObj.optJSONObject("selectedPackage")
                            totalBytes = selPkg?.optLong("size", 0L) ?: 0L
                            downloadedBytes = 0L
                            verifiedApkFile = null
                            lastError = ""
                            phase = if (evalObj.optBoolean("hasUpdate", false)) "update_available" else "up_to_date"
                            buildStatusSnapshotLocked()
                        }
                        emitter.dispatchEventToJs("ota.state", snap.toString())
                        emitter.dispatchRpcResult(reqId, ok = true, data = snap)
                    }
                }
            }
        }
        dispatchOtaWorker(task)
    }

    /** 手动启动升级安装包断点续传下载与 SHA-256 + 证书指纹三重校验。 */
    fun startDownloadAsync(reqId: String, preferStandardLauncher: Boolean) {
        val rawManifest = synchronized(lock) {
            if (phase == "downloading" || phase == "verifying") {
                val snap = buildStatusSnapshotLocked()
                emitter.dispatchRpcResult(reqId, ok = true, data = snap)
                return
            }
            lastManifestRawJson
        }
        if (rawManifest.isBlank()) {
            val err = "请先点击「检查更新」获取最新升级清单"
            val snap = failAndBuildSnapshot(err)
            emitter.dispatchEventToJs("ota.state", snap.toString())
            emitter.dispatchRpcResult(reqId, ok = false, data = snap, error = err)
            return
        }

        val cancelFlag = AtomicBoolean(false)
        synchronized(lock) {
            activeCancelSignal?.set(true)
            activeCancelSignal = cancelFlag
            preferStandardLauncherFlag = preferStandardLauncher
        }

        val task = Runnable {
            val uid2000 = uid2000ReadyProvider(true)
            val reEval = runCatching {
                JSONObject(
                    RustCoreBridge.otaVerifyAndEvaluateManifest(
                        manifestJson = rawManifest,
                        currentVersionCode = currentVersionCodeProvider(),
                        currentIsBydDirect = isBydDirectProvider(),
                        uid2000Ready = uid2000,
                        preferStandardLauncher = preferStandardLauncher
                    )
                )
            }.getOrElse { JSONObject().put("ok", false).put("error", "升级包策略复核异常") }

            if (!reEval.optBoolean("ok", false) || !reEval.optBoolean("hasUpdate", false)) {
                val err = reEval.optString("error", "当前无需下载升级包")
                val snap = failAndBuildSnapshot(err)
                emitter.dispatchEventToJs("ota.state", snap.toString())
                emitter.dispatchRpcResult(reqId, ok = false, data = snap, error = err)
                return@Runnable
            }

            val pkgObj = reEval.optJSONObject("selectedPackage") ?: JSONObject()
            val fileName = pkgObj.optString("fileName", "")
            val expectedSize = pkgObj.optLong("size", 0L)
            val expectedSha = pkgObj.optString("sha256", "")
            val urlsArr = pkgObj.optJSONArray("urls") ?: JSONArray()
            val urls = ArrayList<String>(urlsArr.length())
            for (i in 0 until urlsArr.length()) {
                urlsArr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { urls.add(it) }
            }

            val otaDir = File(context.filesDir, "ota")
            val partLen = File(otaDir, "$fileName.part").takeIf { it.isFile }?.length() ?: 0L

            val startSnap = synchronized(lock) {
                lastEvaluationObj = reEval
                selectedVariant = reEval.optString("selectedVariant", "bydDirect")
                totalBytes = expectedSize
                downloadedBytes = partLen.coerceAtMost(expectedSize)
                verifiedApkFile = null
                lastError = ""
                phase = "downloading"
                buildStatusSnapshotLocked()
            }
            emitter.dispatchEventToJs("ota.state", startSnap.toString())

            val dlRes = downloader.downloadApkWithResume(
                otaDir = otaDir,
                fileName = fileName,
                expectedSize = expectedSize,
                expectedSha256Hex = expectedSha,
                candidateUrls = urls,
                customAllowedHost = resolveCustomAllowedHost(),
                cancelSignal = cancelFlag
            ) { dlBytes, totBytes ->
                val progSnap = synchronized(lock) {
                    if (phase == "downloading") {
                        downloadedBytes = dlBytes
                        totalBytes = totBytes
                        buildStatusSnapshotLocked()
                    } else null
                }
                if (progSnap != null) {
                    emitter.dispatchEventToJs("ota.state", progSnap.toString())
                }
            }

            when (dlRes) {
                is OtaHttpsDownloader.DownloadResult.Cancelled -> {
                    val cancelSnap = synchronized(lock) {
                        if (activeCancelSignal === cancelFlag) activeCancelSignal = null
                        verifiedApkFile = null
                        if (phase == "downloading" || phase == "verifying") {
                            phase = if (lastEvaluationObj?.optBoolean("hasUpdate", false) == true) {
                                "update_available"
                            } else {
                                "idle"
                            }
                        }
                        buildStatusSnapshotLocked()
                    }
                    emitter.dispatchEventToJs("ota.state", cancelSnap.toString())
                    emitter.dispatchRpcResult(reqId, ok = false, data = cancelSnap, error = "已取消下载")
                }
                is OtaHttpsDownloader.DownloadResult.Failure -> {
                    val snap = failAndBuildSnapshot(dlRes.reason, clearSignal = cancelFlag)
                    emitter.dispatchEventToJs("ota.state", snap.toString())
                    emitter.dispatchRpcResult(reqId, ok = false, data = snap, error = dlRes.reason)
                }
                is OtaHttpsDownloader.DownloadResult.Success -> {
                    val verifyingSnap = synchronized(lock) {
                        downloadedBytes = expectedSize
                        totalBytes = expectedSize
                        phase = "verifying"
                        buildStatusSnapshotLocked()
                    }
                    emitter.dispatchEventToJs("ota.state", verifyingSnap.toString())

                    val apkCheck = apkUpgradeExecutor.validateApkForInstall(
                        apkFile = dlRes.value,
                        isOtaMode = true,
                        requireNoHomeCategory = !uid2000
                    )
                    if (apkCheck.isFailure) {
                        runCatching { dlRes.value.delete() }
                        val err = apkCheck.exceptionOrNull()?.message ?: "安装包签名或清单校验未通过"
                        val snap = failAndBuildSnapshot(err, clearSignal = cancelFlag)
                        emitter.dispatchEventToJs("ota.state", snap.toString())
                        emitter.dispatchRpcResult(reqId, ok = false, data = snap, error = err)
                        return@Runnable
                    }

                    val readySnap = synchronized(lock) {
                        if (activeCancelSignal === cancelFlag) activeCancelSignal = null
                        verifiedApkFile = dlRes.value
                        lastError = ""
                        val gate = evaluateCurrentParkGate()
                        phase = if (gate.optBoolean("allowed", false)) "ready_to_install" else "waiting_park_gear"
                        buildStatusSnapshotLocked(parkGateOverride = gate)
                    }
                    emitter.dispatchEventToJs("ota.state", readySnap.toString())
                    emitter.dispatchRpcResult(reqId, ok = true, data = readySnap)
                }
            }
        }
        dispatchOtaWorker(task)
    }

    /** 取消当前正在进行的安装包下载（保留 `.part` 分块供下次断点续传）。 */
    fun cancelDownload(): JSONObject {
        val snap = synchronized(lock) {
            activeCancelSignal?.set(true)
            activeCancelSignal = null
            verifiedApkFile = null
            lastError = ""
            if (phase == "downloading" || phase == "verifying" || phase == "checking") {
                phase = if (lastEvaluationObj?.optBoolean("hasUpdate", false) == true) {
                    "update_available"
                } else {
                    "idle"
                }
            }
            buildStatusSnapshotLocked()
        }
        emitter.dispatchEventToJs("ota.state", snap.toString())
        return JSONObject().put("ok", true).put("cancelled", true).put("status", snap)
    }

    /**
     * 在 `P` 挡驻车安全门禁放行前提下立即触发覆盖安装（`UID 2000` 走轨道 B 零弹窗静默升级，无特权走轨道 A 系统原生安装器）。
     */
    fun installNow(): JSONObject {
        val (apkFile, targetVerName) = synchronized(lock) {
            val f = verifiedApkFile
            val v = lastEvaluationObj?.optString("versionName", "").orEmpty()
            f to v
        }
        if (apkFile == null || !apkFile.isFile) {
            val err = "升级安装包尚未下载并校验就绪"
            val snap = failAndBuildSnapshot(err)
            emitter.dispatchEventToJs("ota.state", snap.toString())
            return JSONObject().put("ok", false).put("error", err).put("status", snap)
        }

        // 1. 强制复核当前挡位与车速（D/R/N 挡或车速 > 0.1 km/h 一律硬阻断）
        val gate = evaluateCurrentParkGate()
        if (!gate.optBoolean("allowed", false)) {
            val reason = gate.optString("reason", "行车途中严禁执行覆盖安装，请挂入 P 挡停稳后再试")
            val lockedSnap = synchronized(lock) {
                phase = "waiting_park_gear"
                buildStatusSnapshotLocked(parkGateOverride = gate)
            }
            emitter.dispatchEventToJs("ota.state", lockedSnap.toString())
            return JSONObject()
                .put("ok", false)
                .put("waitingParkGear", true)
                .put("error", reason)
                .put("status", lockedSnap)
        }

        val uid2000 = uid2000ReadyProvider(false)
        val preCheck = apkUpgradeExecutor.validateApkForInstall(
            apkFile = apkFile,
            isOtaMode = true,
            requireNoHomeCategory = !uid2000
        )
        if (preCheck.isFailure) {
            val err = preCheck.exceptionOrNull()?.message ?: "安装包安全核验未通过"
            val snap = failAndBuildSnapshot(err)
            emitter.dispatchEventToJs("ota.state", snap.toString())
            return JSONObject().put("ok", false).put("error", err).put("status", snap)
        }

        if (uid2000) {
            val installingSnap = synchronized(lock) {
                phase = "installing"
                buildStatusSnapshotLocked(parkGateOverride = gate)
            }
            emitter.dispatchEventToJs("ota.state", installingSnap.toString())

            val task = Runnable {
                val res = apkUpgradeExecutor.installViaUid2000(
                    apkFile = apkFile,
                    isOtaMode = true,
                    targetVersionName = targetVerName
                )
                if (!res.optBoolean("ok", false)) {
                    val err = res.optString("error", "UID 2000 特权覆盖升级执行失败")
                    val errSnap = failAndBuildSnapshot(err)
                    emitter.dispatchEventToJs("ota.state", errSnap.toString())
                }
            }
            dispatchOtaWorker(task)
            return JSONObject()
                .put("ok", true)
                .put("track", "uid2000")
                .put("privileged", true)
                .put("targetVersionName", targetVerName)
                .put("status", installingSnap)
        }

        // 轨道 A：普通无特权模式调起系统 PackageInstaller
        val actCtx = MainActivity.getActiveActivity() ?: context
        val launched = apkUpgradeExecutor.launchSystemPackageInstaller(
            activityContext = actCtx,
            apkFile = apkFile,
            isSelfUpgrade = true,
            targetVersionName = targetVerName
        )
        val afterSnap = synchronized(lock) {
            phase = if (launched) "ready_to_install" else "ready_to_install"
            buildStatusSnapshotLocked(parkGateOverride = gate)
        }
        emitter.dispatchEventToJs("ota.state", afterSnap.toString())
        return JSONObject()
            .put("ok", true)
            .put("track", "system_installer")
            .put("privileged", false)
            .put("installerLaunched", launched)
            .put("awaitingUnknownSourcesPermission", !launched)
            .put("targetVersionName", targetVerName)
            .put("status", afterSnap)
    }

    private fun dispatchOtaWorker(task: Runnable) {
        if (ShizukuPrivilegeClient.syncWorkerForTest) {
            task.run()
        } else {
            otaWorker.execute(task)
        }
    }

    private fun failAndBuildSnapshot(reason: String, clearSignal: AtomicBoolean? = null): JSONObject =
        synchronized(lock) {
            if (clearSignal != null && activeCancelSignal === clearSignal) {
                activeCancelSignal = null
            }
            phase = "error"
            lastError = reason
            buildStatusSnapshotLocked()
        }

    private fun resolveEffectiveManifestUrl(): String {
        val custom = RustCoreBridge.getKv(OtaHttpsDownloader.KV_CUSTOM_MANIFEST_URL, "").trim()
        return custom.ifEmpty { DEFAULT_MANIFEST_URL }
    }

    private fun resolveCustomAllowedHost(): String? {
        val custom = RustCoreBridge.getKv(OtaHttpsDownloader.KV_CUSTOM_MANIFEST_URL, "").trim()
        return if (custom.isNotEmpty()) OtaHttpsDownloader.extractLowerHost(custom) else null
    }

    private fun validateCustomManifestUrlSyntax(urlStr: String): String? {
        if (urlStr.length > 1024 || urlStr.contains('\n') || urlStr.contains('\r')) {
            return "自定义升级清单地址格式非法或过长"
        }
        if (!urlStr.lowercase(Locale.ROOT).startsWith("https://")) {
            return "安全沙箱仅允许 https:// 加密升级清单地址，严禁使用明文 http://"
        }
        val parsed = runCatching { URL(urlStr) }.getOrNull() ?: return "升级清单 URL 解析失败"
        if (!parsed.userInfo.isNullOrEmpty()) {
            return "升级清单 URL 禁止包含用户信息 (@)"
        }
        val host = parsed.host?.trim()?.trim('[', ']')?.lowercase(Locale.ROOT).orEmpty()
        if (host.isEmpty()) return "升级清单 URL 缺少主机名"

        if (SimLoopbackPinnedTls.isSimLoopbackHttpsUrl(urlStr)) {
            return if (downloader.isSimLoopbackBridgeEligible()) {
                null
            } else {
                "仅 -sim 模拟包在非真车环境下允许配置 127.0.0.1 本地回环 HTTPS 升级源"
            }
        }

        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) {
            return "安全沙箱禁止将升级源指向本机或局域网域名: $host"
        }
        // 若主机本身为字面量 IPv4/IPv6，立即同步拦截私网/回环 SSRF 地址
        if (host.all { it.isDigit() || it == '.' } || host.contains(':')) {
            val literalAddr = runCatching { InetAddress.getByName(host) }.getOrNull()
            if (literalAddr == null || SafePublicHttpsTransport.isForbiddenPrivateOrLocalAddress(literalAddr)) {
                return "安全沙箱已拦截内网或回环 IP 升级源 (SSRF 防护): $host"
            }
        }
        return null
    }

    private fun evaluateCurrentParkGate(): JSONObject {
        val (gear, speed) = parseGearAndSpeed(RustCoreBridge.getBydTelemetry())
        return runCatching {
            JSONObject(RustCoreBridge.otaEvaluateParkGate(gear, speed))
        }.getOrElse {
            JSONObject()
                .put("ok", true)
                .put("allowed", false)
                .put("state", "WaitingParkGear")
                .put("phase", "waiting_park_gear")
                .put("gear", gear)
                .put("speedKmh", speed)
                .put("reason", "驻车状态核验异常，已安全锁定安装入口")
        }
    }

    private fun parseGearAndSpeed(telemetryJson: String): Pair<String, Double> {
        val obj = runCatching { JSONObject(telemetryJson) }.getOrNull() ?: return ("P" to 0.0)
        val gear = obj.optString("gear", "P").trim()
        val speed = obj.optDouble("speed", 0.0).let { if (it.isFinite()) it else 0.0 }
        return gear to speed
    }

    private fun buildStatusSnapshotLocked(parkGateOverride: JSONObject? = null): JSONObject {
        val customUrl = RustCoreBridge.getKv(OtaHttpsDownloader.KV_CUSTOM_MANIFEST_URL, "").trim()
        val uid2000 = uid2000ReadyProvider(false)
        val isDirect = isBydDirectProvider()
        val gate = parkGateOverride ?: evaluateCurrentParkGate()
        val pct = if (totalBytes > 0L) {
            ((downloadedBytes * 100L) / totalBytes).coerceIn(0L, 100L).toInt()
        } else 0

        return JSONObject().apply {
            put("ok", true)
            put("phase", phase)
            put("currentVersionName", currentVersionNameProvider())
            put("currentVersionCode", currentVersionCodeProvider())
            put("bydDirectInstall", isDirect)
            put("uid2000Ready", uid2000)
            put("canSwitchToStandardLauncher", uid2000 && isDirect)
            put("preferStandardLauncher", preferStandardLauncherFlag)
            put("selectedVariant", selectedVariant)
            put("downloadedBytes", downloadedBytes)
            put("totalBytes", totalBytes)
            put("progressPercent", pct)
            put("lastCheckedAtMs", lastCheckedAtMs)
            put("customManifestUrl", customUrl)
            put("defaultManifestUrl", DEFAULT_MANIFEST_URL)
            put("effectiveManifestUrl", customUrl.ifEmpty { DEFAULT_MANIFEST_URL })
            put("parkGate", gate)
            if (lastError.isNotEmpty()) put("error", lastError)
            lastEvaluationObj?.let { ev ->
                put("hasUpdate", ev.optBoolean("hasUpdate", false))
                put("upToDate", ev.optBoolean("upToDate", false))
                put("latestVersionCode", ev.optInt("versionCode", 0))
                put("latestVersionName", ev.optString("versionName", ""))
                put("publishedAt", ev.optString("publishedAt", ""))
                put("changelog", ev.optJSONArray("changelog") ?: JSONArray())
                ev.optJSONObject("selectedPackage")?.let { put("selectedPackage", it) }
                ev.optJSONObject("packages")?.let { put("packages", it) }
            }
        }
    }
}
