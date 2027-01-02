package cc.dicore.caros.pip

import android.content.Context
import android.content.Intent
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject
import java.util.Locale

/**
 * 高德地图车机版大灯/主题昼夜模式同步广播协调器。
 *
 * 协议说明：
 * 高德车机版（含原车预装版与 V7.5/V8.1 自装共存版）标准广播接口：
 * - Action: `"AUTONAVI_STANDARD_BROADCAST_RECV"`
 * - `KEY_TYPE = 10048`
 * - `EXTRA_DAY_NIGHT_MODE`: `1` = 日间模式（白昼），`2` = 夜间模式（黑夜）
 *
 * 当实车近光灯 `lowBeam` 开启/关闭或桌面 `theme_mode` 切换深浅色时，
 * 自动对全部已安装的高德车机版包名定向发送昼夜同步广播（带幂等去重，防止 500ms 轮询重复广播风暴）。
 */
object MapDayNightSyncHelper {

    /** 高德车机版标准外部广播接收 Action。 */
    const val ACTION_AUTONAVI_STANDARD_BROADCAST = "AUTONAVI_STANDARD_BROADCAST_RECV"

    /** 高德车机版设置日夜模式指令号。 */
    const val KEY_TYPE_SET_DAY_NIGHT = 10048

    /** 高德车机版日间模式枚举值。 */
    const val EXTRA_MODE_DAY = 1

    /** 高德车机版夜间模式枚举值。 */
    const val EXTRA_MODE_NIGHT = 2

    @Volatile
    private var lastSyncedNightMode: Boolean? = null

    @Volatile
    private var lastObservedLowBeam: Boolean? = null

    /** 重置幂等缓存（仅供 L3 单元测试隔离使用）。 */
    internal fun resetForTest() {
        lastSyncedNightMode = null
        lastObservedLowBeam = null
    }

    /**
     * 当桌面 `theme_mode`（`"dark"` | `"light"`）切换时同步向高德车机版广播对应日夜模式。
     */
    fun syncFromThemeMode(context: Context, rawThemeMode: String, force: Boolean = false): Int {
        val mode = rawThemeMode.trim().lowercase()
        if (mode != "dark" && mode != "light") return 0
        return broadcastDayNightToAmap(context, isNight = mode == "dark", force = force)
    }

    /**
     * 从最新遥测 JSON 中监听真车/模拟近光灯 `lowBeam` 状态边沿，发生日夜翻转时立即向高德车机版广播。
     * 若用户已在 `ui.view_mode` 显式锁定纯浅色 (`"white"`) 或纯深色 (`"black"`)，则尊重人工锁定跳过大灯自动覆盖。
     */
    fun onTelemetryUpdated(context: Context, telemetryJson: String): Int {
        val viewMode = RustCoreBridge.getKv("ui.view_mode", "").trim().lowercase(Locale.ROOT)
        if (viewMode == "white" || viewMode == "black") return 0
        if (!telemetryJson.contains("\"lowBeam\"")) return 0
        val obj = runCatching { JSONObject(telemetryJson) }.getOrNull() ?: return 0
        if (!obj.has("lowBeam") || obj.isNull("lowBeam")) return 0
        val lowBeam = obj.optBoolean("lowBeam", false)
        val prev = lastObservedLowBeam
        if (prev != null && prev == lowBeam) return 0
        lastObservedLowBeam = lowBeam
        return broadcastDayNightToAmap(context, isNight = lowBeam, force = true)
    }

    /**
     * 向全部已安装的高德车机包定向发送 `KEY_TYPE = 10048` 昼夜切换广播，返回实际派发的包数量。
     */
    fun broadcastDayNightToAmap(context: Context, isNight: Boolean, force: Boolean = false): Int {
        if (!force && lastSyncedNightMode == isNight) {
            return 0
        }
        lastSyncedNightMode = isNight
        val modeVal = if (isNight) EXTRA_MODE_NIGHT else EXTRA_MODE_DAY
        val targets = MapPackageCatalog.listInstalledAmapAutoPackages(context.packageManager)
            .ifEmpty { listOf(MapPackageCatalog.AMAP_AUTO_STANDARD_PKG) }

        var sentCount = 0
        for (pkg in targets) {
            val intent = Intent(ACTION_AUTONAVI_STANDARD_BROADCAST).apply {
                setPackage(pkg)
                putExtra("KEY_TYPE", KEY_TYPE_SET_DAY_NIGHT)
                putExtra("EXTRA_DAY_NIGHT_MODE", modeVal)
            }
            if (runCatching { context.sendBroadcast(intent); true }.getOrDefault(false)) {
                sentCount++
            }
        }
        return sentCount
    }
}
