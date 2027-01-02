package cc.dicore.caros.bridge

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.view.KeyEvent
import cc.dicore.caros.BuildConfig
import cc.dicore.caros.adb.AndroidKeyStoreAdbSigner
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BridgeOperatingMode
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.service.CarAccessibilityService
import cc.dicore.caros.service.MediaNotificationService
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/**
 * 系统权限诊断（1:1 顶层扁平契约）、一键 ADB 自授权、应用目录委托、媒体音量与无障碍控制委托器。
 */
class SystemMediaDelegate(
    private val context: Context,
    private val bydRawBridge: BydRawBridge,
    private val pipHostProvider: () -> PipDisplayHost?,
    private val emitter: HostEventEmitter,
    private val isBydDirectProvider: () -> Boolean = { BuildConfig.BYD_DIRECT_INSTALL },
    private val localAdbProber: () -> Boolean = { RustCoreBridge.probeLocalAdb() },
    private val adbIdentityChecker: () -> Boolean = { AndroidKeyStoreAdbSigner.hasExistingIdentity() },
    private val localAdbExecutor: (cmd: String, timeoutMs: Int, allowEnroll: Boolean) -> String = { cmd, timeoutMs, allowEnroll ->
        RustCoreBridge.execLocalAdb(cmd, timeoutMs, allowEnroll = allowEnroll)
    },
    private val localAdbAuthVerifier: () -> String = { RustCoreBridge.verifyLocalAdbAuth() }
) {

    /** 本机 `127.0.0.1:5555` `CMD_AUTH` 显式三态授信缓存（严禁在未经真实握手前默认乐观假定已授信）。 */
    internal enum class AdbAuthVerificationState {
        /** 尚未完成 `CMD_AUTH -> CMD_CNXN` 握手核验（如进程冷启动、车机或 `adbd` 重启后首次探测）。 */
        UNKNOWN,
        /** 已通过零弹窗 `verifyLocalAdbAuth` 或真实特权命令执行确认当前 KeyStore 密钥获 `adbd` 信任。 */
        VERIFIED,
        /** 最近一次握手或配对被 `adbd` 拒绝（含密钥未信任、用户点击取消产生 EOF、KeyStore 签名失败）。 */
        REJECTED
    }

    @Volatile
    private var adbAuthState: AdbAuthVerificationState = AdbAuthVerificationState.UNKNOWN

    companion object {
        @Volatile
        private var logCollectProcess: Process? = null

        @Volatile
        private var logCollectPath: String = "/sdcard/Download/dicore_caros_log.txt"

        private fun isLogCollectingNow(): Boolean = logCollectProcess?.isAlive == true

        /** 检查当前迪核无障碍服务是否已在系统设置中开启或处于活跃绑定态。 */
        fun isAccessibilityServiceEnabled(context: Context): Boolean {
            val pkg = context.packageName
            val accServices = runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }.getOrNull()
            if (accServices != null) {
                return accServices.contains("$pkg/") || accServices.contains(pkg)
            }
            return CarAccessibilityService.isConnected()
        }

        /** 判定 `execLocalAdb` 返回 JSON 是否属于 `CMD_AUTH` 密钥未授信、用户拒绝弹窗或 KeyStore 签名失败。 */
        internal fun isAdbAuthRejection(adbResult: JSONObject): Boolean {
            val combined = buildString {
                append(adbResult.optString("error_code", ""))
                append(' ')
                append(adbResult.optString("error", ""))
                append(' ')
                append(adbResult.optString("required_domain", ""))
                append(' ')
                append(adbResult.optString("output", ""))
            }
            return combined.contains("adb.key_not_trusted") ||
                combined.contains("adb.enroll_rejected") ||
                combined.contains("adb.keystore_")
        }
    }

    /**
     * 汇总车机系统权限、默认桌面、本机 ADB、特权通道与 BYD SDK 状态（100% 对齐原版 `ShellShizukuBridge.getSystemStatus` 顶层扁平字段）。
     */
    fun getSystemStatusJson(): String {
        val pkg = context.packageName
        val accEnabled = isAccessibilityServiceEnabled(context)

        val nlServices = runCatching {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        }.getOrNull().orEmpty()
        val nlBound = MediaNotificationService.isConnected()
        val nlEnabled = nlBound || nlServices.contains("$pkg/") || nlServices.contains(pkg)

        val overlayOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        } else true
        val writeSettingsOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { Settings.System.canWrite(context) }.getOrDefault(false)
        } else true

        val (sysDefaultHome, curHomePkg) = resolveCurrentDefaultLauncher(pkg)
        val isBydDirect = isBydDirectProvider()
        val interceptEnabled = if (isBydDirect) {
            RustCoreBridge.getKv("nav.intercept_oem_home", "false").equals("true", ignoreCase = true)
        } else {
            !RustCoreBridge.getKv("nav.intercept_oem_home", "true").equals("false", ignoreCase = true)
        }
        // bydDirect 直装模式下无需 CATEGORY_HOME，基于「无障碍已开启 + nav.intercept_oem_home == true」零改前端映射默认桌面状态
        val isDefaultHome = if (isBydDirect) {
            accEnabled && interceptEnabled
        } else {
            sysDefaultHome || (accEnabled && interceptEnabled)
        }
        val homeZeroDelayReady = accEnabled && overlayOk
        val adbGlobalFlag = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0)
        }.getOrDefault(0)
        val (localAdbReady, uid2000Ready) = resolveAdbPrivilegeReadiness()
        val propAdbPort = readSystemProperty("service.adb.tcp.port")
        val adbTcpPort = when {
            propAdbPort.isNotBlank() -> propAdbPort
            localAdbReady -> "5555"
            else -> ""
        }
        val localIp = resolveLocalIpv4()
        val suExists = File("/system/bin/su").exists() ||
            File("/system/xbin/su").exists() ||
            File("/sbin/su").exists()

        val bydReady = bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION
        val privCore = buildPrivilegeCoreObj(localAdbReady, uid2000Ready, bydReady)

        return JSONObject().apply {
            put("ok", true)
            put("pkg", pkg)
            put("bydDirectInstall", isBydDirect)
            put("accessibilityEnabled", accEnabled)
            put("notificationEnabled", nlEnabled)
            put("notificationBound", nlBound)
            put("notificationListenerEnabled", nlEnabled)
            put("overlayEnabled", overlayOk)
            put("homeInterceptEnabled", interceptEnabled)
            put("homeZeroDelayReady", homeZeroDelayReady)
            put("logCollecting", isLogCollectingNow())
            put("writeSettingsEnabled", writeSettingsOk)
            put("isDefaultLauncher", isDefaultHome)
            put("currentHomePkg", curHomePkg)
            put("adbEnabled", adbGlobalFlag == 1 || localAdbReady)
            put("adbTcpPort", adbTcpPort)
            put("localIp", localIp)
            put("rootAvailable", false)
            put("suBinary", suExists)
            put("bydSdkAvailable", bydReady)
            put("bydFeatureCount", if (bydReady) bydRawBridge.reflectedFeatureCount else 66)
            // 1:1 顶层扁平特权底座字段（直接供 core-settings-studio renderPrivilegeCard 读取）
            put("shizukuConnected", privCore.optBoolean("shizukuConnected", false))
            put("localAdbReady", privCore.optBoolean("localAdbReady", false))
            put("uid2000Ready", privCore.optBoolean("uid2000Ready", false))
            put("privilegeChannel", privCore.optString("channel", "App"))
            put("bydGenericReadReady", privCore.optBoolean("bydGenericReadReady", false))
            put("bydGenericWriteReady", privCore.optBoolean("bydGenericWriteReady", false))
            // 同时保留嵌套 privilegeCore 兼容结构
            put("privilegeCore", privCore)
        }.toString()
    }

    /** 构造供 `privilegeStatus` / `privilegeMatrix` / `bydCapabilities` 注入的 `privilegeCore` JSON。 */
    fun buildPrivilegeCoreJson(): String {
        val (localAdbReady, uid2000Ready) = resolveAdbPrivilegeReadiness()
        val bydReady = bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION
        return buildPrivilegeCoreObj(localAdbReady, uid2000Ready, bydReady).toString()
    }

    /**
     * 严格拆分本机无线 ADB 端口可达态 (`localAdbReady`) 与 `UID 2000` 特权 Shell 已授信就绪态 (`uid2000Ready`)：
     * 1. `localAdbProber()` 为 `false` 时立即将 [adbAuthState] 重置回 `UNKNOWN`（防 `adbd`/车机重启后沿用旧授信缓存）；
     * 2. 废除对 `hasExistingIdentity()` 的默认乐观信任：当端口可达且 KeyStore 已有密钥、但 [adbAuthState] 处于 `UNKNOWN` 时，
     *    执行一次零弹窗、零子进程的 [localAdbAuthVerifier] 真实握手确认拿到 `CMD_CNXN` 后才置 `VERIFIED`；
     * 3. 仅当 [adbAuthState] 为 `VERIFIED` 时 `uid2000Ready` 方为 `true`，彻底根治冷启动未授信与配对取消 EOF 假阳。
     */
    private fun resolveAdbPrivilegeReadiness(): Pair<Boolean, Boolean> {
        val localAdbReady = localAdbProber()
        if (!localAdbReady) {
            adbAuthState = AdbAuthVerificationState.UNKNOWN
            return false to false
        }
        if (!adbIdentityChecker()) {
            if (adbAuthState == AdbAuthVerificationState.VERIFIED) {
                adbAuthState = AdbAuthVerificationState.UNKNOWN
            }
            return true to false
        }
        if (adbAuthState == AdbAuthVerificationState.UNKNOWN) {
            val verifyObj = runCatching { JSONObject(localAdbAuthVerifier()) }.getOrNull()
            when {
                verifyObj != null &&
                    verifyObj.optBoolean("ok", false) &&
                    verifyObj.optBoolean("verified", false) -> {
                    adbAuthState = AdbAuthVerificationState.VERIFIED
                }
                verifyObj != null && isAdbAuthRejection(verifyObj) -> {
                    adbAuthState = AdbAuthVerificationState.REJECTED
                }
            }
        }
        return true to (adbAuthState == AdbAuthVerificationState.VERIFIED)
    }

    /** 根据最近一次本机 ADB 执行结果推进 [adbAuthState] 显式三态转移。 */
    internal fun recordAdbExecAuthOutcome(adbResult: JSONObject) {
        if (isAdbAuthRejection(adbResult)) {
            adbAuthState = AdbAuthVerificationState.REJECTED
            return
        }
        val errorCode = adbResult.optString("error_code", "")
        val exitCode = adbResult.optInt("exitCode", -1)
        if (adbResult.optBoolean("ok", false) || (errorCode.isEmpty() && exitCode >= 0)) {
            adbAuthState = AdbAuthVerificationState.VERIFIED
        }
    }

    private fun buildPrivilegeCoreObj(
        localAdbReady: Boolean,
        uid2000Ready: Boolean,
        bydReady: Boolean
    ): JSONObject =
        JSONObject().apply {
            put("ok", true)
            put("shizukuConnected", false)
            put("localAdbReady", localAdbReady)
            put("uid2000Ready", uid2000Ready)
            put("channel", if (uid2000Ready) "LocalADB" else "App")
            put("bydGenericReadReady", !bydReady || uid2000Ready)
            put("bydGenericWriteReady", !bydReady || uid2000Ready)
        }

    private fun resolveCurrentDefaultLauncher(selfPkg: String): Pair<Boolean, String> {
        val pm = context.packageManager ?: return (false to "")
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = runCatching { pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) }.getOrNull()
        val homePkg = resolved?.activityInfo?.packageName.orEmpty()
        return (homePkg == selfPkg) to homePkg
    }

    private fun readSystemProperty(key: String): String = runCatching {
        val sp = Class.forName("android.os.SystemProperties")
        val get = sp.getMethod("get", String::class.java, String::class.java)
        (get.invoke(null, key, "") as? String)?.trim().orEmpty()
    }.getOrDefault("")

    /** 扫描车机活跃非回环网卡获取真实局域网 IPv4 地址（无网卡在线时安全回退 `"127.0.0.1"`）。 */
    fun resolveLocalIpv4(): String {
        return try {
            val nics = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
            while (nics.hasMoreElements()) {
                val ni = nics.nextElement() ?: continue
                if (!ni.isUp || ni.isLoopback) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank()) return ip
                    }
                }
            }
            "127.0.0.1"
        } catch (_: Throwable) {
            "127.0.0.1"
        }
    }

    /** 打开 16+ 项系统设置或车机原生页面（对应 `CarOSNative.openSystemPage(page)`）。 */
    fun openSystemPage(page: String): Boolean =
        SystemPageRouter.openSystemPage(
            context = context,
            rawPage = page,
            emitter = emitter,
            isBydDirect = isBydDirectProvider(),
            privilegedAutoGrantRunner = { isDirect ->
                tryAutoAuthorizeDefaultHomeViaUid2000(isDirect)
            }
        )

    /**
     * 当本机无线 ADB `UID 2000` 已授信就绪时，点击「设为默认桌面」自动静默执行幂等自授权脚本，
     * 一键打通无障碍、悬浮窗与媒体通知监听（标准桌面版额外尝试 `cmd package set-home-activity`）。
     */
    internal fun tryAutoAuthorizeDefaultHomeViaUid2000(isBydDirect: Boolean): Boolean {
        val (_, uid2000Ready) = resolveAdbPrivilegeReadiness()
        if (!uid2000Ready) return false
        val baseScript = RustCoreBridge.getOneClickAuthorizeScript()
        val fullCmd = if (!isBydDirect) {
            "$baseScript; cmd package set-home-activity ${context.packageName}/.MainActivity >/dev/null 2>&1 || true"
        } else {
            baseScript
        }
        val res = execShellInternal(fullCmd, usePrivileged = true, timeoutMs = 8_000, allowEnroll = false)
        return res.optBoolean("ok", false)
    }

    /** 执行一键特权自授权（交互态允许首次密钥注册 `allowEnroll = true`）并附带最新 `status` 回传前端。 */
    fun oneClickAuthorize(reqId: String) {
        val script = RustCoreBridge.getOneClickAuthorizeScript()
        val result = execShellInternal(script, usePrivileged = true, timeoutMs = 10_000, allowEnroll = true)
        runCatching { result.put("status", JSONObject(getSystemStatusJson())) }
        val ok = result.optBoolean("ok", false)
        emitter.dispatchRpcResult(reqId, ok = ok, data = result, error = result.optString("error", "").ifEmpty { null })
    }

    /** 开启或关闭车机本机无线 ADB（用户主动交互入口传入 `allowEnroll = true` 允许首次配对弹窗，附带 `enabled`、`ip`、`port` 与最新 `status`）。 */
    fun toggleWirelessAdb(reqId: String, enable: Boolean) {
        val script = RustCoreBridge.getToggleWirelessAdbScript(enable)
        val result = execShellInternal(script, usePrivileged = true, timeoutMs = 8_000, allowEnroll = true)
        runCatching {
            result.put("enabled", enable)
            result.put("ip", resolveLocalIpv4())
            result.put("port", if (enable) "5555" else "")
            result.put("status", JSONObject(getSystemStatusJson()))
        }
        val ok = result.optBoolean("ok", false)
        emitter.dispatchRpcResult(reqId, ok = ok, data = result, error = result.optString("error", "").ifEmpty { null })
    }

    /** 点击开始/停止持续收集 logcat 日志并附带 Rust 脱敏插件诊断快照（对应 `collectLogsAsync`）。 */
    fun collectLogs(reqId: String) {
        val outPath = "/sdcard/Download/dicore_caros_log.txt"
        val diag = runCatching { JSONObject(RustCoreBridge.getDiagnosticsSnapshot()) }.getOrNull() ?: JSONObject()
        val data = try {
            val active = logCollectProcess
            if (active != null && active.isAlive) {
                logCollectProcess = null
                runCatching { active.destroy() }
                JSONObject()
                    .put("ok", true)
                    .put("collecting", false)
                    .put("path", logCollectPath)
                    .put("diagnostics", diag)
            } else {
                val outFile = File(outPath)
                runCatching { outFile.parentFile?.mkdirs() }
                val proc = runCatching {
                    ProcessBuilder("logcat", "-v", "threadtime", "-T", "300", "-f", outPath)
                        .redirectErrorStream(true)
                        .start()
                }.getOrNull()
                logCollectProcess = proc
                logCollectPath = outPath
                JSONObject()
                    .put("ok", true)
                    .put("collecting", proc?.isAlive == true)
                    .put("path", outPath)
                    .put("diagnostics", diag)
            }
        } catch (t: Throwable) {
            JSONObject()
                .put("ok", false)
                .put("collecting", false)
                .put("error", t.message ?: "日志收集异常")
                .put("diagnostics", diag)
        }
        emitter.dispatchRpcResult(reqId, ok = data.optBoolean("ok", false), data = data)
    }

    /**
     * 执行带 `sys.shell` 权限硬门禁校验的 Shell 命令（对应 `shellExecForAsync`）。
     *
     * 安全红线：无论 `usePrivileged` 为 `true`（走 LocalADB UID 2000）还是 `false`（走宿主进程 `sh -c`），
     * 一律无条件强制校验 `sys.shell` 权限域，杜绝第三方插件借 `usePrivileged=false` 越权读取宿主私有配置与密钥。
     */
    fun shellExecFor(reqId: String, pluginId: String, cmd: String, usePrivileged: Boolean, timeoutMs: Int) {
        val check = JSONObject(RustCoreBridge.checkPluginDomain(pluginId, "sys.shell"))
        if (!check.optBoolean("ok", false)) {
            emitter.dispatchEventToJs("rpc.result", check.put("reqId", reqId).toString())
            return
        }
        val res = execShellInternal(cmd, usePrivileged, timeoutMs.coerceIn(2_000, 45_000))
        emitter.dispatchRpcResult(reqId, ok = res.optBoolean("ok", false), data = res, error = res.optString("error", "").ifEmpty { null })
    }

    private fun execShellInternal(
        cmd: String,
        usePrivileged: Boolean,
        timeoutMs: Int,
        allowEnroll: Boolean = false
    ): JSONObject {
        if (cmd.isBlank()) return JSONObject().put("ok", false).put("error", "命令不能为空")
        if (usePrivileged) {
            if (!localAdbProber()) {
                return JSONObject()
                    .put("ok", false)
                    .put("mode", "local_adb")
                    .put("exitCode", -1)
                    .put("error", "本机无线 ADB (127.0.0.1:5555) 未开启或未就绪，已拒绝降级至非特权 Shell")
            }
            val adbOut = runCatching {
                JSONObject(localAdbExecutor(cmd, timeoutMs, allowEnroll))
            }.getOrNull()
            if (adbOut != null) {
                recordAdbExecAuthOutcome(adbOut)
                return adbOut
            }
            return JSONObject()
                .put("ok", false)
                .put("mode", "local_adb")
                .put("exitCode", -1)
                .put("error", "本机 ADB 执行结果解析失败")
        }
        return try {
            val proc = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
            val finished = proc.waitFor(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return JSONObject().put("ok", false).put("mode", "sh").put("exitCode", -1).put("error", "命令执行超时")
            }
            val output = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.take(32_000)
            val rc = proc.exitValue()
            JSONObject().put("ok", rc == 0).put("mode", "sh").put("exitCode", rc).put("output", output)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("mode", "sh").put("exitCode", -1).put("error", t.message ?: "Shell 执行失败")
        }
    }

    /** 枚举车机已安装可启动应用列表（附带 `64x64` PNG Base64 `icon`，对应 `listApps`）。 */
    fun listInstalledAppsJson(keyword: String): String =
        AppCatalogHelper.listInstalledAppsJson(context, keyword)

    /** 按包名或名称拉起应用（对应 `launchApp`）。 */
    fun launchApp(nameOrPkg: String): Boolean =
        AppCatalogHelper.launchApp(context, pipHostProvider(), nameOrPkg)

    /** 读取最近一次定位坐标摘要。 */
    fun getLastLocationJson(): JSONObject = runCatching {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val loc = lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            ?: lm?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        if (loc != null) {
            JSONObject()
                .put("ok", true)
                .put("lat", loc.latitude)
                .put("lng", loc.longitude)
                .put("provider", loc.provider ?: "gps")
        } else {
            JSONObject().put("ok", false).put("error", "暂无有效卫星定位缓存")
        }
    }.getOrElse { JSONObject().put("ok", false).put("error", "无定位权限") }

    fun getMediaVolume(stream: Int): Int {
        if (stream != AudioManager.STREAM_MUSIC && stream != 14) return -1
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return -1
        return runCatching { am.getStreamVolume(stream) }.getOrDefault(-1)
    }

    fun setStreamVolume(stream: Int, vol: Int): Int {
        if (stream != AudioManager.STREAM_MUSIC && stream != 14) return -1
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return -1
        return runCatching {
            val max = am.getStreamMaxVolume(stream)
            val target = vol.coerceIn(0, max)
            am.setStreamVolume(stream, target, 0)
            target
        }.getOrDefault(-1)
    }

    fun getMusicStateJson(): String = MediaNotificationService.latestMusicStateJson()

    fun sendMusicControl(cmd: String) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val keyCode = when (cmd.trim().lowercase()) {
            "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
    }

    fun setKeyLearnMode(start: Boolean) {
        CarAccessibilityService.setLearningActive(start)
    }
}
