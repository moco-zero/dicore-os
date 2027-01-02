package cc.dicore.caros.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.ScreenRotationCoordinator
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 比亚迪方向盘实体按键重映射、顶层窗口横竖屏联动与全局最近任务辅助无障碍服务。
 *
 * 核心边界（v0.2.7-sim 回归布丁 UI / 手机桌面纯净体验）：
 * 1. **零原车桌面劫持**：在 [onAccessibilityEvent] 中彻底移除检测到 `com.byd.launcher` 等原车桌面就强拉回迪核的逻辑；
 *    当车主点击「返回原车桌面」或切换到比亚迪原车桌面时，永久安静停留在原车桌面，绝不反跳，随时支持正常使用原车桌面或长按卸载；
 * 2. **方控按键重映射**：通过 [RustCoreBridge.resolveSteeringKey] 调用 `dicore-auto` 解析槽位与绑定动作；
 * 3. **STR 亮屏事件转发**：将动态监听的 `ACTION_SCREEN_ON` 统一交由 [BootReceiver.handleStrScreenOn] 校验（仅 `launcher.boot == true` 且迪核已是系统默认 `HOME` 且车主未停留在原车桌面时唤醒）；
 * 4. **全局最近任务支持**：暴露 [performRecents] 供桌面底部虚拟导航栏调用 `GLOBAL_ACTION_RECENTS`。
 */
class CarAccessibilityService : AccessibilityService() {

    companion object {
        /** 标识由方控自定义主页键等显式返回迪核桌面主页视图的 Intent Extra 键名。 */
        const val EXTRA_FROM_HOME_INTERCEPT = "cc.dicore.caros.EXTRA_FROM_HOME_INTERCEPT"

        @Volatile
        private var learningUntilClockMs: Long = 0L

        @Volatile
        private var lastWindowPkg: String = ""

        @Volatile
        private var activeServiceInstance: CarAccessibilityService? = null

        private val assistFallbackExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dicore-home-adb-assist").apply { isDaemon = true }
        }

        /** 可注入单调时钟源（供 L3 Robolectric 无头单测精准推进按键长按与学习计时）。 */
        internal var clockMsProvider: () -> Long = { SystemClock.uptimeMillis() }

        /** 可注入开机运行时长时钟源（供 L3 单测兼容注入）。 */
        internal var elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() }

        /** 可选直装模式开关覆写（仅供 L3 单测兼容覆盖）。 */
        internal var directModeOverrideForTest: Boolean? = null

        /** 可注入 Activity 启动器钩子（供 L3 单测模拟常规拉起受限并验证兜底链路）。 */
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

        /** 当宿主 [MainActivity] 回到前台时同步更新当前顶层窗口包名。 */
        fun notifyHostResumed(hostPkg: String) {
            if (hostPkg.isNotBlank()) {
                lastWindowPkg = hostPkg
            }
        }

        /** 调用无障碍全局动作呼出系统最近任务列表（供 `MainActivity.performSystemNav("recent")` 对接）。 */
        @JvmStatic
        fun performRecents(): Boolean {
            val svc = activeServiceInstance ?: return false
            return runCatching { svc.performGlobalAction(GLOBAL_ACTION_RECENTS) }.getOrDefault(false)
        }

        /** 查询当前无障碍服务记录的最新顶层非瞬态窗口包名（供开机防抢屏与 STR 唤醒排除第三方应用及原车桌面）。 */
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

        /** 判断是否为状态栏、系统弹窗、输入法或原车语音浮层等瞬态覆盖包名（不触发窗口包名覆盖）。 */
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

        /** 仅排除对话框、Toast、Popup、权限弹窗或输入法子窗口。 */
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
            lastWindowPkg = ""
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

    private var downTimestampMs: Long = 0L
    private var initialConnectBootHandled: Boolean = false
    private var strScreenOnReceiverRegistered: Boolean = false

    /** 动态接收 `ACTION_SCREEN_ON` 并统一交由 [BootReceiver.handleStrScreenOn] 按严格默认桌面守卫判定。 */
    private val strScreenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_ON) return
            BootReceiver.handleStrScreenOn(context ?: this@CarAccessibilityService)
        }
    }

    public override fun onServiceConnected() {
        super.onServiceConnected()
        activeServiceInstance = this
        registerStrScreenOnReceiverIfNeeded()
        // 仅当开启了开机自启、当前迪核已是系统默认 HOME 桌面、车主未主动停留在原车桌面且宿主尚未在前台时补偿唤醒一次
        if (!initialConnectBootHandled) {
            initialConnectBootHandled = true
            if (BootFlagStore.isBootAutoLaunchEnabled(this) &&
                OemLauncherResolver.isSelfCurrentDefaultHome(this) &&
                !BootFlagStore.isUserStayingOnOemHome(this) &&
                !MainActivity.isCurrentlyResumed()
            ) {
                launchMainActivityFromService(fromHomeIntercept = false)
            }
        }
    }

    override fun onDestroy() {
        unregisterStrScreenOnReceiverIfNeeded()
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (isTransientOverlayPkg(pkg)) return

        val cls = event.className?.toString()?.trim().orEmpty()
        if (isExcludedSubWindowClass(cls)) return

        lastWindowPkg = pkg
        if (OemLauncherResolver.isOemLauncherPackage(this, pkg)) {
            // 车主进入原车桌面（如点击返回原车桌面或选择比亚迪桌面）：安静记录状态并保持在原车桌面，绝不反跳劫持
            BootFlagStore.setUserStayingOnOemHome(this, true)
        } else if (pkg == packageName) {
            BootFlagStore.setUserStayingOnOemHome(this, false)
        }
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

    private fun launchMainActivityFromService(fromHomeIntercept: Boolean) {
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
