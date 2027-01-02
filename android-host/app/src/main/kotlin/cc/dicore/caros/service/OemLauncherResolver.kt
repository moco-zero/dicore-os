package cc.dicore.caros.service

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import java.util.Locale

/**
 * 比亚迪 DiLink 全系原车系统桌面包名动态识别与 TTL 缓存解析器。
 *
 * 核心职责：
 * 1. 动态扫描系统 `PackageManager.queryIntentActivities` 中注册了 `CATEGORY_HOME` 或比亚迪定制 `HOME_ONLY` 的全部桌面包名；
 * 2. 显式排除宿主自身（`cc.dicore.caros`）、历史包名与 `com.android.settings`（`FallbackHome` 占位页）；
 * 3. 合并比亚迪已知桌面包名族（`com.byd.launcher*`、`com.byd.carlauncher*`、`com.byd.dilink.launcher*`、`com.android.launcher3`）；
 * 4. 内置 30 秒单调时钟 TTL 缓存，兼顾高频 `onAccessibilityEvent` 0ms 判定性能与安装/更新应用后的动态刷新。
 */
object OemLauncherResolver {

    /** 动态 HOME 包名查询缓存有效期（毫秒）。 */
    internal const val CACHE_TTL_MS = 30_000L

    /** 比亚迪定制桌面专属 Intent Category。 */
    const val CATEGORY_BYD_HOME_ONLY = "android.intent.category.HOME_ONLY"

    /** 显式排除的非原车桌面包名集合（防自我回环与系统设置 FallbackHome 误判）。 */
    private val EXCLUDED_PACKAGES: Set<String> = setOf(
        "cc.dicore.caros",
        "com.xiaodi.caros",
        "com.android.settings"
    )

    /** 比亚迪全系车机已知原车桌面包名前缀族。 */
    private val KNOWN_BYD_LAUNCHER_PREFIXES: Array<String> = arrayOf(
        "com.byd.launcher",
        "com.byd.carlauncher",
        "com.byd.dilink.launcher"
    )

    private val cacheLock = Any()
    private var cachedDynamicPackages: Set<String> = emptySet()
    private var cacheExpireAtMs: Long = 0L

    /** 可注入单调时钟（供 L3 单元测试验证 TTL 缓存刷新）。 */
    internal var clockMsProvider: () -> Long = { SystemClock.uptimeMillis() }

    /** 可选系统默认 HOME 判定覆写（供双 Flavor L3 单元测试在 `bydDirect` 与 `standardLauncher` 下确定性模拟默认桌面归属）。 */
    @Volatile
    internal var selfDefaultHomeOverrideForTest: Boolean? = null

    /** 主动失效动态桌面包名缓存（供包变更广播或单元测试重置调用）。 */
    fun invalidateCache() {
        synchronized(cacheLock) {
            cachedDynamicPackages = emptySet()
            cacheExpireAtMs = 0L
        }
    }

    /** 重置解析器静态测试状态。 */
    internal fun resetForTest() {
        clockMsProvider = { SystemClock.uptimeMillis() }
        selfDefaultHomeOverrideForTest = null
        invalidateCache()
    }

    /**
     * 判断指定包名是否命中比亚迪已知桌面包名族或 Android AOSP Launcher3。
     */
    fun matchesKnownOemLauncherFamily(pkg: String): Boolean {
        val clean = pkg.trim()
        if (clean.isEmpty()) return false
        val low = clean.lowercase(Locale.ROOT)
        if (low in EXCLUDED_PACKAGES) return false
        if (low == "com.android.launcher3") return true
        return KNOWN_BYD_LAUNCHER_PREFIXES.any { prefix ->
            low == prefix || low.startsWith("$prefix.") || low.startsWith(prefix)
        }
    }

