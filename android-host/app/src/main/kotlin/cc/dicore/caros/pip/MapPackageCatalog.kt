package cc.dicore.caros.pip

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import java.util.Locale

/**
 * 比亚迪车机全系高德地图（原车预装 / 自装车机共存版 / 标准车机版 / 移动版）与百度地图家族识别、
 * 无 `CATEGORY_LAUNCHER` 预装入口兜底解析及智能显示名区分目录器。
 */
object MapPackageCatalog {

    /** 标准高德地图车机版包名。 */
    const val AMAP_AUTO_STANDARD_PKG = "com.autonavi.amapauto"

    /** 高德地图移动版包名。 */
    const val AMAP_MOBILE_PKG = "com.autonavi.minimap"

    /** 标准百度地图车机版包名。 */
    const val BAIDU_NAVI_STANDARD_PKG = "com.baidu.naviauto"

    /** 地图类型常量：高德家族。 */
    const val MAP_TYPE_AMAP = "amap"

    /** 地图类型常量：百度家族。 */
    const val MAP_TYPE_BAIDU = "baidu"

    /**
     * 识别指定包名所属地图家族类型：返回 `"amap"`、`"baidu"` 或 `null`（非地图应用）。
     */
    fun classifyMapType(rawPkg: String?): String? {
        val pkg = rawPkg?.trim().orEmpty()
        if (pkg.isEmpty()) return null
        val low = pkg.lowercase(Locale.ROOT)
        return when {
            low == AMAP_MOBILE_PKG ||
                low.startsWith("com.autonavi.amapauto") ||
                low.startsWith("com.byd.autonavi") -> MAP_TYPE_AMAP
            low.startsWith("com.baidu.naviauto") ||
                low.startsWith("com.baidu.baidumap") -> MAP_TYPE_BAIDU
            else -> null
        }
    }

    /** 判断指定包名是否属于高德或百度导航地图家族。 */
    fun isMapPackage(rawPkg: String?): Boolean = classifyMapType(rawPkg) != null

    /** 判断是否为高德地图移动版（需采用 `amapuri://` 而非 `androidauto://` 路线规划协议）。 */
    fun isMobileAmapPackage(rawPkg: String?): Boolean =
        rawPkg?.trim()?.equals(AMAP_MOBILE_PKG, ignoreCase = true) == true

    /** 判断是否为高德地图车机版家族（支持接收 `AUTONAVI_STANDARD_BROADCAST_RECV` 日夜广播）。 */
    fun isAmapAutoBroadcastSupported(rawPkg: String?): Boolean {
        val low = rawPkg?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return low.startsWith("com.autonavi.amapauto") || low.startsWith("com.byd.autonavi")
    }

    /**
     * 计算高德家族包名优选优先级（数值越小优先级越高）：
     * `0` 自装高德车机共存版（如 `amapauto8` / `amapautolite`）
     *  `< 1` 用户自装标准高德车机版（非系统分区的 `com.autonavi.amapauto`）
     *  `< 2` 原车预装高德（系统分区 `com.autonavi.amapauto`、`com.autonavi.amapauto.byd`、`com.byd.autonavi*`）
     *  `< 3` 移动版高德（`com.autonavi.minimap`）
     */
    fun computeMapPriorityRank(pm: PackageManager?, rawPkg: String): Int {
        val clean = rawPkg.trim()
        val low = clean.lowercase(Locale.ROOT)
        val type = classifyMapType(clean) ?: return 99
        if (type == MAP_TYPE_BAIDU) {
            return when {
                low == BAIDU_NAVI_STANDARD_PKG -> 0
                low.startsWith("com.baidu.naviauto") -> 1
                else -> 2
            }
        }
        if (low == AMAP_MOBILE_PKG) return 3
        val isBydOemSlug = low.startsWith("com.byd.autonavi") || low.endsWith(".byd")
        if (isBydOemSlug) return 2
        val isSys = isSystemPreinstalledApp(pm, clean)
        if (low.startsWith("com.autonavi.amapauto") && low != AMAP_AUTO_STANDARD_PKG) {
            return if (isSys) 2 else 0
        }
        // exact com.autonavi.amapauto
        return if (isSys) 2 else 1
    }

