package cc.dicore.caros.pip

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.net.Uri
import android.os.Build
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import cc.dicore.caros.ui.HoleRect
import org.json.JSONObject

/**
 * Layer 0 底层导航虚拟屏画中画宿主容器（1:1 动态对齐前端 `#pip-hole` 物理像素矩形）。
 *
 * - 接收 `setMapHoleRect` 计算出的物理像素 [HoleRect]，实时更新自身 `FrameLayout.LayoutParams(width, height, leftMargin, topMargin)`；
 * - 当地图投射活跃状态变化时，触发 [onVisibilityChanged] 向顶层 WebView 推送 `window.__carosEvent("pip.visibility", {"visible": bool})`；
 * - Android 7.x（DiLink 2.0）或受限 ROM 下自动平滑降级，绝不引发崩溃。
 */
class PipDisplayHost(
    context: Context,
    private val sdkInt: Int = Build.VERSION.SDK_INT
) : FrameLayout(context), SurfaceHolder.Callback {

    /** 当前实际生效的画中画渲染模式。 */
    var activeMode: PipRenderMode = PipCompatibilityPolicy.resolveMode(sdkInt)
        private set

    /** 画中画可见性状态变更回调（驱动前端 `#pip-hole.pip-active` 切换透明背景与壁纸圆角挖洞）。 */
    var onVisibilityChanged: ((Boolean) -> Unit)? = null

    private var virtualDisplay: VirtualDisplay? = null
    private val surfaceView: SurfaceView = SurfaceView(context)
    private var displayingMap: Boolean = false
    private var activePackage: String = ""

    init {
        setBackgroundColor(Color.TRANSPARENT)
        if (activeMode == PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED) {
            surfaceView.holder.addCallback(this)
            addView(
                surfaceView,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            )
        }
    }

    /** 查询当前底层虚拟屏是否正在展示嵌入式导航地图。 */
    fun isDisplayingMap(): Boolean = displayingMap

    /** 供宿主或单测显式更新地图展示态并同步广播 `pip.visibility` 事件。 */
    fun updateMapDisplayingState(visible: Boolean) {
        if (displayingMap != visible) {
            displayingMap = visible
            onVisibilityChanged?.invoke(visible)
        }
    }

    /**
     * 根据前端 `#pip-hole` 转换后的物理像素矩形实时重定位底层 `PipDisplayHost` 布局参数。
     */
    fun applyHoleRectLayout(holePx: HoleRect) {
        val w = holePx.width.coerceAtLeast(100)
        val h = holePx.height.coerceAtLeast(100)
        val cur = layoutParams as? LayoutParams
        if (cur != null && cur.width == w && cur.height == h &&
            cur.leftMargin == holePx.left && cur.topMargin == holePx.top
        ) {
            return
        }
        val lp = LayoutParams(w, h, Gravity.TOP or Gravity.START).apply {
            leftMargin = holePx.left
            topMargin = holePx.top
        }
        layoutParams = lp
        if (virtualDisplay != null) {
            val dpi = resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_MEDIUM)
            runCatching { virtualDisplay?.resize(w.coerceAtLeast(320), h.coerceAtLeast(240), dpi) }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        bindVirtualDisplaySafe(
            holder.surface,
            width.coerceAtLeast(800),
            height.coerceAtLeast(480)
        )
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
        val dpi = resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_MEDIUM)
        runCatching { virtualDisplay?.resize(w.coerceAtLeast(320), h.coerceAtLeast(240), dpi) }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        releaseVirtualDisplay()
    }

    /** 安全创建嵌入式虚拟显示屏；受限 ROM 下自动捕获异常并降级。 */
    fun bindVirtualDisplaySafe(surface: Surface?, widthPx: Int, heightPx: Int): PipRenderMode {
        if (activeMode != PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED || surface == null || !surface.isValid) {
            activeMode = PipRenderMode.FULLSCREEN_INTENT_FALLBACK
            updateMapDisplayingState(false)
            return activeMode
        }
        return try {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                ?: return switchToFallback()
            releaseVirtualDisplay()
            val density = resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_MEDIUM)
            virtualDisplay = dm.createVirtualDisplay(
                "DiCoreCarOS_NavPIP",
                widthPx.coerceAtLeast(320),
                heightPx.coerceAtLeast(240),
                density,
                surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            )
            activeMode
        } catch (_: Throwable) {
            switchToFallback()
        }
    }

    /** 按地图类型（`"baidu"` | `"amap"`）在底层画中画虚拟屏启动导航（对应 `CarOSNative.pipOpen`）。 */
    fun openMapByType(mapType: String): JSONObject {
        val pkg = if (mapType.trim().equals("amap", ignoreCase = true)) {
            PipCompatibilityPolicy.AMAP_AUTO_PACKAGE
        } else {
            PipCompatibilityPolicy.BAIDU_NAVI_PACKAGE
        }
        return openAppInPip(pkg)
    }

    /** 在画中画虚拟屏启动指定包名应用（对应 `CarOSNative.pipOpenApp`）。 */
    fun openAppInPip(pkg: String): JSONObject {
        val out = JSONObject().put("pkg", pkg)
        if (pkg.isBlank() || pkg == context.packageName) {
            return out.put("ok", false).put("error", "不支持将宿主自身投射入画中画")
        }
        val displayId = virtualDisplay?.display?.displayId
        val pm = context.packageManager
        val launchIntent = pm?.getLaunchIntentForPackage(pkg)
            ?: return out.put("ok", false).put("error", "未安装目标地图或应用: $pkg")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && displayId != null && displayId > 0) {
            return try {
                launchIntent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
                val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
                context.startActivity(launchIntent, opts.toBundle())
                activePackage = pkg
                updateMapDisplayingState(true)
                out.put("ok", true).put("displayId", displayId)
            } catch (t: Throwable) {
                out.put("ok", false).put("error", "跨屏启动受限: ${t.message}")
            }
        }
        return out.put("ok", false).put("pending", true).put("error", "画中画虚拟屏尚未就绪")
    }

    /** 在画中画地图中发起指定目的地与经纬度路线规划（对应 `CarOSNative.pipNavigate`）。 */
    fun navigateTo(dest: String, lat: Double, lng: Double, mapType: String): JSONObject {
        val isAmap = mapType.trim().equals("amap", ignoreCase = true)
        val pkg = if (isAmap) PipCompatibilityPolicy.AMAP_AUTO_PACKAGE else PipCompatibilityPolicy.BAIDU_NAVI_PACKAGE
        val uriStr = if (isAmap) {
            "androidauto://navi?sourceApplication=DiCore&poiname=${Uri.encode(dest)}&lat=$lat&lon=$lng&dev=0&style=2"
        } else {
            "baidunavi://navi?dest_name=${Uri.encode(dest)}&coord_type=gcj02&location=$lat,$lng"
        }
        val out = JSONObject()
            .put("destination", dest)
            .put("uri", uriStr)
            .put("pkg", pkg)
            .put("mapType", if (isAmap) "amap" else "baidu")
            .put("lat", lat)
            .put("lng", lng)
        val displayId = virtualDisplay?.display?.displayId ?: -1
        out.put("displayId", displayId)
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && displayId > 0) {
                val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
                context.startActivity(intent, opts.toBundle())
                updateMapDisplayingState(true)
            } else {
                context.startActivity(intent)
            }
            out.put("ok", true)
        } catch (t: Throwable) {
            out.put("ok", false).put("error", t.message ?: "发起导航失败")
        }
    }

    /** 结束画中画导航状态（对应 `CarOSNative.pipStop`）。 */
    fun stopNavigation(mapType: String): JSONObject {
        updateMapDisplayingState(false)
        return JSONObject()
            .put("ok", true)
            .put("method", "pip_release")
            .put("message", "已退出画中画导航视图 ($mapType)")
    }

    /** 低版本 DiLink 2.0 兼容全屏拉起地图。 */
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

    /** 释放底层 `VirtualDisplay` 资源并同步通知前端隐藏镂空态。 */
    fun releaseVirtualDisplay() {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
            // 忽略特定车机 ROM 重复释放异常
        } finally {
            virtualDisplay = null
            updateMapDisplayingState(false)
        }
    }

    private fun switchToFallback(): PipRenderMode {
        releaseVirtualDisplay()
        activeMode = PipRenderMode.FULLSCREEN_INTENT_FALLBACK
        return activeMode
    }
}
