package cc.dicore.caros.overlay

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * 跨第三方应用的全局悬浮灵动顶栏（转向/媒体胶囊）与常驻空调 Dock 宿主服务。
 *
 * 安全设计：在挂载系统悬浮窗前强制检查 `Settings.canDrawOverlays(this)`，
 * 若用户尚未授予悬浮窗权限则静默退出待命，绝不抛出 `WindowManager$BadTokenException` 崩溃。
 */
class GlobalBarService : Service() {

    private var windowManager: WindowManager? = null
    private var capsuleView: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        attachGlobalCapsuleIfPermitted()
    }

    override fun onDestroy() {
        detachGlobalCapsuleSafe()
        super.onDestroy()
    }

    private fun attachGlobalCapsuleIfPermitted() {
        if (!Settings.canDrawOverlays(this)) {
            return
        }
        try {
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return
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
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = 12
            }
            val pill = TextView(this).apply {
                text = "DiCore 灵动胶囊"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#CC0F172A"))
                setPadding(36, 12, 36, 12)
            }
            wm.addView(pill, params)
            windowManager = wm
            capsuleView = pill
        } catch (_: Throwable) {
            // 车机定制窗口管理器拒绝时静默降级
        }
    }

    private fun detachGlobalCapsuleSafe() {
        val view = capsuleView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Throwable) {
            // 忽略重复移除异常
        } finally {
            capsuleView = null
        }
    }
}
