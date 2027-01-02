package cc.dicore.caros.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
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
 * 比亚迪方向盘实体按键按需捕获、顶层窗口横竖屏联动与全局最近任务辅助无障碍服务。
 *
 * 核心安全与原车按键 100% 保护准则（v0.2.7-sim）：
 * 1. **零原车桌面劫持**：[onAccessibilityEvent] 彻底移除见原车桌面就拉回迪核的逻辑，回原车桌面永久安静停留、随时可卸载；
 * 2. **动态按需启停 `FLAG_REQUEST_FILTER_KEY_EVENTS`**：`keys.master_enabled` 出厂默认为 `"false"`；
 *    仅当 `keys.master_enabled == "true"` 或处于 15 秒按键学习态 [isLearningActive] 时才动态挂载按键过滤 Flag，
 *    默认关闭时系统 `InputDispatcher` 物理按键 100% 绕过无障碍 Binder 零延迟直达原车系统；
 * 3. **未绑定自定义动作（`none`）必 `return false` 原样放行**：即使开启了 `keys.master_enabled`，只要该按键的 `hasAnyBoundAction == false`，
 *    在 `ACTION_DOWN` 与 `ACTION_UP` 时均立即 `return false` 交回原车系统，100% 保护宋PLUS DM-i 360 全景影像键、原车语音键、电话键与旋转键。
 */
class CarAccessibilityService : AccessibilityService() {

