package cc.dicore.caros.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Layer 1 三栏玻璃质感桌面卡片视图组件集（零第三方库纯原生高性能绘制）。
 *
 * 布局结构：
 * - 顶部状态与转向/歌词灵动胶囊栏；
 * - 中部左栏（56% 宽度）：全透明高德地图镂空穿透区；
 * - 中部右栏（44% 宽度）：上层媒体实时歌词毛玻璃卡片 + 下层车速/SOC/四轮胎压毛玻璃卡片；
 * - 底部常驻空调与快捷控车 Dock（主驾温度调节、设置弹窗开关、应用抽屉开关）；
 * - 居中模态设置面板（打开时联动关闭 `mapPassThrough` 穿透锁）。
 */
class DesktopGlassCardsView(
    context: Context,
    private val onModalVisibilityChanged: (tag: String, visible: Boolean) -> Unit,
    private val onAcTempDeltaClicked: (delta: Int) -> Unit
) : FrameLayout(context) {

    val topStatusText = TextView(context)
    val mapViewportPlaceholder = View(context)
    val mediaCardText = TextView(context)
    val telemetryCardText = TextView(context)
    val acDockStatusText = TextView(context)
    val settingsModalOverlay = FrameLayout(context)

    private var currentTargetTempC: Int = 24

    init {
        setBackgroundColor(Color.TRANSPARENT)
        buildThreeColumnGlassHierarchy()
    }

    private fun buildThreeColumnGlassHierarchy() {
        val rootColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
        }

        // 1. 顶部状态栏（固定高度，拦截顶部手势不穿透地图）
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedGlassDrawable("#D90F172A", cornerPx = 0f)
            setPadding(32, 12, 32, 12)
        }
        topStatusText.apply {
            text = "DiCore 迪核桌面  |  P 挡 · 正常上电  |  灵动胶囊就绪"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 14f
        }
        topBar.addView(topStatusText)
        rootColumn.addView(topBar, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(48)))

        // 2. 中部核心工作区：左侧 56% 地图空洞 + 右侧 44% 双毛玻璃功能卡片
        val middleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.TRANSPARENT)
        }
        mapViewportPlaceholder.setBackgroundColor(Color.TRANSPARENT)
        middleRow.addView(
            mapViewportPlaceholder,
            LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 0.56f)
        )

        val rightCardsColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(16), dp(12))
            background = roundedGlassDrawable("#400B1120", cornerPx = 0f)
        }

        mediaCardText.apply {
            background = roundedGlassDrawable("#CC1E293B", cornerPx = dp(16).toFloat())
            setPadding(dp(18), dp(16), dp(18), dp(16))
            setTextColor(Color.WHITE)
            textSize = 15f
            text = "🎵 迪核Hi-Fi媒体卡\n暂无播放曲目 · 等待车载蓝牙/通知同步歌词"
        }
        rightCardsColumn.addView(
            mediaCardText,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                bottomMargin = dp(12)
            }
        )

        telemetryCardText.apply {
            background = roundedGlassDrawable("#CC1E293B", cornerPx = dp(16).toFloat())
            setPadding(dp(18), dp(16), dp(18), dp(16))
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 15f
            text = "车速 0.0 km/h  |  SOC 85.0% (420 km)\n胎压 左前240 / 右前240 / 左后240 / 右后240 kPa"
        }
        rightCardsColumn.addView(
            telemetryCardText,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
        )

        middleRow.addView(
            rightCardsColumn,
            LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 0.44f)
        )
        rootColumn.addView(middleRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // 3. 底部常驻空调与系统抽屉 Dock 栏
        val bottomDock = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedGlassDrawable("#E60F172A", cornerPx = 0f)
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        val btnTempMinus = createDockButton("温度 -") {
            currentTargetTempC = (currentTargetTempC - 1).coerceAtLeast(16)
            updateAcLabel()
            onAcTempDeltaClicked(currentTargetTempC)
        }
        val btnTempPlus = createDockButton("温度 +") {
            currentTargetTempC = (currentTargetTempC + 1).coerceAtMost(32)
            updateAcLabel()
            onAcTempDeltaClicked(currentTargetTempC)
        }
        acDockStatusText.apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(dp(16), 0, dp(24), 0)
        }
        updateAcLabel()

        val btnSettings = createDockButton("桌面设置") { setSettingsModalVisible(true) }
        bottomDock.addView(btnTempMinus)
        bottomDock.addView(acDockStatusText)
        bottomDock.addView(btnTempPlus)
        bottomDock.addView(
            View(context),
            LinearLayout.LayoutParams(0, dp(1), 1f)
        )
        bottomDock.addView(btnSettings)
        rootColumn.addView(bottomDock, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(68)))

        addView(rootColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 4. 顶层模态设置面板（默认隐藏，打开时立即锁死地图穿透）
        buildSettingsModal()
    }

    private fun buildSettingsModal() {
        settingsModalOverlay.apply {
            setBackgroundColor(Color.parseColor("#B3020617"))
            visibility = View.GONE
            isClickable = true
        }
        val dialogBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundedGlassDrawable("#F21E293B", cornerPx = dp(20).toFloat())
            setPadding(dp(32), dp(28), dp(32), dp(28))
        }
        val title = TextView(context).apply {
            text = "DiCore 桌面设置面板（模态防穿透锁已激活）"
            setTextColor(Color.WHITE)
            textSize = 17f
            setPadding(0, 0, 0, dp(18))
        }
        val closeBtn = createDockButton("关闭设置并恢复地图触控") {
            setSettingsModalVisible(false)
        }
        dialogBox.addView(title)
        dialogBox.addView(closeBtn)
        settingsModalOverlay.addView(
            dialogBox,
            LayoutParams(dp(460), LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
        addView(
            settingsModalOverlay,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
    }

    /**
     * 打开或关闭桌面设置模态弹窗，并立即同步更新触摸穿透控制器的模态锁。
     */
    fun setSettingsModalVisible(visible: Boolean) {
        settingsModalOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        onModalVisibilityChanged(MODAL_TAG_SETTINGS, visible)
    }

    private fun updateAcLabel() {
        acDockStatusText.text = "空调 AUTO · ${currentTargetTempC}℃"
    }

    private fun createDockButton(label: String, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundedGlassDrawable("#CC334155", cornerPx = dp(10).toFloat())
            setOnClickListener { onClick() }
        }
    }

    private fun roundedGlassDrawable(colorHex: String, cornerPx: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerPx
            setColor(Color.parseColor(colorHex))
            setStroke(1, Color.parseColor("#3394A3B8"))
        }
    }

    private fun dp(value: Int): Int {
        val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
        return (value * density).toInt()
    }

    companion object {
        const val MODAL_TAG_SETTINGS = "modal.settings"
        const val MODAL_TAG_APP_DRAWER = "modal.app_drawer"
    }
}
