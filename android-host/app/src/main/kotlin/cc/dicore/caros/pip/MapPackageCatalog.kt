package cc.dicore.caros.pip

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import java.util.Locale

/**
 * 比亚迪车机全系高德地图（原车预装 / 自装车机共存版 / 深度改名魔改版 / 标准车机版 / 移动版）与百度地图家族深度识别、
 * APK 内部 Activity 指纹与 URI Scheme 探测、无 `CATEGORY_LAUNCHER` 预装入口兜底解析及版本号区分目录器。
 */
object MapPackageCatalog {

    /** 标准高德地图车机版包名。 */
    const val AMAP_AUTO_STANDARD_PKG = "com.autonavi.amapauto"

    /** 高德地图移动版包名。 */
    const val AMAP_MOBILE_PKG = "com.autonavi.minimap"

    /** 标准百度地图车机版包名。 */
    const val BAIDU_NAVI_STANDARD_PKG = "com.baidu.naviauto"

    /** 比亚迪原车预装百度地图车机版包名。 */
    const val BAIDU_MAP_AUTO_BYD_PKG = "com.baidu.mapauto"

    /** 地图类型常量：高德家族。 */
    const val MAP_TYPE_AMAP = "amap"

    /** 地图类型常量：百度家族。 */
    const val MAP_TYPE_BAIDU = "baidu"

    private val AMAP_INTERNAL_ACTIVITY_PREFIXES = arrayOf(
        "com.autonavi.auto.",
        "com.autonavi.amapauto.",
        "com.autonavi.minimap.",
        "com.autonavi.map.",
        "com.amap.auto."
    )

    private val BAIDU_INTERNAL_ACTIVITY_PREFIXES = arrayOf(
        "com.baidu.naviauto.",
        "com.baidu.mapauto.",
        "com.baidu.baidumap.",
        "com.baidu.navi."
    )

    private val AMAP_PROBE_URIS = arrayOf(
        "androidauto://navi?sourceApplication=DiCore&lat=34.26&lon=108.94&dev=0&style=2",
        "amapuri://route/plan/?sourceApplication=DiCore&dlat=34.26&dlon=108.94&dev=0&t=0"
    )

    private val BAIDU_PROBE_URIS = arrayOf(
        "baidunavi://navi?coord_type=gcj02&location=34.26,108.94",
        "bdnavi://plan?dest=34.26,108.94,dest"
    )

    /**
     * 基于包名与应用展示标题识别所属地图家族类型：返回 `"amap"`、`"baidu"` 或 `null`（非地图应用）。
     *
     * 覆盖全网酷安/车友群各类重打包高德/百度车机共存版：
     * - 高德家族：`com.autonavi.*`、`com.amap.*`、`*amapauto*`、`*autonavi*`、`com.byd.autonavi*` 以及标题含 `"高德"` / `"amap"` / `"autonavi"`；
     * - 百度家族：`com.baidu.navi*`、`com.baidu.mapauto*`、`com.baidu.baidumap*`、`*baidunavi*`、`*baidumap*` 以及标题含 `"百度地图"` / `"百度导航"` / `"baidumap"`。
     */
    @JvmOverloads
    fun classifyMapType(rawPkg: String?, appLabel: String? = null): String? {
        val pkg = rawPkg?.trim().orEmpty()
        if (pkg.isEmpty()) return null
        val low = pkg.lowercase(Locale.ROOT)
        if (low == "cc.dicore.caros" || low == "com.xiaodi.caros") return null
        when {
            low == AMAP_MOBILE_PKG ||
                low.startsWith("com.autonavi.") ||
                low.startsWith("com.amap.") ||
                low.contains("amapauto") ||
                low.contains("autonavi") ||
                low.startsWith("com.byd.autonavi") -> return MAP_TYPE_AMAP
            low == BAIDU_MAP_AUTO_BYD_PKG ||
                low.startsWith("com.baidu.navi") ||
                low.startsWith("com.baidu.mapauto") ||
                low.startsWith("com.baidu.baidumap") ||
                low.contains("baidunavi") ||
                low.contains("baidumap") -> return MAP_TYPE_BAIDU
        }
        val lbl = appLabel?.trim().orEmpty()
        if (lbl.isNotEmpty()) {
            val lowLbl = lbl.lowercase(Locale.ROOT)
            if (lbl.contains("高德") || lowLbl.contains("amap") || lowLbl.contains("autonavi")) {
                return MAP_TYPE_AMAP
            }
            if (lbl.contains("百度地图") ||
                lbl.contains("百度导航") ||
                lowLbl.contains("baidumap") ||
                (lbl.contains("百度") && lbl.contains("车机"))
            ) {
                return MAP_TYPE_BAIDU
            }
        }
        return null
    }

