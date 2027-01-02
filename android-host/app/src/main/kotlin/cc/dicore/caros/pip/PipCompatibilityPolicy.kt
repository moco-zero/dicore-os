package cc.dicore.caros.pip

import android.os.Build

/**
 * Layer 0 导航地图承载渲染策略枚举。
 */
enum class PipRenderMode {
    /** Android 8.0+ (API >= 26, DiLink 3.0/4.0/5.0) 启用 `VirtualDisplay` + `SurfaceView` 原生嵌入式画中画。 */
    VIRTUAL_DISPLAY_EMBEDDED,

    /** Android 7.x (API 24~25, DiLink 2.0) 或虚拟显示受限设备自动优雅降级为一键全屏拉起地图应用。 */
    FULLSCREEN_INTENT_FALLBACK
}

/**
 * 跨代车机画中画兼容性判定策略（纯函数无副作用，便于覆盖 API 24~34 全矩阵单测）。
 */
object PipCompatibilityPolicy {

    /** 高德地图车机版标准包名。 */
    const val AMAP_AUTO_PACKAGE = "com.autonavi.amapauto"

    /** 百度地图车机版备选包名。 */
    const val BAIDU_NAVI_PACKAGE = "com.baidu.naviauto"

    /** 支持多屏 Activity 投射的最低 Android SDK 版本（Android 8.0 Oreo / API 26）。 */
    const val MIN_VIRTUAL_DISPLAY_SDK = Build.VERSION_CODES.O

    /**
     * 根据系统 SDK 版本号与虚拟屏硬件可用性决定 Layer 0 承载模式。
     */
    fun resolveMode(sdkInt: Int, virtualDisplaySupported: Boolean = true): PipRenderMode {
        return if (sdkInt >= MIN_VIRTUAL_DISPLAY_SDK && virtualDisplaySupported) {
            PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED
        } else {
            PipRenderMode.FULLSCREEN_INTENT_FALLBACK
        }
    }

    /**
     * 按优先级选择已安装的导航地图包名（优先自装高德共存版 > 标准/原车高德 > 百度车机版）。
     */
    fun selectPreferredMapPackage(installedPackages: Set<String>): String? {
        val amapCandidates = installedPackages.filter {
            MapPackageCatalog.classifyMapType(it) == MapPackageCatalog.MAP_TYPE_AMAP
        }
        if (amapCandidates.isNotEmpty()) {
            return amapCandidates.minWithOrNull(
                compareBy<String> { MapPackageCatalog.computeMapPriorityRank(null, it) }.thenBy { it }
            )
        }
        val baiduCandidates = installedPackages.filter {
            MapPackageCatalog.classifyMapType(it) == MapPackageCatalog.MAP_TYPE_BAIDU
        }
        return baiduCandidates.minWithOrNull(
            compareBy<String> { MapPackageCatalog.computeMapPriorityRank(null, it) }.thenBy { it }
        )
    }
}
