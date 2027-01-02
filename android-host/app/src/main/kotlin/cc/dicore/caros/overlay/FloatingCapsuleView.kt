package cc.dicore.caros.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 跨第三方应用的贴边半透明圆角灵动返回胶囊视图（纯 Android 原生轻量视图，零第三方 UI 依赖）。
 *
 * 交互与展示规格：
 * 1. 实时展示微缩 **「迪核 | <车速>km/h <挡位> | <当前歌名/歌词>」**；
 * 2. 支持手指自由拖拽移动，松手后自动吸附最近的屏幕左/右/上边缘，并将吸附坐标回调持久化至 KV；
 * 3. 内置拖拽距离阈值（`touchSlop`）防拖拽误判点击；
 * 4. 单击胶囊 0 延迟拉回迪核 `MainActivity`（若从全屏高德返回自动回嵌画中画），双击胶囊快捷切换音乐播放/暂停。
 */
@SuppressLint("ViewConstructor")
class FloatingCapsuleView(
    context: Context,
    private val onDragMoved: (newX: Int, newY: Int) -> Unit,
    private val onEdgeSnapped: (snappedX: Int, snappedY: Int) -> Unit,
    private val onSingleTapHome: () -> Unit,
    private val onDoubleTapPlayPause: () -> Unit
) : LinearLayout(context) {

    companion object {
        /** 双击胶囊切换音乐播放/暂停的时间判定窗口（毫秒）。 */
        const val DOUBLE_TAP_WINDOW_MS = 230L

        /** 吸附屏幕边缘保留的安全内边距（像素）。 */
        const val EDGE_SNAP_MARGIN_PX = 12

        /**
         * 根据最新遥测 JSON 与媒体状态 JSON 格式化胶囊微缩展示文本：
         * `「迪核 | <车速>km/h <挡位> | <当前歌名/歌词>」`。
         */
        fun formatSummaryText(telemetryJson: String, musicStateJson: String): String {
            val tel = runCatching { JSONObject(telemetryJson) }.getOrNull()
            val speedText = if (tel != null && tel.has("speed") && !tel.isNull("speed")) {
                "${tel.optInt("speed", 0)}km/h"
            } else {
                "--km/h"
            }
            val gearText = tel?.optString("gear", "")?.trim()?.takeIf { it.isNotEmpty() } ?: "P"

            val mus = runCatching { JSONObject(musicStateJson) }.getOrNull()
            val playing = mus?.optBoolean("playing", false) == true
            val lyricCurr = mus?.optString("lyricCurr", "")?.trim().orEmpty()
            val title = mus?.optString("title", "")?.trim().orEmpty()
            val mediaSnippet = when {
                playing && lyricCurr.isNotEmpty() -> truncateSnippet(lyricCurr, 15)
                title.isNotEmpty() && title != "未在播放" && title != "暂未播放" && title != "等待播放音乐" ->
                    truncateSnippet(title, 15)
                else -> "回桌面"
            }
            return "迪核 | $speedText $gearText | $mediaSnippet"
        }

        private fun truncateSnippet(text: String, maxChars: Int): String =
            if (text.length <= maxChars) text else text.take(maxChars) + "…"

        /**
         * 计算松手后自动吸附屏幕左、右或上边缘的目标 `(x, y)` 物理像素坐标。
         */
        fun computeEdgeSnappedPosition(
            curX: Int,
            curY: Int,
            capsuleWidth: Int,
            capsuleHeight: Int,
            screenWidth: Int,
            screenHeight: Int,
            marginPx: Int = EDGE_SNAP_MARGIN_PX
        ): Pair<Int, Int> {
            val safeScreenW = screenWidth.coerceAtLeast(320)
            val safeScreenH = screenHeight.coerceAtLeast(240)
            val safeW = capsuleWidth.coerceIn(80, safeScreenW - marginPx * 2)
            val safeH = capsuleHeight.coerceIn(32, safeScreenH - marginPx * 2)

            val clampedX = curX.coerceIn(marginPx, (safeScreenW - safeW - marginPx).coerceAtLeast(marginPx))
            val clampedY = curY.coerceIn(marginPx, (safeScreenH - safeH - marginPx).coerceAtLeast(marginPx))

            val distLeft = clampedX - marginPx
            val distRight = ((safeScreenW - marginPx) - (clampedX + safeW)).coerceAtLeast(0)
            val distTop = clampedY - marginPx

            return when {
                distTop <= distLeft && distTop <= distRight -> clampedX to marginPx
                distLeft <= distRight -> marginPx to clampedY
                else -> (safeScreenW - safeW - marginPx).coerceAtLeast(marginPx) to clampedY
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlopPx: Float = ViewConfiguration.get(context).scaledTouchSlop.coerceAtLeast(8).toFloat()
    private val summaryTextView: TextView

    private var currentWinX: Int = EDGE_SNAP_MARGIN_PX
    private var currentWinY: Int = 36
    private var screenWidthPx: Int = context.resources.displayMetrics.widthPixels.coerceAtLeast(1280)
    private var screenHeightPx: Int = context.resources.displayMetrics.heightPixels.coerceAtLeast(720)

    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var downStartX: Int = 0
    private var downStartY: Int = 0
    private var isDraggingGesture: Boolean = false
    private var lastTapUpAtMs: Long = -10_000L

    /** 可注入单调时钟（供 L3 单元测试精确控制单击/双击时间窗）。 */
    internal var clockMsProvider: () -> Long = { SystemClock.uptimeMillis() }

    private val pendingSingleTapRunnable = Runnable {
        onSingleTapHome.invoke()
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val padH = (14f * density).roundToInt()
        val padV = (7f * density).roundToInt()
        setPadding(padH, padV, padH, padV)

        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f
            setColor(Color.parseColor("#D80F172A"))
            setStroke((1f * density).roundToInt().coerceAtLeast(1), Color.parseColor("#4794A3B8"))
        }

        val dotView = TextView(context).apply {
            text = "●"
            setTextColor(Color.parseColor("#34D399"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setPadding(0, 0, (6f * density).roundToInt(), 0)
        }
        summaryTextView = TextView(context).apply {
            text = "迪核 | --km/h P | 回桌面"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(dotView)
        addView(summaryTextView)
    }

    /** 同步当前窗口起点坐标与屏幕物理宽高。 */
    fun bindWindowGeometry(winX: Int, winY: Int, screenW: Int, screenH: Int) {
        currentWinX = winX
        currentWinY = winY
        if (screenW > 0) screenWidthPx = screenW
        if (screenH > 0) screenHeightPx = screenH
    }

    /** 刷新胶囊微缩车速/挡位/歌名歌词展示文本（文本未变时短路跳过重绘）。 */
    fun updateSummary(telemetryJson: String, musicStateJson: String) {
        val formatted = formatSummaryText(telemetryJson, musicStateJson)
        if (summaryTextView.text?.toString() != formatted) {
            summaryTextView.text = formatted
        }
    }

    /** 读取当前胶囊展示的完整摘要文本（供 L3 单元测试断言）。 */
    fun currentSummaryText(): String = summaryTextView.text?.toString().orEmpty()

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(pendingSingleTapRunnable)
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent?): Boolean {
        val ev = event ?: return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                downStartX = currentWinX
                downStartY = currentWinY
                isDraggingGesture = false
                alpha = 0.96f
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (!isDraggingGesture && hypot(dx, dy) > touchSlopPx) {
                    isDraggingGesture = true
                    mainHandler.removeCallbacks(pendingSingleTapRunnable)
                }
                if (isDraggingGesture) {
                    val nextX = (downStartX + dx.roundToInt()).coerceIn(0, (screenWidthPx - 80).coerceAtLeast(0))
                    val nextY = (downStartY + dy.roundToInt()).coerceIn(0, (screenHeightPx - 36).coerceAtLeast(0))
                    currentWinX = nextX
                    currentWinY = nextY
                    onDragMoved.invoke(nextX, nextY)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                alpha = 1.0f
                if (isDraggingGesture) {
                    isDraggingGesture = false
                    val viewW = width.takeIf { it > 0 } ?: 240
                    val viewH = height.takeIf { it > 0 } ?: 44
                    val (snapX, snapY) = computeEdgeSnappedPosition(
                        curX = currentWinX,
                        curY = currentWinY,
                        capsuleWidth = viewW,
                        capsuleHeight = viewH,
                        screenWidth = screenWidthPx,
                        screenHeight = screenHeightPx
                    )
                    currentWinX = snapX
                    currentWinY = snapY
                    onEdgeSnapped.invoke(snapX, snapY)
                    return true
                }
                handleCleanTapUp()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                alpha = 1.0f
                isDraggingGesture = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleCleanTapUp() {
        val now = clockMsProvider()
        if (now - lastTapUpAtMs <= DOUBLE_TAP_WINDOW_MS) {
            lastTapUpAtMs = -10_000L
            mainHandler.removeCallbacks(pendingSingleTapRunnable)
            onDoubleTapPlayPause.invoke()
        } else {
            lastTapUpAtMs = now
            mainHandler.removeCallbacks(pendingSingleTapRunnable)
            mainHandler.postDelayed(pendingSingleTapRunnable, DOUBLE_TAP_WINDOW_MS)
        }
    }
}