    /**
     * 结合 `PackageManager` 执行全深度地图指纹探测（包名/标题 → APK 内部 `ActivityInfo` 类名指纹 → 导航 URI Scheme 响应），
     * 确保「改包名 + 改桌面名称（如“巡航版 8.1”）」的深度魔改高德共存版 100% 被检出。
     */
    @JvmOverloads
    fun classifyInstalledPackage(
        pm: PackageManager?,
        rawPkg: String?,
        appLabel: String? = null
    ): String? {
        val pkg = rawPkg?.trim().orEmpty()
        if (pkg.isEmpty()) return null
        val low = pkg.lowercase(Locale.ROOT)
        if (low == "cc.dicore.caros" || low == "com.xiaodi.caros") return null

        val effectiveLabel = appLabel?.takeIf { it.isNotBlank() } ?: resolveInstalledAppLabelOrNull(pm, pkg)
        classifyMapType(pkg, effectiveLabel)?.let { return it }
        if (pm == null) return null

        // 1. 扫描 APK 内部声明的 Activity 组件类名指纹
        @Suppress("DEPRECATION")
        val pkgInfo = runCatching { pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES) }.getOrNull()
        val activities = pkgInfo?.activities.orEmpty()
        for (ai in activities) {
            val clsLow = ai?.name?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (clsLow.isEmpty()) continue
            if (AMAP_INTERNAL_ACTIVITY_PREFIXES.any { clsLow.startsWith(it) || clsLow.contains(it) }) {
                return MAP_TYPE_AMAP
            }
            if (BAIDU_INTERNAL_ACTIVITY_PREFIXES.any { clsLow.startsWith(it) || clsLow.contains(it) }) {
                return MAP_TYPE_BAIDU
            }
        }

