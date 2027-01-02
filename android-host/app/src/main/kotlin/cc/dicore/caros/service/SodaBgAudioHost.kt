package cc.dicore.caros.service

import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.provider.MediaStore
import android.view.Surface
import cc.dicore.caros.pip.MapPackageCatalog
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import java.util.concurrent.ConcurrentHashMap

/**
 * 车载音乐纯后台零跳转唤醒第三层：`UID 2000` 离屏微缩虚拟屏（`DiCoreBgAudioHost`，`64x64` / `160 dpi`）静默冷启动宿主。
 *
 * 架构设计要点：
 * 1. 针对手机版汽水音乐（`com.luna.music`）等未导出 `MediaBrowserService`、仅在主 `Activity.onCreate` 中初始化音频播放引擎的应用，
 *    懒加载创建全局唯一的 `64x64` 离屏 `VirtualDisplay`（底层绑定离屏 `SurfaceTexture(0)` + `Surface`，不挂载任何屏幕可见 View），
 *    通过 `UID 2000` 执行 `am start --display <bgDisplayId> --activity-no-animation` 静默拉起，主屏 `Display 0` 100% 零跳转、零闪烁；
 * 2. 在整个宿主会话播放期间保持该 `64x64` 离屏虚拟屏常驻复用，仅在宿主最终销毁或 `resetForTest()` 时释放，
 *    严防 Android 10 `onDisplayRemoved` 将存活的音乐 Task 自动回迁并跳到主屏 `Display 0`；
 * 3. 记录曾在离屏虚拟屏启动的音乐包集合 `bgHostedMusicPackages`，当车主主动点击黑胶封面或应用抽屉图标打开音乐界面时，
 *    协同 [cc.dicore.caros.bridge.AppCatalogHelper.launchApp] 通过 `--display 0` 将其平滑迁回主屏全屏展示。
 */
internal object SodaBgAudioHost {

    /** 离屏微缩音频宿主虚拟屏固定名称。 */
    const val BG_DISPLAY_NAME: String = "DiCoreBgAudioHost"
    const val BG_DISPLAY_WIDTH_PX: Int = 64
    const val BG_DISPLAY_HEIGHT_PX: Int = 64
    const val BG_DISPLAY_DENSITY_DPI: Int = 160

    /** 受管的离屏 `VirtualDisplay` 抽象句柄（兼容真实 `DisplayManager` 与 L3 单测虚拟显示桩）。 */
    internal interface ManagedBgDisplay {
        val displayId: Int
        fun release()
    }

    private val lock = Any()
    private val bgHostedMusicPackages: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private var bgSurfaceTexture: SurfaceTexture? = null
    private var bgSurface: Surface? = null
    private var bgVirtualDisplay: ManagedBgDisplay? = null

    /** 可选测试桩：供 L3 单元测试按需指定离屏虚拟屏 `displayId`。 */
    @Volatile
    internal var displayFactoryForTest: ((Context, Surface) -> ManagedBgDisplay?)? = null

    /** 累计分配 `DiCoreBgAudioHost` 离屏虚拟屏的次数（供 L3 单测验证常驻复用不重复创建）。 */
    @Volatile
    internal var displayCreateCountForTest: Int = 0
        private set

    /** 查询指定音乐包当前是否驻留在 `DiCoreBgAudioHost` 离屏虚拟屏上。 */
    fun isHostedOnBackgroundDisplay(rawPkg: String): Boolean {
        val clean = rawPkg.trim()
        return clean.isNotEmpty() && bgHostedMusicPackages.contains(clean)
    }

    /** 将指定音乐包移出离屏驻留集合（用户主动将其迁回主屏 `Display 0` 后调用）。 */
    fun clearHostedOnBackgroundDisplay(rawPkg: String) {
        val clean = rawPkg.trim()
        if (clean.isNotEmpty()) {
            bgHostedMusicPackages.remove(clean)
        }
    }

    /** 查询当前活跃离屏虚拟屏的 `displayId`（尚未创建时返回 `-1`）。 */
    fun activeBackgroundDisplayId(): Int = synchronized(lock) {
        bgVirtualDisplay?.displayId ?: -1
    }

