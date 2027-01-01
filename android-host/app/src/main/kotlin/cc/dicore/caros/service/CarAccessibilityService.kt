package cc.dicore.caros.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import cc.dicore.caros.BuildConfig
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 比亚迪方向盘实体按键（`0x130` 语音键、`0x125` 滚轮按压键、旋转键、自定义键）捕获与原车主页键无障碍秒级接管服务。
 *
 * 核心职责：
 * 1. 方控按键重映射：通过 [RustCoreBridge.resolveSteeringKey] 调用 `dicore-auto` 解析槽位与绑定动作；
 * 2. 原车桌面秒级接管：监听 `TYPE_WINDOW_STATE_CHANGED`，在比亚迪 DiLink 4.0 直装免拦截模式（`bydDirect`）或标准桌面模式下，
 *    当检测到 SystemUI 强拉原车桌面（`com.byd.launcher` / `com.android.launcher3`）时毫秒级拉回 [MainActivity] 并推送 `"nav.home"`；
 *    同时支持用户点击「返回原车桌面」时的 12 秒放行窗口，以及离开原车桌面后立即清零放行计时；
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

        /** 可注入单调时钟源（供 L3 Robolectric 无头单测精准推进 12s 放行窗口与 450ms 防抖）。 */
        internal var clockMsProvider: () -> Long = { SystemClock.uptimeMillis() }

        /** 可注入开机运行时长时钟源（供 L3 单测验证 180s 开机自启窗口）。 */
        internal var elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() }

        /** 可选直装模式开关覆写（仅用于 L3 单测同时覆盖 `bydDirect` 与 `standardLauncher` 双分支）。 */
        internal var directModeOverrideForTest: Boolean? = null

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

        /** 判断是否为比亚迪 DiLink 原车桌面包名。 */
        internal fun isOemLauncherPkg(pkg: String): Boolean =
            pkg == "com.byd.launcher" || pkg == "com.android.launcher3"

        /** 排除原车桌面包内的对话框、Toast、Popup、最近任务或微件配置子窗口。 */
        internal fun isExcludedSubWindowClass(cls: String): Boolean {
            if (cls.isBlank()) return false
            val low = cls.lowercase(Locale.ROOT)
            return low.contains("dialog") ||
                low.contains("toast") ||
                low.contains("popup") ||
                low.contains("recent") ||
                low.contains("widget")
        }

        /** 判断类名是否属于原车桌面主 Launcher Activity。 */
        internal fun isOemLauncherMainClass(cls: String): Boolean {
            if (cls.isBlank()) return true
            if (isExcludedSubWindowClass(cls)) return false
            val low = cls.lowercase(Locale.ROOT)
            return low.endsWith(".launcher") ||
                low.endsWith(".mainactivity") ||
                low.contains("launcher3.launcher") ||
                low.contains("launcher3.home")
        }

        /** 仅供 L3 单元测试重置静态状态使用。 */
        internal fun resetStateForTest() {
            learningUntilClockMs = 0L
            allowOemHomeUntilMs = 0L
            lastWindowPkg = ""
            lastHomeRedirectAtMs = -10_000L
            directModeOverrideForTest = null
            clockMsProvider = { SystemClock.uptimeMillis() }
            elapsedRealtimeProvider = { SystemClock.elapsedRealtime() }
        }
    }

    private var downTimestampMs: Long = 0L

    public override fun onServiceConnected() {
        super.onServiceConnected()
        activeServiceInstance = this
        // 解决非 HOME 应用在 DiLink 4.0 开机 BOOT_COMPLETED 广播延迟或受限问题：开机 3 分钟内自动拉起迪核桌面
        if (elapsedRealtimeProvider() < BOOT_AUTO_LAUNCH_WINDOW_MS && isBootAutoLaunchEnabled()) {
            launchMainActivityFromService(fromHomeIntercept = false)
        }
    }

    override fun onDestroy() {
        if (activeServiceInstance === this) activeServiceInstance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (isTransientOverlayPkg(pkg)) return

        val cls = event.className?.toString()?.trim().orEmpty()
        val prev = lastWindowPkg

        if (isOemLauncherPkg(pkg)) {
            if (isExcludedSubWindowClass(cls)) return
            val isMainLauncher = event.isFullScreen || isOemLauncherMainClass(cls)
            if (!isMainLauncher) return

            val enteredOem = pkg != prev
            lastWindowPkg = pkg
            if (!enteredOem) return

            // 处于用户主动点击「返回原车桌面」的 12 秒临时放行窗口期内则放行
            if (isOemHomeTemporarilyAllowed()) return

            // 校验双模式接管条件
            if (!shouldInterceptOemHome()) return

            val now = clockMsProvider()
            if (now - lastHomeRedirectAtMs < HOME_REDIRECT_DEBOUNCE_MS) return
            lastHomeRedirectAtMs = now

            // 毫秒级无障碍拉回迪核桌面并通知前端切回主页视图
            launchMainActivityFromService(fromHomeIntercept = true)
            MainActivity.dispatchGlobalEvent("nav.home", "{}")
            return
        }

        // 一旦离开原车桌面进入第三方应用或回到 DiCore，立即将临时放行计时归零，确保下次按车机 Home 键立刻回迪核
        if (isOemLauncherPkg(prev) || pkg == packageName) {
            allowOemHomeUntilMs = 0L
        }
        lastWindowPkg = pkg
    }

    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent?): Boolean {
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

    private fun shouldInterceptOemHome(): Boolean {
        val isDirect = directModeOverrideForTest ?: BuildConfig.BYD_DIRECT_INSTALL
        return if (isDirect) {
            RustCoreBridge.getKv("nav.intercept_oem_home", "false").equals("true", ignoreCase = true)
        } else {
            !RustCoreBridge.getKv("nav.intercept_oem_home", "true").equals("false", ignoreCase = true) &&
                isSelfSystemDefaultHome()
        }
    }

    private fun isSelfSystemDefaultHome(): Boolean = runCatching {
        val pm = packageManager ?: return false
        val hi = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val ri = pm.resolveActivity(hi, PackageManager.MATCH_DEFAULT_ONLY)
        ri?.activityInfo?.packageName == packageName
    }.getOrDefault(false)

    private fun isBootAutoLaunchEnabled(): Boolean {
        if (RustCoreBridge.getKv("launcher.boot", "false").equals("true", ignoreCase = true)) {
            return true
        }
        // 冷启动时若 MainActivity 尚未挂载 filesDir，直接兜底检查持久化 kv_store.json
        val kvFile = runCatching { File(filesDir, "kv_store.json") }.getOrNull() ?: return false
        if (!kvFile.isFile) return false
        return runCatching {
            JSONObject(kvFile.readText(Charsets.UTF_8))
                .optString("launcher.boot", "false")
                .equals("true", ignoreCase = true)
        }.getOrDefault(false)
    }

    private fun launchMainActivityFromService(fromHomeIntercept: Boolean) {
        runCatching {
            val intent = Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                if (fromHomeIntercept) {
                    putExtra(EXTRA_FROM_HOME_INTERCEPT, true)
                }
            }
            startActivity(intent)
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
