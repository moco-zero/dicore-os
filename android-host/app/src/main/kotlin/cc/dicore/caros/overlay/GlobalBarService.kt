package cc.dicore.caros.overlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.service.CarAccessibilityService
import cc.dicore.caros.service.MediaNotificationService
import cc.dicore.caros.service.SodaMusicController

/**
 * 跨第三方应用的全局悬浮灵动返回胶囊宿主服务（v0.2.5 功能 A）。
 *
 * 生命周期与安全边界：
 * 1. 当 `MainActivity` 处于前台（`onResume`）时自动隐藏胶囊（0 遮挡桌面）；
 * 2. 当 `MainActivity` 退至后台（`onStop`，如切进全屏高德、汽水音乐、原车 360 或系统设置）
 *    且 `overlay.global_capsule == "true"` 且 `Settings.canDrawOverlays(context)` 为真时挂载贴边半透明圆角胶囊；
 * 3. 单击胶囊 0 延迟拉回 `MainActivity` 并推送 `"nav.home"`（全屏高德自动回嵌画中画），双击快捷切换音乐播放/暂停。
 */
class GlobalBarService : Service() {

    companion object {
        const val ACTION_HOST_FOREGROUND = "cc.dicore.caros.action.CAPSULE_HOST_FOREGROUND"
        const val ACTION_HOST_BACKGROUND = "cc.dicore.caros.action.CAPSULE_HOST_BACKGROUND"
        const val ACTION_REFRESH_CAPSULE = "cc.dicore.caros.action.CAPSULE_REFRESH"

        private const val CAPSULE_POLL_REFRESH_MS = 1500L

        @Volatile
        private var activeInstance: GlobalBarService? = null

        /** 查询当前全局悬浮返回胶囊是否正处于屏幕挂载显示态（供 L3 单元测试断言前后台显隐联动）。 */
        fun isCapsuleShowing(): Boolean = activeInstance?.capsuleView != null

        /** 获取当前活跃挂载的胶囊视图引用（仅供 L3 单元测试验证拖拽吸附与点击交互）。 */
        internal fun activeCapsuleViewForTest(): FloatingCapsuleView? = activeInstance?.capsuleView

        /**
         * 由 [MainActivity.onResume] / [MainActivity.onStop] 及设置开关变更统一驱动胶囊前后台显隐。
         */
        fun syncWithHostVisibility(context: Context, hostInForeground: Boolean) {
            if (hostInForeground) {
                activeInstance?.detachGlobalCapsuleSafe()
                return
            }
            if (!isGlobalCapsuleEnabledAndPermitted(context)) {
                activeInstance?.detachGlobalCapsuleSafe()
                return
            }
            runCatching {
                val intent = Intent(context, GlobalBarService::class.java).apply {
                    action = ACTION_HOST_BACKGROUND
                }
                context.startService(intent)
            }
        }

        /** 当后台音乐曲目或歌词发生变化时即时刷新已挂载胶囊摘要。 */
        fun notifyContentUpdatedIfShowing() {
            activeInstance?.refreshCapsuleContent()
        }

        /** 检查 `overlay.global_capsule` 开关与系统 `SYSTEM_ALERT_WINDOW` 权限是否同时满足。 */
        fun isGlobalCapsuleEnabledAndPermitted(context: Context): Boolean {
            if (!RustCoreBridge.getKv("overlay.global_capsule", "true").equals("true", ignoreCase = true)) {
                return false
            }
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
            } else {
                true
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var capsuleView: FloatingCapsuleView? = null

    private val periodicRefreshRunnable = object : Runnable {
        override fun run() {
            if (capsuleView == null) return
            if (MainActivity.isCurrentlyResumed() || !isGlobalCapsuleEnabledAndPermitted(this@GlobalBarService)) {
                detachGlobalCapsuleSafe()
                return
            }
            refreshCapsuleContent()
            mainHandler.postDelayed(this, CAPSULE_POLL_REFRESH_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HOST_FOREGROUND -> detachGlobalCapsuleSafe()
            ACTION_REFRESH_CAPSULE -> {
                if (isGlobalCapsuleEnabledAndPermitted(this) && !MainActivity.isCurrentlyResumed()) {
                    if (capsuleView == null) attachGlobalCapsuleIfPermitted()
                    refreshCapsuleContent()
                } else {
                    detachGlobalCapsuleSafe()
                }
            }
            else -> {
                if (!MainActivity.isCurrentlyResumed() && isGlobalCapsuleEnabledAndPermitted(this)) {
                    attachGlobalCapsuleIfPermitted()
                    refreshCapsuleContent()
                } else {
                    detachGlobalCapsuleSafe()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        detachGlobalCapsuleSafe()
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    private fun attachGlobalCapsuleIfPermitted() {
        if (capsuleView != null || !isGlobalCapsuleEnabledAndPermitted(this)) {
            return
        }
        try {
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return
            val dm = resources.displayMetrics
            val screenW = dm.widthPixels.coerceAtLeast(1280)
            val screenH = dm.heightPixels.coerceAtLeast(720)
            val savedX = RustCoreBridge.getKv("overlay.capsule_x", "")
                .toIntOrNull()?.coerceIn(0, (screenW - 100).coerceAtLeast(0))
                ?: FloatingCapsuleView.EDGE_SNAP_MARGIN_PX
            val savedY = RustCoreBridge.getKv("overlay.capsule_y", "")
                .toIntOrNull()?.coerceIn(0, (screenH - 44).coerceAtLeast(0))
                ?: 48

            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = savedX
                y = savedY
            }

            val pill = FloatingCapsuleView(
                context = this,
                onDragMoved = { nx, ny -> updateCapsuleLayoutPosition(nx, ny) },
                onEdgeSnapped = { sx, sy ->
                    updateCapsuleLayoutPosition(sx, sy)
                    RustCoreBridge.setKv("overlay.capsule_x", sx.toString())
                    RustCoreBridge.setKv("overlay.capsule_y", sy.toString())
                },
                onSingleTapHome = { handleSingleTapReturnHome() },
                onDoubleTapPlayPause = {
                    SodaMusicController.sendTargetedMediaControl(applicationContext, "play_pause")
                    mainHandler.postDelayed({ refreshCapsuleContent() }, 250L)
                }
            ).apply {
                bindWindowGeometry(savedX, savedY, screenW, screenH)
                updateSummary(RustCoreBridge.getBydTelemetry(), MediaNotificationService.latestMusicStateJson())
            }

            wm.addView(pill, params)
            windowManager = wm
            windowParams = params
            capsuleView = pill
            mainHandler.removeCallbacks(periodicRefreshRunnable)
            mainHandler.postDelayed(periodicRefreshRunnable, CAPSULE_POLL_REFRESH_MS)
        } catch (_: Throwable) {
            // 车机定制窗口管理器拒绝时静默降级
        }
    }

    private fun updateCapsuleLayoutPosition(newX: Int, newY: Int) {
        val view = capsuleView ?: return
        val lp = windowParams ?: return
        val wm = windowManager ?: return
        lp.x = newX
        lp.y = newY
        runCatching { wm.updateViewLayout(view, lp) }
    }

    private fun refreshCapsuleContent() {
        val view = capsuleView ?: return
        val dm = resources.displayMetrics
        val lp = windowParams
        if (lp != null) {
            view.bindWindowGeometry(lp.x, lp.y, dm.widthPixels, dm.heightPixels)
        }
        view.updateSummary(
            telemetryJson = RustCoreBridge.getBydTelemetry(),
            musicStateJson = MediaNotificationService.latestMusicStateJson()
        )
    }

    private fun handleSingleTapReturnHome() {
        // 胶囊本身是可见的 TYPE_APPLICATION_OVERLAY 窗口，在 Android 10 (DiLink 4.0) 下具备 100% 0 延迟后台拉起豁免权
        val homeIntent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
            putExtra(CarAccessibilityService.EXTRA_FROM_HOME_INTERCEPT, true)
        }
        val started = CarAccessibilityService.launchActivitySafe(homeIntent) ||
            runCatching { startActivity(homeIntent); true }.getOrDefault(false)
        if (started) {
            MainActivity.dispatchGlobalEvent("nav.home", "{}")
            detachGlobalCapsuleSafe()
        }
    }

    internal fun detachGlobalCapsuleSafe() {
        mainHandler.removeCallbacks(periodicRefreshRunnable)
        val view = capsuleView ?: return
        capsuleView = null
        windowParams = null
        try {
            windowManager?.removeView(view)
        } catch (_: Throwable) {
            // 忽略重复移除异常
        }
    }
}
