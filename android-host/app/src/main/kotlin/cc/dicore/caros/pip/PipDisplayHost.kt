package cc.dicore.caros.pip

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.ui.HoleRect
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * 抽象底层 `VirtualDisplay` 受管句柄，支持按需创建、尺寸调整与确定性释放核验。
 */
internal interface ManagedVirtualDisplay {
    val displayId: Int
    fun resize(widthPx: Int, heightPx: Int, densityDpi: Int)
    fun release()
}

private class SystemManagedVirtualDisplay(
    private val raw: VirtualDisplay
) : ManagedVirtualDisplay {
    override val displayId: Int
        get() = raw.display?.displayId ?: -1

    override fun resize(widthPx: Int, heightPx: Int, densityDpi: Int) {
        raw.resize(widthPx, heightPx, densityDpi)
    }

    override fun release() {
        raw.release()
    }
}

/**
 * Layer 0 底层导航虚拟屏画中画宿主容器（1:1 动态对齐前端 `#pip-hole` 物理像素矩形，按需懒创建/释放虚拟屏）。
 *
 * v0.2.5 双高德直投与全屏/回嵌增强：
 * 1. [openMapByType] 与 [navigateTo] 优先读取用户选定的 `apps.default.nav`，当包名已安装且归属对应地图家族时直接投射该包；
 *    若未保存或家族不匹配，则按「自装高德共存版 > 标准高德车机版 > 原车预装高德 > 移动版高德」自动优选并回写 `apps.default.nav`；
 * 2. 统一通过 [MapPackageCatalog.resolveLaunchIntent] 兼容无 `CATEGORY_LAUNCHER` 的比亚迪 OEM 预装高德，并对 `minimap` 移动版兼容 `amapuri://` 路线协议；
 * 3. 支持 [expandActiveMapFullscreen] 一键将当前画中画地图投至主屏幕（`Display.DEFAULT_DISPLAY`）全屏交互，回到桌面 `onResume` 时由 [reembedFromFullscreenIfNeeded] 自动回嵌画中画。
 */
