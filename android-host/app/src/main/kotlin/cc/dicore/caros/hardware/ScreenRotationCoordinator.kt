package cc.dicore.caros.hardware

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.provider.Settings
import android.view.Surface
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.service.OemLauncherResolver
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 宋PLUS DM-i 15.6 英寸自适应电动旋转屏「横竖屏智能联动」协调执行器（v0.2.5 功能 B）。
 *
 * 三重协同控制链路：
 * 1. 反射探测比亚迪原厂 `BYDAutoSettingDevice` / 系统旋转广播（驱动 15.6 寸物理电机横竖翻转）；
 * 2. 联动 `Settings.System`（`ACCELEROMETER_ROTATION = 0` + `USER_ROTATION = 0/1`，支持 `WRITE_SETTINGS` 或 `LocalADB UID 2000` 异步落库）；
 * 3. 同步更新宿主 `MainActivity.requestedOrientation`；
 * 4. 当开启 `ui.auto_rotate_portrait_apps == "true"` 时，进入竖屏第三方应用自动切竖屏，回到迪核 `MainActivity`（且 `ui.force_land == "true"`）立即自动回正横屏。
 */
object ScreenRotationCoordinator {

    /** 比亚迪 DiLink 常见的系统屏幕旋转广播 Action 列表。 */
    val BYD_ROTATE_BROADCAST_ACTIONS: Array<String> = arrayOf(
        "com.byd.action.ROTATE_SCREEN",
        "byd.intent.action.SCREEN_ROTATE"
    )