    /**
     * 判断指定应用是否为系统固件分区预装应用。
     */
    fun isSystemPreinstalledApp(pm: PackageManager?, pkg: String): Boolean {
        if (pm == null || pkg.isBlank()) return false
        val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return false
        return (ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
    }

    /**
     * 解析目标包名的可启动主入口 Intent：
     * 1. 优先尝试标准 `pm.getLaunchIntentForPackage(pkg)`；
     * 2. 若返回 `null`（例如部分比亚迪 OEM 预装高德仅声明 `ACTION_MAIN` + `CATEGORY_DEFAULT` / `CATEGORY_CAR_MODE`），
     *    依次通过 `queryIntentActivities` 扫描 `LAUNCHER` / `CAR_MODE` / `INFO` / `DEFAULT` / 裸 `ACTION_MAIN`；
     * 3. 仍未命中时通过 `getPackageInfo(pkg, GET_ACTIVITIES)` 提取主入口 Activity `ComponentName` 兜底。
     */
    fun resolveLaunchIntent(pm: PackageManager?, rawPkg: String?): Intent? {
        val pkg = rawPkg?.trim().orEmpty()
        if (pm == null || pkg.isEmpty()) return null

        pm.getLaunchIntentForPackage(pkg)?.let { return it }

        val probeCategories = arrayOf<String?>(
            Intent.CATEGORY_LAUNCHER,
            Intent.CATEGORY_CAR_MODE,
            Intent.CATEGORY_INFO,
            Intent.CATEGORY_DEFAULT,
            null
        )
        for (cat in probeCategories) {
            val probe = Intent(Intent.ACTION_MAIN).setPackage(pkg).apply {
                if (cat != null) addCategory(cat)
            }
            val list = runCatching { pm.queryIntentActivities(probe, 0) }.getOrNull().orEmpty()
            val best = list.firstOrNull { ri ->
                val ai = ri.activityInfo
                ai != null && ai.packageName == pkg && ai.enabled && !ai.name.isNullOrBlank()
            }
            if (best != null) {
                return Intent(Intent.ACTION_MAIN).apply {
                    component = ComponentName(pkg, best.activityInfo.name)
                    if (cat != null) addCategory(cat)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        }

        @Suppress("DEPRECATION")
        val pkgInfo = runCatching { pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES) }.getOrNull()
        val activities = pkgInfo?.activities?.filter { it.enabled && !it.name.isNullOrBlank() }.orEmpty()
        if (activities.isNotEmpty()) {
            val preferred = activities.firstOrNull { ai ->
                ai.exported && isLikelyMainEntryActivityName(ai.name)
            } ?: activities.firstOrNull { it.exported }
                ?: activities.first()
            return Intent(Intent.ACTION_MAIN).apply {
                component = ComponentName(pkg, preferred.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return null
    }

    private fun isLikelyMainEntryActivityName(className: String): Boolean {
        val low = className.lowercase(Locale.ROOT)
        return low.contains("splash") ||
            low.contains("main") ||
            low.contains("launch") ||
            low.contains("start") ||
            low.contains("naviactivity") ||
            low.contains("autoactivity")
    }

    /** 判断指定包名当前是否已安装且具备可解析的启动入口。 */
    fun isPackageInstalledAndLaunchable(pm: PackageManager?, rawPkg: String?): Boolean =
        resolveLaunchIntent(pm, rawPkg) != null

    /**
     * 扫描车机已安装的全部指定家族（`"amap"` | `"baidu"`）地图包并按优先级排序返回最优包名。
     */
    fun selectBestInstalledPackageForType(pm: PackageManager?, rawMapType: String): String? {
        if (pm == null) return null
        val targetType = if (rawMapType.trim().equals(MAP_TYPE_AMAP, ignoreCase = true)) {
            MAP_TYPE_AMAP
        } else {
            MAP_TYPE_BAIDU
        }
        val candidates = listInstalledMapPackages(pm).filter { classifyMapType(it) == targetType }
        return candidates.minWithOrNull(
            compareBy<String> { computeMapPriorityRank(pm, it) }.thenBy { it }
        )
    }

    /** 枚举当前已安装且支持车机标准日夜广播的全部高德车机版包名列表。 */
    fun listInstalledAmapAutoPackages(pm: PackageManager?): List<String> {
        if (pm == null) return emptyList()
        return listInstalledMapPackages(pm).filter { isAmapAutoBroadcastSupported(it) }
    }

    /** 扫描系统已安装（含无 `LAUNCHER` 的 OEM 预装地图）的全部高德/百度地图包名集合。 */
    fun listInstalledMapPackages(pm: PackageManager?): Set<String> {
        if (pm == null) return emptySet()
        val out = LinkedHashSet<String>()
        val installed = runCatching { pm.getInstalledApplications(0) }.getOrNull().orEmpty()
        for (ai in installed) {
            val pkg = ai.packageName?.trim().orEmpty()
            if (classifyMapType(pkg) != null && resolveLaunchIntent(pm, pkg) != null) {
                out.add(pkg)
            }
        }
        for (cat in arrayOf(Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_CAR_MODE, Intent.CATEGORY_DEFAULT)) {
            val probe = Intent(Intent.ACTION_MAIN).addCategory(cat)
            val acts = runCatching { pm.queryIntentActivities(probe, 0) }.getOrNull().orEmpty()
            for (ri in acts) {
                val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
                if (classifyMapType(pkg) != null) {
                    out.add(pkg)
                }
            }
        }
        return out
    }

    /**
     * 为地图应用生成区分原车自带、自装共存版、标准车机版与移动版的友好中文展示名。
     *
     * 例如：
     * - `高德地图（原车自带 · amapauto）`
     * - `高德地图（自装共存版 · amapauto8）`
     * - `高德地图（移动版 · minimap）`
     */
    fun formatDistinguishedMapLabel(
        pm: PackageManager?,
        rawPkg: String,
        baseLabel: String,
        installedMapPackages: Set<String>
    ): String {
        val pkg = rawPkg.trim()
        val low = pkg.lowercase(Locale.ROOT)
        val type = classifyMapType(pkg) ?: return baseLabel
        val shortSlug = extractShortPackageSlug(pkg)
        if (baseLabel.contains(shortSlug, ignoreCase = true)) {
            return baseLabel
        }
        if (type == MAP_TYPE_AMAP) {
            val cleanBase = if (baseLabel.isBlank() || baseLabel.equals(pkg, ignoreCase = true)) {
                "高德地图"
            } else {
                baseLabel
            }
            val roleTag = when {
                low == AMAP_MOBILE_PKG -> "移动版"
                low.startsWith("com.byd.autonavi") || low.endsWith(".byd") -> "原车自带"
                low == AMAP_AUTO_STANDARD_PKG && isSystemPreinstalledApp(pm, pkg) -> "原车自带"
                low.startsWith("com.autonavi.amapauto") && low != AMAP_AUTO_STANDARD_PKG -> "自装共存版"
                installedMapPackages.count { classifyMapType(it) == MAP_TYPE_AMAP } > 1 -> "车机版"
                else -> "车机版"
            }
            return "$cleanBase（$roleTag · $shortSlug）"
        }

        // 百度家族：当车上存在多个百度地图包时自动追加区分后缀
        val baiduCount = installedMapPackages.count { classifyMapType(it) == MAP_TYPE_BAIDU }
        if (baiduCount <= 1) return baseLabel
        val cleanBase = if (baseLabel.isBlank() || baseLabel.equals(pkg, ignoreCase = true)) {
            "百度地图"
        } else {
            baseLabel
        }
        val roleTag = if (low.startsWith("com.baidu.naviauto")) "车机版" else "移动版"
        return "$cleanBase（$roleTag · $shortSlug）"
    }

    private fun extractShortPackageSlug(pkg: String): String {
        val parts = pkg.split('.').filter { it.isNotBlank() }
        if (parts.isEmpty()) return pkg
        val last = parts.last()
        return if (last.equals("byd", ignoreCase = true) && parts.size >= 2) {
            "${parts[parts.size - 2]}.$last"
        } else {
            last
        }
    }
}
