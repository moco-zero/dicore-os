package cc.dicore.caros.bridge

import android.app.Activity
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import cc.dicore.caros.BuildConfig
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.service.BootFlagStore
import cc.dicore.caros.service.CarAccessibilityService
import cc.dicore.caros.service.OemLauncherResolver
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * 16+ 项系统与车机页面路由器（v0.2.7-sim 回归布丁 UI / 手机桌面纯净体验）。
 *
 * 安全边界：
 * 1. 点击「设为默认桌面」（`default_home`）**仅调起系统原生默认桌面设置页**（`RoleManager.createRequestRoleIntent(RoleManager.ROLE_HOME)` /
 *    `Settings.ACTION_HOME_SETTINGS` / 干净的 `CATEGORY_HOME` 选择器），绝不在后台执行 `set-home-activity` 或 `add-role-holder` 静默锁死；
 * 2. 点击「返回原车桌面」（`oem_home` / `byd_home`）直接显式启动比亚迪原车桌面 Activity，记录用户停留态，绝不反跳。
 */
object SystemPageRouter {

    private const val REQUEST_CODE_ROLE_HOME = 4190

    private val fallbackAccessExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dicore-router-adb").apply { isDaemon = true }
    }

    private val KNOWN_BYD_ACCESSIBILITY_COMPONENTS = arrayOf(
        "com.byd.systemsettings" to "com.byd.systemsettings.accessibility.AccessibilityMainActivity",
        "com.byd.vehiclesettings" to "com.byd.vehiclesettings.system.mvp.view.app.AccessibilityActivity",
        "com.byd.carsettings" to "com.byd.carsettings.accessibility.AccessibilitySettingsActivity"
    )

    private val BYD_SETTINGS_PACKAGES = arrayOf(
        "com.byd.systemsettings",
        "com.byd.vehiclesettings",
        "com.byd.carsettings"
    )

    /**
     * 按页面代号路由打开系统设置、比亚迪原生车机设置、系统原生默认桌面设置页或原车 OEM 桌面。
     */
    fun openSystemPage(
        context: Context,
        rawPage: String,
        emitter: HostEventEmitter? = null,
        activeActivityProvider: () -> Activity? = { MainActivity.getActiveActivity() },
        isBydDirect: Boolean = BuildConfig.BYD_DIRECT_INSTALL,
        vehicleReadAccessHandler: (() -> Boolean)? = null
    ): Boolean {
        val page = rawPage.trim().lowercase()
        return try {
            when (page) {
                "default_home" -> handleSetDefaultHome(
                    context = context,
                    emitter = emitter,
                    activity = activeActivityProvider(),
                    isBydDirect = isBydDirect
                )
                "reset_home" -> {
                    RustCoreBridge.setKv("nav.intercept_oem_home", "false")
                    BootFlagStore.setInterceptOemHomeEnabled(context, false, explicit = true)
                    dispatchHostResumedRefresh(emitter)
                    openSystemHomeSettingsOrChooser(context)
                }
                "vehicle_read_access" -> {
                    if (vehicleReadAccessHandler != null) {
                        vehicleReadAccessHandler.invoke()
                    } else {
                        handleDefaultVehicleReadAccess(context, emitter)
                    }
                }
                "wifi" -> launchSafeOrStart(context, Intent(Settings.ACTION_WIFI_SETTINGS))
                "bluetooth" -> launchSafeOrStart(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                "date" -> launchSafeOrStart(context, Intent(Settings.ACTION_DATE_SETTINGS))
                "accessibility" -> openAccessibilitySettings(context)
                "notification", "notification_listener" ->
                    launchSafeOrStart(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                "overlay" -> openOverlayPermissionPage(context)
                "write_settings" -> launchSafeOrStart(
                    context,
                    Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
                )
                "adb_settings", "adb", "developer" ->
                    openDeveloperSettings(context)
                "running_services" -> {
                    val pm = context.packageManager
                    val running = Intent().setClassName(
                        "com.android.settings",
                        "com.android.settings.Settings\$RunningServicesActivity"
                    )
                    val target = if (pm != null && running.resolveActivity(pm) != null) {
                        running
                    } else {
                        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    }
                    launchSafeOrStart(context, target)
                }
                "car_energy" -> {
                    val pm = context.packageManager ?: return false
                    val it = Intent("android.intent.action.BYD_NEW_ENERGY_ENERGY_MANAGEMENT")
                        .setPackage("com.byd.carsettings")
                    if (it.resolveActivity(pm) == null) false else launchDirectOnly(context, it)
                }
                "car_climate" -> {
                    val pm = context.packageManager ?: return false
                    val it = Intent("OPEN_AIR_CONDITIONING").setPackage("com.byd.airconditioning")
                    if (it.resolveActivity(pm) == null) false else launchDirectOnly(context, it)
                }
                "car_settings" -> {
                    val it = context.packageManager?.getLaunchIntentForPackage("com.byd.carsettings")
                        ?: return false
                    launchSafeOrStart(context, it)
                }
                "settings" -> {
                    for (pkg in arrayOf("com.byd.carsettings", "com.byd.systemsettings")) {
                        if (launchPackageSafelyExcludingSelf(context, pkg)) return true
                    }
                    launchSafeOrStart(context, Intent(Settings.ACTION_SETTINGS))
                }
                "oem_home", "byd_home" -> openOemOrBydLauncherExcludingSelf(context, page)
                else -> false
            }
        } catch (_: Throwable) {
            launchSafeOrStart(context, Intent(Settings.ACTION_SETTINGS))
        }
    }

    /**
     * 点击「设为默认桌面」：仅调起系统原生默认桌面设置页 / `RoleManager` 选择弹窗 / `CATEGORY_HOME` 选择器，
     * 绝不静默执行 `cmd package set-home-activity` 或 `cmd role add-role-holder`，亦不静默开启无障碍劫持。
     */
    private fun handleSetDefaultHome(
        context: Context,
        emitter: HostEventEmitter?,
        activity: Activity?,
        isBydDirect: Boolean
    ): Boolean {
        val opened = openDefaultHomeRoleOrSettings(context, activity, isBydDirect)
        dispatchHostResumedRefresh(emitter)
        return opened
    }

    internal fun openDeveloperSettings(context: Context): Boolean =
        launchSafeOrStart(context, Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))

    private fun handleDefaultVehicleReadAccess(context: Context, emitter: HostEventEmitter?): Boolean {
        if (ShizukuPrivilegeClient.isBinderAlive() && !ShizukuPrivilegeClient.isAuthorized()) {
            if (ShizukuPrivilegeClient.requestAuthorization()) {
                notifyToast(context, emitter, "已发起 Shizuku 授权请求，请在弹窗中点击「允许」")
            } else {
                ShizukuPrivilegeClient.openManagerApp(context)
                notifyToast(context, emitter, "请在 Shizuku 管理器中开启迪核 CarOS 授权")
            }
            return true
        }
        if (ShizukuPrivilegeClient.isAuthorized()) {
            notifyToast(context, emitter, "Shizuku (UID 2000) 已连接就绪")
            ShizukuPrivilegeClient.triggerAsyncSelfAuthorizeRefresh()
            dispatchHostResumedRefresh(emitter)
            return true
        }
        if (ShizukuPrivilegeClient.isManagerInstalled(context)) {
            ShizukuPrivilegeClient.openManagerApp(context)
            notifyToast(context, emitter, "请先在 Shizuku 管理器中启动服务，返回迪核即可自动连接")
            return true
        }
        if (RustCoreBridge.probeLocalAdb()) {
            notifyToast(context, emitter, "检测到无线 ADB (5555) 在线，正在发起配对与一键授权…")
            val task = {
                val out = runCatching {
                    JSONObject(
                        RustCoreBridge.execLocalAdb(
                            RustCoreBridge.getOneClickAuthorizeScript(),
                            timeoutMs = 10_000,
                            allowEnroll = true
                        )
                    )
                }.getOrNull()
                if (out?.optBoolean("ok", false) == true) {
                    notifyToast(context, emitter, "本机无线 ADB (UID 2000) 授权已就绪")
                } else {
                    notifyToast(context, emitter, out?.optString("error", "本机无线 ADB 授权未通过").orEmpty())
                }
                dispatchHostResumedRefresh(emitter)
                MainActivity.notifyPrivilegeStateChanged()
            }
            if (ShizukuPrivilegeClient.syncWorkerForTest) task() else fallbackAccessExecutor.execute(task)
            return true
        }
        notifyToast(context, emitter, "请启动 Shizuku 服务，或在开发者选项开启无线调试 (5555)")
        return openDeveloperSettings(context)
    }

    private fun openAccessibilitySettings(context: Context): Boolean {
        return if (openBydAccessibilityDirect(context)) {
            true
        } else {
            launchSafeOrStart(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    private fun openOverlayPermissionPage(context: Context): Boolean =
        launchSafeOrStart(
            context,
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
        )

    private fun notifyToast(context: Context, emitter: HostEventEmitter?, message: String) {
        if (emitter != null) {
            emitter.showToast(message)
        } else {
            runCatching { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
        }
    }

    private fun dispatchHostResumedRefresh(emitter: HostEventEmitter?) {
        val activeMain = MainActivity.getActiveActivity()
        MainActivity.dispatchGlobalEvent("host.resumed", "{}")
        if (emitter != null && emitter !== activeMain) {
            emitter.dispatchEventToJs("host.resumed", "{}")
        }
    }

    private fun openDefaultHomeRoleOrSettings(
        context: Context,
        activity: Activity?,
        isBydDirect: Boolean
    ): Boolean {
        if (!isBydDirect && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && activity != null) {
            val rm = runCatching { activity.getSystemService(RoleManager::class.java) }.getOrNull()
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                activity.runOnUiThread {
                    try {
                        @Suppress("DEPRECATION")
                        activity.startActivityForResult(
                            rm.createRequestRoleIntent(RoleManager.ROLE_HOME),
                            REQUEST_CODE_ROLE_HOME
                        )
                    } catch (_: RuntimeException) {
                        openSystemHomeSettingsOrChooser(context)
                    }
                }
                return true
            }
        }
        return openSystemHomeSettingsOrChooser(context)
    }

    private fun openSystemHomeSettingsOrChooser(context: Context): Boolean {
        val homeSettings = Intent(Settings.ACTION_HOME_SETTINGS)
        if (launchSafeOrStart(context, homeSettings)) {
            return true
        }
        val homePicker = Intent.createChooser(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            "选择主屏幕应用"
        )
        return launchSafeOrStart(context, homePicker)
    }

    /** 优先直达比亚迪 DiLink 定制设置中的“无障碍/辅助功能”Activity，未命中时回退 Android 标准设置页。 */
    private fun openBydAccessibilityDirect(context: Context): Boolean {
        for ((pkg, cls) in KNOWN_BYD_ACCESSIBILITY_COMPONENTS) {
            val explicit = Intent().apply {
                component = ComponentName(pkg, cls)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(explicit); true }.getOrDefault(false)) {
                return true
            }
        }
        val pm = context.packageManager ?: return false
        for (pkg in BYD_SETTINGS_PACKAGES) {
            @Suppress("DEPRECATION")
            val pi = runCatching { pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES) }.getOrNull() ?: continue
            val activities = pi.activities ?: continue
            for (ai in activities) {
                val actName = ai.name ?: continue
                val low = actName.lowercase()
                if (!low.contains("accessib") || low.contains("service")) continue
                val explicit = Intent().apply {
                    component = ComponentName(pkg, actName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { context.startActivity(explicit); true }.getOrDefault(false)) {
                    return true
                }
            }
        }
        return false
    }

    /** 返回比亚迪原车桌面（显式启动原车桌面 Activity，记录用户停留状态，绝不反跳）。 */
    private fun openOemOrBydLauncherExcludingSelf(context: Context, page: String): Boolean {
        BootFlagStore.setUserStayingOnOemHome(context, true)
        val selfPkg = context.packageName
        val pm = context.packageManager
        val candidates = OemLauncherResolver.resolveOrderedLauncherCandidates(
            context = context,
            preferBydFirst = page == "byd_home"
        )

        for (pkg in candidates) {
            if (pkg == selfPkg) continue
            if (pkg == "com.android.launcher3" && pm != null) {
                for (cls in arrayOf("com.android.launcher3.home.MainActivity", "com.android.launcher3.Launcher")) {
                    val explicit = Intent(Intent.ACTION_MAIN).apply {
                        setClassName(pkg, cls)
                        addCategory(OemLauncherResolver.CATEGORY_BYD_HOME_ONLY)
                    }
                    if (pm.resolveActivity(explicit, 0) != null && launchSafeOrStart(context, explicit)) {
                        return true
                    }
                }
            }
            if (pm != null) {
                for (category in arrayOf(OemLauncherResolver.CATEGORY_BYD_HOME_ONLY, Intent.CATEGORY_HOME)) {
                    val hi = Intent(Intent.ACTION_MAIN).addCategory(category).setPackage(pkg)
                    val ri = runCatching { pm.resolveActivity(hi, PackageManager.MATCH_DEFAULT_ONLY) }.getOrNull()
                    val actPkg = ri?.activityInfo?.packageName
                    val actCls = ri?.activityInfo?.name
                    if (actPkg == pkg && actPkg != selfPkg && !actCls.isNullOrBlank()) {
                        hi.setClassName(pkg, actCls)
                        if (launchSafeOrStart(context, hi)) return true
                    }
                }
                val anyHome = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(pkg)
                val homeList = runCatching { pm.queryIntentActivities(anyHome, 0) }.getOrNull().orEmpty()
                for (ri in homeList) {
                    val actPkg = ri.activityInfo?.packageName
                    val actCls = ri.activityInfo?.name
                    if (actPkg == pkg && actPkg != selfPkg && !actCls.isNullOrBlank()) {
                        val explicit = Intent(anyHome).setClassName(pkg, actCls)
                        if (launchSafeOrStart(context, explicit)) return true
                    }
                }
            }
            if (launchPackageSafelyExcludingSelf(context, pkg)) return true
        }
        return openSystemHomeSettingsOrChooser(context)
    }

    private fun launchPackageSafelyExcludingSelf(context: Context, pkg: String): Boolean {
        if (pkg.isBlank() || pkg == context.packageName) return false
        val pm = context.packageManager ?: return false
        val launch = pm.getLaunchIntentForPackage(pkg)
        if (launch != null && launchSafeOrStart(context, launch)) return true

        val probe = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
        val ri = runCatching { pm.resolveActivity(probe, 0) }.getOrNull()
        val actPkg = ri?.activityInfo?.packageName
        val actName = ri?.activityInfo?.name
        if (actPkg == pkg && actPkg != context.packageName && !actName.isNullOrBlank()) {
            val explicit = Intent(probe).setClassName(pkg, actName)
            if (launchSafeOrStart(context, explicit)) return true
        }
        return false
    }

    private fun launchDirectOnly(context: Context, intent: Intent): Boolean =
        runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)

    private fun launchSafeOrStart(context: Context, intent: Intent): Boolean {
        runCatching { intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        if (CarAccessibilityService.launchActivitySafe(intent)) return true
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
