package cc.dicore.caros.bridge

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.KeyEvent
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BridgeOperatingMode
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.pip.PipCompatibilityPolicy
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.service.CarAccessibilityService
import cc.dicore.caros.service.MediaNotificationService
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 系统权限诊断、一键 ADB 自授权、应用列表拉起、媒体音量与无障碍状态委托器。
 */
class SystemMediaDelegate(
    private val context: Context,
    private val bydRawBridge: BydRawBridge,
    private val pipHostProvider: () -> PipDisplayHost?,
    private val emitter: HostEventEmitter
) {

    /** 汇总车机系统权限、默认桌面、ADB 与 BYD SDK 状态（对应 `CarOSNative.getSystemStatus()`）。 */
    fun getSystemStatusJson(): String {
        val pkg = context.packageName
        val accServices = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull().orEmpty()
        val nlServices = runCatching {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        }.getOrNull().orEmpty()
        val overlayOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        } else true
        val isDefaultHome = isDefaultHomeLauncher()
        val localAdbReady = RustCoreBridge.probeLocalAdb()
        val bydReady = bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION

        return JSONObject().apply {
            put("ok", true)
            put("pkg", pkg)
            put("bydSdkAvailable", bydReady)
            put("bydFeatureCount", if (bydReady) 2860 else 66)
            put("accessibilityEnabled", accServices.contains(pkg))
            put("notificationListenerEnabled", nlServices.contains(pkg))
            put("overlayEnabled", overlayOk)
            put("isDefaultLauncher", isDefaultHome)
            put("adbEnabled", localAdbReady)
            put("adbTcpPort", if (localAdbReady) 5555 else 0)
            put("localIp", "127.0.0.1")
            put("privilegeCore", buildPrivilegeCoreObj(localAdbReady, bydReady))
        }.toString()
    }

    /** 构造供 `privilegeStatus` / `privilegeMatrix` / `bydCapabilities` 注入的 `privilegeCore` JSON。 */
    fun buildPrivilegeCoreJson(): String {
        val localAdb = RustCoreBridge.probeLocalAdb()
        val bydReady = bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION
        return buildPrivilegeCoreObj(localAdb, bydReady).toString()
    }

    private fun buildPrivilegeCoreObj(localAdb: Boolean, bydReady: Boolean): JSONObject =
        JSONObject().apply {
            put("ok", true)
            put("shizukuConnected", false)
            put("localAdbReady", localAdb)
            put("uid2000Ready", localAdb)
            put("channel", if (localAdb) "LocalADB" else "App")
            put("bydGenericReadReady", !bydReady || localAdb)
            put("bydGenericWriteReady", !bydReady || localAdb)
        }

    private fun isDefaultHomeLauncher(): Boolean {
        val pm = context.packageManager ?: return false
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        return resolved?.activityInfo?.packageName == context.packageName
    }

    /** 打开系统授权或默认桌面设置页（对应 `CarOSNative.openSystemPage(page)`）。 */
    fun openSystemPage(page: String): Boolean {
        val actionIntent = when (page.trim()) {
            "default_home" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val rm = context.getSystemService(RoleManager::class.java)
                    if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                        rm.createRequestRoleIntent(RoleManager.ROLE_HOME)
                    } else Intent(Settings.ACTION_HOME_SETTINGS)
                } else Intent(Settings.ACTION_HOME_SETTINGS)
            }
            "reset_home" -> Intent(Settings.ACTION_HOME_SETTINGS)
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "overlay" -> Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
            "notification_listener" -> Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "developer", "adb" -> Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            else -> Intent(Settings.ACTION_SETTINGS)
        }
        return runCatching {
            actionIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(actionIntent)
            true
        }.getOrDefault(false)
    }

    /** 执行一键特权自授权（优先走 Rust `127.0.0.1:5555` 本机 ADB，回退 `su`/`sh`）。 */
    fun oneClickAuthorize(reqId: String) {
        val script = RustCoreBridge.getOneClickAuthorizeScript()
        val result = execShellInternal(script, usePrivileged = true, timeoutMs = 10_000)
        emitter.dispatchRpcResult(reqId, ok = result.optBoolean("ok", false), data = result, error = result.optString("error", "").ifEmpty { null })
    }

    /** 开启或关闭车机本机无线 ADB 守护进程。 */
    fun toggleWirelessAdb(reqId: String, enable: Boolean) {
        val script = RustCoreBridge.getToggleWirelessAdbScript(enable)
        val result = execShellInternal(script, usePrivileged = true, timeoutMs = 8_000)
        emitter.dispatchRpcResult(reqId, ok = result.optBoolean("ok", false), data = result, error = result.optString("error", "").ifEmpty { null })
    }

    /** 导出脱敏插件诊断与控制台快照日志（对应 `collectLogsAsync`）。 */
    fun collectLogs(reqId: String) {
        val diag = runCatching { JSONObject(RustCoreBridge.getDiagnosticsSnapshot()) }.getOrNull() ?: JSONObject()
        val data = JSONObject()
            .put("ok", true)
            .put("diagnostics", diag)
            .put("systemStatus", JSONObject(getSystemStatusJson()))
        emitter.dispatchRpcResult(reqId, ok = true, data = data)
    }

    /** 执行带 `sys.shell` 权限校验的 Shell 命令（对应 `shellExecForAsync`）。 */
    fun shellExecFor(reqId: String, pluginId: String, cmd: String, usePrivileged: Boolean, timeoutMs: Int) {
        if (usePrivileged) {
            val check = JSONObject(RustCoreBridge.checkPluginDomain(pluginId, "sys.shell"))
            if (!check.optBoolean("ok", false)) {
                emitter.dispatchEventToJs("rpc.result", check.put("reqId", reqId).toString())
                return
            }
        }
        val res = execShellInternal(cmd, usePrivileged, timeoutMs.coerceIn(2_000, 45_000))
        emitter.dispatchRpcResult(reqId, ok = res.optBoolean("ok", false), data = res, error = res.optString("error", "").ifEmpty { null })
    }

    private fun execShellInternal(cmd: String, usePrivileged: Boolean, timeoutMs: Int): JSONObject {
        if (cmd.isBlank()) return JSONObject().put("ok", false).put("error", "命令不能为空")
        if (usePrivileged && RustCoreBridge.probeLocalAdb()) {
            val adbOut = runCatching { JSONObject(RustCoreBridge.execLocalAdb(cmd, timeoutMs)) }.getOrNull()
            if (adbOut != null && adbOut.has("exitCode")) {
                return adbOut
            }
        }
        return try {
            val proc = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
            val finished = proc.waitFor(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return JSONObject().put("ok", false).put("mode", "sh").put("error", "命令执行超时")
            }
            val output = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.take(32_000)
            val rc = proc.exitValue()
            JSONObject().put("ok", rc == 0).put("mode", "sh").put("exitCode", rc).put("output", output)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("mode", "sh").put("error", t.message ?: "Shell 执行失败")
        }
    }

    /** 枚举车机已安装可启动应用列表（对应 `CarOSNative.listApps(keyword)`）。 */
    fun listInstalledAppsJson(keyword: String): String {
        val pm = context.packageManager ?: return "[]"
        val kw = keyword.trim().lowercase()
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrNull().orEmpty()
        val seen = HashSet<String>()
        val arr = JSONArray()
        for (ri in activities) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (!seen.add(pkg)) continue
            val label = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull().takeUnless { it.isNullOrEmpty() } ?: pkg
            if (kw.isNotEmpty() && !label.lowercase().contains(kw) && !pkg.lowercase().contains(kw)) continue
            arr.put(JSONObject().put("pkg", pkg).put("name", label))
        }
        return arr.toString()
    }

    /** 按包名或应用名称拉起应用（高德/百度自动路由至底层画中画虚拟屏，对应 `launchApp`）。 */
    fun launchApp(nameOrPkg: String): Boolean {
        val target = nameOrPkg.trim()
        if (target.isEmpty()) return false
        if (target == PipCompatibilityPolicy.AMAP_AUTO_PACKAGE || target == PipCompatibilityPolicy.BAIDU_NAVI_PACKAGE) {
            val pip = pipHostProvider()
            if (pip != null && pip.openAppInPip(target).optBoolean("ok", false)) {
                return true
            }
        }
        val pm = context.packageManager ?: return false
        var pkg = target
        var intent = pm.getLaunchIntentForPackage(pkg)
        if (intent == null) {
            val list = JSONArray(listInstalledAppsJson(target))
            if (list.length() > 0) {
                pkg = list.optJSONObject(0)?.optString("pkg", "").orEmpty()
                if (pkg.isNotEmpty()) intent = pm.getLaunchIntentForPackage(pkg)
            }
        }
        if (intent == null) return false
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /** 读取最近一次定位坐标摘要（对应 `getLocation` / `pipLocationAsync`）。 */
    fun getLastLocationJson(): JSONObject {
        return runCatching {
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
    }

    /** 查询音频流当前音量（仅开放媒体流 `3` 与导航流 `14`，对应 `mediaVolume`）。 */
    fun getMediaVolume(stream: Int): Int {
        if (stream != AudioManager.STREAM_MUSIC && stream != 14) return -1
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return -1
        return runCatching { am.getStreamVolume(stream) }.getOrDefault(-1)
    }

    /** 设置指定音频流音量（对应 `setVolume`）。 */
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

    /** 获取当前系统媒体曲目与同步歌词状态（对应 `CarOSNative.musicState()`）。 */
    fun getMusicStateJson(): String = MediaNotificationService.latestMusicStateJson()

    /** 发送系统媒体播放控制按键（`"play"|"pause"|"toggle"|"prev"|"next"`，对应 `musicControl`）。 */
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

    /** 切换方控按键录制学习窗口（对应 `learnButton`）。 */
    fun setKeyLearnMode(start: Boolean) {
        CarAccessibilityService.setLearningActive(start)
    }
}