    private val adbRotateExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dicore-screen-rotate").apply { isDaemon = true }
    }

    @Volatile
    private var logicalPortraitState: Boolean? = null

    @Volatile
    private var autoRotatedByPortraitApp: Boolean = false

    /** 记录最近一次执行的物理旋转目标方向（`"landscape"` | `"portrait"`，供 L3 单元测试断言）。 */
    @Volatile
    internal var lastExecutedOrientation: String = "landscape"
        private set

    /** 可选测试执行钩子（供 L3 单元测试验证反射/ADB 旋转触发）。 */
    internal var rotationHookForTest: ((targetPortrait: Boolean) -> Unit)? = null

    /** 重置旋转状态机（仅供 L3 单元测试隔离使用）。 */
    internal fun resetForTest() {
        logicalPortraitState = null
        autoRotatedByPortraitApp = false
        lastExecutedOrientation = "landscape"
        rotationHookForTest = null
    }

    /**
     * 查询当前屏幕是否处于竖屏态：
     * 优先以最近一次显式下发的目标方向为准（消除宋PLUS DM-i 15.6 寸物理电机 1.5s 旋转行程期间 Configuration 滞后竞态），
     * 冷启动未下发过旋转指令时依次读取 `Settings.System.USER_ROTATION` 与窗口 `Configuration`。
     */
    fun isCurrentlyPortrait(context: Context?): Boolean {
        logicalPortraitState?.let { return it }
        if (context != null) {
            val sysRot = runCatching {
                Settings.System.getInt(context.contentResolver, Settings.System.USER_ROTATION, -1)
            }.getOrDefault(-1)
            if (sysRot >= 0) {
                return sysRot == Surface.ROTATION_90 || sysRot == Surface.ROTATION_270
            }
        }
        val cfgOrientation = context?.resources?.configuration?.orientation
        return cfgOrientation == Configuration.ORIENTATION_PORTRAIT
    }

    /** 一键翻转 15.6 寸旋转屏横/竖方向（供方控 `Rotate` 旋转键及 `performSystemNav("rotate_screen")` 调用）。 */
    fun toggleScreenRotation(context: Context): Boolean {
        val nextPortrait = !isCurrentlyPortrait(context)
        autoRotatedByPortraitApp = false
        return if (nextPortrait) {
            rotateToPortrait(context)
        } else {
            rotateToLandscape(context)
        }
    }

    /** 显式将 15.6 寸旋转屏切换为横屏（`ROTATION_0`）。 */
    fun rotateToLandscape(context: Context): Boolean =
        applyScreenRotation(context, targetPortrait = false)

    /** 显式将 15.6 寸旋转屏切换为竖屏（`ROTATION_90`）。 */
    fun rotateToPortrait(context: Context): Boolean =
        applyScreenRotation(context, targetPortrait = true)

    /**
     * 当宿主 [MainActivity.onResume] 回到前台时调用：
     * 若此前因进入竖屏第三方应用触发了自动切竖屏，且用户保持 `ui.force_land == "true"`，立即将 15.6 寸屏自动回正为横屏。
     */
    fun onHostResumed(activity: Activity) {
        val forceLand = !RustCoreBridge.getKv("ui.force_land", "true").equals("false", ignoreCase = true)
        if (forceLand && (autoRotatedByPortraitApp || logicalPortraitState == true)) {
            autoRotatedByPortraitApp = false
            rotateToLandscape(activity)
        }
    }

    /**
     * 由 [cc.dicore.caros.service.CarAccessibilityService] 在窗口切换时调用：
     * 当 `ui.auto_rotate_portrait_apps == "true"` 时，识别进入竖屏第三方应用自动切竖屏，回到桌面自动回正横屏。
     */
    fun onForegroundWindowChanged(context: Context, rawPkg: String, rawClassName: String) {
        if (!RustCoreBridge.getKv("ui.auto_rotate_portrait_apps", "false").equals("true", ignoreCase = true)) {
            return
        }
        val pkg = rawPkg.trim()
        if (pkg.isEmpty()) return

        if (pkg == context.packageName) {
            val forceLand = !RustCoreBridge.getKv("ui.force_land", "true").equals("false", ignoreCase = true)
            if (forceLand && (autoRotatedByPortraitApp || logicalPortraitState == true)) {
                autoRotatedByPortraitApp = false
                rotateToLandscape(context)
            }
            return
        }

        if (OemLauncherResolver.isOemLauncherPackage(context, pkg)) {
            return
        }

        // 防护 1：当迪核桌面本身仍处于全屏前台可见态（非分屏多窗）时，内嵌虚拟屏或后台子窗口切换严禁误翻转 15.6 寸旋转屏
        if (MainActivity.isCurrentlyResumed() && !MainActivity.isResumedInMultiWindowMode()) {
            return
        }
        // 防护 2：若该第三方包当前正内嵌投射于 DiCoreCarOS_NavPIP 画中画虚拟屏（未点全屏展开），严禁触发主屏竖屏翻转
        if (MainActivity.isPackageEmbeddedInActivePip(pkg)) {
            return
        }

        if (isPortraitTargetActivity(context, pkg, rawClassName.trim())) {
            if (logicalPortraitState != true) {
                autoRotatedByPortraitApp = true
                rotateToPortrait(context)
            }
        } else if (autoRotatedByPortraitApp && isExplicitLandscapeTargetActivity(context, pkg, rawClassName.trim())) {
            autoRotatedByPortraitApp = false
            rotateToLandscape(context)
        }
    }

    /**
     * 判定目标第三方应用/Activity 是否声明为竖屏应用或命中用户自定义竖屏包名列表。
     */
    internal fun isPortraitTargetActivity(context: Context, pkg: String, className: String): Boolean {
        val customPortraitPkgs = RustCoreBridge.getKv("ui.portrait_app_pkgs", "")
            .split(',', ';', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        if (pkg in customPortraitPkgs) return true

        val pm = context.packageManager ?: return false
        if (className.isNotEmpty()) {
            val ai = runCatching { pm.getActivityInfo(ComponentName(pkg, className), 0) }.getOrNull()
            if (ai != null) {
                return isPortraitOrientationConstant(ai.screenOrientation)
            }
        }
        val launchIntent = runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull()
        val launchComp = launchIntent?.component
        if (launchComp != null) {
            val ai = runCatching { pm.getActivityInfo(launchComp, 0) }.getOrNull()
            if (ai != null) {
                return isPortraitOrientationConstant(ai.screenOrientation)
            }
        }
        return false
    }

    private fun isExplicitLandscapeTargetActivity(context: Context, pkg: String, className: String): Boolean {
        if (className.isEmpty()) return false
        val pm = context.packageManager ?: return false
        val ai = runCatching { pm.getActivityInfo(ComponentName(pkg, className), 0) }.getOrNull() ?: return false
        return ai.screenOrientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE ||
            ai.screenOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE ||
            ai.screenOrientation == ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE ||
            ai.screenOrientation == ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
    }

    private fun isPortraitOrientationConstant(screenOrientation: Int): Boolean =
        screenOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT ||
            screenOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT ||
            screenOrientation == ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT ||
            screenOrientation == ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT

    private fun applyScreenRotation(context: Context, targetPortrait: Boolean): Boolean {
        logicalPortraitState = targetPortrait
        lastExecutedOrientation = if (targetPortrait) "portrait" else "landscape"
        rotationHookForTest?.invoke(targetPortrait)

        val userRotation = if (targetPortrait) Surface.ROTATION_90 else Surface.ROTATION_0
        val activityOrientation = if (targetPortrait) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }

        // 1. 尝试调用比亚迪 BYDAutoSettingDevice 原厂旋转屏硬件接口 + 系统旋转广播
        val bydDispatched = invokeBydHardwareScreenRotate(context, targetPortrait)
        for (action in BYD_ROTATE_BROADCAST_ACTIONS) {
            runCatching {
                val bcast = Intent(action).apply {
                    putExtra("orientation", if (targetPortrait) 1 else 0)
                    putExtra("portrait", targetPortrait)
                }
                context.sendBroadcast(bcast)
            }
        }

        // 2. 更新 Settings.System USER_ROTATION（具备 WRITE_SETTINGS 时直接同步写，否则走 LocalADB UID 2000 异步写）
        val canWriteSys = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { Settings.System.canWrite(context) }.getOrDefault(false)
        } else {
            true
        }
        var wroteSystemSettings = false
        if (canWriteSys) {
            wroteSystemSettings = runCatching {
                val cr = context.contentResolver
                Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0)
                Settings.System.putInt(cr, Settings.System.USER_ROTATION, userRotation)
            }.getOrDefault(false)
        }
        if (!wroteSystemSettings) {
            dispatchRotationViaLocalAdbIfReady(userRotation)
        }

        // 3. 协同更新当前活跃宿主 MainActivity 的方向约束
        MainActivity.getActiveActivity()?.let { act ->
            val forceLand = !RustCoreBridge.getKv("ui.force_land", "true").equals("false", ignoreCase = true)
            if (!targetPortrait || !forceLand) {
                runCatching { act.requestedOrientation = activityOrientation }
            }
        }

        return bydDispatched || wroteSystemSettings || true
    }

    private fun invokeBydHardwareScreenRotate(context: Context, targetPortrait: Boolean): Boolean {
        val targetVal = if (targetPortrait) 1 else 0
        val candidateClasses = arrayOf(
            "android.hardware.bydauto.setting.BYDAutoSettingDevice",
            "android.hardware.bydauto.multimedia.BYDAutoMultimediaDevice"
        )
        for (clsName in candidateClasses) {
            val invoked = runCatching {
                val cls = Class.forName(clsName)
                val getInst = cls.methods.firstOrNull {
                    it.name == "getInstance" && it.parameterTypes.size == 1
                } ?: return@runCatching false
                val dev = getInst.invoke(null, context.applicationContext) ?: return@runCatching false
                val rotMethod = cls.methods.firstOrNull { m ->
                    val low = m.name.lowercase(Locale.ROOT)
                    (low.contains("screenrotate") || low.contains("rotatescreen") || low == "setscreenorientation") &&
                        m.parameterTypes.size == 1 &&
                        (m.parameterTypes[0] == Int::class.javaPrimitiveType || m.parameterTypes[0] == Boolean::class.javaPrimitiveType)
                } ?: return@runCatching false
                if (rotMethod.parameterTypes[0] == Boolean::class.javaPrimitiveType) {
                    rotMethod.invoke(dev, targetPortrait)
                } else {
                    rotMethod.invoke(dev, targetVal)
                }
                true
            }.getOrDefault(false)
            if (invoked) return true
        }
        return false
    }

    private fun dispatchRotationViaLocalAdbIfReady(userRotation: Int) {
        val rot = userRotation.coerceIn(0, 3)
        adbRotateExecutor.execute {
            runCatching {
                if (!RustCoreBridge.probeLocalAdb()) return@execute
                val auth = JSONObject(RustCoreBridge.verifyLocalAdbAuth())
                if (!auth.optBoolean("ok", false) || !auth.optBoolean("verified", false)) return@execute
                val cmd = "settings put system accelerometer_rotation 0; settings put system user_rotation $rot"
                RustCoreBridge.execLocalAdb(cmd, timeoutMs = 3_000, allowEnroll = false)
            }
        }
    }
}
