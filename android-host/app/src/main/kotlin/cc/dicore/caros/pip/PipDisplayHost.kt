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
 * 抽象底层 `VirtualDisplay` 受管句柄，支持按需创建、尺寸调整与确定性释放核验。
 */
internal interface ManagedVirtualDisplay {
    val displayId: Int
    fun resize(widthPx: Int, heightPx: Int, densityDpi: Int)
    fun release()
}

private class SystemManagedVirtualDisplay(
    private val raw: VirtualDisplay
) : ManagedVirtualDisplay {
    override val displayId: Int
        get() = raw.display?.displayId ?: -1

    override fun resize(widthPx: Int, heightPx: Int, densityDpi: Int) {
        raw.resize(widthPx, heightPx, densityDpi)
    }

    override fun release() {
        raw.release()
    }
}

/**
 * Layer 0 底层导航虚拟屏画中画宿主容器（1:1 动态对齐前端 `#pip-hole` 物理像素矩形，按需懒创建/释放虚拟屏）。
 *
 * 性能优化与生命周期规范（P2-4 专项治理）：
 * 1. **彻底消除常驻 60fps 虚拟屏开销**：冷启动与 `surfaceCreated` 仅记录就绪 `Surface`，**绝不提前创建 `DiCoreCarOS_NavPIP`**；
 * 2. **按需分配**：仅当调用 [openMapByType] / [openAppInPip] / [navigateTo] 且确认目标地图应用已安装时，才按需创建 `VirtualDisplay`；
 * 3. **即时释放**：调用 [stopNavigation]（`CarOSNative.pipStop`）、跨屏拉起失败或 `surfaceDestroyed` / `onDestroy` 时立即 `release()` 归还 `SurfaceFlinger` 合成资源；
 * 4. Android 7.x（DiLink 2.0）或受限 ROM 下自动平滑降级，绝不引发崩溃。
 */