    /**
     * 懒加载创建或复用全局唯一的 `64x64` `DiCoreBgAudioHost` 离屏 `VirtualDisplay`，返回有效 `displayId`（`> 0`）。
     */
    fun ensureOffscreenDisplayId(context: Context): Int = synchronized(lock) {
        val existing = bgVirtualDisplay
        if (existing != null && existing.displayId > 0) {
            return existing.displayId
        }
        releaseDisplayLocked()

        val appCtx = context.applicationContext ?: context
        val tex = try {
            SurfaceTexture(0).apply {
                setDefaultBufferSize(BG_DISPLAY_WIDTH_PX, BG_DISPLAY_HEIGHT_PX)
            }
        } catch (_: Throwable) {
            return -1
        }
        val surface = try {
            Surface(tex)
        } catch (_: Throwable) {
            runCatching { tex.release() }
            return -1
        }

        val created = try {
            val customFactory = displayFactoryForTest
            if (customFactory != null) {
                customFactory.invoke(appCtx, surface)
            } else {
                val dm = appCtx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                val vd = dm?.createVirtualDisplay(
                    BG_DISPLAY_NAME,
                    BG_DISPLAY_WIDTH_PX,
                    BG_DISPLAY_HEIGHT_PX,
                    BG_DISPLAY_DENSITY_DPI,
                    surface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                )
                if (vd != null) {
                    object : ManagedBgDisplay {
                        override val displayId: Int
                            get() = vd.display?.displayId ?: -1

                        override fun release() {
                            vd.release()
                        }
                    }
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        }

        if (created == null || created.displayId <= 0) {
            runCatching { created?.release() }
            runCatching { surface.release() }
            runCatching { tex.release() }
            return -1
        }

        bgSurfaceTexture = tex
        bgSurface = surface
        bgVirtualDisplay = created
        displayCreateCountForTest++
        return created.displayId
    }

    /**
     * 构造在离屏虚拟屏 `<bgDisplayId>` 静默赋权后台运行并拉起目标音乐主入口的 `UID 2000` Shell 命令。
     */
    internal fun buildOffscreenLaunchCommand(
        bgDisplayId: Int,
        targetPkg: String,
        launchComp: ComponentName
    ): String? {
        val cleanPkg = targetPkg.trim()
        if (bgDisplayId <= 0 ||
            !PipDisplayHost.isSafeShellPackageName(cleanPkg) ||
            !PipDisplayHost.isSafeShellPackageName(launchComp.packageName) ||
            !PipDisplayHost.isSafeShellComponentClass(launchComp.className)
        ) {
            return null
        }
        return "appops set $cleanPkg RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true; " +
            "appops set $cleanPkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true; " +
            "am start --display $bgDisplayId --activity-no-animation -n ${launchComp.packageName}/${launchComp.className}"
    }

    /**
     * 构造在离屏虚拟屏 `<bgDisplayId>` 静默执行 `MEDIA_PLAY_FROM_SEARCH` 搜索点歌 Activity 的 `UID 2000` Shell 命令。
     */
    internal fun buildOffscreenSearchLaunchCommand(
        bgDisplayId: Int,
        targetPkg: String,
        searchComp: ComponentName,
        searchPhrase: String,
        extras: Bundle?
    ): String? {
        val cleanPkg = targetPkg.trim()
        if (bgDisplayId <= 0 ||
            !PipDisplayHost.isSafeShellPackageName(cleanPkg) ||
            !PipDisplayHost.isSafeShellPackageName(searchComp.packageName) ||
            !PipDisplayHost.isSafeShellComponentClass(searchComp.className)
        ) {
            return null
        }
        val escapedQuery = escapeSingleQuotedShellArg(searchPhrase) ?: return null
        val sb = StringBuilder()
        sb.append("appops set ").append(cleanPkg).append(" RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true; ")
        sb.append("appops set ").append(cleanPkg).append(" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true; ")
        sb.append("am start --display ").append(bgDisplayId)
            .append(" --activity-no-animation -a ").append(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .append(" -n ").append(searchComp.packageName).append('/').append(searchComp.className)
            .append(" --es ").append(SearchManager.QUERY).append(" '").append(escapedQuery).append('\'')

        extras?.getString(MediaStore.EXTRA_MEDIA_FOCUS)
            ?.takeIf { it.isNotBlank() }
            ?.let { escapeSingleQuotedShellArg(it) }
            ?.let { sb.append(" --es ").append(MediaStore.EXTRA_MEDIA_FOCUS).append(" '").append(it).append('\'') }

        extras?.getString(MediaStore.EXTRA_MEDIA_TITLE)
            ?.takeIf { it.isNotBlank() }
            ?.let { escapeSingleQuotedShellArg(it) }
            ?.let { sb.append(" --es ").append(MediaStore.EXTRA_MEDIA_TITLE).append(" '").append(it).append('\'') }

        extras?.getString(MediaStore.EXTRA_MEDIA_ARTIST)
            ?.takeIf { it.isNotBlank() }
            ?.let { escapeSingleQuotedShellArg(it) }
            ?.let { sb.append(" --es ").append(MediaStore.EXTRA_MEDIA_ARTIST).append(" '").append(it).append('\'') }

        return sb.toString()
    }

    /**
     * 构造将此前驻留在离屏虚拟屏的音乐应用平滑迁回主屏 `Display 0` 全屏展示的 `UID 2000` Shell 命令。
     */
    internal fun buildMoveToMainDisplayCommand(launchComp: ComponentName): String? {
        if (!PipDisplayHost.isSafeShellPackageName(launchComp.packageName) ||
            !PipDisplayHost.isSafeShellComponentClass(launchComp.className)
        ) {
            return null
        }
        return "am start --display 0 --activity-clear-top --activity-new-task -n ${launchComp.packageName}/${launchComp.className}"
    }

    private fun escapeSingleQuotedShellArg(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.length > 512) return null
        if (trimmed.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
        return trimmed.replace("'", "'\\''")
    }

    /**
     * 在后台工作线程通过 `UID 2000` 将目标音乐应用静默投射至 `64x64` `DiCoreBgAudioHost` 离屏虚拟屏（主屏 0 跳转）。
     */
    fun launchPackageOnOffscreenDisplay(
        context: Context,
        targetPkg: String,
        searchPhrase: String? = null,
        searchExtras: Bundle? = null
    ): Boolean {
        val cleanPkg = targetPkg.trim()
        if (cleanPkg.isEmpty()) return false
        if (!Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = true)) return false

        val pm = context.packageManager ?: return false
        val searchComp = if (!searchPhrase.isNullOrBlank()) {
            val searchProbe = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                setPackage(cleanPkg)
                if (searchExtras != null) putExtras(searchExtras)
            }
            runCatching {
                pm.resolveActivity(searchProbe, 0)?.activityInfo?.let { ai ->
                    if (!ai.packageName.isNullOrBlank() && !ai.name.isNullOrBlank()) {
                        ComponentName(ai.packageName, ai.name)
                    } else null
                }
            }.getOrNull()
        } else {
            null
        }

        val launchComp = resolveMainLaunchComponent(pm, cleanPkg)
        if (searchComp == null && launchComp == null) return false

        val bgDisplayId = ensureOffscreenDisplayId(context)
        if (bgDisplayId <= 0) return false

        val cmd = if (searchComp != null && !searchPhrase.isNullOrBlank()) {
            buildOffscreenSearchLaunchCommand(bgDisplayId, cleanPkg, searchComp, searchPhrase, searchExtras)
                ?: launchComp?.let { buildOffscreenLaunchCommand(bgDisplayId, cleanPkg, it) }
        } else {
            launchComp?.let { buildOffscreenLaunchCommand(bgDisplayId, cleanPkg, it) }
        } ?: return false

        val wasAlreadyHosted = bgHostedMusicPackages.contains(cleanPkg)
        bgHostedMusicPackages.add(cleanPkg)
        val res = Uid2000PrivilegeEngine.execPrivilegedCommand(
            cmd = cmd,
            timeoutMs = 3_500,
            allowAdbEnroll = false
        )
        val ok = res.optBoolean("ok", false)
        if (!ok && !wasAlreadyHosted) {
            bgHostedMusicPackages.remove(cleanPkg)
        }
        return ok
    }

    internal fun resolveMainLaunchComponent(
        pm: android.content.pm.PackageManager?,
        rawPkg: String
    ): ComponentName? {
        if (pm == null) return null
        val launch = MapPackageCatalog.resolveLaunchIntent(pm, rawPkg.trim()) ?: return null
        launch.component?.let { comp ->
            if (comp.packageName.isNotBlank() && comp.className.isNotBlank()) return comp
        }
        return runCatching {
            pm.resolveActivity(launch, 0)?.activityInfo?.let { ai ->
                if (!ai.packageName.isNullOrBlank() && !ai.name.isNullOrBlank()) {
                    ComponentName(ai.packageName, ai.name)
                } else null
            }
        }.getOrNull()
    }

    /** 释放常驻离屏虚拟屏与底层离屏 `Surface`/`SurfaceTexture`（仅在宿主彻底销毁或测试清理时调用）。 */
    fun releaseAll() {
        bgHostedMusicPackages.clear()
        synchronized(lock) {
            releaseDisplayLocked()
        }
    }

    private fun releaseDisplayLocked() {
        val vd = bgVirtualDisplay
        val surf = bgSurface
        val tex = bgSurfaceTexture
        bgVirtualDisplay = null
        bgSurface = null
        bgSurfaceTexture = null
        runCatching { vd?.release() }
        runCatching { surf?.release() }
        runCatching { tex?.release() }
    }

    internal fun resetForTest() {
        releaseAll()
        displayFactoryForTest = null
        displayCreateCountForTest = 0
    }
}
