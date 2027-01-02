package cc.dicore.caros.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import cc.dicore.caros.BuildConfig
import cc.dicore.caros.MainActivity
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 车机四重开机、FBE 解锁前 Direct Boot、STR 快速上电与覆盖升级自启广播接收器（v0.2.6 实车根治版）。
 *
 * 1. 监听 `LOCKED_BOOT_COMPLETED`、`BOOT_COMPLETED`、`QUICKBOOT_POWERON`（标准与 HTC/高通变体）及 `MY_PACKAGE_REPLACED`；
 * 2. 通过 [BootFlagStore] 优先读取 DE 设备加密区同步落盘标记，彻底解决 FBE 解锁前 CE `filesDir` 不可读与勾选后立刻断电丢失问题，
 *    且严禁在广播接收器内调用 `initKernel(useMockSource = true)` 重置运行中的真车微内核；
 * 3. 四重唤醒突破 Android 10 `BAL` 后台启动限制与原车 `CarHome` 晚启动抢屏：
 *    ① 若持有 `SYSTEM_ALERT_WINDOW` 先发 `1x1` 透明悬浮窗脉冲拿 `BAL_ALLOW_SAW` 豁免；
 *    ② 若 [CarAccessibilityService] 已连接优先借无障碍服务上下文拉起，否则走 `ctx.startActivity`；
 *    ③ 若 `UID 2000`（Shizuku / LocalADB）可用，异步重申 `set-home-activity` + `ROLE_HOME`（标准桌面版防看门狗重置）并执行 `am start`；
 *    ④ 调度开机后 `3s / 8s` 延迟复检，仅在宿主尚未处于前台且用户未主动打开第三方应用时将迪核重新置顶，防原车桌面晚启动反盖。
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        /** 支持触发自启核验的全部系统开机、STR 快速上电与自身覆盖升级广播 Action 集合。 */
        val SUPPORTED_BOOT_ACTIONS: Set<String> = setOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED
        )

        /** 防止比亚迪原车 `CarHome` 晚几秒启动反盖住迪核桌面的双阶延迟复检时间点（毫秒）。 */
        internal val ANTI_PREEMPT_RECHECK_DELAYS_MS: LongArray = longArrayOf(3_000L, 8_000L)

        private val mainHandler = Handler(Looper.getMainLooper())
        private val pendingRecheckRunnables = CopyOnWriteArrayList<Runnable>()

        private val bootAssistExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dicore-boot-uid2000").apply { isDaemon = true }
        }

        /** 可选直装模式开关覆写（供 L3 单元测试同时验证 `bydDirect` 与 `standardLauncher` 开机 HOME 锁定行为）。 */
        @Volatile
        internal var directModeOverrideForTest: Boolean? = null

        /** 只读判定是否已开启开机自启（委托 [BootFlagStore] 联合读取 DE 区与磁盘 `kv_store.json`，绝不调用 `initKernel`）。 */
        internal fun isBootAutoLaunchEnabled(ctx: Context): Boolean =
            BootFlagStore.isBootAutoLaunchEnabled(ctx)

        /** 取消所有尚未执行的 `3s / 8s` 开机防抢屏延迟复检任务（供 L3 单元测试隔离使用）。 */
        internal fun cancelPendingChecksForTest() {
            val snapshot = pendingRecheckRunnables.toList()
            pendingRecheckRunnables.clear()
            for (r in snapshot) {
                mainHandler.removeCallbacks(r)
            }
            directModeOverrideForTest = null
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

        /** 执行单次迪核桌面唤醒（无障碍上下文优先 -> `BAL_ALLOW_SAW` + `ctx.startActivity` -> `UID 2000` 异步重申 HOME 与 `am start`）。 */
        internal fun wakeDiCoreDesktopNow(ctx: Context, reassertHomeRole: Boolean) {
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
            val isDirect = directModeOverrideForTest ?: BuildConfig.BYD_DIRECT_INSTALL

            val uid2000Task = Runnable {
                runCatching {
                    val ready = Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = true) ||
                        ShizukuPrivilegeClient.isAuthorized()
                    if (!ready) return@runCatching
                    val cmd = buildString {
                        if (reassertHomeRole && !isDirect) {
                            append("cmd package set-home-activity $selfPkg/.MainActivity >/dev/null 2>&1 || true; ")
                            append("cmd role add-role-holder android.app.role.HOME $selfPkg >/dev/null 2>&1 || true; ")
                        }
                        append("am start --activity-reorder-to-front --activity-single-top -n $selfPkg/.MainActivity")
                    }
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
                    if (MainActivity.isCurrentlyResumed()) return@Runnable
                    // 若车主已主动打开非桌面类第三方应用（如高德、360 影像、汽水音乐），绝不强行抢回打断用户
                    val topPkg = CarAccessibilityService.currentForegroundWindowPackage()
                    if (topPkg.isNotEmpty() &&
                        topPkg != appCtx.packageName &&
                        !OemLauncherResolver.isOemLauncherPackage(appCtx, topPkg)
                    ) {
                        return@Runnable
                    }
                    wakeDiCoreDesktopNow(appCtx, reassertHomeRole = false)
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
        if (!isBootAutoLaunchEnabled(ctx)) return

        // 若无障碍服务或系统 HOME 已率先将 MainActivity 拉起且正处于前台活跃态，0ms 立即短路不重复 startActivity
        if (MainActivity.hasActiveInstance() && MainActivity.isCurrentlyResumed()) {
            return
        }

        wakeDiCoreDesktopNow(ctx, reassertHomeRole = true)
        scheduleAntiPreemptRechecks(ctx)
    }
}
