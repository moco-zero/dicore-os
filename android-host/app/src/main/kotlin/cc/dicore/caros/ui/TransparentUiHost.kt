package cc.dicore.caros.ui

import android.content.Context
import android.graphics.Color
import android.view.MotionEvent
import android.widget.FrameLayout
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject

/**
 * Layer 1 顶层全透明桌面宿主视图容器。
 *
 * 核心职责：
 * 1. 承载 [DesktopGlassCardsView] 三栏玻璃质感桌面 UI，并在布局完成时实时同步左侧地图镂空区 `mapHoleRectPx`；
 * 2. 重写 [dispatchTouchEvent]：委托 [passThroughController] 判定触摸坐标与模态弹窗状态——
 *    - 落在地图空洞内且 `mapPassThrough == true` 时返回 `false`，令触摸事件零延迟穿透至底层 Layer 0 高德地图；
 *    - 落在顶栏/底栏/右侧音乐与胎压卡，或当设置弹窗/抽屉打开（`mapPassThrough == false`）时，100% 拦截消费；
 * 3. 接收 Rust 微内核 60ms 合并后的增量 `StateDiff` JSON 快照，仅对发生变化的卡片执行局部文本更新。
 */
class TransparentUiHost(
    context: Context,
    val passThroughController: TouchPassThroughController = TouchPassThroughController()
) : FrameLayout(context) {

    /** 内部承载的三栏毛玻璃卡片视图树。 */
    val cardsView: DesktopGlassCardsView = DesktopGlassCardsView(
        context = context,
        onModalVisibilityChanged = { tag, visible ->
            passThroughController.setModalOpen(tag, visible)
        },
        onAcTempDeltaClicked = { targetTempC ->
            // 经由 Rust 7 域插件权限网关（cc.dicore.dock.climate 持有 byd.write 白名单权限）下发空调温度调节
            val req = """{"plugin_id":"cc.dicore.dock.climate","command":{"WriteBydFeature":{"feature_code":536936450,"target_value":$targetTempC}}}"""
            RustCoreBridge.executePluginCommand(req)
        }
    )

    private var cachedSpeedKmh: Double = 0.0
    private var cachedSocPercent: Double = 85.0
    private var cachedEvRangeKm: Int = 420
    private var cachedTireSummary: String = "左前240 / 右前240 / 左后240 / 右后240 kPa"

    init {
        setBackgroundColor(Color.TRANSPARENT)
        addView(cardsView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        syncMapHoleRectFromPlaceholder()
    }

    /**
     * 从三栏布局左侧地图占位视窗提取相对于当前容器的精确像素矩形，更新 `mapHoleRectPx`。
     */
    fun syncMapHoleRectFromPlaceholder() {
        val placeholder = cardsView.mapViewportPlaceholder
        val middleParent = placeholder.parent as? android.view.View
        val offsetX = (middleParent?.left ?: 0) + placeholder.left
        val offsetY = (middleParent?.top ?: 0) + placeholder.top
        val width = placeholder.width
        val height = placeholder.height
        if (width > 0 && height > 0) {
            passThroughController.updateMapHoleRect(
                left = offsetX,
                top = offsetY,
                right = offsetX + width,
                bottom = offsetY + height
            )
        }
    }

    /**
     * 顶层透明桌面触摸分发门禁：
     * - 返回 `false`：当前点击位于 `mapHoleRectPx` 空洞内且无弹窗开启，直接穿透给底层高德/百度地图画中画；
     * - 返回 `true`：点击位于桌面 UI 卡片/顶底栏或存在打开的模态弹窗，由桌面 UI 层消费，严禁穿透！
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (passThroughController.shouldPassThroughToMap(ev.x, ev.y)) {
            return false
        }
        val handledByChild = super.dispatchTouchEvent(ev)
        return handledByChild || true
    }

    /**
     * 解析来自 `RustCoreBridge` 的微内核复合事件帧 JSON，按需局部刷新发生变更的桌面卡片。
     */
    fun applyKernelEventJson(rawEnvelopeJson: String) {
        try {
            val root = JSONObject(rawEnvelopeJson)
            if (!root.optBoolean("ok", false)) return
            val data = root.optJSONObject("data") ?: return
            val diff = data.optJSONObject("state_diff") ?: return

            var telemetryDirty = false
            if (diff.has("speed_kmh")) {
                cachedSpeedKmh = diff.optDouble("speed_kmh", cachedSpeedKmh)
                telemetryDirty = true
            }
            if (diff.has("soc_percent")) {
                cachedSocPercent = diff.optDouble("soc_percent", cachedSocPercent)
                telemetryDirty = true
            }
            if (diff.has("ev_range_km")) {
                cachedEvRangeKm = diff.optInt("ev_range_km", cachedEvRangeKm)
                telemetryDirty = true
            }
            diff.optJSONObject("tire_pressure")?.let { tp ->
                val fl = tp.optInt("front_left_kpa", 240)
                val fr = tp.optInt("front_right_kpa", 240)
                val rl = tp.optInt("rear_left_kpa", 240)
                val rr = tp.optInt("rear_right_kpa", 240)
                cachedTireSummary = "左前$fl / 右前$fr / 左后$rl / 右后$rr kPa"
                telemetryDirty = true
            }
            if (telemetryDirty) {
                cardsView.telemetryCardText.text = String.format(
                    java.util.Locale.US,
                    "车速 %.1f km/h  |  SOC %.1f%% (%d km)\n胎压 %s",
                    cachedSpeedKmh,
                    cachedSocPercent,
                    cachedEvRangeKm,
                    cachedTireSummary
                )
            }

            diff.optJSONObject("media")?.let { media ->
                val title = media.optString("title", "未知曲目")
                val artist = media.optString("artist", "")
                val lyric = media.optString("current_lyric", "")
                val header = if (artist.isBlank()) "🎵 $title" else "🎵 $title - $artist"
                cardsView.mediaCardText.text = "$header\n$lyric"
            }

            if (diff.has("gear")) {
                val gear = diff.optString("gear", "Park")
                cardsView.topStatusText.text = "DiCore 迪核桌面  |  挡位: $gear  |  Rust 微内核在线"
            }
        } catch (_: Throwable) {
            // 非法 JSON 静默丢弃，保持当前 UI 帧稳定不崩溃
        }
    }
}
