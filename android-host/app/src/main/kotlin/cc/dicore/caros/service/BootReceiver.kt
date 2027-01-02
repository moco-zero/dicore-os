package cc.dicore.caros.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import cc.dicore.caros.MainActivity
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 车机开机、FBE 解锁前 Direct Boot、STR 快速上电 / 亮屏唤醒与覆盖升级自启广播接收器。
 *
 * 安全红线（v0.2.7-sim）：
 * 1. `launcher.boot` 出厂默认严格保持 `false`；
 * 2. **彻底废除静默篡改锁定默认桌面**：严禁执行 `cmd package set-home-activity` 或 `cmd role add-role-holder android.app.role.HOME`；
 * 3. **STR 亮屏唤醒守卫（`ACTION_SCREEN_ON`）**：仅当 `launcher.boot == true` **且当前 `cc.dicore.caros` 已是系统默认 `HOME` 桌面**、
 *    且车主未主动停留在原车桌面或第三方应用时才执行唤醒，绝不在车主使用原车桌面时趁亮屏强抢桌面！
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        /** 支持触发冷启动/覆盖安装自启核验的系统开机广播 Action 集合。 */
        val SUPPORTED_COLD_BOOT_ACTIONS: Set<String> = setOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED
        )

        /** 全部受支持的广播 Action 集合（含 `ACTION_SCREEN_ON` STR 亮屏唤醒）。 */
        val SUPPORTED_BOOT_ACTIONS: Set<String> = SUPPORTED_COLD_BOOT_ACTIONS + Intent.ACTION_SCREEN_ON

        /** 防止冷启动早期原车组件晚几秒启动覆盖桌面的双阶复检时间点（毫秒，仅在车主未切入原车桌面/第三方应用时生效）。 */
        internal val ANTI_PREEMPT_RECHECK_DELAYS_MS: LongArray = longArrayOf(3_000L, 8_000L)

        /** STR `ACTION_SCREEN_ON` 双源转发防抖时间窗（毫秒）。 */
        private const val SCREEN_ON_WAKE_DEBOUNCE_MS = 1_000L

        private val mainHandler = Handler(Looper.getMainLooper())
        private val pendingRecheckRunnables = CopyOnWriteArrayList<Runnable>()

        private val bootAssistExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dicore-boot-uid2000").apply { isDaemon = true }
        }

        @Volatile
        private var lastScreenOnWakeAtMs: Long = -10_000L

        /** 可选直装模式开关覆写（供 L3 单元测试兼容使用）。 */
        @Volatile
        internal var directModeOverrideForTest: Boolean? = null

        /** 只读判定是否已开启开机自启（委托 [BootFlagStore] 联合读取 DE 区与磁盘 `kv_store.json`，绝不调用 `initKernel`）。 */
        internal fun isBootAutoLaunchEnabled(ctx: Context): Boolean =
            BootFlagStore.isBootAutoLaunchEnabled(ctx)

        /** 取消所有尚未执行的 `3s / 8s` 开机延迟复检任务（供 L3 单元测试隔离使用）。 */
        internal fun cancelPendingChecksForTest() {
            val snapshot = pendingRecheckRunnables.toList()
            pendingRecheckRunnables.clear()
            for (r in snapshot) {
                mainHandler.removeCallbacks(r)
            }
            directModeOverrideForTest = null
            lastScreenOnWakeAtMs = -10_000L
        }

        /**
         * 处理 `ACTION_SCREEN_ON`（STR 浅休眠重新点火亮屏唤醒）：
         * - 必须满足 `launcher.boot == true`；
         * - 必须满足 `cc.dicore.caros` 当前已是系统默认 `HOME` 桌面（[OemLauncherResolver.isSelfCurrentDefaultHome]）；
         * - 若车主此前主动停留在原车桌面（[BootFlagStore.isUserStayingOnOemHome] 或当前顶层为原车桌面/第三方应用），绝不趁亮屏强抢桌面！
         */
        internal fun handleStrScreenOn(ctx: Context) {
            val appCtx = ctx.applicationContext ?: ctx
            if (!isBootAutoLaunchEnabled(appCtx)) return
            if (!OemLauncherResolver.isSelfCurrentDefaultHome(appCtx)) return
            if (BootFlagStore.isUserStayingOnOemHome(appCtx)) return
            if (MainActivity.hasActiveInstance() && MainActivity.isCurrentlyResumed()) return
            if (MainActivity.isResumedInMultiWindowMode()) return

            val topPkg = CarAccessibilityService.currentForegroundWindowPackage()
            if (topPkg.isNotEmpty() && topPkg != appCtx.packageName) {
                return
            }

            val now = SystemClock.uptimeMillis()
            if (now - lastScreenOnWakeAtMs < SCREEN_ON_WAKE_DEBOUNCE_MS) return
            lastScreenOnWakeAtMs = now

            wakeDiCoreDesktopNow(appCtx)
            MainActivity.dispatchGlobalEvent("nav.home", "{}")
        }

        private fun canDrawOverlaySafe(ctx: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)
            } else {
                true
            }

        /** 发送 `1x1` 透明悬浮窗脉冲（`150ms` 自动移除）以在 Android 10 上获取 `BAL_ALLOW_SAW` 后台启动豁免。 */
        private fun pulseSawExemptionWindowIfPermitted(ctx: Context) {
            if (!canDrawOverlaySafe(ctx)) return
            val appCtx = ctx.applicationContext ?: ctx
            val mountPulse = Runnable {
                runCatching {
                    val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@runCatching
                    val winType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    }
                    val lp = WindowManager.LayoutParams(
                        1,
                        1,
                        winType,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.START
                        x = 0
                        y = 0
                    }
                    val view = View(appCtx).apply { setBackgroundColor(Color.TRANSPARENT) }
                    wm.addView(view, lp)
                    mainHandler.postDelayed({
                        runCatching { wm.removeView(view) }
                    }, 150L)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                mountPulse.run()
            } else {
                mainHandler.post(mountPulse)
            }
        }

        /** 执行单次干净的迪核桌面 Activity 唤醒（严禁执行 `set-home-activity` 或 `add-role-holder` 篡改系统默认桌面）。 */
        internal fun wakeDiCoreDesktopNow(ctx: Context) {
            val appCtx = ctx.applicationContext ?: ctx
            pulseSawExemptionWindowIfPermitted(appCtx)

            val launchIntent = Intent(appCtx, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
            }
            val startedViaAcc = CarAccessibilityService.launchMainActivityForBoot()
            if (!startedViaAcc) {
                runCatching { appCtx.startActivity(launchIntent) }
            }

            val selfPkg = appCtx.packageName
            if (!PipDisplayHost.isSafeShellPackageName(selfPkg)) return

            val uid2000Task = Runnable {
                runCatching {
                    val ready = Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = true) ||
                        ShizukuPrivilegeClient.isAuthorized()
                    if (!ready) return@runCatching
                    val cmd = "am start --activity-reorder-to-front --activity-single-top -n $selfPkg/.MainActivity"
                    Uid2000PrivilegeEngine.execPrivilegedCommand(
                        cmd = cmd,
                        timeoutMs = 5_000,
                        allowAdbEnroll = false
                    )
                }
            }
            if (ShizukuPrivilegeClient.syncWorkerForTest) {
                uid2000Task.run()
            } else {
                bootAssistExecutor.execute(uid2000Task)
            }
        }

        private fun scheduleAntiPreemptRechecks(ctx: Context) {
            val appCtx = ctx.applicationContext ?: ctx
            for (delayMs in ANTI_PREEMPT_RECHECK_DELAYS_MS) {
                lateinit var task: Runnable
                task = Runnable {
                    pendingRecheckRunnables.remove(task)
                    if (!isBootAutoLaunchEnabled(appCtx)) return@Runnable
                    if (BootFlagStore.isUserStayingOnOemHome(appCtx)) return@Runnable
                    if (MainActivity.isCurrentlyResumed()) return@Runnable
                    // 若车主已进入原车桌面或主动打开第三方应用，绝不强行抢回打断用户
                    val topPkg = CarAccessibilityService.currentForegroundWindowPackage()
                    if (topPkg.isNotEmpty() && topPkg != appCtx.packageName) {
                        return@Runnable
                    }
                    wakeDiCoreDesktopNow(appCtx)
                }
                pendingRecheckRunnables.add(task)
                mainHandler.postDelayed(task, delayMs)
            }
        }
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        val action = intent?.action?.trim().orEmpty()
        if (action !in SUPPORTED_BOOT_ACTIONS) return

        if (action == Intent.ACTION_SCREEN_ON) {
            handleStrScreenOn(ctx)
            return
        }

        // 优先核验 OTA 主动升级一次性自唤醒标记：命中时即便 launcher.boot == false 也无条件立即拉回迪核桌面并提示升级成功
        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val upgradedVer = BootFlagStore.consumePendingOtaRelaunch(ctx)
            if (upgradedVer != null) {
                BootFlagStore.setUserStayingOnOemHome(ctx, false)
                if (!(MainActivity.hasActiveInstance() && MainActivity.isCurrentlyResumed())) {
                    wakeDiCoreDesktopNow(ctx)
                }
                val toastMsg = BootFlagStore.consumePendingOtaUpgradeToast(ctx)
                    ?: "🎉 已成功升级至 v$upgradedVer"
                val appCtx = ctx.applicationContext ?: ctx
                val showTask = Runnable {
                    runCatching { Toast.makeText(appCtx, toastMsg, Toast.LENGTH_LONG).show() }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    showTask.run()
                } else {
                    mainHandler.post(showTask)
                }
                return
            }
        }

        if (!isBootAutoLaunchEnabled(ctx)) return
        if (action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            BootFlagStore.setUserStayingOnOemHome(ctx, false)
        } else if (BootFlagStore.isUserStayingOnOemHome(ctx)) {
            return
        }

        // 若无障碍服务或系统 HOME 已率先将 MainActivity 拉起且正处于前台活跃态，0ms 立即短路不重复 startActivity
        if (MainActivity.hasActiveInstance() && MainActivity.isCurrentlyResumed()) {
            return
        }

        wakeDiCoreDesktopNow(ctx)
        scheduleAntiPreemptRechecks(ctx)
    }
}