class PipDisplayHost internal constructor(
    context: Context,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val virtualDisplayFactory: ((name: String, widthPx: Int, heightPx: Int, densityDpi: Int, surface: Surface) -> ManagedVirtualDisplay?)? = null,
    private val surfaceValidityChecker: (Surface) -> Boolean = { it.isValid }
) : FrameLayout(context), SurfaceHolder.Callback {

    constructor(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT
    ) : this(
        context = context,
        sdkInt = sdkInt,
        virtualDisplayFactory = null,
        surfaceValidityChecker = { it.isValid }
    )

    companion object {
        const val VIRTUAL_DISPLAY_NAME = "DiCoreCarOS_NavPIP"
        /** 高德地图车机版标准路线规划外部广播指令号（当重打包共存版剥离 `androidauto://` Scheme 时兜底导航）。 */
        const val KEY_TYPE_AUTONAVI_ROUTE_PLAN = 10038
        /** 拉起高德车机共存版后发送路线规划广播的缓冲延迟（毫秒）。 */
        const val ROUTE_BROADCAST_DELAY_MS = 600L

        private val reembedAssistExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dicore-pip-reembed-adb").apply { isDaemon = true }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 可注入本机 UID 2000 跨屏迁移钩子（供 L3 单元测试验证 `am start --display <displayId>` 协同指令）。 */
    internal var uid2000DisplayStarterForTest: ((ComponentName, Int) -> Unit)? = null

    /** 当前实际生效的画中画渲染模式。 */
    var activeMode: PipRenderMode = PipCompatibilityPolicy.resolveMode(sdkInt)
        private set

    /** 画中画可见性状态变更回调（驱动前端 `#pip-hole.pip-active` 切换透明背景与壁纸圆角挖洞）。 */
    var onVisibilityChanged: ((Boolean) -> Unit)? = null

    /** 当前画中画地图是否已被用户通过「全屏 ↗」临时切换至主显示屏全屏态。 */
    var expandedToFullscreen: Boolean = false
        private set

    private data class PendingNavigateRequest(
        val dest: String,
        val lat: Double,
        val lng: Double,
        val mapType: String
    )

    private var managedDisplay: ManagedVirtualDisplay? = null
    private val surfaceView: SurfaceView = SurfaceView(context)
    private var availableSurface: Surface? = null
    private var surfaceWidthPx: Int = 0
    private var surfaceHeightPx: Int = 0
    private var pipSessionRequested: Boolean = false
    private var displayingMap: Boolean = false
    private var activePackage: String = ""
    private var fullscreenPackage: String = ""
    private var pendingLaunchPackage: String = ""
    private var pendingClearTaskReembed: Boolean = false
    private var pendingNavigateRequest: PendingNavigateRequest? = null

    /** 累计成功创建的 `VirtualDisplay` 次数（供 L3 性能生命周期单测断言按需创建）。 */
    internal var virtualDisplayCreateCount: Int = 0
        private set

    /** 累计释放 `VirtualDisplay` 的次数（供 L3 性能生命周期单测断言即时回收）。 */
    internal var virtualDisplayReleaseCount: Int = 0
        private set

    init {
        setBackgroundColor(Color.TRANSPARENT)
        if (activeMode == PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED) {
            surfaceView.holder.addCallback(this)
            addView(
                surfaceView,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            )
        }
    }

    /** 查询当前底层是否持有已分配的 `VirtualDisplay` 实例。 */
    fun hasActiveVirtualDisplay(): Boolean = managedDisplay != null

    /** 查询当前底层虚拟屏是否正在展示嵌入式导航地图。 */
    fun isDisplayingMap(): Boolean = displayingMap

    /** 查询当前活跃投射中的地图包名。 */
    fun currentActiveMapPackage(): String = activePackage

    /** 供宿主或单测显式更新地图展示态并同步广播 `pip.visibility` 事件。 */
    fun updateMapDisplayingState(visible: Boolean) {
        if (displayingMap != visible) {
            displayingMap = visible
            onVisibilityChanged?.invoke(visible)
        }
    }

    /**
     * 根据前端 `#pip-hole` 转换后的物理像素矩形实时重定位底层 `PipDisplayHost` 布局参数。
     */
    fun applyHoleRectLayout(holePx: HoleRect) {
        val w = holePx.width.coerceAtLeast(100)
        val h = holePx.height.coerceAtLeast(100)
        val cur = layoutParams as? LayoutParams
        if (cur != null && cur.width == w && cur.height == h &&
            cur.leftMargin == holePx.left && cur.topMargin == holePx.top
        ) {
            return
        }
        val lp = LayoutParams(w, h, Gravity.TOP or Gravity.START).apply {
            leftMargin = holePx.left
            topMargin = holePx.top
        }
        layoutParams = lp
        surfaceWidthPx = w
        surfaceHeightPx = h
        if (managedDisplay != null) {
            val dpi = resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_MEDIUM)
            runCatching { managedDisplay?.resize(w.coerceAtLeast(320), h.coerceAtLeast(240), dpi) }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        availableSurface = holder.surface
        surfaceWidthPx = (if (width > 0) width else surfaceWidthPx).coerceAtLeast(800)
        surfaceHeightPx = (if (height > 0) height else surfaceHeightPx).coerceAtLeast(480)
        // 仅当已有挂起或活跃的画中画导航会话请求时才按需创建虚拟屏，冷启动空闲态保持 0 VirtualDisplay
        if (pipSessionRequested) {
            bindVirtualDisplaySafe(availableSurface, surfaceWidthPx, surfaceHeightPx)
            val readyDisplayId = managedDisplay?.displayId ?: -1
            if (readyDisplayId > 0) {
                val navReq = pendingNavigateRequest
                if (navReq != null) {
                    pendingNavigateRequest = null
                    pendingLaunchPackage = ""
                    pendingClearTaskReembed = false
                    navigateTo(navReq.dest, navReq.lat, navReq.lng, navReq.mapType)
                } else if (pendingLaunchPackage.isNotBlank()) {
                    val pkgToLaunch = pendingLaunchPackage
                    val clearTask = pendingClearTaskReembed
                    pendingLaunchPackage = ""
                    pendingClearTaskReembed = false
                    openAppInPip(pkgToLaunch, clearTaskForReembed = clearTask)
                }
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
        availableSurface = holder.surface
        surfaceWidthPx = w.coerceAtLeast(320)
        surfaceHeightPx = h.coerceAtLeast(240)
        if (managedDisplay != null) {
            val dpi = resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_MEDIUM)
            runCatching { managedDisplay?.resize(surfaceWidthPx, surfaceHeightPx, dpi) }
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (pipSessionRequested &&
            activePackage.isNotBlank() &&
            pendingNavigateRequest == null &&
            pendingLaunchPackage.isBlank()
        ) {
            // 常规退后台（切汽水音乐、挂 R 挡弹 360 等）触发 Surface 销毁时保存当前地图包，待回桌面 surfaceCreated 自动续投至新 displayId
            pendingLaunchPackage = activePackage
        }
        availableSurface = null
        releaseVirtualDisplay()
    }

    /** 供单测或宿主注入已就绪的渲染 `Surface`（不主动触发虚拟屏创建，直至导航请求到来）。 */
    internal fun attachReadySurface(surface: Surface?, widthPx: Int = 1200, heightPx: Int = 720) {
        availableSurface = surface
        surfaceWidthPx = widthPx
        surfaceHeightPx = heightPx
    }

    /** 安全创建嵌入式虚拟显示屏；受限 ROM 下自动捕获异常并降级。 */
    fun bindVirtualDisplaySafe(surface: Surface?, widthPx: Int, heightPx: Int): PipRenderMode {
        if (activeMode != PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED ||
            surface == null ||
            !surfaceValidityChecker(surface)
        ) {
            activeMode = PipRenderMode.FULLSCREEN_INTENT_FALLBACK
            updateMapDisplayingState(false)
            return activeMode
        }
        return try {
            val density = resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_MEDIUM)
            val safeW = widthPx.coerceAtLeast(320)
            val safeH = heightPx.coerceAtLeast(240)
            val created = if (virtualDisplayFactory != null) {
                virtualDisplayFactory.invoke(VIRTUAL_DISPLAY_NAME, safeW, safeH, density, surface)
            } else {
                val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    ?: return switchToFallback()
                dm.createVirtualDisplay(
                    VIRTUAL_DISPLAY_NAME,
                    safeW,
                    safeH,
                    density,
                    surface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                )?.let { SystemManagedVirtualDisplay(it) }
            } ?: return switchToFallback()

            releaseVirtualDisplayInternal(notifyHide = false)
            managedDisplay = created
            virtualDisplayCreateCount++
            activeMode
        } catch (_: Throwable) {
            switchToFallback()
        }
    }

    private fun ensureVirtualDisplayOnDemand(): Int? {
        if (activeMode != PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED || sdkInt < Build.VERSION_CODES.O) {
            return null
        }
        managedDisplay?.displayId?.takeIf { it > 0 }?.let { return it }
        val surf = availableSurface ?: runCatching { surfaceView.holder?.surface }.getOrNull()
        if (surf == null || !surfaceValidityChecker(surf)) {
            return null
        }
        val targetW = (if (surfaceWidthPx > 0) surfaceWidthPx else width).coerceAtLeast(800)
        val targetH = (if (surfaceHeightPx > 0) surfaceHeightPx else height).coerceAtLeast(480)
        bindVirtualDisplaySafe(surf, targetW, targetH)
        return managedDisplay?.displayId?.takeIf { it > 0 }
    }

    /**
     * 解析指定地图类型（`"amap"` | `"baidu"`）应当投射的目标包名：
     * 1. 若用户已在 `apps.default.nav` 保存了已安装且属于该类型的包名（如自装高德共存版或原车高德），直接命中该包名；
     * 2. 若未保存或与 `mapType` 家族不匹配，则按高德共存版优先级自动优选已安装包并同步回写 `apps.default.nav`。
     */
    internal fun resolvePreferredPackageForType(mapType: String): String {
        val isAmap = mapType.trim().equals(MapPackageCatalog.MAP_TYPE_AMAP, ignoreCase = true)
        val normType = if (isAmap) MapPackageCatalog.MAP_TYPE_AMAP else MapPackageCatalog.MAP_TYPE_BAIDU
        val pm = context.packageManager
        val savedNav = RustCoreBridge.getKv("apps.default.nav", "").trim()
        val savedLabel = MapPackageCatalog.resolveInstalledAppLabelOrNull(pm, savedNav)
        if (savedNav.isNotEmpty() &&
            MapPackageCatalog.classifyMapType(savedNav, savedLabel) == normType &&
            MapPackageCatalog.isPackageInstalledAndLaunchable(pm, savedNav)
        ) {
            return savedNav
        }
        val bestInstalled = MapPackageCatalog.selectBestInstalledPackageForType(pm, normType)
        if (!bestInstalled.isNullOrBlank()) {
            RustCoreBridge.setKv("apps.default.nav", bestInstalled)
            return bestInstalled
        }
        return if (isAmap) {
            PipCompatibilityPolicy.AMAP_AUTO_PACKAGE
        } else {
            PipCompatibilityPolicy.BAIDU_NAVI_PACKAGE
        }
    }

    /** 按地图类型（`"baidu"` | `"amap"`）在底层画中画虚拟屏启动导航（对应 `CarOSNative.pipOpen`）。 */
    fun openMapByType(mapType: String): JSONObject {
        val pkg = resolvePreferredPackageForType(mapType)
        return openAppInPip(pkg)
    }

    /**
     * 在画中画虚拟屏按需创建并启动指定包名应用（对应 `CarOSNative.pipOpenApp`）。
     *
     * @param clearTaskForReembed 从主屏全屏返回桌面自动回嵌时置 `true`，附加 `FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_CLEAR_TASK`
     *   （并在 `UID 2000` 就绪时协同 `am start --display <displayId>`），防止 Android 10 因已有主屏 `singleTask` 任务栈拒绝跨屏迁移而把全屏地图反拉回前台。
     */
    @JvmOverloads
    fun openAppInPip(pkg: String, clearTaskForReembed: Boolean = false): JSONObject {
        val cleanPkg = pkg.trim()
        val out = JSONObject().put("pkg", cleanPkg)
        if (cleanPkg.isBlank() || cleanPkg == context.packageName) {
            return out.put("ok", false).put("error", "不支持将宿主自身投射入画中画")
        }
        val pm = context.packageManager
        val launchIntent = MapPackageCatalog.resolveLaunchIntent(pm, cleanPkg)
            ?: return out.put("ok", false).put("error", "未安装目标地图或应用: $cleanPkg")

        pipSessionRequested = true
        val displayId = ensureVirtualDisplayOnDemand()
        if (sdkInt >= Build.VERSION_CODES.O && displayId != null && displayId > 0) {
            return try {
                if (clearTaskForReembed) {
                    launchIntent.addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TASK
                    )
                } else {
                    launchIntent.addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    )
                }
                val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
                context.startActivity(launchIntent, opts.toBundle())
                if (clearTaskForReembed) {
                    launchIntent.component?.let { comp ->
                        triggerUid2000DisplayMoveAssistAsync(comp, displayId)
                    }
                }
                activePackage = cleanPkg
                expandedToFullscreen = false
                fullscreenPackage = ""
                pendingLaunchPackage = ""
                pendingClearTaskReembed = false
                pendingNavigateRequest = null
                updateMapDisplayingState(true)
                out.put("ok", true).put("displayId", displayId).put("clearTaskReembed", clearTaskForReembed)
            } catch (t: Throwable) {
                if (!displayingMap) {
                    pipSessionRequested = false
                    pendingLaunchPackage = ""
                    pendingClearTaskReembed = false
                    releaseVirtualDisplay()
                }
                out.put("ok", false).put("error", "跨屏启动受限: ${t.message}")
            }
        }
        if (activeMode == PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED && sdkInt >= Build.VERSION_CODES.O) {
            // SurfaceView 尚未完成 surfaceCreated（如 onResume 先于下一帧 surfaceCreated 回调）：保存挂起请求等待 Surface 重建自动投射
            activePackage = cleanPkg
            pendingLaunchPackage = cleanPkg
            pendingClearTaskReembed = pendingClearTaskReembed || clearTaskForReembed
            return out
                .put("ok", false)
                .put("pending", true)
                .put("clearTaskReembed", pendingClearTaskReembed)
                .put("error", "画中画虚拟屏尚未就绪")
        }
        return out.put("ok", false).put("pending", true).put("error", "画中画虚拟屏尚未就绪")
    }

    private fun triggerUid2000DisplayMoveAssistAsync(comp: ComponentName, displayId: Int) {
        val hook = uid2000DisplayStarterForTest
        if (hook != null) {
            hook.invoke(comp, displayId)
            return
        }
        reembedAssistExecutor.execute {
            runCatching {
                if (!RustCoreBridge.probeLocalAdb()) return@execute
                val auth = JSONObject(RustCoreBridge.verifyLocalAdbAuth())
                if (!auth.optBoolean("ok", false) || !auth.optBoolean("verified", false)) return@execute
                val cmd = "am start --display $displayId --activity-clear-top --activity-clear-task -n ${comp.flattenToShortString()}"
                RustCoreBridge.execLocalAdb(cmd, timeoutMs = 3_000, allowEnroll = false)
            }
        }
    }

    /**
     * 在画中画地图中按需分配虚拟屏并发起指定目的地路线规划（对应 `CarOSNative.pipNavigate`）。
     *
     * 多级兼容防崩溃兜底（专治第三方重打包共存版剥离 `androidauto://` Scheme 过滤器）：
     * 1. 优先用 `PackageManager.resolveActivity` 探测 `androidauto://` 与 `amapuri://` 匹配入口；
     * 2. 若改包共存版移除了全部 URI Scheme 过滤器，自动调用 [openAppInPip] 拉起地图画中画，并延迟 `600ms`
     *    定向发送高德车机标准路线规划广播 `AUTONAVI_STANDARD_BROADCAST_RECV` (`KEY_TYPE = 10038`)，彻底杜绝 `ActivityNotFoundException`。
     */
    fun navigateTo(dest: String, lat: Double, lng: Double, mapType: String): JSONObject {
        val isAmap = mapType.trim().equals(MapPackageCatalog.MAP_TYPE_AMAP, ignoreCase = true)
        val pkg = resolvePreferredPackageForType(mapType)
        val amapAutoUri =
            "androidauto://navi?sourceApplication=DiCore&poiname=${Uri.encode(dest)}&lat=$lat&lon=$lng&dev=0&style=2"
        val amapMobileUri =
            "amapuri://route/plan/?sourceApplication=DiCore&dname=${Uri.encode(dest)}&dlat=$lat&dlon=$lng&dev=0&t=0"
        val baiduUri =
            "baidunavi://navi?dest_name=${Uri.encode(dest)}&coord_type=gcj02&location=$lat,$lng"

        val uriCandidates = when {
            isAmap && MapPackageCatalog.isMobileAmapPackage(pkg) -> listOf(amapMobileUri, amapAutoUri)
            isAmap -> listOf(amapAutoUri, amapMobileUri)
            else -> listOf(baiduUri)
        }
        val primaryUri = uriCandidates.first()
        val out = JSONObject()
            .put("destination", dest)
            .put("uri", primaryUri)
            .put("pkg", pkg)
            .put("mapType", if (isAmap) MapPackageCatalog.MAP_TYPE_AMAP else MapPackageCatalog.MAP_TYPE_BAIDU)
            .put("lat", lat)
            .put("lng", lng)

        val pm = context.packageManager
        var resolvedSchemeIntent: Intent? = null
        var matchedUriStr = primaryUri
        if (pm != null) {
            for (candUri in uriCandidates) {
                val probe = Intent(Intent.ACTION_VIEW, Uri.parse(candUri)).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (pm.resolveActivity(probe, 0) != null) {
                    resolvedSchemeIntent = probe
                    matchedUriStr = candUri
                    break
                }
            }
        }
        out.put("uri", matchedUriStr)

        val targetLaunchIntent = MapPackageCatalog.resolveLaunchIntent(pm, pkg)
        if (resolvedSchemeIntent == null && targetLaunchIntent == null) {
            return out.put("displayId", -1).put("ok", false).put("error", "未安装目标导航地图应用: $pkg")
        }

        if (activeMode == PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED && sdkInt >= Build.VERSION_CODES.O) {
            pipSessionRequested = true
            val displayId = ensureVirtualDisplayOnDemand()
            if (displayId == null || displayId <= 0) {
                // Surface 尚未就绪时严禁误走无 displayId 的全屏 startActivity 跳出桌面，挂起等待 surfaceCreated 自动投射
                activePackage = pkg
                pendingNavigateRequest = PendingNavigateRequest(dest, lat, lng, mapType)
                return out
                    .put("displayId", -1)
                    .put("ok", false)
                    .put("pending", true)
                    .put("error", "画中画虚拟屏尚未就绪")
            }
            pendingNavigateRequest = null
            pendingLaunchPackage = ""
            pendingClearTaskReembed = false
            out.put("displayId", displayId)

            if (resolvedSchemeIntent != null) {
                return try {
                    val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
                    context.startActivity(resolvedSchemeIntent, opts.toBundle())
                    activePackage = pkg
                    expandedToFullscreen = false
                    fullscreenPackage = ""
                    updateMapDisplayingState(true)
                    out.put("ok", true).put("method", "uri")
                } catch (t: Throwable) {
                    if (!displayingMap) {
                        pipSessionRequested = false
                        releaseVirtualDisplay()
                    }
                    out.put("ok", false).put("error", t.message ?: "发起导航失败")
                }
            }

            // 高德共存版未注册 URI Scheme 过滤器时：先拉起画中画，延迟 600ms 发送高德车机标准路线规划广播 KEY_TYPE=10038
            if (isAmap) {
                val pipRes = openAppInPip(pkg)
                out.put("displayId", pipRes.optInt("displayId", -1))
                val routeBroadcast = Intent(MapDayNightSyncHelper.ACTION_AUTONAVI_STANDARD_BROADCAST).apply {
                    setPackage(pkg)
                    putExtra("KEY_TYPE", KEY_TYPE_AUTONAVI_ROUTE_PLAN)
                    putExtra("EXTRA_DLAT", lat)
                    putExtra("EXTRA_DLON", lng)
                    putExtra("EXTRA_DNAME", dest)
                    putExtra("EXTRA_DEV", 0)
                    putExtra("EXTRA_M", 0)
                }
                mainHandler.postDelayed(
                    { runCatching { context.sendBroadcast(routeBroadcast) } },
                    ROUTE_BROADCAST_DELAY_MS
                )
                return out
                    .put("ok", pipRes.optBoolean("ok", false))
                    .put("method", "autonavi_broadcast_10038")
            }

            val pipRes = openAppInPip(pkg)
            return out
                .put("displayId", pipRes.optInt("displayId", -1))
                .put("ok", pipRes.optBoolean("ok", false))
                .put("method", "pip_launch_fallback")
        }

        // DiLink 2.0 (< Android 8.0) 或不支持 VirtualDisplay 时的全屏降级分支
        out.put("displayId", -1)
        val fallbackIntent = resolvedSchemeIntent ?: targetLaunchIntent!!
        return try {
            context.startActivity(fallbackIntent)
            out.put("ok", true).put("method", "fullscreen_fallback")
        } catch (t: Throwable) {
            out.put("ok", false).put("error", t.message ?: "发起导航失败")
        }
    }

    /**
     * 将当前活跃画中画地图以 `Display.DEFAULT_DISPLAY` 全屏拉起至主屏，并置 `expandedToFullscreen = true`（对应右上角「全屏 ↗」）。
     *
     * 关键修复：在发起 `DEFAULT_DISPLAY` `startActivity` **之前**先保存目标包名并调用 [releaseVirtualDisplay] 释放虚拟屏，
     * 使 Android 10 彻底解绑虚拟屏上的 `singleTask` 地图栈，确保 100% 切至主屏全屏而不留在旧虚拟屏上。
     */
    fun expandActiveMapFullscreen(): JSONObject {
        val fallbackMapType = runCatching {
            JSONObject(RustCoreBridge.getConfig()).optString("nav_map", MapPackageCatalog.MAP_TYPE_BAIDU)
        }.getOrDefault(MapPackageCatalog.MAP_TYPE_BAIDU)
        val targetPkg = activePackage.ifBlank { resolvePreferredPackageForType(fallbackMapType) }
        val out = JSONObject().put("pkg", targetPkg)
        val launchIntent = MapPackageCatalog.resolveLaunchIntent(context.packageManager, targetPkg)
            ?: return out.put("ok", false).put("error", "未安装可全屏拉起的地图应用: $targetPkg")

        // 先清空挂起队列并释放虚拟屏解绑虚拟显示屏上的 singleTask 任务栈，再向主屏幕发起全屏启动
        pipSessionRequested = false
        pendingLaunchPackage = ""
        pendingClearTaskReembed = false
        pendingNavigateRequest = null
        releaseVirtualDisplay()

        return try {
            launchIntent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            if (sdkInt >= Build.VERSION_CODES.O) {
                val opts = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY)
                context.startActivity(launchIntent, opts.toBundle())
            } else {
                context.startActivity(launchIntent)
            }
            activePackage = targetPkg
            expandedToFullscreen = true
            fullscreenPackage = targetPkg
            out.put("ok", true)
                .put("displayId", Display.DEFAULT_DISPLAY)
                .put("virtualDisplayReleasedFirst", !hasActiveVirtualDisplay())
                .put("expanded", true)
        } catch (t: Throwable) {
            out.put("ok", false).put("error", t.message ?: "全屏拉起地图失败")
        }
    }

    /**
     * 当用户从全屏地图回到桌面 `MainActivity.onResume()` 时，若此前处于全屏展开态则自动平滑投回 `DiCoreCarOS_NavPIP` 虚拟屏。
     * 先清零 `expandedToFullscreen` 防止任何重复触发，并以 `clearTaskForReembed = true` 重建虚拟屏栈防止全屏反跳。
     */
    fun reembedFromFullscreenIfNeeded(): Boolean {
        if (!expandedToFullscreen) return false
        expandedToFullscreen = false
        val pkg = fullscreenPackage.ifBlank { activePackage }
        fullscreenPackage = ""
        if (pkg.isBlank()) return false
        return openAppInPip(pkg, clearTaskForReembed = true).optBoolean("ok", false)
    }

    /** 结束画中画导航并立即销毁释放 `DiCoreCarOS_NavPIP` 虚拟屏（对应 `CarOSNative.pipStop`）。 */
    fun stopNavigation(mapType: String): JSONObject {
        pipSessionRequested = false
        activePackage = ""
        expandedToFullscreen = false
        fullscreenPackage = ""
        pendingLaunchPackage = ""
        pendingClearTaskReembed = false
        pendingNavigateRequest = null
        releaseVirtualDisplay()
        return JSONObject()
            .put("ok", true)
            .put("method", "pip_release")
            .put("released", !hasActiveVirtualDisplay())
            .put("message", "已退出画中画导航视图并释放虚拟屏 ($mapType)")
    }

    /** 低版本 DiLink 2.0 兼容全屏拉起地图。 */
    fun launchNavigationFullscreenSafe(): Boolean {
        val pm = context.packageManager ?: return false
        val preferred = MapPackageCatalog.selectBestInstalledPackageForType(pm, MapPackageCatalog.MAP_TYPE_AMAP)
            ?: MapPackageCatalog.selectBestInstalledPackageForType(pm, MapPackageCatalog.MAP_TYPE_BAIDU)
            ?: return false
        val launchIntent = MapPackageCatalog.resolveLaunchIntent(pm, preferred) ?: return false
        return try {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchIntent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 释放底层 `VirtualDisplay` 资源并同步通知前端隐藏镂空态。 */
    fun releaseVirtualDisplay() {
        releaseVirtualDisplayInternal(notifyHide = true)
    }

    private fun releaseVirtualDisplayInternal(notifyHide: Boolean) {
        val existing = managedDisplay
        managedDisplay = null
        if (existing != null) {
            virtualDisplayReleaseCount++
            try {
                existing.release()
            } catch (_: Throwable) {
                // 忽略特定车机 ROM 重复释放异常
            }
        }
        if (notifyHide) {
            updateMapDisplayingState(false)
        }
    }

    private fun switchToFallback(): PipRenderMode {
        pipSessionRequested = false
        releaseVirtualDisplay()
        activeMode = PipRenderMode.FULLSCREEN_INTENT_FALLBACK
        return activeMode
    }
}