class PipDisplayHost internal constructor(
    context: Context,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val virtualDisplayFactory: ((name: String, widthPx: Int, heightPx: Int, densityDpi: Int, surface: Surface) -> ManagedVirtualDisplay?)? = null,
    private val surfaceValidityChecker: (Surface) -> Boolean = { it.isValid }
) : FrameLayout(context), SurfaceHolder.Callback {

    constructor(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT
    ) : this(
        context = context,
        sdkInt = sdkInt,
        virtualDisplayFactory = null,
        surfaceValidityChecker = { it.isValid }
    )

    companion object {
        const val VIRTUAL_DISPLAY_NAME = "DiCoreCarOS_NavPIP"
    }

    /** 当前实际生效的画中画渲染模式。 */
    var activeMode: PipRenderMode = PipCompatibilityPolicy.resolveMode(sdkInt)
        private set

    /** 画中画可见性状态变更回调（驱动前端 `#pip-hole.pip-active` 切换透明背景与壁纸圆角挖洞）。 */
    var onVisibilityChanged: ((Boolean) -> Unit)? = null

    private var managedDisplay: ManagedVirtualDisplay? = null
    private val surfaceView: SurfaceView = SurfaceView(context)
    private var availableSurface: Surface? = null
    private var surfaceWidthPx: Int = 0
    private var surfaceHeightPx: Int = 0
    private var pipSessionRequested: Boolean = false
    private var displayingMap: Boolean = false
    private var activePackage: String = ""

    /** 累计成功创建的 `VirtualDisplay` 次数（供 L3 性能生命周期单测断言按需创建）。 */
    internal var virtualDisplayCreateCount: Int = 0
        private set

    /** 累计释放 `VirtualDisplay` 的次数（供 L3 性能生命周期单测断言即时回收）。 */
    internal var virtualDisplayReleaseCount: Int = 0
        private set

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

    /** 查询当前底层是否持有已分配的 `VirtualDisplay` 实例。 */
    fun hasActiveVirtualDisplay(): Boolean = managedDisplay != null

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
        surfaceWidthPx = w
        surfaceHeightPx = h
        if (managedDisplay != null) {
            val dpi = resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_MEDIUM)
            runCatching { managedDisplay?.resize(w.coerceAtLeast(320), h.coerceAtLeast(240), dpi) }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        availableSurface = holder.surface
        surfaceWidthPx = width.coerceAtLeast(800)
        surfaceHeightPx = height.coerceAtLeast(480)
        // 仅当已有挂起或活跃的画中画导航会话请求时才按需创建虚拟屏，冷启动空闲态保持 0 VirtualDisplay
        if (pipSessionRequested) {
            bindVirtualDisplaySafe(availableSurface, surfaceWidthPx, surfaceHeightPx)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
        availableSurface = holder.surface
        surfaceWidthPx = w.coerceAtLeast(320)
        surfaceHeightPx = h.coerceAtLeast(240)
        if (managedDisplay != null) {
            val dpi = resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_MEDIUM)
            runCatching { managedDisplay?.resize(surfaceWidthPx, surfaceHeightPx, dpi) }
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        availableSurface = null
        releaseVirtualDisplay()
    }

    /** 供单测或宿主注入已就绪的渲染 `Surface`（不主动触发虚拟屏创建，直至导航请求到来）。 */
    internal fun attachReadySurface(surface: Surface?, widthPx: Int = 1200, heightPx: Int = 720) {
        availableSurface = surface
        surfaceWidthPx = widthPx
        surfaceHeightPx = heightPx
    }

    /** 安全创建嵌入式虚拟显示屏；受限 ROM 下自动捕获异常并降级。 */
    fun bindVirtualDisplaySafe(surface: Surface?, widthPx: Int, heightPx: Int): PipRenderMode {
        if (activeMode != PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED ||
            surface == null ||
            !surfaceValidityChecker(surface)
        ) {
            activeMode = PipRenderMode.FULLSCREEN_INTENT_FALLBACK
            updateMapDisplayingState(false)
            return activeMode
        }
        return try {
            val density = resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_MEDIUM)
            val safeW = widthPx.coerceAtLeast(320)
            val safeH = heightPx.coerceAtLeast(240)
            val created = if (virtualDisplayFactory != null) {
                virtualDisplayFactory.invoke(VIRTUAL_DISPLAY_NAME, safeW, safeH, density, surface)
            } else {
                val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    ?: return switchToFallback()
                dm.createVirtualDisplay(
                    VIRTUAL_DISPLAY_NAME,
                    safeW,
                    safeH,
                    density,
                    surface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                )?.let { SystemManagedVirtualDisplay(it) }
            } ?: return switchToFallback()

            releaseVirtualDisplayInternal(notifyHide = false)
            managedDisplay = created
            virtualDisplayCreateCount++
            activeMode
        } catch (_: Throwable) {
            switchToFallback()
        }
    }

    private fun ensureVirtualDisplayOnDemand(): Int? {
        if (activeMode != PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED || sdkInt < Build.VERSION_CODES.O) {
            return null
        }
        managedDisplay?.displayId?.takeIf { it > 0 }?.let { return it }
        val surf = availableSurface ?: runCatching { surfaceView.holder?.surface }.getOrNull()
        if (surf == null || !surfaceValidityChecker(surf)) {
            return null
        }
        val targetW = (if (surfaceWidthPx > 0) surfaceWidthPx else width).coerceAtLeast(800)
        val targetH = (if (surfaceHeightPx > 0) surfaceHeightPx else height).coerceAtLeast(480)
        bindVirtualDisplaySafe(surf, targetW, targetH)
        return managedDisplay?.displayId?.takeIf { it > 0 }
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

    /** 在画中画虚拟屏按需创建并启动指定包名应用（对应 `CarOSNative.pipOpenApp`）。 */
    fun openAppInPip(pkg: String): JSONObject {
        val out = JSONObject().put("pkg", pkg)
        if (pkg.isBlank() || pkg == context.packageName) {
            return out.put("ok", false).put("error", "不支持将宿主自身投射入画中画")
        }
        val pm = context.packageManager
        val launchIntent = pm?.getLaunchIntentForPackage(pkg)
            ?: return out.put("ok", false).put("error", "未安装目标地图或应用: $pkg")

        pipSessionRequested = true
        val displayId = ensureVirtualDisplayOnDemand()
        if (sdkInt >= Build.VERSION_CODES.O && displayId != null && displayId > 0) {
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
                if (!displayingMap) {
                    pipSessionRequested = false
                    releaseVirtualDisplay()
                }
                out.put("ok", false).put("error", "跨屏启动受限: ${t.message}")
            }
        }
        return out.put("ok", false).put("pending", true).put("error", "画中画虚拟屏尚未就绪")
    }

    /** 在画中画地图中按需分配虚拟屏并发起指定目的地路线规划（对应 `CarOSNative.pipNavigate`）。 */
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

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
            setPackage(pkg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pm = context.packageManager
        val targetInstalled = pm != null && (pm.resolveActivity(intent, 0) != null || pm.getLaunchIntentForPackage(pkg) != null)
        val displayId = if (targetInstalled) {
            pipSessionRequested = true
            ensureVirtualDisplayOnDemand() ?: -1
        } else {
            -1
        }
        out.put("displayId", displayId)

        return try {
            if (sdkInt >= Build.VERSION_CODES.O && displayId > 0) {
                val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
                context.startActivity(intent, opts.toBundle())
                activePackage = pkg
                updateMapDisplayingState(true)
            } else {
                context.startActivity(intent)
            }
            out.put("ok", true)
        } catch (t: Throwable) {
            if (!displayingMap) {
                pipSessionRequested = false
                releaseVirtualDisplay()
            }
            out.put("ok", false).put("error", t.message ?: "发起导航失败")
        }
    }

    /** 结束画中画导航并立即销毁释放 `DiCoreCarOS_NavPIP` 虚拟屏（对应 `CarOSNative.pipStop`）。 */
    fun stopNavigation(mapType: String): JSONObject {
        pipSessionRequested = false
        activePackage = ""
        releaseVirtualDisplay()
        return JSONObject()
            .put("ok", true)
            .put("method", "pip_release")
            .put("released", !hasActiveVirtualDisplay())
            .put("message", "已退出画中画导航视图并释放虚拟屏 ($mapType)")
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
        releaseVirtualDisplayInternal(notifyHide = true)
    }

    private fun releaseVirtualDisplayInternal(notifyHide: Boolean) {
        val existing = managedDisplay
        managedDisplay = null
        if (existing != null) {
            virtualDisplayReleaseCount++
            try {
                existing.release()
            } catch (_: Throwable) {
                // 忽略特定车机 ROM 重复释放异常
            }
        }
        if (notifyHide) {
            updateMapDisplayingState(false)
        }
    }

    private fun switchToFallback(): PipRenderMode {
        pipSessionRequested = false
        releaseVirtualDisplay()
        activeMode = PipRenderMode.FULLSCREEN_INTENT_FALLBACK
        return activeMode
    }
}
