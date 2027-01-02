package cc.dicore.caros.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import cc.dicore.caros.BuildConfig
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.ScreenRotationCoordinator
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 比亚迪方向盘实体按键（`0x130` 语音键、`0x125` 滚轮按压键、旋转键、自定义键）捕获与原车主页键 0 延迟无障碍秒级接管服务。
 *
 * 核心职责：
 * 1. 方控按键重映射：通过 [RustCoreBridge.resolveSteeringKey] 调用 `dicore-auto` 解析槽位与绑定动作；
 * 2. 原车桌面 0 延迟接管（v0.2.5 实车深度修复）：
 *    - 通过 [OemLauncherResolver] 动态识别实车全部 `CATEGORY_HOME` / `HOME_ONLY` 及比亚迪已知桌面包名族；
 *    - 移除 `event.isFullScreen || isOemLauncherMainClass(cls)` 与 `pkg != prev` 误杀陷阱，解决 DiLink 4.0 顶栏/底栏常驻导致 `isFullScreen == false` 及连续按 Home 键不切回的问题；
 *    - 当 `SYSTEM_ALERT_WINDOW` 悬浮窗已开启时豁免 Android 10 `stopAppSwitches()` 5 秒主页键冻结；若常规拉起异常且本机 `UID 2000` 就绪则异步兜底协助唤醒；
 * 3. 开机延迟自启补偿：在车机冷启动 180 秒窗口内服务绑定成功且开启 `launcher.boot` 时自动唤醒迪核桌面；
 * 4. 全局最近任务支持：暴露 [performRecents] 供桌面底部虚拟导航栏调用 `GLOBAL_ACTION_RECENTS`。
 */
class CarAccessibilityService : AccessibilityService() {

    companion object {
        /** 标识由无障碍原车主页键拦截拉回迪核桌面的 Intent Extra 键名。 */
        const val EXTRA_FROM_HOME_INTERCEPT = "cc.dicore.caros.EXTRA_FROM_HOME_INTERCEPT"

        /** 原车主页键连续拉回防抖间隔（毫秒）。 */
        const val HOME_REDIRECT_DEBOUNCE_MS = 450L

        /** 车机开机无障碍服务连接补偿自启有效时间窗（毫秒，180 秒）。 */
        const val BOOT_AUTO_LAUNCH_WINDOW_MS = 180_000L

        @Volatile
        private var learningUntilClockMs: Long = 0L

        @Volatile
        private var allowOemHomeUntilMs: Long = 0L

        @Volatile
        private var lastWindowPkg: String = ""

        @Volatile
        private var lastHomeRedirectAtMs: Long = -10_000L

        @Volatile
        private var activeServiceInstance: CarAccessibilityService? = null

        private val assistFallbackExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dicore-home-adb-assist").apply { isDaemon = true }
        }

        /** 可注入单调时钟源（供 L3 Robolectric 无头单测精准推进 12s 放行窗口与 450ms 防抖）。 */
        internal var clockMsProvider: () -> Long = { SystemClock.uptimeMillis() }

