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
import cc.dicore.caros.service.CarAccessibilityService

/**
 * 100% 对齐原版 `HostJsBridge.openSystemPage` 与 `ShellShizukuBridge.openSystemPage` 的 16+ 项系统与车机页面路由器。
 */
object SystemPageRouter {

    private const val REQUEST_CODE_ROLE_HOME = 4190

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
     * 按页面代号路由打开系统设置、比亚迪原生车机设置、RoleManager 默认桌面弹窗或原车 OEM 桌面。
     *
     * 在 `bydDirect` 比亚迪车机免拦截直装模式下，`default_home` 与 `reset_home` 自动切换无障碍原车主页键接管开关，
     * 并推送 `"host.resumed"` 事件使前端设置页零改动实时刷新「已设为默认桌面 / 未设为默认桌面」徽标。
     */
    fun openSystemPage(
        context: Context,
        rawPage: String,
        emitter: HostEventEmitter? = null,
        activeActivityProvider: () -> Activity? = { MainActivity.getActiveActivity() },
        isBydDirect: Boolean = BuildConfig.BYD_DIRECT_INSTALL
    ): Boolean {
        val page = rawPage.trim().lowercase()
        return try {
            when (page) {
                "default_home" -> {
                    if (isBydDirect) {
                        handleBydDirectSetDefaultHome(context, emitter)
                    } else {
                        openDefaultHomeRoleOrSettings(context, activeActivityProvider())
                    }
                }
                "reset_home" -> {
                    if (isBydDirect) {
                        handleBydDirectResetDefaultHome(context, emitter)
                    } else {
                        launchSafeOrStart(context, Intent(Settings.ACTION_HOME_SETTINGS))
                    }
                }
                "vehicle_read_access" -> {
                    emitter?.showToast("可在「车机权限与工具」开启无线 ADB 或一键授权以激活 UID 2000 全量读写")
                    true
                }
                "wifi" -> launchSafeOrStart(context, Intent(Settings.ACTION_WIFI_SETTINGS))
                "bluetooth" -> launchSafeOrStart(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                "date" -> launchSafeOrStart(context, Intent(Settings.ACTION_DATE_SETTINGS))
                "accessibility" -> {
                    if (openBydAccessibilityDirect(context)) true
                    else launchSafeOrStart(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                "notification", "notification_listener" ->
                    launchSafeOrStart(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                "overlay" -> launchSafeOrStart(
                    context,
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                )
                "write_settings" -> launchSafeOrStart(
                    context,
                    Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
                )
                "adb_settings", "adb", "developer" ->
                    launchSafeOrStart(context, Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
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

    private fun handleBydDirectSetDefaultHome(context: Context, emitter: HostEventEmitter?): Boolean {
        RustCoreBridge.setKv("nav.intercept_oem_home", "true")
        val accEnabled = SystemMediaDelegate.isAccessibilityServiceEnabled(context)
        return if (accEnabled) {
            notifyToast(context, emitter, "已开启车机主页键无障碍秒级接管")
            dispatchHostResumedRefresh(emitter)
            true
        } else {
            val opened = if (openBydAccessibilityDirect(context)) {
                true
            } else {
                launchSafeOrStart(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            notifyToast(context, emitter, "直装版：请开启「迪核无障碍服务」以接管原车主页键")
            dispatchHostResumedRefresh(emitter)
            opened || true
        }
    }

    private fun handleBydDirectResetDefaultHome(context: Context, emitter: HostEventEmitter?): Boolean {
        RustCoreBridge.setKv("nav.intercept_oem_home", "false")
        notifyToast(context, emitter, "已关闭原车主页键接管")
        dispatchHostResumedRefresh(emitter)
        return true
    }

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

    private fun openDefaultHomeRoleOrSettings(context: Context, activity: Activity?): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && activity != null) {
            val rm = activity.getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                activity.runOnUiThread {
                    try {
                        @Suppress("DEPRECATION")
                        activity.startActivityForResult(
                            rm.createRequestRoleIntent(RoleManager.ROLE_HOME),
                            REQUEST_CODE_ROLE_HOME
                        )
                    } catch (_: RuntimeException) {
                        launchSafeOrStart(context, Intent(Settings.ACTION_HOME_SETTINGS))
                    }
                }
                return true
            }
        }
        return launchSafeOrStart(context, Intent(Settings.ACTION_HOME_SETTINGS))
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

    /** 返回比亚迪原车桌面（显式排除 `cc.dicore.caros` 自身防止 HOME_ONLY 自我回环）。 */
    private fun openOemOrBydLauncherExcludingSelf(context: Context, page: String): Boolean {
        CarAccessibilityService.allowOemHomeTemporarily(12_000L)
        val selfPkg = context.packageName
        val pm = context.packageManager
        val candidates = if (page == "byd_home") {
            arrayOf("com.byd.launcher", "com.android.launcher3")
        } else {
            arrayOf("com.android.launcher3", "com.byd.launcher")
        }

        for (pkg in candidates) {
            if (pkg == selfPkg) continue
            if (pkg == "com.android.launcher3" && pm != null) {
                for (cls in arrayOf("com.android.launcher3.home.MainActivity", "com.android.launcher3.Launcher")) {
                    val explicit = Intent(Intent.ACTION_MAIN).apply {
                        setClassName(pkg, cls)
                        addCategory("android.intent.category.HOME_ONLY")
                    }
                    if (pm.resolveActivity(explicit, 0) != null && launchSafeOrStart(context, explicit)) {
                        return true
                    }
                }
            }
            if (pm != null) {
                for (category in arrayOf("android.intent.category.HOME_ONLY", Intent.CATEGORY_HOME)) {
                    val hi = Intent(Intent.ACTION_MAIN).addCategory(category).setPackage(pkg)
                    val ri = runCatching { pm.resolveActivity(hi, PackageManager.MATCH_DEFAULT_ONLY) }.getOrNull()
                    val actPkg = ri?.activityInfo?.packageName
                    val actCls = ri?.activityInfo?.name
                    if (actPkg == pkg && actPkg != selfPkg && !actCls.isNullOrBlank()) {
                        hi.setClassName(pkg, actCls)
                        if (launchSafeOrStart(context, hi)) return true
                    }
                }
            }
            if (launchPackageSafelyExcludingSelf(context, pkg)) return true
        }
        return launchSafeOrStart(context, Intent(Settings.ACTION_HOME_SETTINGS))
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
