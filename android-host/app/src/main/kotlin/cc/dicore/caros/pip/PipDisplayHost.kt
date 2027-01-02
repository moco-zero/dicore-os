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
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import cc.dicore.caros.adb.AndroidKeyStoreAdbSigner
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import cc.dicore.caros.ui.HoleRect
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.Locale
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
 * v0.2.6 实车多高德与 `UID 2000` 跨屏直投升级：
 * 1. **路径 A（`UID 2000` 特权直投 — 首选）**：当 `Shizuku` 已授权或 `LocalADB` 已授信时，经严格白名单校验后在独立工作线程执行
 *    `am start --display <displayId> ...`（限时 `2500ms`），彻底根治 Android 10 普通应用 `u0a*` 调用 `setLaunchDisplayId` 跨屏投射第三方地图触发的 `Permission Denial`；
 * 2. **路径 B（普通 `startActivity` + `SecurityException` 智能自愈与优雅全屏降级）**：无 `UID 2000` 时尝试常规启动；若捕获 `Permission Denial`：
 *    - 检测到 `Shizuku` 正在运行但尚未授权时，自动记录 `pendingLaunchAfterPrivilegePkg` 并弹出 Shizuku 授权框，用户点允许后自动走路径 A 投射进画中画；
 *    - 否则释放空虚拟屏并自动降级为无 `displayId` 全屏启动所选地图（返回 `{"ok":true,"fallbackFullscreen":true}` 并给出友好提示），绝不卡死失败；
 * 3. 默认优选高德（`nav_map = "amap"`），若车上未装任何高德仅安装了百度地图则自动回退已安装的百度包。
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
        /** `UID 2000` `am start --display` 单次跨屏直投最大等待上限（毫秒）。 */
        const val UID2000_DIRECT_LAUNCH_TIMEOUT_MS = 2_500

        private val SAFE_PACKAGE_REGEX = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")
        private val SAFE_CLASS_REGEX = Regex("^[A-Za-z0-9_.$]+$")
        private val ALLOWED_NAV_URI_SCHEMES = setOf("androidauto", "amapuri", "baidunavi", "bdnavi")

        private val uid2000LaunchExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dicore-pip-uid2000").apply { isDaemon = true }
        }

        /** 校验包名是否严格符合 Android 标识符白名单（防 Shell 命令注入）。 */
        internal fun isSafeShellPackageName(rawPkg: String): Boolean =
            rawPkg.length in 3..160 && SAFE_PACKAGE_REGEX.matches(rawPkg)

        /** 校验组件类名是否严格符合 Java/Kotlin 类名白名单（防 Shell 命令注入）。 */
        internal fun isSafeShellComponentClass(rawCls: String): Boolean =
            rawCls.isNotEmpty() && rawCls.length <= 220 && SAFE_CLASS_REGEX.matches(rawCls)

        /**
         * 构造安全的 `UID 2000` 主入口跨屏启动命令（白名单校验不通过时返回 `null` 硬拒绝执行）。
         */
        internal fun buildSafeUid2000MainLaunchCommand(
            displayId: Int,
            pkg: String,
            component: ComponentName?,
            clearTaskForReembed: Boolean
        ): String? {
            if (displayId <= 0 || !isSafeShellPackageName(pkg)) return null
            val flags = if (clearTaskForReembed) {
                "--activity-clear-top --activity-clear-task"
            } else {
                "--activity-single-top --activity-reorder-to-front"
            }
            val compPkg = component?.packageName?.trim().orEmpty()
            val compCls = component?.className?.trim().orEmpty()
            return if (compPkg.isNotEmpty() && compCls.isNotEmpty() &&
                isSafeShellPackageName(compPkg) && isSafeShellComponentClass(compCls)
            ) {
                "am start --display $displayId $flags -n $compPkg/$compCls"
            } else {
                "am start --display $displayId $flags -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $pkg"
            }
        }

        /**
         * 构造安全的 `UID 2000` 导航 URI 跨屏启动命令（强制限定导航协议 Scheme、禁绝换行/空字节并做 POSIX 单引号转义）。
         */
        internal fun buildSafeUid2000UriNavigateCommand(
            displayId: Int,
            pkg: String,
            rawUri: String
        ): String? {
            if (displayId <= 0 || !isSafeShellPackageName(pkg)) return null
            val cleanUri = rawUri.trim()
            if (cleanUri.isEmpty() || cleanUri.length > 2048) return null
            if (cleanUri.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
            val parsed = runCatching { Uri.parse(cleanUri) }.getOrNull() ?: return null
            val scheme = parsed.scheme?.lowercase(Locale.ROOT).orEmpty()
            if (scheme !in ALLOWED_NAV_URI_SCHEMES) return null
            val escapedUri = cleanUri.replace("'", "'\\''")
            return "am start --display $displayId --activity-single-top --activity-reorder-to-front -a android.intent.action.VIEW -d '$escapedUri' -p $pkg"
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 可注入本机 UID 2000 跨屏迁移钩子（兼容既有 L3 单元测试验证回嵌协同）。 */
    internal var uid2000DisplayStarterForTest: ((ComponentName, Int) -> Unit)? = null

    /** 可注入带 `ActivityOptions` Bundle 的 `startActivity` 钩子（供 L3 单元测试模拟 Android 10 `launchDisplayId` `SecurityException`）。 */
    internal var displayActivityStarterForTest: ((Intent, Bundle?) -> Unit)? = null

    /** 宿主 Toast 提示回调（用于在无特权全屏优雅降级或等待 Shizuku 授权时向车主提示）。 */
    var toastNotifier: ((String) -> Unit)? = null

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

    /** 当遭遇 `Permission Denial` 且 `Shizuku` 在线未授权时暂存的待投射包名与导航请求（点允许后自动走路径 A 续投）。 */
    internal var pendingLaunchAfterPrivilegePkg: String = ""
        private set
    private var pendingNavigateAfterPrivilege: PendingNavigateRequest? = null
    private var pendingAllowFullscreenAfterPrivilege: Boolean = false

    private val shizukuAuthListener: () -> Unit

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
        val selfRef = WeakReference(this)
        shizukuAuthListener = {
            selfRef.get()?.onShizukuAuthorizationGranted()
        }
        ShizukuPrivilegeClient.addAuthorizationGrantedListener(shizukuAuthListener)
    }

    private fun onShizukuAuthorizationGranted() {
        mainHandler.post {
            val navReq = pendingNavigateAfterPrivilege
            val pkgReq = pendingLaunchAfterPrivilegePkg
            val allowFull = pendingAllowFullscreenAfterPrivilege
            pendingAllowFullscreenAfterPrivilege = false
            if (navReq != null) {
                pendingNavigateAfterPrivilege = null
                pendingLaunchAfterPrivilegePkg = ""
                navigateTo(navReq.dest, navReq.lat, navReq.lng, navReq.mapType)
            } else if (pkgReq.isNotBlank()) {
                pendingLaunchAfterPrivilegePkg = ""
                openAppInPip(pkgReq, allowFullscreenFallbackOnDenial = allowFull)
            }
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
                    openAppInPip(
                        pkg = pkgToLaunch,
                        clearTaskForReembed = clearTask,
                        allowFullscreenFallbackOnDenial = false
                    )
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
                    // 严禁附加 VIRTUAL_DISPLAY_FLAG_PUBLIC，彻底避免触发比亚迪多屏/高德仪表盘广播死锁
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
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
     * 1. 若用户已在 `apps.default.nav` 保存了已安装且属于该类型的包名，直接命中该包名；
     * 2. 若未保存或与 `mapType` 家族不匹配，则按高德共存版优先级自动优选已安装包并同步回写 `apps.default.nav`；
     * 3. 若车上未装任何目标类型地图（例如默认 `nav_map = "amap"` 但车上仅装有原车百度地图），自动回退已安装的另一地图家族包。
     */
    internal fun resolvePreferredPackageForType(mapType: String): String {
        val isAmap = mapType.trim().equals(MapPackageCatalog.MAP_TYPE_AMAP, ignoreCase = true)
        val normType = if (isAmap) MapPackageCatalog.MAP_TYPE_AMAP else MapPackageCatalog.MAP_TYPE_BAIDU
        val pm = context.packageManager
        val savedNav = RustCoreBridge.getKv("apps.default.nav", "").trim()
        val savedLabel = MapPackageCatalog.resolveInstalledAppLabelOrNull(pm, savedNav)
        if (savedNav.isNotEmpty() &&
            MapPackageCatalog.classifyInstalledPackage(pm, savedNav, savedLabel) == normType &&
            MapPackageCatalog.isPackageInstalledAndLaunchable(pm, savedNav)
        ) {
            return savedNav
        }
        val bestInstalled = MapPackageCatalog.selectBestInstalledPackageForType(pm, normType)
        if (!bestInstalled.isNullOrBlank()) {
            RustCoreBridge.setKv("apps.default.nav", bestInstalled)
            return bestInstalled
        }
        val otherType = if (isAmap) MapPackageCatalog.MAP_TYPE_BAIDU else MapPackageCatalog.MAP_TYPE_AMAP
        val otherInstalled = MapPackageCatalog.selectBestInstalledPackageForType(pm, otherType)
        if (!otherInstalled.isNullOrBlank()) {
            RustCoreBridge.setKv("apps.default.nav", otherInstalled)
            return otherInstalled
        }
        return if (isAmap) {
            PipCompatibilityPolicy.AMAP_AUTO_PACKAGE
        } else {
            PipCompatibilityPolicy.BAIDU_NAVI_PACKAGE
        }
    }

    /** 按地图类型（`"amap"` | `"baidu"`）在底层画中画虚拟屏启动导航（对应 `CarOSNative.pipOpen` 自动投射入口，无特权时绝不踢出桌面跳全屏）。 */
    fun openMapByType(mapType: String): JSONObject {
        val pkg = resolvePreferredPackageForType(mapType)
        return openAppInPip(
            pkg = pkg,
            clearTaskForReembed = false,
            allowFullscreenFallbackOnDenial = false
        )
    }

    /**
     * 在画中画虚拟屏按需创建并启动指定包名应用（对应 `CarOSNative.pipOpenApp`）。
     *
     * 1. 优先走 **路径 A（`UID 2000` `am start --display <displayId>`）** 根治 Android 10 跨屏 `Permission Denial`；
     * 2. 无 `UID 2000` 时走 **路径 B**，遭遇 `SecurityException` 时：
     *    - 若 `Shizuku` 在线未授权则引导弹窗授权并在点允许后自动续投画中画；
     *    - 否则当 [allowFullscreenFallbackOnDenial] 为 `true`（用户显式点选地图或发起路线导航）时优雅降级全屏启动，
     *      为 `false`（开机 `auto_pip` / `openMapByType` / `surfaceCreated` 自动续投）时释放虚拟屏并严格留在迪核桌面不跳全屏。
     */
    @JvmOverloads
    fun openAppInPip(
        pkg: String,
        clearTaskForReembed: Boolean = false,
        allowFullscreenFallbackOnDenial: Boolean = true
    ): JSONObject {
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
            val resolvedComp = launchIntent.component ?: runCatching {
                pm?.resolveActivity(launchIntent, 0)?.activityInfo?.let { ai ->
                    if (!ai.packageName.isNullOrBlank() && !ai.name.isNullOrBlank()) {
                        ComponentName(ai.packageName, ai.name)
                    } else null
                }
            }.getOrNull()

            // ==================== 路径 A：UID 2000 纯异步非阻塞特权直投（零 future.get 同步等待） ====================
            val uid2000Cmd = buildSafeUid2000MainLaunchCommand(
                displayId = displayId,
                pkg = cleanPkg,
                component = resolvedComp,
                clearTaskForReembed = clearTaskForReembed
            )
            if (uid2000Cmd != null) {
                val fastChannel = dispatchDirectLaunchViaUid2000Async(
                    cmd = uid2000Cmd,
                    cleanPkg = cleanPkg,
                    onAsyncFallback = {
                        launchAppViaStandardDisplayOrFallback(
                            cleanPkg = cleanPkg,
                            displayId = displayId,
                            launchIntent = MapPackageCatalog.resolveLaunchIntent(pm, cleanPkg) ?: launchIntent,
                            resolvedComp = resolvedComp,
                            clearTaskForReembed = clearTaskForReembed,
                            allowFullscreenFallbackOnDenial = allowFullscreenFallbackOnDenial
                        )
                    }
                )
                if (fastChannel != null) {
                    if (clearTaskForReembed && resolvedComp != null) {
                        uid2000DisplayStarterForTest?.invoke(resolvedComp, displayId)
                    }
                    return out
                        .put("ok", true)
                        .put("displayId", displayId)
                        .put("uid2000Direct", true)
                        .put("channel", fastChannel)
                        .put("clearTaskReembed", clearTaskForReembed)
                }
            }

            // ==================== 路径 B：普通 startActivity 尝试 + SecurityException 智能自愈与优雅全屏降级 ====================
            return launchAppViaStandardDisplayOrFallback(
                cleanPkg = cleanPkg,
                displayId = displayId,
                launchIntent = launchIntent,
                resolvedComp = resolvedComp,
                clearTaskForReembed = clearTaskForReembed,
                allowFullscreenFallbackOnDenial = allowFullscreenFallbackOnDenial,
                out = out
            )
        }
        if (activeMode == PipRenderMode.VIRTUAL_DISPLAY_EMBEDDED && sdkInt >= Build.VERSION_CODES.O) {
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

    private fun markPipProjectionActive(cleanPkg: String) {
        activePackage = cleanPkg
        expandedToFullscreen = false
        fullscreenPackage = ""
        pendingLaunchPackage = ""
        pendingClearTaskReembed = false
        pendingNavigateRequest = null
        pendingLaunchAfterPrivilegePkg = ""
        pendingNavigateAfterPrivilege = null
        pendingAllowFullscreenAfterPrivilege = false
        updateMapDisplayingState(true)
    }

    private fun startActivityWithOptions(intent: Intent, options: Bundle?) {
        val starter = displayActivityStarterForTest
        if (starter != null) {
            starter.invoke(intent, options)
        } else if (options != null) {
            context.startActivity(intent, options)
        } else {
            context.startActivity(intent)
        }
    }

    private fun isCrossDisplayPermissionDenial(t: Throwable): Boolean {
        if (t is SecurityException) return true
        val msg = t.message.orEmpty()
        return msg.contains("Permission Denial", ignoreCase = true) ||
            msg.contains("SecurityException", ignoreCase = true) ||
            msg.contains("launchDisplayId", ignoreCase = true)
    }

    private fun launchAppViaStandardDisplayOrFallback(
        cleanPkg: String,
        displayId: Int,
        launchIntent: Intent,
        resolvedComp: ComponentName?,
        clearTaskForReembed: Boolean,
        allowFullscreenFallbackOnDenial: Boolean,
        out: JSONObject = JSONObject().put("pkg", cleanPkg)
    ): JSONObject {
        val pm = context.packageManager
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
            startActivityWithOptions(launchIntent, opts.toBundle())
            if (clearTaskForReembed && resolvedComp != null) {
                triggerUid2000DisplayMoveAssistAsync(resolvedComp, displayId)
            }
            markPipProjectionActive(cleanPkg)
            out.put("ok", true).put("displayId", displayId).put("clearTaskReembed", clearTaskForReembed)
        } catch (t: Throwable) {
            if (isCrossDisplayPermissionDenial(t)) {
                handlePermissionDenialSelfHealOrFullscreenFallback(
                    cleanPkg = cleanPkg,
                    fallbackIntent = MapPackageCatalog.resolveLaunchIntent(pm, cleanPkg) ?: launchIntent,
                    pendingNav = null,
                    allowFullscreenFallback = allowFullscreenFallbackOnDenial,
                    out = out
                )
            } else {
                if (!displayingMap) {
                    pipSessionRequested = false
                    pendingLaunchPackage = ""
                    pendingClearTaskReembed = false
                    releaseVirtualDisplay()
                }
                out.put("ok", false).put("error", "跨屏启动受限: ${t.message}")
            }
        }
    }

    /**
     * 纯异步非阻塞投递 `UID 2000`（`Shizuku` 或已配对 `LocalADB`）跨屏 `am start --display` 命令：
     * - 彻底废除 `future.get(...)` 同步阻塞，UI 主线程与桥接线程 0ms 立即返回；
     * - 若后台工作线程握手发现 `LocalADB` 实际未授信或 `am start` 报错，自动在主线程回退路径 B 降级处理。
     */
    private fun dispatchDirectLaunchViaUid2000Async(
        cmd: String,
        cleanPkg: String,
        onAsyncFallback: () -> Unit
    ): String? {
        val shizukuReady = ShizukuPrivilegeClient.isAuthorized()
        val syncedAdbReady = Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = false)
        val hasTestOverride = Uid2000PrivilegeEngine.testOverride != null
        val mayHaveLocalAdb = !shizukuReady && !syncedAdbReady && AndroidKeyStoreAdbSigner.hasExistingIdentity()
        if (!shizukuReady && !syncedAdbReady && !hasTestOverride && !mayHaveLocalAdb) {
            return null
        }

        val predictedChannel = if (shizukuReady || syncedAdbReady || hasTestOverride) {
            Uid2000PrivilegeEngine.activePrivilegeChannel(allowBlockingAdbProbe = false)
        } else {
            "LocalADB"
        }

        // 先行标记投射态（确保 UI/桥接线程零等待返回），若后台异步校验失败则自动回滚并切换路径 B
        markPipProjectionActive(cleanPkg)

        var syncFailed = false
        val runSyncForTest = ShizukuPrivilegeClient.syncWorkerForTest || hasTestOverride
        val task = Runnable {
            val workerReady = Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = true) ||
                ShizukuPrivilegeClient.isAuthorized()
            val ok = if (workerReady) {
                val res = Uid2000PrivilegeEngine.execPrivilegedCommand(
                    cmd = cmd,
                    timeoutMs = UID2000_DIRECT_LAUNCH_TIMEOUT_MS,
                    allowAdbEnroll = false
                )
                val output = res.optString("output", "")
                val hasAmError = output.contains("Error:", ignoreCase = true) ||
                    output.contains("SecurityException", ignoreCase = true) ||
                    output.contains("Permission Denial", ignoreCase = true) ||
                    output.contains("Activity not started", ignoreCase = true)
                res.optBoolean("ok", false) && !hasAmError
            } else {
                false
            }
            if (!ok) {
                if (runSyncForTest) {
                    syncFailed = true
                } else {
                    mainHandler.post {
                        if (activePackage == cleanPkg) {
                            displayingMap = false
                            onAsyncFallback()
                        }
                    }
                }
            }
        }
        if (runSyncForTest) {
            task.run()
            if (syncFailed) {
                displayingMap = false
                return null
            }
        } else {
            uid2000LaunchExecutor.execute(task)
        }
        return predictedChannel
    }

    /**
     * 遭遇 `launchDisplayId` `Permission Denial` 时的分级智能自愈与静默留桌/全屏降级策略：
     * 1. 若 `Shizuku.pingBinder() == true` 且尚未授权：记录待投射包名并自动弹出 Shizuku 原生授权框，待用户点允许后自动走路径 A 嵌入画中画；
     * 2. 若 [allowFullscreenFallback] 为 `false`（开机 `auto_pip` / `openMapByType` / `surfaceCreated` 自动续投）：
     *    释放空虚拟屏并严格留在迪核桌面绝不跳全屏，返回 `{"ok":false,"privilegeRequired":true,"error":"连接 Shizuku 后即可在桌面内嵌高德画中画"}`；
     * 3. 若 [allowFullscreenFallback] 为 `true`（用户显式点选地图或发起导航）：
     *    释放空虚拟屏并自动降级为标准无 `displayId` 全屏启动所选地图，返回 `{"ok":true,"fallbackFullscreen":true}` + 友好提示。
     */
    private fun handlePermissionDenialSelfHealOrFullscreenFallback(
        cleanPkg: String,
        fallbackIntent: Intent,
        pendingNav: PendingNavigateRequest?,
        allowFullscreenFallback: Boolean,
        out: JSONObject
    ): JSONObject {
        if (!displayingMap) {
            pipSessionRequested = false
            activePackage = ""
            pendingLaunchPackage = ""
            pendingClearTaskReembed = false
            pendingNavigateRequest = null
            releaseVirtualDisplay()
        }

        if (ShizukuPrivilegeClient.isBinderAlive() && !ShizukuPrivilegeClient.isAuthorized()) {
            pendingLaunchAfterPrivilegePkg = cleanPkg
            pendingNavigateAfterPrivilege = pendingNav
            pendingAllowFullscreenAfterPrivilege = allowFullscreenFallback
            if (ShizukuPrivilegeClient.requestAuthorization()) {
                val msg = "请在弹出的 Shizuku 授权框点击「允许」，授权后自动将地图嵌入画中画"
                toastNotifier?.invoke(msg)
                return out
                    .put("ok", false)
                    .put("awaitingShizukuAuth", true)
                    .put("pkg", cleanPkg)
                    .put("error", msg)
            }
            pendingLaunchAfterPrivilegePkg = ""
            pendingNavigateAfterPrivilege = null
            pendingAllowFullscreenAfterPrivilege = false
        }

        if (!allowFullscreenFallback) {
            return out
                .put("ok", false)
                .put("privilegeRequired", true)
                .put("pkg", cleanPkg)
                .put("error", "连接 Shizuku 后即可在桌面内嵌高德画中画")
        }

        return try {
            val cleanFullIntent = Intent(fallbackIntent).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivityWithOptions(cleanFullIntent, null)
            val pm = context.packageManager
            val mapName = MapPackageCatalog.resolveInstalledAppLabelOrNull(pm, cleanPkg)
                ?.takeIf { it.isNotBlank() }
                ?: if (MapPackageCatalog.classifyInstalledPackage(pm, cleanPkg) == MapPackageCatalog.MAP_TYPE_BAIDU) {
                    "百度地图"
                } else {
                    "高德地图"
                }
            val tip = "未开启 Shizuku/ADB 画中画特权，已全屏启动$mapName"
            toastNotifier?.invoke(tip)
            out.put("ok", true)
                .put("fallbackFullscreen", true)
                .put("pkg", cleanPkg)
                .put("message", tip)
        } catch (fallbackErr: Throwable) {
            out.put("ok", false)
                .put("error", "跨屏与全屏降级启动均受限: ${fallbackErr.message}")
        }
    }

    private fun triggerUid2000DisplayMoveAssistAsync(comp: ComponentName, displayId: Int) {
        val hook = uid2000DisplayStarterForTest
        if (hook != null) {
            hook.invoke(comp, displayId)
            return
        }
        val cmd = buildSafeUid2000MainLaunchCommand(
            displayId = displayId,
            pkg = comp.packageName,
            component = comp,
            clearTaskForReembed = true
        ) ?: return
        uid2000LaunchExecutor.execute {
            runCatching {
                if (!Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = true)) return@execute
                Uid2000PrivilegeEngine.execPrivilegedCommand(cmd, timeoutMs = 3_000, allowAdbEnroll = false)
            }
        }
    }

    /**
     * 在画中画地图中按需分配虚拟屏并发起指定目的地路线规划（对应 `CarOSNative.pipNavigate`）。
     */
    fun navigateTo(dest: String, lat: Double, lng: Double, mapType: String): JSONObject {
        val reqAmap = !mapType.trim().equals(MapPackageCatalog.MAP_TYPE_BAIDU, ignoreCase = true)
        val pkg = resolvePreferredPackageForType(if (reqAmap) MapPackageCatalog.MAP_TYPE_AMAP else MapPackageCatalog.MAP_TYPE_BAIDU)
        val pm = context.packageManager
        val actualFamily = MapPackageCatalog.classifyInstalledPackage(pm, pkg)
            ?: if (reqAmap) MapPackageCatalog.MAP_TYPE_AMAP else MapPackageCatalog.MAP_TYPE_BAIDU
        val isAmap = actualFamily == MapPackageCatalog.MAP_TYPE_AMAP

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
            .put("mapType", actualFamily)
            .put("lat", lat)
            .put("lng", lng)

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
                activePackage = pkg
                pendingNavigateRequest = PendingNavigateRequest(dest, lat, lng, actualFamily)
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
                val launchUriStandardOrFallback: () -> JSONObject = {
                    try {
                        val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
                        startActivityWithOptions(resolvedSchemeIntent, opts.toBundle())
                        markPipProjectionActive(pkg)
                        out.put("ok", true).put("method", "uri")
                    } catch (t: Throwable) {
                        if (isCrossDisplayPermissionDenial(t)) {
                            handlePermissionDenialSelfHealOrFullscreenFallback(
                                cleanPkg = pkg,
                                fallbackIntent = resolvedSchemeIntent,
                                pendingNav = PendingNavigateRequest(dest, lat, lng, actualFamily),
                                allowFullscreenFallback = true,
                                out = out
                            )
                        } else {
                            if (!displayingMap) {
                                pipSessionRequested = false
                                releaseVirtualDisplay()
                            }
                            out.put("ok", false).put("error", t.message ?: "发起导航失败")
                        }
                    }
                }

                // 路径 A：UID 2000 纯异步非阻塞特权直投导航 URI
                val uid2000UriCmd = buildSafeUid2000UriNavigateCommand(displayId, pkg, matchedUriStr)
                if (uid2000UriCmd != null) {
                    val fastChannel = dispatchDirectLaunchViaUid2000Async(
                        cmd = uid2000UriCmd,
                        cleanPkg = pkg,
                        onAsyncFallback = { launchUriStandardOrFallback() }
                    )
                    if (fastChannel != null) {
                        return out
                            .put("ok", true)
                            .put("method", "uri")
                            .put("uid2000Direct", true)
                            .put("channel", fastChannel)
                    }
                }

                // 路径 B：普通 startActivity + SecurityException 智能自愈或全屏降级
                return launchUriStandardOrFallback()
            }

            // 高德共存版未注册 URI Scheme 过滤器时：先拉起画中画，延迟 600ms 发送高德车机标准路线规划广播 KEY_TYPE=10038
            if (isAmap) {
                val pipRes = openAppInPip(pkg)
                out.put("displayId", pipRes.optInt("displayId", -1))
                if (pipRes.optBoolean("fallbackFullscreen", false)) {
                    out.put("fallbackFullscreen", true)
                }
                if (pipRes.optBoolean("awaitingShizukuAuth", false)) {
                    pendingLaunchAfterPrivilegePkg = ""
                    pendingNavigateAfterPrivilege = PendingNavigateRequest(dest, lat, lng, actualFamily)
                    return out
                        .put("ok", false)
                        .put("awaitingShizukuAuth", true)
                        .put("error", pipRes.optString("error"))
                }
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
            startActivityWithOptions(fallbackIntent, null)
            out.put("ok", true).put("method", "fullscreen_fallback")
        } catch (t: Throwable) {
            out.put("ok", false).put("error", t.message ?: "发起导航失败")
        }
    }

    /**
     * 将当前活跃画中画地图以 `Display.DEFAULT_DISPLAY` 全屏拉起至主屏，并置 `expandedToFullscreen = true`（对应右上角「全屏 ↗」）。
     */
    fun expandActiveMapFullscreen(): JSONObject {
        val fallbackMapType = runCatching {
            JSONObject(RustCoreBridge.getConfig()).optString("nav_map", MapPackageCatalog.MAP_TYPE_AMAP)
        }.getOrDefault(MapPackageCatalog.MAP_TYPE_AMAP)
        val targetPkg = activePackage.ifBlank { resolvePreferredPackageForType(fallbackMapType) }
        return expandPackageFullscreen(targetPkg)
    }

    /**
     * 将指定地图包先解绑释放虚拟屏，再以 `Display.DEFAULT_DISPLAY` 全屏拉起至车机主屏幕。
     */
    fun expandPackageFullscreen(rawPkg: String): JSONObject {
        val targetPkg = rawPkg.trim()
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
                startActivityWithOptions(launchIntent, opts.toBundle())
            } else {
                startActivityWithOptions(launchIntent, null)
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
     */
    fun reembedFromFullscreenIfNeeded(): Boolean {
        if (!expandedToFullscreen) return false
        expandedToFullscreen = false
        val pkg = fullscreenPackage.ifBlank { activePackage }
        fullscreenPackage = ""
        if (pkg.isBlank()) return false
        return openAppInPip(
            pkg = pkg,
            clearTaskForReembed = true,
            allowFullscreenFallbackOnDenial = false
        ).optBoolean("ok", false)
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
        pendingLaunchAfterPrivilegePkg = ""
        pendingNavigateAfterPrivilege = null
        pendingAllowFullscreenAfterPrivilege = false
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
            startActivityWithOptions(launchIntent, null)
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
