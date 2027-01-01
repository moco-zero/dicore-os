package cc.dicore.caros.ui

/**
 * 像素级地图镂空矩形定义（左闭右开区间：`[left, right)` x `[top, bottom)`）。
 */
data class HoleRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    /**
     * 判断屏幕像素坐标 `(x, y)` 是否严格落在地图镂空视窗内部。
     */
    fun contains(x: Float, y: Float): Boolean {
        if (right <= left || bottom <= top) return false
        return x >= left.toFloat() && x < right.toFloat() &&
            y >= top.toFloat() && y < bottom.toFloat()
    }
}

/**
 * 顶层透明桌面触摸穿透几何矩阵与模态防误触锁控制器。
 *
 * 核心安全规则（总纲二.3.1 & 三.L3）：
 * 1. 维护 [mapHoleRectPx] 地图空洞像素矩形与 [mapPassThrough] 实时穿透布尔锁；
 * 2. **只要设置弹窗、应用抽屉或 360 盲区浮窗中任意模态层处于打开状态，[mapPassThrough] 立即强制锁死为 `false`**，
 *    严防点击弹窗按钮时穿透误触背后的高德地图；
 * 3. 仅当 [mapPassThrough] 为 `true` 且触摸坐标位于 [mapHoleRectPx] 内部时才允许穿透至底层 Layer 0。
 */
class TouchPassThroughController(
    initialHole: HoleRect = HoleRect(0, 0, 0, 0)
) {

    /** 当前左侧导航地图镂空区域的像素坐标边界。 */
    var mapHoleRectPx: HoleRect = initialHole
        private set

    /** 宿主基础穿透开关（例如全屏壁纸模式可手动关闭地图穿透）。 */
    private var basePassThroughEnabled: Boolean = true

    /** 当前处于打开状态的模态浮层标识集合（设置面板、应用抽屉、下拉控制中心等）。 */
    private val activeModalTags: MutableSet<String> = mutableSetOf()

    /**
     * 当前生效的地图穿透布尔锁：基础开关开启且**没有任何模态弹窗/抽屉打开**时才为 `true`。
     */
    val mapPassThrough: Boolean
        get() = basePassThroughEnabled && activeModalTags.isEmpty()

    /**
     * 更新地图空洞像素矩形（在屏幕尺寸变化或分栏比例切换时同步刷新）。
     */
    fun updateMapHoleRect(left: Int, top: Int, right: Int, bottom: Int) {
        mapHoleRectPx = HoleRect(
            left = left.coerceAtLeast(0),
            top = top.coerceAtLeast(0),
            right = right.coerceAtLeast(left.coerceAtLeast(0)),
            bottom = bottom.coerceAtLeast(top.coerceAtLeast(0))
        )
    }

    /**
     * 显式设定基础地图穿透开关。
     */
    fun setBasePassThrough(enabled: Boolean) {
        basePassThroughEnabled = enabled
    }

    /**
     * 登记模态弹窗/设置面板/应用抽屉开关状态。
     * 当 `open == true` 时立即令 [mapPassThrough] 变为 `false`，彻底阻断底层地图误触。
     */
    fun setModalOpen(modalTag: String, open: Boolean) {
        if (open) {
            activeModalTags.add(modalTag)
        } else {
            activeModalTags.remove(modalTag)
        }
    }

    /**
     * 判断给定触摸坐标 `(x, y)` 是否应当穿透给底层 Layer 0 导航地图。
     *
     * @return `true` 表示应穿透到底层地图（`TransparentUiHost.dispatchTouchEvent` 应返回 `false`）；
     *         `false` 表示必须由顶层 Layer 1 UI 拦截消费。
     */
    fun shouldPassThroughToMap(x: Float, y: Float): Boolean {
        if (!mapPassThrough) {
            return false
        }
        return mapHoleRectPx.contains(x, y)
    }
}
