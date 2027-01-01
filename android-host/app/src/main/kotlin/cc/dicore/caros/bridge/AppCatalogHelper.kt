package cc.dicore.caros.bridge

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.util.Base64
import cc.dicore.caros.pip.PipCompatibilityPolicy
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.service.CarAccessibilityService
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * 车机已安装应用列表检索、`64x64` PNG Base64 图标有界缓存与应用安全拉起辅助器。
 *
 * 100% 对齐原版 `core-virtual-navbar`（「全部应用」抽屉）与 `core-settings-studio`（「常用应用」）
 * 对 `{name, pkg, icon: "data:image/png;base64,..."}` 的数据结构契约。
 */
object AppCatalogHelper {

    private const val ICON_SIZE_PX = 64
    /** 图标 Base64 内存缓存最大容量上限（超出 96 项自动按 LRU 淘汰最久未访问项，防止大量装机应用撑爆堆内存）。 */
    internal const val MAX_ICON_CACHE_ENTRIES = 96

    private val iconCacheLock = Any()
    private val appIconCache = object : LinkedHashMap<String, String>(96, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_ICON_CACHE_ENTRIES
    }

    /** 清空应用图标内存缓存（供单测或包变更刷新使用）。 */
    fun clearIconCache() {
        synchronized(iconCacheLock) {
            appIconCache.clear()
        }
    }

    /** 返回当前内存缓存中的应用图标条目数量（供 L3 容量边界单元测试断言）。 */
    internal fun cachedIconCount(): Int = synchronized(iconCacheLock) { appIconCache.size }

    private fun getCachedIcon(pkg: String): String? = synchronized(iconCacheLock) { appIconCache[pkg] }

    private fun putCachedIcon(pkg: String, dataUrl: String) {
        synchronized(iconCacheLock) {
            appIconCache[pkg] = dataUrl
        }
    }

    /**
     * 将应用 `Drawable` 图标渲染为 `64x64` PNG 并编码为 `data:image/png;base64,...` Data URL（按包名有界 LRU 缓存）。
     */
    fun renderDrawableToBase64Png(pkg: String, drawable: Drawable?): String {
        if (pkg.isBlank() || drawable == null) return ""
        getCachedIcon(pkg)?.let { return it }

        var bitmap: Bitmap? = null
        return try {
            val bmp = Bitmap.createBitmap(ICON_SIZE_PX, ICON_SIZE_PX, Bitmap.Config.ARGB_8888)
            bitmap = bmp
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, ICON_SIZE_PX, ICON_SIZE_PX)
            drawable.draw(canvas)
            val baos = ByteArrayOutputStream()
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)) return ""
            val encoded = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            if (encoded.isNullOrEmpty()) return ""
            val dataUrl = "data:image/png;base64,$encoded"
            putCachedIcon(pkg, dataUrl)
            dataUrl
        } catch (_: Throwable) {
            ""
        } finally {
            runCatching { bitmap?.recycle() }
        }
    }

    /**
     * 枚举所有包含启动入口的已安装应用并附带 `64x64` PNG Base64 `icon` 字段（对应 `CarOSNative.listApps`）。
     */
    fun listInstalledAppsJson(context: Context, keyword: String): String {
        val pm = context.packageManager ?: return "[]"
        val kw = keyword.trim().lowercase()
        val seen = LinkedHashSet<String>()
        val result = JSONArray()

        // 1. 优先扫描 PackageManager.getInstalledApplications（对齐原版 ShellShizukuBridge.listInstalledApps）
        val installedApps = runCatching { pm.getInstalledApplications(0) }.getOrNull().orEmpty()
        for (ai in installedApps) {
            val pkg = ai.packageName ?: continue
            if (pm.getLaunchIntentForPackage(pkg) == null) continue
            if (!seen.add(pkg)) continue
            appendAppEntryIfMatched(pm, ai, pkg, null, kw, result)
        }

        // 2. 兼容补充通过 CATEGORY_LAUNCHER 注册的 Activity（覆盖定制 ROM 与 Robolectric ShadowPackageManager）
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching { pm.queryIntentActivities(launcherIntent, 0) }.getOrNull().orEmpty()
        for (ri in activities) {
            val ai = ri.activityInfo?.applicationInfo
            val pkg = ri.activityInfo?.packageName ?: ai?.packageName ?: continue
            if (!seen.add(pkg)) continue
            val labelOverride = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull()
            val iconDrawable = runCatching { ri.loadIcon(pm) }.getOrNull()
                ?: ai?.let { runCatching { pm.getApplicationIcon(it) }.getOrNull() }
            val label = labelOverride.takeUnless { it.isNullOrEmpty() }
                ?: ai?.let { runCatching { pm.getApplicationLabel(it).toString().trim() }.getOrNull() }
                ?: pkg
            if (kw.isNotEmpty() && !label.lowercase().contains(kw) && !pkg.lowercase().contains(kw)) {
                continue
            }
            val iconData = getCachedIcon(pkg) ?: renderDrawableToBase64Png(pkg, iconDrawable)
            result.put(
                JSONObject()
                    .put("name", label)
                    .put("pkg", pkg)
                    .put("icon", iconData)
            )
        }
        return result.toString()
    }

    private fun appendAppEntryIfMatched(
        pm: PackageManager,
        ai: ApplicationInfo,
        pkg: String,
        fallbackDrawable: Drawable?,
        kw: String,
        out: JSONArray
    ) {
        val label = runCatching { pm.getApplicationLabel(ai).toString().trim() }.getOrNull()
            .takeUnless { it.isNullOrEmpty() } ?: pkg
        if (kw.isNotEmpty() && !label.lowercase().contains(kw) && !pkg.lowercase().contains(kw)) {
            return
        }
        val icon = getCachedIcon(pkg) ?: run {
            val drawable = runCatching { pm.getApplicationIcon(ai) }.getOrNull() ?: fallbackDrawable
            renderDrawableToBase64Png(pkg, drawable)
        }
        out.put(
            JSONObject()
                .put("name", label)
                .put("pkg", pkg)
                .put("icon", icon)
        )
    }

    /**
     * 按包名或应用名称安全启动目标应用（高德/百度优先投射入画中画虚拟屏，对应 `CarOSNative.launchApp`）。
     */
    fun launchApp(context: Context, pipHost: PipDisplayHost?, nameOrPkg: String): Boolean {
        val target = nameOrPkg.trim()
        if (target.isEmpty()) return false

        if (target == PipCompatibilityPolicy.AMAP_AUTO_PACKAGE ||
            target == PipCompatibilityPolicy.BAIDU_NAVI_PACKAGE
        ) {
            if (pipHost != null && pipHost.openAppInPip(target).optBoolean("ok", false)) {
                return true
            }
        }

        val pm = context.packageManager ?: return false
        var intent = pm.getLaunchIntentForPackage(target)
        if (intent == null) {
            val matches = JSONArray(listInstalledAppsJson(context, target))
            if (matches.length() > 0) {
                val matchedPkg = matches.optJSONObject(0)?.optString("pkg", "").orEmpty()
                if (matchedPkg.isNotEmpty()) {
                    intent = pm.getLaunchIntentForPackage(matchedPkg)
                }
            }
        }
        val resolvedIntent = intent ?: return false
        resolvedIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (CarAccessibilityService.launchActivitySafe(resolvedIntent)) return true
        return runCatching {
            context.startActivity(resolvedIntent)
            true
        }.getOrDefault(false)
    }
}