        /** 可注入开机运行时长时钟源（供 L3 单测验证 180s 开机自启窗口）。 */
        internal var elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() }

        /** 可选直装模式开关覆写（仅用于 L3 单测同时覆盖 `bydDirect` 与 `standardLauncher` 双分支）。 */
        internal var directModeOverrideForTest: Boolean? = null

        /** 可注入 Activity 启动器钩子（供 L3 单测模拟常规拉起受限并验证 UID 2000 兜底协助唤醒）。 */
        internal var activityStarterOverrideForTest: ((Intent) -> Unit)? = null

        /** 可注入本机 UID 2000 兜底唤醒回调（供 L3 单测断言异常兜底链路）。 */
        internal var uid2000AssistFallbackForTest: ((Boolean) -> Unit)? = null

        /** 查询当前无障碍服务实例是否已由系统成功绑定连接。 */
        fun isConnected(): Boolean = activeServiceInstance != null

        /** 开启或关闭 15 秒方控按键学习捕获窗口（对应 `CarOSNative.learnButton`）。 */
        fun setLearningActive(start: Boolean) {
            learningUntilClockMs = if (start) {
                clockMsProvider() + 15_000L
            } else {
                0L
            }
        }

        fun isLearningActive(): Boolean = learningUntilClockMs > 0L && clockMsProvider() < learningUntilClockMs

        /** 用户主动点击“返回原车桌面”时临时放行（如 12 秒），窗口期内不将原车桌面拉回迪核。 */
        fun allowOemHomeTemporarily(durationMs: Long) {
            val clamped = durationMs.coerceIn(0L, 60_000L)
            allowOemHomeUntilMs = if (clamped > 0L) clockMsProvider() + clamped else 0L
        }

        fun isOemHomeTemporarilyAllowed(): Boolean =
            allowOemHomeUntilMs > 0L && clockMsProvider() < allowOemHomeUntilMs

        /** 当宿主 [MainActivity] 回到前台时同步更新窗口包名并立即归零原车桌面临时放行窗口。 */
        fun notifyHostResumed(hostPkg: String) {
            if (hostPkg.isNotBlank()) {
                lastWindowPkg = hostPkg
            }
            allowOemHomeUntilMs = 0L
        }

        /** 调用无障碍全局动作呼出系统最近任务列表（供 `MainActivity.performSystemNav("recent")` 对接）。 */
        @JvmStatic
        fun performRecents(): Boolean {
            val svc = activeServiceInstance ?: return false
            return runCatching { svc.performGlobalAction(GLOBAL_ACTION_RECENTS) }.getOrDefault(false)
        }

        /** 查询当前无障碍服务记录的最新顶层非瞬态窗口包名（供开机 `3s/8s` 防抢屏复检排除用户主动打开的第三方应用）。 */
        fun currentForegroundWindowPackage(): String = lastWindowPkg

        /** 供 [BootReceiver] 优先借助已连接的无障碍服务上下文执行开机唤醒（天然豁免 Android 10 `BAL` 限制）。 */
        fun launchMainActivityForBoot(): Boolean {
            val svc = activeServiceInstance ?: return false
            svc.launchMainActivityFromService(fromHomeIntercept = false)
            return true
        }

        /** 优先借助已连接的无障碍服务上下文启动外部 Activity（天然豁免 Android 10 后台拉起限制）。 */
        fun launchActivitySafe(intent: Intent): Boolean {
            val svc = activeServiceInstance ?: return false
            return runCatching {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                svc.startActivity(intent)
                true
            }.getOrDefault(false)
        }

        /** 判断是否为状态栏、系统弹窗、输入法或原车语音浮层等瞬态覆盖包名（不触发桌面切换判定）。 */
        internal fun isTransientOverlayPkg(pkg: String): Boolean {
            if (pkg.isBlank()) return true
            val low = pkg.lowercase(Locale.ROOT)
            return low == "com.android.systemui" ||
                low == "android" ||
                low.contains("inputmethod") ||
                low.contains(".ime") ||
                low.contains("baidu.input") ||
                low.contains("iflytek") ||
                low.contains("sogou.input") ||
                low.contains("autovoice")
        }

        /** 判断是否为比亚迪 DiLink 原车系统桌面包名（联合静态比亚迪桌面族与动态 HOME 解析器）。 */
        internal fun isOemLauncherPkg(pkg: String): Boolean =
            OemLauncherResolver.isOemLauncherPackage(activeServiceInstance, pkg)

        /** 仅排除原车桌面包内的对话框、Toast、Popup、权限弹窗或输入法子窗口（严禁依赖 `isFullScreen` 误杀分屏/常驻底栏桌面）。 */
        internal fun isExcludedSubWindowClass(cls: String): Boolean {
            if (cls.isBlank()) return false
            val low = cls.lowercase(Locale.ROOT)
            return low.contains("dialog") ||
                low.contains("toast") ||
                low.contains("popup") ||
                low.contains("permission") ||
                low.contains("inputmethod")
        }

        /** 仅供 L3 单元测试重置静态状态使用。 */
        internal fun resetStateForTest() {
            learningUntilClockMs = 0L
            allowOemHomeUntilMs = 0L
            lastWindowPkg = ""
            lastHomeRedirectAtMs = -10_000L
            directModeOverrideForTest = null
            activityStarterOverrideForTest = null
            uid2000AssistFallbackForTest = null
            clockMsProvider = { SystemClock.uptimeMillis() }
            elapsedRealtimeProvider = { SystemClock.elapsedRealtime() }
            BootReceiver.cancelPendingChecksForTest()
            BootFlagStore.resetForTest(activeServiceInstance)
            OemLauncherResolver.resetForTest()
            MainActivity.resetResumedStateForTest()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var downTimestampMs: Long = 0L
    private var antiFreezePulseView: View? = null
    private var initialConnectBootHandled: Boolean = false
    private var strScreenOnReceiverRegistered: Boolean = false

    /**
     * 监听比亚迪 DiLink 4.0 STR 浅休眠（熄火休眠内核不重启、`elapsedRealtime` 不归零）重新点火亮屏广播：
     * 当开启了 `launcher.boot == true` 且亮屏瞬间顶层为原车 OEM 桌面（或尚未进入其他第三方应用且迪核不在前台）时，
     * 0 延迟自动切回迪核桌面。
     */
    private val strScreenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_ON) return
            handleStrScreenOnWakeup()
        }
    }

    public override fun onServiceConnected() {
        super.onServiceConnected()
        activeServiceInstance = this
        registerStrScreenOnReceiverIfNeeded()
        // 移除 elapsedRealtime() < 180s 假死限制（STR 休眠恢复或无障碍延迟重连时内核运行时间远超 180s）：
        // 服务首次绑定连接时，只要开启了 launcher.boot 且宿主尚未在前台，即自动唤醒一次迪核桌面
        if (!initialConnectBootHandled) {
            initialConnectBootHandled = true
            if (isBootAutoLaunchEnabled() && !MainActivity.isCurrentlyResumed()) {
                launchMainActivityFromService(fromHomeIntercept = false)
            }
        }
    }

    override fun onDestroy() {
        unregisterStrScreenOnReceiverIfNeeded()
        removeAntiFreezeOverlayPulse()
        if (activeServiceInstance === this) activeServiceInstance = null
        super.onDestroy()
    }

    private fun registerStrScreenOnReceiverIfNeeded() {
        if (strScreenOnReceiverRegistered) return
        runCatching {
            registerReceiver(strScreenOnReceiver, IntentFilter(Intent.ACTION_SCREEN_ON))
            strScreenOnReceiverRegistered = true
        }
    }

    private fun unregisterStrScreenOnReceiverIfNeeded() {
        if (!strScreenOnReceiverRegistered) return
        strScreenOnReceiverRegistered = false
        runCatching { unregisterReceiver(strScreenOnReceiver) }
    }

    internal fun handleStrScreenOnWakeup() {
        if (!isBootAutoLaunchEnabled()) return
        if (isOemHomeTemporarilyAllowed()) return
        if (MainActivity.isResumedInMultiWindowMode()) return

        val topPkg = lastWindowPkg
        val topIsOemHome = topPkg.isNotEmpty() && OemLauncherResolver.isOemLauncherPackage(this, topPkg)
        val hostNotResumedAndNoThirdParty = topPkg.isEmpty() && !MainActivity.isCurrentlyResumed()
        if (!topIsOemHome && !hostNotResumedAndNoThirdParty) return

        lastHomeRedirectAtMs = clockMsProvider()
        launchMainActivityFromService(fromHomeIntercept = true)
        MainActivity.dispatchGlobalEvent("nav.home", "{}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (isTransientOverlayPkg(pkg)) return

        val cls = event.className?.toString()?.trim().orEmpty()
        val prev = lastWindowPkg

        if (OemLauncherResolver.isOemLauncherPackage(this, pkg)) {
            if (isExcludedSubWindowClass(cls)) return
            lastWindowPkg = pkg

            // 处于用户主动点击「返回原车桌面」的 12 秒临时放行窗口期内则放行
            if (isOemHomeTemporarilyAllowed()) return

            // 校验双模式无障碍主页键接管开关（standardLauncher 下即便 DiLink 锁死 ROLE_HOME 亦支持秒级接管）
            if (!shouldInterceptOemHome()) return

            // 仅在分屏多窗模式下且宿主已处于前台可见态时跳过重拉起，避免分屏自激循环；
            // 常规全屏态下即使 onPause 晚到数毫秒（如桌面打开设置面板时按底栏 Home 键），仍走 450ms 防抖立即拉回并派发 nav.home
            if (MainActivity.isResumedInMultiWindowMode()) return

            val now = clockMsProvider()
            if (now - lastHomeRedirectAtMs < HOME_REDIRECT_DEBOUNCE_MS) return
            lastHomeRedirectAtMs = now

            // 0 延迟无障碍拉回迪核桌面并通知前端切回主页视图
            launchMainActivityFromService(fromHomeIntercept = true)
            MainActivity.dispatchGlobalEvent("nav.home", "{}")
            return
        }

        // 一旦离开原车桌面进入第三方应用或回到 DiCore，立即将临时放行计时归零，确保下次按车机 Home 键立刻回迪核
        if (OemLauncherResolver.isOemLauncherPackage(this, prev) || pkg == packageName) {
            allowOemHomeUntilMs = 0L
        }
        lastWindowPkg = pkg
        ScreenRotationCoordinator.onForegroundWindowChanged(this, pkg, cls)
    }

    override fun onInterrupt() {}

    public override fun onKeyEvent(event: KeyEvent?): Boolean {
        val ke = event ?: return false
        val code = ke.keyCode

        if (isLearningActive() && ke.action == KeyEvent.ACTION_DOWN && ke.repeatCount == 0) {
            learningUntilClockMs = 0L
            val payload = JSONObject()
                .put("keyCode", code)
                .put("keyName", KeyEvent.keyCodeToString(code))
                .put("learning", true)
                .put("longPress", false)
                .put("holdMs", 0)
            MainActivity.dispatchGlobalEvent("hardware.key_raw", payload.toString())
            return true
        }

        if (RustCoreBridge.getKv("keys.master_enabled", "true") == "false") {
            return super.onKeyEvent(event)
        }

        val resolved = runCatching {
            JSONObject(RustCoreBridge.resolveSteeringKey(code, "single"))
        }.getOrNull() ?: return super.onKeyEvent(event)
        if (!resolved.optBoolean("matched", false)) {
            return super.onKeyEvent(event)
        }

        val slot = resolved.optString("slot", "")
        val dedicatedLp = resolved.optBoolean("dedicatedLongPress", false)

        if (ke.action == KeyEvent.ACTION_DOWN && ke.repeatCount == 0) {
            downTimestampMs = clockMsProvider()
            if (dedicatedLp) {
                dispatchSteeringKey(code, slot, holdMs = 550L, isLong = true)
                return true
            }
            return true
        }

        if (ke.action == KeyEvent.ACTION_UP) {
            if (!dedicatedLp) {
                val hold = (clockMsProvider() - downTimestampMs).coerceAtLeast(0L)
                dispatchSteeringKey(code, slot, holdMs = hold, isLong = hold >= 550L)
            }
            return true
        }
        return super.onKeyEvent(event)
    }

    private fun shouldInterceptOemHome(): Boolean =
        BootFlagStore.isInterceptOemHomeEnabled(this)

    private fun isBootAutoLaunchEnabled(): Boolean =
        BootFlagStore.isBootAutoLaunchEnabled(this)

    private fun canDrawOverlayZeroDelay(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { Settings.canDrawOverlays(this) }.getOrDefault(false)
        } else {
            true
        }

    /**
     * 当 `SYSTEM_ALERT_WINDOW` 已获授权时，挂载瞬态 `1x1` 零焦点透明覆盖窗口脉冲（120ms 自动回收），
     * 确保定制 Android 10 (DiLink 4.0) 窗口管理器同时命中 `BAL_ALLOW_SAW` 与 `hasVisibleWindow` 双重豁免条件，
     * 彻底消除按下原车主页键后 `stopAppSwitches()` 导致的 5 秒启动冻结。
     */
    private fun pulseAntiFreezeOverlayIfPermitted() {
        if (!canDrawOverlayZeroDelay() || antiFreezePulseView != null) return
        runCatching {
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val lp = WindowManager.LayoutParams(
                1,
                1,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
            }
            val pixel = View(this).apply { setBackgroundColor(Color.TRANSPARENT) }
            wm.addView(pixel, lp)
            antiFreezePulseView = pixel
            mainHandler.postDelayed({ removeAntiFreezeOverlayPulse() }, 120L)
        }
    }

    private fun removeAntiFreezeOverlayPulse() {
        val view = antiFreezePulseView ?: return
        antiFreezePulseView = null
        runCatching {
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
            wm?.removeView(view)
        }
    }

    private fun launchMainActivityFromService(fromHomeIntercept: Boolean) {
        if (fromHomeIntercept) {
            pulseAntiFreezeOverlayIfPermitted()
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
            if (fromHomeIntercept) {
                putExtra(EXTRA_FROM_HOME_INTERCEPT, true)
            }
        }
        val launchedOk = runCatching {
            val starter = activityStarterOverrideForTest
            if (starter != null) {
                starter.invoke(intent)
            } else {
                startActivity(intent)
            }
            true
        }.getOrDefault(false)

        if (!launchedOk) {
            triggerUid2000AssistFallbackAsync(fromHomeIntercept)
        }
    }

    private fun triggerUid2000AssistFallbackAsync(fromHomeIntercept: Boolean) {
        val testHook = uid2000AssistFallbackForTest
        if (testHook != null) {
            testHook.invoke(fromHomeIntercept)
            return
        }
        val selfPkg = packageName
        if (!PipDisplayHost.isSafeShellPackageName(selfPkg)) return
        val task = Runnable {
            runCatching {
                val ready = Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = true) ||
                    ShizukuPrivilegeClient.isAuthorized()
                if (!ready) return@runCatching
                val extraArg = if (fromHomeIntercept) {
                    " --ez $EXTRA_FROM_HOME_INTERCEPT true"
                } else {
                    ""
                }
                val cmd = "am start --activity-reorder-to-front --activity-single-top -n $selfPkg/.MainActivity$extraArg"
                Uid2000PrivilegeEngine.execPrivilegedCommand(cmd, timeoutMs = 3_000, allowAdbEnroll = false)
            }
        }
        if (ShizukuPrivilegeClient.syncWorkerForTest) {
            task.run()
        } else {
            assistFallbackExecutor.execute(task)
        }
    }

    private fun dispatchSteeringKey(keyCode: Int, slot: String, holdMs: Long, isLong: Boolean) {
        val gesture = if (isLong) "long" else "single"
        val resolved = runCatching {
            JSONObject(RustCoreBridge.resolveSteeringKey(keyCode, gesture))
        }.getOrNull()
        val boundAct = resolved?.optString("boundAction", "").orEmpty()
        var handledNative = false
        if (boundAct == "go_home") {
            launchMainActivityFromService(fromHomeIntercept = true)
            MainActivity.dispatchGlobalEvent("nav.home", "{}")
            handledNative = true
        } else if (boundAct == "rotate_screen" ||
            (slot == "Rotate" && !isLong && (boundAct.isEmpty() || boundAct == "none"))
        ) {
            ScreenRotationCoordinator.toggleScreenRotation(this)
            handledNative = true
        }
        if (slot == "Voice" && !isLong) {
            MainActivity.dispatchGlobalEvent("hardware.voice_key", JSONObject().put("keyCode", keyCode).toString())
        } else if (slot == "Phone" && !isLong) {
            MainActivity.dispatchGlobalEvent("hardware.phone_key", JSONObject().put("keyCode", keyCode).toString())
        }
        val rawPayload = JSONObject()
            .put("keyCode", keyCode)
            .put("slot", slot)
            .put("keyName", KeyEvent.keyCodeToString(keyCode))
            .put("holdMs", holdMs)
            .put("longPress", isLong)
            .put("learning", false)
            .put("handledNative", handledNative)
        MainActivity.dispatchGlobalEvent("hardware.key_raw", rawPayload.toString())
    }
}
