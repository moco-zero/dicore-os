package cc.dicore.caros.pip

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Layer 0 底层导航虚拟屏画中画宿主容器。
 *
 * - 在 Android 8.0+（DiLink 3.0/4.0/5.0）上通过 `DisplayManager.createVirtualDisplay` 将高德/百度车机版嵌入桌面底层；
 * - 在 Android 7.x（DiLink 2.0）或无权限创建虚拟屏的设备上自动优雅降级为点击一键全屏拉起地图，确保 100% 零闪退。
 */
class PipDisplayHost(
    context: Context,
    private val sdkInt: Int = Build.VERSION.SDK_INT
) : FrameLayout(context), SurfaceHolder.Callback {

    /** 当前实际生效的画中画渲染模式。 */
    var activeMode: PipRenderMode = PipCompatibilityPolicy.resolveMode(sdkInt)
        private set

    private var virtualDisplay: VirtualDisplay? = null
    private val surfaceView: SurfaceView = SurfaceView(context)
    private val fallbackBanner: TextView = TextView(context)

    init {
        setBackgroundColor(Color.parseColor("#0A101D"))
        setupLayers()
    }

    private fun setupLayers() {
        if (activeMode == PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED) {
            surfaceView.holder.addCallback(this)
            addView(
                surfaceView,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            )
        }
        fallbackBanner.apply {
            text = buildBannerText()
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 15f
            gravity = Gravity.CENTER
            setOnClickListener { launchNavigationFullscreenSafe() }
        }
        addView(
            fallbackBanner,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        bindVirtualDisplaySafe(holder.surface, width.coerceAtLeast(800), height.coerceAtLeast(480))
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
        virtualDisplay?.resize(w.coerceAtLeast(320), h.coerceAtLeast(240), DisplayMetrics.DENSITY_MEDIUM)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        releaseVirtualDisplay()
    }

    /**
     * 安全创建嵌入式虚拟显示屏；若车机 ROM 限制虚拟屏标志位则自动捕获异常并平滑降级至全屏拉起模式。
     */
    fun bindVirtualDisplaySafe(surface: Surface?, widthPx: Int, heightPx: Int): PipRenderMode {
        if (activeMode != PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED || surface == null || !surface.isValid) {
            activeMode = PipRenderMode.FULLSCREEN_INTENT_FALLBACK
            fallbackBanner.text = buildBannerText()
            return activeMode
        }

        return try {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                ?: return switchToFallback()
            releaseVirtualDisplay()
            val density = resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_MEDIUM)
            virtualDisplay = dm.createVirtualDisplay(
                "DiCoreNaviPip",
                widthPx,
                heightPx,
                density,
                surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            )
            val displayId = virtualDisplay?.display?.displayId
            if (displayId != null) {
                tryLaunchMapOnDisplay(displayId)
            }
            activeMode
        } catch (_: Throwable) {
            switchToFallback()
        }
    }

    /**
     * 低版本 DiLink 2.0 或未启动嵌入态时安全全屏拉起高德/百度车机版地图。
     */
    fun launchNavigationFullscreenSafe(): Boolean {
        val pm = context.packageManager ?: return false
        for (pkg in listOf(PipCompatibilityPolicy.AMAP_AUTO_PACKAGE, PipCompatibilityPolicy.BAIDU_NAVI_PACKAGE)) {
            val launchIntent = pm.getLaunchIntentForPackage(pkg)
            if (launchIntent != null) {
                return try {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launchIntent)
                    true
                } catch (_: Throwable) {
                    false
                }
            }
        }
        return false
    }

    /**
     * 释放底层 `VirtualDisplay` 资源，防止切后台或销毁时发生显存泄漏。
     */
    fun releaseVirtualDisplay() {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
            // 忽略特定车机 ROM 重复释放异常
        } finally {
            virtualDisplay = null
        }
    }

    private fun tryLaunchMapOnDisplay(targetDisplayId: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val pm = context.packageManager ?: return
        val intent = pm.getLaunchIntentForPackage(PipCompatibilityPolicy.AMAP_AUTO_PACKAGE)
            ?: pm.getLaunchIntentForPackage(PipCompatibilityPolicy.BAIDU_NAVI_PACKAGE)
            ?: return
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            val opts = ActivityOptions.makeBasic().setLaunchDisplayId(targetDisplayId)
            context.startActivity(intent, opts.toBundle())
            fallbackBanner.text = ""
        } catch (_: Throwable) {
            // 若车机禁止跨屏投射 Activity，则保留点击拉起提示横幅而不闪退
        }
    }

    private fun switchToFallback(): PipRenderMode {
        releaseVirtualDisplay()
        activeMode = PipRenderMode.FULLSCREEN_INTENT_FALLBACK
        fallbackBanner.text = buildBannerText()
        return activeMode
    }

    private fun buildBannerText(): String {
        return if (activeMode == PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED) {
            "高德/百度车机导航画中画就绪（点击可唤醒导航）"
        } else {
            "DiLink 2.0 兼容降级模式：轻触此处一键全屏拉起车机导航"
        }
    }
}