    companion object {
        /** 标识由方控自定义主页键等显式返回迪核桌面主页视图的 Intent Extra 键名。 */
        const val EXTRA_FROM_HOME_INTERCEPT = "cc.dicore.caros.EXTRA_FROM_HOME_INTERCEPT"

        /** 按键学习窗口最大持续时长（毫秒，15 秒）。 */
        private const val KEY_LEARNING_WINDOW_MS = 15_000L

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

        /** 查询方控自定义总开关 `keys.master_enabled` 是否已显式开启（出厂默认严格为 `false`）。 */
        fun isMasterKeyFilterEnabled(): Boolean {
            val raw = RustCoreBridge.getKv("keys.master_enabled", "false").trim()
            return raw.equals("true", ignoreCase = true) || raw == "1"
        }

        /** 当 `keys.master_enabled` 变更或进入/退出 15 秒学习态时立即动态同步 `FLAG_REQUEST_FILTER_KEY_EVENTS`。 */
        fun refreshKeyEventFilterPolicy() {
            activeServiceInstance?.syncKeyEventFilterFlag()
        }

        /** 开启或关闭 15 秒方控按键学习捕获窗口（对应 `CarOSNative.learnButton`），并实时同步按键过滤 Flag。 */
        fun setLearningActive(start: Boolean) {
            learningUntilClockMs = if (start) {
                clockMsProvider() + KEY_LEARNING_WINDOW_MS
            } else {
                0L
            }
            activeServiceInstance?.onLearningWindowUpdated(start)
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
            activeServiceInstance?.syncKeyEventFilterFlag()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val learningExpirySyncRunnable = Runnable {
        syncKeyEventFilterFlag()
    }
    private var downTimestampMs: Long = 0L
    private var initialConnectBootHandled: Boolean = false
    private var strScreenOnReceiverRegistered: Boolean = false

    @Volatile
    internal var isKeyEventFilterFlagActive: Boolean = false
        private set

    @Volatile
    private var lastAppliedServiceInfoFlags: Int = AccessibilityServiceInfo.DEFAULT

    /** 返回当前已应用至无障碍服务配置的 `AccessibilityServiceInfo.flags`（兼容真机 Binder 连接与 Robolectric 离线单测）。 */
    internal fun currentAppliedServiceInfoFlags(): Int =
        runCatching { serviceInfo?.flags }.getOrNull() ?: lastAppliedServiceInfoFlags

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
        // 连接瞬间立即按需同步按键拦截 Flag：默认关闭时不挂载 FLAG_REQUEST_FILTER_KEY_EVENTS，让物理键零延迟直通原车系统
        syncKeyEventFilterFlag()
        registerStrScreenOnReceiverIfNeeded()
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
        mainHandler.removeCallbacks(learningExpirySyncRunnable)
        unregisterStrScreenOnReceiverIfNeeded()
        if (activeServiceInstance === this) activeServiceInstance = null
        super.onDestroy()
    }

    private fun onLearningWindowUpdated(started: Boolean) {
        mainHandler.removeCallbacks(learningExpirySyncRunnable)
        syncKeyEventFilterFlag()
        if (started) {
            mainHandler.postDelayed(learningExpirySyncRunnable, KEY_LEARNING_WINDOW_MS + 50L)
        }
    }

    /**
     * 动态同步 `AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS`：
     * - 仅当 `keys.master_enabled == "true"` 或处于 15 秒学习态时挂载 `FLAG_REQUEST_FILTER_KEY_EVENTS`；
     * - 其余时刻立即卸下该 Flag，确保系统 `InputDispatcher` 物理按键事件完全绕过无障碍 Binder 直达原车系统。
     */
    internal fun syncKeyEventFilterFlag(): Boolean {
        val shouldFilterKeys = isMasterKeyFilterEnabled() || isLearningActive()
        val info = runCatching { serviceInfo }.getOrNull() ?: AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.DEFAULT
            notificationTimeout = 80L
        }
        val targetFlags = if (shouldFilterKeys) {
            info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        } else {
            info.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS.inv()
        }
        info.flags = targetFlags
        lastAppliedServiceInfoFlags = targetFlags
        isKeyEventFilterFlagActive = shouldFilterKeys
        runCatching { serviceInfo = info }
        return shouldFilterKeys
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

        // 1. 15 秒显式按键学习态：捕获单次 ACTION_DOWN 后立即退出学习态并按总开关同步回收按键过滤 Flag
        if (isLearningActive()) {
            if (ke.action == KeyEvent.ACTION_DOWN && ke.repeatCount == 0) {
                learningUntilClockMs = 0L
                mainHandler.removeCallbacks(learningExpirySyncRunnable)
                syncKeyEventFilterFlag()
                val payload = JSONObject()
                    .put("keyCode", code)
                    .put("keyName", KeyEvent.keyCodeToString(code))
                    .put("learning", true)
                    .put("longPress", false)
                    .put("holdMs", 0)
                MainActivity.dispatchGlobalEvent("hardware.key_raw", payload.toString())
                return true
            }
            return false
        }

        // 2. 方控自定义总开关默认关闭 ("false")：立即 return false 原样放行并确保卸下按键过滤 Flag
        if (!isMasterKeyFilterEnabled()) {
            if (isKeyEventFilterFlagActive) {
                syncKeyEventFilterFlag()
            }
            return false
        }

        // 3. 解析键码槽位与绑定状态：凡未匹配，或该按键尚未绑定任何非 "none" 自定义动作 (hasAnyBoundAction == false)，
        //    必须在 ACTION_DOWN 与 ACTION_UP 时立即 return false 交回原车系统，严禁吞掉任何“不自定义（默认）”物理按键！
        val resolved = runCatching {
            JSONObject(RustCoreBridge.resolveSteeringKey(code, "single"))
        }.getOrNull() ?: return false
        if (!resolved.optBoolean("matched", false)) {
            return false
        }
        if (!resolved.optBoolean("hasAnyBoundAction", false)) {
            return false
        }

        val slot = resolved.optString("slot", "")
        val dedicatedLp = resolved.optBoolean("dedicatedLongPress", false)

        if (ke.action == KeyEvent.ACTION_DOWN) {
            if (ke.repeatCount == 0) {
                downTimestampMs = clockMsProvider()
                if (dedicatedLp) {
                    dispatchSteeringKey(code, slot, holdMs = 550L, isLong = true)
                }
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
        return false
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
        val doubleAct = if (!isLong) {
            runCatching {
                JSONObject(RustCoreBridge.resolveSteeringKey(keyCode, "double"))
                    .optString("boundAction", "")
            }.getOrDefault("")
        } else {
            ""
        }

        // 若该槽位仅绑定了长按动作而短按与双击均为 "none"，短按松手时不得触发前端 plugin.js 的硬编码默认回退动作
        if (boundAct.isEmpty() && (isLong || doubleAct.isEmpty())) {
            return
        }

        var handledNative = false
        if (boundAct == "go_home") {
            launchMainActivityFromService(fromHomeIntercept = true)
            MainActivity.dispatchGlobalEvent("nav.home", "{}")
            handledNative = true
        } else if (boundAct == "rotate_screen") {
            ScreenRotationCoordinator.toggleScreenRotation(this)
            handledNative = true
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