        // 2. 探测导航 URI Scheme 过滤器响应
        for (uriStr in AMAP_PROBE_URIS) {
            val probe = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).setPackage(pkg)
            if (!runCatching { pm.queryIntentActivities(probe, 0) }.getOrNull().isNullOrEmpty()) {
                return MAP_TYPE_AMAP
            }
        }
        for (uriStr in BAIDU_PROBE_URIS) {
            val probe = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).setPackage(pkg)
            if (!runCatching { pm.queryIntentActivities(probe, 0) }.getOrNull().isNullOrEmpty()) {
                return MAP_TYPE_BAIDU
            }
        }
        return null
    }

    /** 判断指定包名（或应用标题）是否属于高德或百度导航地图家族。 */
    @JvmOverloads
    fun isMapPackage(rawPkg: String?, appLabel: String? = null, pm: PackageManager? = null): Boolean =
        classifyInstalledPackage(pm, rawPkg, appLabel) != null

    /** 判断是否为高德地图移动版（需采用 `amapuri://` 而非 `androidauto://` 路线规划协议）。 */
    fun isMobileAmapPackage(rawPkg: String?): Boolean =
        rawPkg?.trim()?.equals(AMAP_MOBILE_PKG, ignoreCase = true) == true

    /** 判断是否为高德地图车机版家族（含第三方改包改名共存版，支持接收 `AUTONAVI_STANDARD_BROADCAST_RECV` 广播）。 */
    @JvmOverloads
    fun isAmapAutoBroadcastSupported(
        rawPkg: String?,
        appLabel: String? = null,
        pm: PackageManager? = null
    ): Boolean = classifyInstalledPackage(pm, rawPkg, appLabel) == MAP_TYPE_AMAP && !isMobileAmapPackage(rawPkg)

    /** 安全提取已安装应用的显示名称（异常或未安装时返回 `null`）。 */
    internal fun resolveInstalledAppLabelOrNull(pm: PackageManager?, rawPkg: String?): String? {
        val pkg = rawPkg?.trim().orEmpty()
        if (pm == null || pkg.isEmpty()) return null
        val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return null
        return resolveInstalledAppLabelOrNull(pm, ai)
    }

    internal fun resolveInstalledAppLabelOrNull(pm: PackageManager?, ai: ApplicationInfo?): String? {
        if (pm == null || ai == null) return null
        return runCatching { pm.getApplicationLabel(ai).toString().trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
    }

    /** 安全提取已安装应用的 `versionName` 版本号字符串（未声明或异常时返回空串 `""`）。 */
    fun resolveInstalledVersionName(pm: PackageManager?, rawPkg: String?): String {
        val pkg = rawPkg?.trim().orEmpty()
        if (pm == null || pkg.isEmpty()) return ""
        @Suppress("DEPRECATION")
        return runCatching { pm.getPackageInfo(pkg, 0)?.versionName?.trim().orEmpty() }.getOrDefault("")
    }

    /**
     * 计算高德/百度家族包名优选优先级（数值越小优先级越高）：
     * - `0`：车主自装高德车机共存版（含 `amapauto8` / `amapautolite` 及酷安/车友群改包名改名共存版）
     * - `1`：用户自装标准高德车机版（非系统分区的 `com.autonavi.amapauto`）
     * - `2`：原车预装高德（系统分区 `com.autonavi.amapauto`、`*.byd`、`com.byd.autonavi*`）
     * - `3`：移动版高德（`com.autonavi.minimap`）
     */
    @JvmOverloads
    fun computeMapPriorityRank(pm: PackageManager?, rawPkg: String, appLabel: String? = null): Int {
        val clean = rawPkg.trim()
        val low = clean.lowercase(Locale.ROOT)
        val label = appLabel ?: resolveInstalledAppLabelOrNull(pm, clean)
        val type = classifyInstalledPackage(pm, clean, label) ?: return 99
        val isSys = isSystemPreinstalledApp(pm, clean)
        if (type == MAP_TYPE_BAIDU) {
            return when {
                !isSys && (low.contains("naviauto") || low.contains("baidunavi") || low.contains("mapauto")) &&
                    low != BAIDU_NAVI_STANDARD_PKG && low != BAIDU_MAP_AUTO_BYD_PKG -> 0
                low == BAIDU_NAVI_STANDARD_PKG || low == BAIDU_MAP_AUTO_BYD_PKG -> if (isSys) 1 else 0
                low.startsWith("com.baidu.navi") || low.startsWith("com.baidu.mapauto") || low.contains("baidunavi") -> 1
                else -> 2
            }
        }
        if (low == AMAP_MOBILE_PKG) return 3
        val isBydOemSlug = low.startsWith("com.byd.autonavi") || low.endsWith(".byd")
        if (isBydOemSlug) return 2
        if (low != AMAP_AUTO_STANDARD_PKG) {
            return if (isSys) 2 else 0
        }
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
            low.contains("autoactivity") ||
            low.contains("mapautoactivity")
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
        val candidates = listInstalledMapPackages(pm).filter {
            classifyInstalledPackage(pm, it, resolveInstalledAppLabelOrNull(pm, it)) == targetType
        }
        return candidates.minWithOrNull(
            compareBy<String> { computeMapPriorityRank(pm, it) }.thenBy { it }
        )
    }

    /** 枚举当前已安装且支持车机标准日夜/路线广播的全部高德车机版（含改包改名共存版）包名列表。 */
    fun listInstalledAmapAutoPackages(pm: PackageManager?): List<String> {
        if (pm == null) return emptyList()
        return listInstalledMapPackages(pm).filter {
            isAmapAutoBroadcastSupported(it, resolveInstalledAppLabelOrNull(pm, it), pm)
        }
    }

    /** 扫描系统已安装（含无 `LAUNCHER` 的 OEM 预装地图、改包名与改标题魔改共存版）的全部高德/百度地图包名集合。 */
    fun listInstalledMapPackages(pm: PackageManager?): Set<String> {
        if (pm == null) return emptySet()
        val out = LinkedHashSet<String>()
        val installed = runCatching { pm.getInstalledApplications(0) }.getOrNull().orEmpty()
        for (ai in installed) {
            val pkg = ai.packageName?.trim().orEmpty()
            val lbl = resolveInstalledAppLabelOrNull(pm, ai)
            if (classifyInstalledPackage(pm, pkg, lbl) != null && resolveLaunchIntent(pm, pkg) != null) {
                out.add(pkg)
            }
        }
        @Suppress("DEPRECATION")
        val installedPkgs = runCatching { pm.getInstalledPackages(PackageManager.GET_ACTIVITIES) }.getOrNull().orEmpty()
        for (pi in installedPkgs) {
            val pkg = pi.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || pkg in out) continue
            val lbl = resolveInstalledAppLabelOrNull(pm, pi.applicationInfo)
            if (classifyInstalledPackage(pm, pkg, lbl) != null && resolveLaunchIntent(pm, pkg) != null) {
                out.add(pkg)
            }
        }
        for (cat in arrayOf(Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_CAR_MODE, Intent.CATEGORY_DEFAULT)) {
            val probe = Intent(Intent.ACTION_MAIN).addCategory(cat)
            val acts = runCatching { pm.queryIntentActivities(probe, 0) }.getOrNull().orEmpty()
            for (ri in acts) {
                val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
                if (pkg.isEmpty() || pkg in out) continue
                val lbl = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull()
                    ?: resolveInstalledAppLabelOrNull(pm, ri.activityInfo?.applicationInfo)
                if (classifyInstalledPackage(pm, pkg, lbl) != null) {
                    out.add(pkg)
                }
            }
        }
        return out
    }

    /**
     * 为地图应用生成区分原车自带、自装共存版、标准车机版、移动版与版本号（`versionName`）的友好中文展示名。
     */
    fun formatDistinguishedMapLabel(
        pm: PackageManager?,
        rawPkg: String,
        baseLabel: String,
        installedMapPackages: Set<String>
    ): String {
        val pkg = rawPkg.trim()
        val low = pkg.lowercase(Locale.ROOT)
        val type = classifyInstalledPackage(pm, pkg, baseLabel) ?: return baseLabel
        val shortSlug = extractShortPackageSlug(pkg)
        val rawVer = resolveInstalledVersionName(pm, pkg)
        val verPart = if (rawVer.isNotEmpty() && !baseLabel.contains(rawVer, ignoreCase = true)) {
            " v${rawVer.removePrefix("v").removePrefix("V")}"
        } else {
            ""
        }
        if (baseLabel.contains(shortSlug, ignoreCase = true)) {
            return if (verPart.isNotEmpty()) "$baseLabel ($rawVer)" else baseLabel
        }
        if (type == MAP_TYPE_AMAP) {
            val cleanBase = if (baseLabel.isBlank() || baseLabel.equals(pkg, ignoreCase = true)) {
                "高德地图"
            } else {
                baseLabel
            }
            val isSys = isSystemPreinstalledApp(pm, pkg)
            val roleTag = when {
                low == AMAP_MOBILE_PKG -> "移动版"
                low.startsWith("com.byd.autonavi") || low.endsWith(".byd") -> "原车自带"
                low == AMAP_AUTO_STANDARD_PKG && isSys -> "原车自带"
                low != AMAP_AUTO_STANDARD_PKG && !isSys -> "自装共存版"
                installedMapPackages.count {
                    classifyInstalledPackage(pm, it, resolveInstalledAppLabelOrNull(pm, it)) == MAP_TYPE_AMAP
                } > 1 -> "车机版"
                else -> "车机版"
            }
            return "$cleanBase（$roleTag$verPart · $shortSlug）"
        }

        // 百度家族：当车上存在多个百度地图包、带版本号或自装改包共存版时自动追加区分后缀
        val baiduCount = installedMapPackages.count {
            classifyInstalledPackage(pm, it, resolveInstalledAppLabelOrNull(pm, it)) == MAP_TYPE_BAIDU
        }
        if (baiduCount <= 1 && verPart.isEmpty() &&
            (low == BAIDU_NAVI_STANDARD_PKG || low == BAIDU_MAP_AUTO_BYD_PKG || low.startsWith("com.baidu.baidumap"))
        ) {
            return baseLabel
        }
        val cleanBase = if (baseLabel.isBlank() || baseLabel.equals(pkg, ignoreCase = true)) {
            "百度地图"
        } else {
            baseLabel
        }
        val isSys = isSystemPreinstalledApp(pm, pkg)
        val roleTag = when {
            isSys && (low == BAIDU_MAP_AUTO_BYD_PKG || low == BAIDU_NAVI_STANDARD_PKG) -> "原车自带"
            !isSys && low != BAIDU_NAVI_STANDARD_PKG &&
                (low.contains("naviauto") || low.contains("baidunavi") || low.contains("mapauto")) -> "自装共存版"
            low.startsWith("com.baidu.navi") || low.startsWith("com.baidu.mapauto") || low.contains("baidunavi") -> "车机版"
            else -> "移动版"
        }
        return "$cleanBase（$roleTag$verPart · $shortSlug）"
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
