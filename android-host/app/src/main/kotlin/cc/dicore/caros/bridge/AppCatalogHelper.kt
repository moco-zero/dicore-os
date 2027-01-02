package cc.dicore.caros.bridge

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Base64
import android.view.Display
import cc.dicore.caros.MainActivity
import cc.dicore.caros.pip.MapPackageCatalog
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.service.CarAccessibilityService
import cc.dicore.caros.service.SodaBgAudioHost
import cc.dicore.caros.service.SodaMusicController
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 车机已安装应用列表检索、双高德/多地图家族智能区分标注、`64x64` PNG Base64 图标有界缓存与应用安全拉起辅助器。
 *
 * 100% 对齐原版 `core-virtual-navbar`（「全部应用」抽屉）与 `core-settings-studio`（「常用应用」）
 * 对 `{name, pkg, icon: "data:image/png;base64,...", mapType?}` 的数据结构契约。
 */
object AppCatalogHelper {

    private const val ICON_SIZE_PX = 64
    /** 图标 Base64 内存缓存最大容量上限（超出 96 项自动按 LRU 淘汰最久未访问项，防止大量装机应用撑爆堆内存）。 */
    internal const val MAX_ICON_CACHE_ENTRIES = 96

    private val iconCacheLock = Any()
    private val appLaunchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dicore-app-launch-uid2000").apply { isDaemon = true }
    }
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
     * 枚举所有包含启动入口（含无 `CATEGORY_LAUNCHER` 的比亚迪原车预装高德）的已安装应用，
     * 附带 `64x64` PNG Base64 `icon` 与可选规范化 `mapType`（`"amap"` | `"baidu"`）字段。
     */
    fun listInstalledAppsJson(context: Context, keyword: String): String {
        val pm = context.packageManager ?: return "[]"
        val kw = keyword.trim().lowercase()
        val installedMapPkgs = MapPackageCatalog.listInstalledMapPackages(pm)
        val seen = LinkedHashSet<String>()
        val result = JSONArray()

        // 1. 优先扫描 PackageManager.getInstalledApplications（覆盖标准启动应用、无 LAUNCHER 的预装地图及深度改名共存版）
        val installedApps = runCatching { pm.getInstalledApplications(0) }.getOrNull().orEmpty()
        for (ai in installedApps) {
            val pkg = ai.packageName ?: continue
            val rawLabel = MapPackageCatalog.resolveInstalledAppLabelOrNull(pm, ai).orEmpty()
            val mapType = MapPackageCatalog.classifyInstalledPackage(pm, pkg, rawLabel)
            val launchable = pm.getLaunchIntentForPackage(pkg) != null ||
                (mapType != null && MapPackageCatalog.resolveLaunchIntent(pm, pkg) != null)
            if (!launchable) continue
            if (!seen.add(pkg)) continue
            appendAppEntryIfMatched(pm, ai, pkg, mapType, installedMapPkgs, null, kw, result)
        }

        // 2. 扫描 CATEGORY_LAUNCHER 以及预装地图常用的 CAR_MODE / DEFAULT 入口（覆盖定制 ROM 与 Robolectric 测试桩）
        val scanCategories = arrayOf(
            Intent.CATEGORY_LAUNCHER,
            Intent.CATEGORY_CAR_MODE,
            Intent.CATEGORY_DEFAULT
        )
        for (cat in scanCategories) {
            val probe = Intent(Intent.ACTION_MAIN).addCategory(cat)
            val activities = runCatching { pm.queryIntentActivities(probe, 0) }.getOrNull().orEmpty()
            for (ri in activities) {
                val ai = ri.activityInfo?.applicationInfo
                val pkg = ri.activityInfo?.packageName ?: ai?.packageName ?: continue
                val labelOverride = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull()
                val rawLabel = labelOverride.takeUnless { it.isNullOrEmpty() }
                    ?: ai?.let { runCatching { pm.getApplicationLabel(it).toString().trim() }.getOrNull() }
                    ?: pkg
                val mapType = MapPackageCatalog.classifyInstalledPackage(pm, pkg, rawLabel)
                // 非 LAUNCHER 类别仅兜底补充地图家族应用，避免将系统内部普通 DEFAULT Activity 误混入应用抽屉
                if (cat != Intent.CATEGORY_LAUNCHER && mapType == null) continue
                if (!seen.add(pkg)) continue
                val iconDrawable = runCatching { ri.loadIcon(pm) }.getOrNull()
                    ?: ai?.let { runCatching { pm.getApplicationIcon(it) }.getOrNull() }
                val displayLabel = if (mapType != null) {
                    MapPackageCatalog.formatDistinguishedMapLabel(pm, pkg, rawLabel, installedMapPkgs)
                } else {
                    rawLabel
                }
                if (kw.isNotEmpty() && !displayLabel.lowercase().contains(kw) && !pkg.lowercase().contains(kw)) {
                    continue
                }
                val iconData = getCachedIcon(pkg) ?: renderDrawableToBase64Png(pkg, iconDrawable)
                val entry = JSONObject()
                    .put("name", displayLabel)
                    .put("pkg", pkg)
                    .put("icon", iconData)
                    .put("versionName", MapPackageCatalog.resolveInstalledVersionName(pm, pkg))
                    .put("isSystemApp", MapPackageCatalog.isSystemPreinstalledApp(pm, pkg))
                if (mapType != null) {
                    entry.put("mapType", mapType)
                }
                result.put(entry)
            }
        }
        return result.toString()
    }

    private fun appendAppEntryIfMatched(
        pm: PackageManager,
        ai: ApplicationInfo,
        pkg: String,
        mapType: String?,
        installedMapPkgs: Set<String>,
        fallbackDrawable: Drawable?,
        kw: String,
        out: JSONArray
    ) {
        val rawLabel = runCatching { pm.getApplicationLabel(ai).toString().trim() }.getOrNull()
            .takeUnless { it.isNullOrEmpty() } ?: pkg
        val displayLabel = if (mapType != null) {
            MapPackageCatalog.formatDistinguishedMapLabel(pm, pkg, rawLabel, installedMapPkgs)
        } else {
            rawLabel
        }
        if (kw.isNotEmpty() && !displayLabel.lowercase().contains(kw) && !pkg.lowercase().contains(kw)) {
            return
        }
        val icon = getCachedIcon(pkg) ?: run {
            val drawable = runCatching { pm.getApplicationIcon(ai) }.getOrNull() ?: fallbackDrawable
            renderDrawableToBase64Png(pkg, drawable)
        }
        val entry = JSONObject()
            .put("name", displayLabel)
            .put("pkg", pkg)
            .put("icon", icon)
            .put("versionName", MapPackageCatalog.resolveInstalledVersionName(pm, pkg))
            .put("isSystemApp", MapPackageCatalog.isSystemPreinstalledApp(pm, pkg))
        if (mapType != null) {
            entry.put("mapType", mapType)
        }
        out.put(entry)
    }

    /**
     * 强制在车机主显示屏（全屏模式，不嵌入画中画）直接拉起指定包名应用（供设置页与桌面选包浮层「全屏打开」按钮调用）。
     */
    fun launchAppFullscreen(context: Context, pipHost: PipDisplayHost?, rawPkg: String): Boolean {
        val cleanPkg = rawPkg.trim()
        if (cleanPkg.isEmpty() || cleanPkg == context.packageName) return false
        if (pipHost != null && pipHost.expandPackageFullscreen(cleanPkg).optBoolean("ok", false)) {
            return true
        }
        val pm = context.packageManager ?: return false
        val resolvedIntent = MapPackageCatalog.resolveLaunchIntent(pm, cleanPkg) ?: return false
        return launchAppOnMainDisplay(context, pm, cleanPkg, resolvedIntent)
    }

    /**
     * 按包名或应用名称安全启动目标应用（全系高德/百度地图优先投射入画中画虚拟屏，对应 `CarOSNative.launchApp`）：
     * 1. 若目标音乐应用此前曾在离屏微缩虚拟屏 `DiCoreBgAudioHost` 中静默冷启动过，优先通过 `UID 2000` `--display 0`
     *    或 `ActivityOptions.setLaunchDisplayId(Display.DEFAULT_DISPLAY)` 将其平滑迁回主屏 `Display 0` 全屏展示并移出离屏驻留表；
     * 2. 普通应用启动优先使用当前前台 `MainActivity.getActiveActivity()?.startActivity(resolvedIntent, opts)`
     *    （消除 DiLink 4.0 拦截后台无障碍 `Service.startActivity` 静默失败隐患），仅在宿主不在前台时回退无障碍与 `Context`。
     */
    fun launchApp(context: Context, pipHost: PipDisplayHost?, nameOrPkg: String): Boolean {
        val target = nameOrPkg.trim()
        if (target.isEmpty()) return false

        val pm = context.packageManager
        val directLabel = MapPackageCatalog.resolveInstalledAppLabelOrNull(pm, target)
        if (MapPackageCatalog.isMapPackage(target, directLabel, pm)) {
            if (pipHost != null && pipHost.openAppInPip(target).optBoolean("ok", false)) {
                return true
            }
        }

        if (pm == null) return false
        var resolvedPkg = target
        var intent = MapPackageCatalog.resolveLaunchIntent(pm, target)
        if (intent == null) {
            val matches = JSONArray(listInstalledAppsJson(context, target))
            if (matches.length() > 0) {
                val matchedObj = matches.optJSONObject(0)
                val matchedPkg = matchedObj?.optString("pkg", "").orEmpty()
                val matchedName = matchedObj?.optString("name", "").orEmpty()
                if (matchedPkg.isNotEmpty()) {
                    if (MapPackageCatalog.isMapPackage(matchedPkg, matchedName, pm) &&
                        pipHost != null &&
                        pipHost.openAppInPip(matchedPkg).optBoolean("ok", false)
                    ) {
                        return true
                    }
                    resolvedPkg = matchedPkg
                    intent = MapPackageCatalog.resolveLaunchIntent(pm, matchedPkg)
                }
            }
        }
        val resolvedIntent = intent ?: return false
        resolvedIntent.component?.packageName?.takeIf { it.isNotBlank() }?.let { compPkg ->
            resolvedPkg = compPkg
        }
        return launchAppOnMainDisplay(context, pm, resolvedPkg, resolvedIntent)
    }

    private fun launchAppOnMainDisplay(
        context: Context,
        pm: PackageManager,
        resolvedPkg: String,
        resolvedIntent: Intent
    ): Boolean {
        val mainDisplayOpts = buildMainDisplayOptionsBundle()

        // 协同分支：若目标包此前在离屏微缩虚拟屏 DiCoreBgAudioHost 上静默冷启动过，显式将其迁回主屏 Display 0 全屏展示
        if (SodaMusicController.isHostedOnBackgroundDisplay(resolvedPkg)) {
            val launchComp = resolvedIntent.component
                ?.takeIf { it.packageName.isNotBlank() && it.className.isNotBlank() }
                ?: SodaBgAudioHost.resolveMainLaunchComponent(pm, resolvedPkg)
            val moveCmd = launchComp?.let { SodaBgAudioHost.buildMoveToMainDisplayCommand(it) }
            if (moveCmd != null && Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = false)) {
                if (execUid2000MoveToMainDisplayBounded(moveCmd)) {
                    SodaMusicController.clearHostedOnBackgroundDisplay(resolvedPkg)
                    return true
                }
            }
            resolvedIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val movedByIntent = startActivityPrioritizingForegroundHost(context, resolvedIntent, mainDisplayOpts)
            if (movedByIntent) {
                SodaMusicController.clearHostedOnBackgroundDisplay(resolvedPkg)
            }
            return movedByIntent
        }

        resolvedIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return startActivityPrioritizingForegroundHost(context, resolvedIntent, mainDisplayOpts)
    }

    private fun buildMainDisplayOptionsBundle(): Bundle? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
            }.getOrNull()
        } else {
            null
        }

    private fun execUid2000MoveToMainDisplayBounded(moveCmd: String): Boolean {
        val callDirect = ShizukuPrivilegeClient.syncWorkerForTest ||
            Uid2000PrivilegeEngine.testOverride != null ||
            Looper.myLooper() != Looper.getMainLooper()
        return if (callDirect) {
            Uid2000PrivilegeEngine.execPrivilegedCommand(
                cmd = moveCmd,
                timeoutMs = 2_500,
                allowAdbEnroll = false
            ).optBoolean("ok", false)
        } else {
            runCatching {
                appLaunchExecutor.submit(Callable {
                    Uid2000PrivilegeEngine.execPrivilegedCommand(
                        cmd = moveCmd,
                        timeoutMs = 2_500,
                        allowAdbEnroll = false
                    ).optBoolean("ok", false)
                }).get(2_600L, TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
        }
    }

    /**
     * 主屏 `Display 0` 应用启动顺序：
     * 1. 当迪核宿主处于前台可见态（`MainActivity.isCurrentlyResumed()`）时，优先使用前台 `MainActivity.getActiveActivity()?.startActivity(intent, opts)`
     *    直接关联拉起（彻底规避 DiLink 4.0 静默拦截后台 `AccessibilityService.startActivity` 的隐患）；
     * 2. 仅当宿主不在前台时才回退 `CarAccessibilityService.launchActivitySafe` 与 `Context.startActivity`。
     */
    private fun startActivityPrioritizingForegroundHost(
        context: Context,
        resolvedIntent: Intent,
        opts: Bundle?
    ): Boolean {
        val fgActivity = if (MainActivity.isCurrentlyResumed()) {
            MainActivity.getActiveActivity()?.takeIf { !it.isFinishing }
        } else {
            null
        }
        if (fgActivity != null) {
            val startedFromFg = if (opts != null) {
                runCatching {
                    fgActivity.startActivity(resolvedIntent, opts)
                    true
                }.getOrElse {
                    runCatching {
                        fgActivity.startActivity(resolvedIntent)
                        true
                    }.getOrDefault(false)
                }
            } else {
                runCatching {
                    fgActivity.startActivity(resolvedIntent)
                    true
                }.getOrDefault(false)
            }
            if (startedFromFg) return true
        }

        if (CarAccessibilityService.launchActivitySafe(resolvedIntent)) return true

        // 兜底：若宿主 Activity 实例存活但尚未进入 resumed（如无头单测态），或仅持有 Application Context
        val nonResumedAct = MainActivity.getActiveActivity()?.takeIf { !it.isFinishing && it !== fgActivity }
        if (nonResumedAct != null) {
            val started = runCatching {
                if (opts != null) nonResumedAct.startActivity(resolvedIntent, opts)
                else nonResumedAct.startActivity(resolvedIntent)
                true
            }.getOrDefault(false)
            if (started) return true
        }

        return if (opts != null) {
            runCatching {
                context.startActivity(resolvedIntent, opts)
                true
            }.getOrElse {
                runCatching {
                    context.startActivity(resolvedIntent)
                    true
                }.getOrDefault(false)
            }
        } else {
            runCatching {
                context.startActivity(resolvedIntent)
                true
            }.getOrDefault(false)
        }
    }
}
