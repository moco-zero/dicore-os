package cc.dicore.caros.ui

import kotlin.math.roundToInt

/**
 * 物理像素级地图镂空矩形定义（左闭右开区间：`[left, right)` x `[top, bottom)`）。
 */
data class HoleRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    /** 镂空视窗物理像素宽度。 */
    val width: Int
        get() = (right - left).coerceAtLeast(0)

    /** 镂空视窗物理像素高度。 */
    val height: Int
        get() = (bottom - top).coerceAtLeast(0)

    /**
     * 判断屏幕物理像素坐标 `(x, y)` 是否严格落在有效地图镂空视窗（宽高均 `> 20px`）内部。
     */
    fun contains(x: Float, y: Float): Boolean {
        if (width <= 20 || height <= 20) return false
        return x >= left.toFloat() && x < right.toFloat() &&
            y >= top.toFloat() && y < bottom.toFloat()
    }
}

/**
 * 顶层透明 `CarDashboardWebView` 触摸穿透几何矩阵与模态防误触锁控制器。
 *
 * 核心安全规则（《DiCore 架构与测试总纲 v2.0》三.2）：
 * 1. 前端 `runtime.js` `syncMapHole()` 上报 `#pip-hole` CSS 坐标，乘以 `displayMetrics.density` 转为物理像素 [mapHoleRectPx]；
 * 2. 当任意前端模态弹窗调用 `CarOS.setModalOpen(true)` -> `CarOSNative.setMapPassThrough(false)` 时，
 *    立即锁死 [mapPassThrough] 为 `false`，彻底阻断底层高德/百度地图误触；
 * 3. 仅当 `mapPassThrough == true`、底层画中画正在展示地图且触摸点落在 [mapHoleRectPx] 内部时才穿透。
 */
class TouchPassThroughController(
    initialHole: HoleRect = HoleRect(0, 0, 0, 0)
) {

    /** 当前 `#pip-hole` 地图镂空区域的物理像素边界。 */
    var mapHoleRectPx: HoleRect = initialHole
        private set

    /** 画中画顶层悬浮交互按钮（如右上角「全屏 ↗」）的免穿透排除物理像素区域。 */
    var pipOverlayActionRectPx: HoleRect = HoleRect(0, 0, 0, 0)
        private set

    /** 画中画顶层第二悬浮交互按钮（如左下角「🗺️ 选择高德/地图」）的免穿透排除物理像素区域。 */
    var pipSecondaryActionRectPx: HoleRect = HoleRect(0, 0, 0, 0)
        private set

    /** 前端 `CarOSNative.setMapPassThrough(enabled)` 同步的穿透总开关（无模态框时默认 `true`）。 */
    private var basePassThroughEnabled: Boolean = true

    /** 宿主原生覆盖层（如独立 `StudioWindow` 或弹窗）附加的模态标签锁集合。 */
    private val activeModalTags: MutableSet<String> = mutableSetOf()

    /** 当前生效的地图穿透布尔锁。 */
    val mapPassThrough: Boolean
        get() = basePassThroughEnabled && activeModalTags.isEmpty()

    /**
     * 将前端 WebView CSS 逻辑像素乘以屏幕 `density` 转换为物理像素并更新 [mapHoleRectPx]。
     */
    fun updateMapHoleRectFromCss(
        leftCss: Float,
        topCss: Float,
        rightCss: Float,
        bottomCss: Float,
        density: Float
    ): HoleRect {
        val scale = if (density.isFinite() && density > 0f) density else 1f
        val l = (leftCss * scale).roundToInt().coerceAtLeast(0)
        val t = (topCss * scale).roundToInt().coerceAtLeast(0)
        val r = (rightCss * scale).roundToInt().coerceAtLeast(l)
        val b = (bottomCss * scale).roundToInt().coerceAtLeast(t)
        updateMapHoleRect(l, t, r, b)
        return mapHoleRectPx
    }

    /**
     * 直接以物理像素坐标更新地图空洞矩形。
     */
    fun updateMapHoleRect(left: Int, top: Int, right: Int, bottom: Int) {
        val l = left.coerceAtLeast(0)
        val t = top.coerceAtLeast(0)
        mapHoleRectPx = HoleRect(
            left = l,
            top = t,
            right = right.coerceAtLeast(l),
            bottom = bottom.coerceAtLeast(t)
        )
    }

    /**
     * 设定前端 `CarOSNative.setMapPassThrough(enabled)` 基础穿透开关。
     */
    fun setBasePassThrough(enabled: Boolean) {
        basePassThroughEnabled = enabled
    }

    /**
     * 登记原生模态浮层（如 `StudioWindow`）开关状态。
     */
    fun setModalOpen(modalTag: String, open: Boolean) {
        if (open) {
            activeModalTags.add(modalTag)
        } else {
            activeModalTags.remove(modalTag)
        }
    }

    /**
     * 更新画中画区域内悬浮在 WebView 顶层的交互按钮 CSS 矩形（点击该按钮时留在 WebView 处理，不穿透给底层地图）。
     */
    fun updatePipOverlayActionRectFromCss(
        leftCss: Float,
        topCss: Float,
        rightCss: Float,
        bottomCss: Float,
        density: Float
    ): HoleRect {
        val scale = if (density.isFinite() && density > 0f) density else 1f
        val l = (leftCss * scale).roundToInt().coerceAtLeast(0)
        val t = (topCss * scale).roundToInt().coerceAtLeast(0)
        val r = (rightCss * scale).roundToInt().coerceAtLeast(l)
        val b = (bottomCss * scale).roundToInt().coerceAtLeast(t)
        pipOverlayActionRectPx = HoleRect(left = l, top = t, right = r, bottom = b)
        return pipOverlayActionRectPx
    }

    /**
     * 更新画中画区域内左下角第二悬浮按钮（如「🗺️ 选择高德/地图」）CSS 矩形（点击该按钮时留在 WebView 处理，不穿透给底层地图）。
     */
    fun updatePipSecondaryActionRectFromCss(
        leftCss: Float,
        topCss: Float,
        rightCss: Float,
        bottomCss: Float,
        density: Float
    ): HoleRect {
        val scale = if (density.isFinite() && density > 0f) density else 1f
        val l = (leftCss * scale).roundToInt().coerceAtLeast(0)
        val t = (topCss * scale).roundToInt().coerceAtLeast(0)
        val r = (rightCss * scale).roundToInt().coerceAtLeast(l)
        val b = (bottomCss * scale).roundToInt().coerceAtLeast(t)
        pipSecondaryActionRectPx = HoleRect(left = l, top = t, right = r, bottom = b)
        return pipSecondaryActionRectPx
    }

    /**
     * 判断给定物理像素触摸坐标 `(x, y)` 是否应当穿透至底层 Layer 0 导航画中画。
     */
    fun shouldPassThroughToMap(x: Float, y: Float, isMapDisplaying: Boolean = true): Boolean {
        if (!mapPassThrough || !isMapDisplaying) {
            return false
        }
        if (pipOverlayActionRectPx.contains(x, y) || pipSecondaryActionRectPx.contains(x, y)) {
            return false
        }
        return mapHoleRectPx.contains(x, y)
    }
}