    /**
     * 判断当前宿主包（`cc.dicore.caros`）是否已被用户在 Android 系统中正式设为默认 `HOME` 主屏幕应用。
     */
    fun isSelfCurrentDefaultHome(context: Context?): Boolean {
        selfDefaultHomeOverrideForTest?.let { return it }
        val ctx = context ?: return false
        val selfPkg = ctx.packageName?.trim().orEmpty()
        if (selfPkg.isEmpty()) return false
        val pm = ctx.packageManager
        if (pm != null) {
            val probe = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = runCatching {
                pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
            }.getOrNull()
            val curHomePkg = resolved?.activityInfo?.packageName?.trim().orEmpty()
            if (curHomePkg == selfPkg) {
                return true
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = runCatching { ctx.getSystemService(RoleManager::class.java) }.getOrNull()
            if (rm != null && runCatching { rm.isRoleHeld(RoleManager.ROLE_HOME) }.getOrDefault(false)) {
                return true
            }
        }
        return false
    }

    /**
     * 判断目标包名是否属于实车原车系统桌面（静态比亚迪桌面族 + 动态 `CATEGORY_HOME` / `HOME_ONLY` 联合判定）。
     */
    fun isOemLauncherPackage(context: Context?, rawPkg: String?): Boolean {
        val clean = rawPkg?.trim().orEmpty()
        if (clean.isEmpty()) return false
        val selfPkg = context?.packageName?.trim().orEmpty()
        if (clean == selfPkg || clean.lowercase(Locale.ROOT) in EXCLUDED_PACKAGES) {
            return false
        }
        if (matchesKnownOemLauncherFamily(clean)) {
            return true
        }
        val dynamicSet = resolveDynamicHomePackages(context)
        return clean in dynamicSet
    }

    /**
     * 动态解析系统当前已安装的全部原车桌面包名集合（带 TTL 缓存）。
     */
    fun resolveDynamicHomePackages(context: Context?): Set<String> {
        val ctx = context ?: return emptySet()
        val now = clockMsProvider()
        synchronized(cacheLock) {
            if (now < cacheExpireAtMs && cachedDynamicPackages.isNotEmpty()) {
                return cachedDynamicPackages
            }
        }
        val pm = ctx.packageManager ?: return emptySet()
        val selfPkg = ctx.packageName?.trim().orEmpty()
        val discovered = LinkedHashSet<String>()

        for (category in arrayOf(Intent.CATEGORY_HOME, CATEGORY_BYD_HOME_ONLY)) {
            val probe = Intent(Intent.ACTION_MAIN).addCategory(category)
            val activities = runCatching { pm.queryIntentActivities(probe, 0) }.getOrNull().orEmpty()
            for (ri in activities) {
                val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
                if (pkg.isEmpty() || pkg == selfPkg || pkg.lowercase(Locale.ROOT) in EXCLUDED_PACKAGES) {
                    continue
                }
                discovered.add(pkg)
            }
            val defaultRi = runCatching {
                pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
            }.getOrNull()
            val defPkg = defaultRi?.activityInfo?.packageName?.trim().orEmpty()
            if (defPkg.isNotEmpty() && defPkg != selfPkg && defPkg.lowercase(Locale.ROOT) !in EXCLUDED_PACKAGES) {
                discovered.add(defPkg)
            }
        }

        val snapshot = discovered.toSet()
        synchronized(cacheLock) {
            cachedDynamicPackages = snapshot
            cacheExpireAtMs = now + CACHE_TTL_MS
        }
        return snapshot
    }

    /**
     * 生成用于「返回原车桌面」按优先级排序的候选原车桌面包名列表（确保在 `com.byd.carlauncher` / `com.byd.dilink.launcher` 等车型上同样精准直达）。
     */
    fun resolveOrderedLauncherCandidates(context: Context, preferBydFirst: Boolean): List<String> {
        val selfPkg = context.packageName.trim()
        val dynamic = resolveDynamicHomePackages(context)
        val bydDynamic = dynamic.filter { it.lowercase(Locale.ROOT).contains("byd") }
        val otherDynamic = dynamic.filterNot { it.lowercase(Locale.ROOT).contains("byd") }
        val ordered = LinkedHashSet<String>()
        if (preferBydFirst) {
            ordered.addAll(bydDynamic)
            ordered.add("com.byd.launcher")
            ordered.add("com.byd.carlauncher")
            ordered.add("com.byd.dilink.launcher")
            ordered.addAll(otherDynamic)
            ordered.add("com.android.launcher3")
        } else {
            ordered.addAll(otherDynamic)
            ordered.add("com.android.launcher3")
            ordered.addAll(bydDynamic)
            ordered.add("com.byd.launcher")
            ordered.add("com.byd.carlauncher")
            ordered.add("com.byd.dilink.launcher")
        }
        ordered.remove(selfPkg)
        EXCLUDED_PACKAGES.forEach { ordered.remove(it) }
        return ordered.toList()
    }
}
