package cc.dicore.caros

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.PluginAssetUnpacker
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.ffi.TelemetryPollDelta
import cc.dicore.caros.hardware.BridgeOperatingMode
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.hardware.CabinLinkageCoordinator
import cc.dicore.caros.hardware.RealCarPollCadenceController
import cc.dicore.caros.hardware.ScreenRotationCoordinator
import cc.dicore.caros.overlay.GlobalBarService
import cc.dicore.caros.pip.MapDayNightSyncHelper
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.service.CarAccessibilityService
import cc.dicore.caros.service.MediaNotificationService
import cc.dicore.caros.service.SodaMusicController
import cc.dicore.caros.ui.CarDashboardWebView
import cc.dicore.caros.ui.StudioWindow
import cc.dicore.caros.ui.TouchPassThroughController
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot

/**
 * DiCore（迪核 CarOS / `cc.dicore.caros`）v2.0 双层 WebView 桌面宿主主容器 Activity。
 *
 * 严格遵循《DiCore 架构与测试总纲 v2.0》三.2 双层叠加与桥接契约：
 * - **Layer 0（底层）**：[PipDisplayHost] 动态对齐前端 `#pip-hole` 物理像素矩形，承载高德/百度导航 `VirtualDisplay`；
 * - **Layer 1（顶层）**：[CarDashboardWebView] 全透明加载虚拟安全域 `https://appassets.androidplatform.net/assets/dashboard/index.html`，
 *   挂载 `"CarOSNative"` 同名桥接并基于 [TouchPassThroughController] 实现零延迟触摸穿透与模态防误触锁死；
 * - **受信覆盖层**：[StudioWindow] 按需懒加载挂载 `"Studio"` 同名桥接，支持顶部居中（`downY < 34dp`, `|downX - width/2| < 110dp`）
 *   长按 `850ms` 原生逃生手势一键呼出插件工作室。
 */
class MainActivity : Activity(), HostEventEmitter {

    companion object {
        /** 车况遥测轮询周期（真车高频 500ms / P 挡静止满 3s 自适应退避 1500ms / 模拟态 1500ms，切后台/STR 立即零功耗挂起）。 */
        internal const val REAL_CAR_POLL_INTERVAL_MS = RealCarPollCadenceController.FAST_POLL_INTERVAL_MS
        internal const val REAL_CAR_PARKED_BACKOFF_INTERVAL_MS =
            RealCarPollCadenceController.PARKED_IDLE_POLL_INTERVAL_MS
        /** 真车车控指令下发后用于捕捉 CAN/LIN ECU（80~300ms）回传状态的延迟增量补采样窗口。 */
        internal const val REAL_CAR_CONTROL_FOLLOWUP_DELAY_MS = 220L
        internal const val SIM_CAR_POLL_INTERVAL_MS = 1500L
        /** 上车冷启动进桌面温和自动续播默认音乐的延迟时间窗（3.5 秒）。 */
        internal const val BOOT_MUSIC_AUTO_RESUME_DELAY_MS = 3500L
        private const val STUDIO_ESCAPE_HOLD_MS = 850L

        @Volatile
        private var activeRef: WeakReference<MainActivity>? = null

        @Volatile
        private var currentlyResumed: Boolean = false

        fun hasActiveInstance(): Boolean = activeRef?.get() != null

        /** 查询桌面宿主当前是否正处于前台可见交互态（`onResume` ~ `onPause`）。 */
        fun isCurrentlyResumed(): Boolean = currentlyResumed && activeRef?.get() != null

        /** 仅供 L3 单元测试重置静态前台标记使用。 */
        internal fun resetResumedStateForTest() {
            currentlyResumed = false
        }

        /** 获取当前前台活跃的 [MainActivity] 引用（供 `RoleManager.ROLE_HOME` 默认桌面授权弹窗发起 `startActivityForResult`）。 */
        fun getActiveActivity(): Activity? = activeRef?.get()

        fun isRealBydHardwareActive(): Boolean =
            activeRef?.get()?.bydRawBridge?.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION

        /** 供 `SimDebugReceiver` / 无障碍服务 / 媒体通知服务跨组件向当前活跃桌面推送全局 JS 事件。 */
        fun dispatchGlobalEvent(type: String, payloadJson: String) {
            activeRef?.get()?.dispatchEventToJs(type, payloadJson)
        }

        /** 供 `SimDebugReceiver` 收到 ADB 仿真广播后实时刷新前端仪表与外设卡片（直接复用 Rust 增量签名，零主线程 JSON 解析）。 */
        fun pushTelemetryToActiveWebView(telemetryJson: String) {
            val active = activeRef?.get() ?: return
            active.restoreFastRealCarPollingOnWakeup()
            val delta = RustCoreBridge.pollTelemetryIfChanged(force = true)
            if (delta != null) {
                active.emitTelemetryDelta(delta)
            } else {
                active.dispatchEventToJs("car.telemetry", telemetryJson)
            }
        }
    }

    lateinit var rootStack: FrameLayout
        private set
    lateinit var layer0PipHost: PipDisplayHost
        private set
    lateinit var layer1DashboardWeb: CarDashboardWebView
        private set
    lateinit var studioWindow: StudioWindow
        private set
    lateinit var carOsBridge: CarOSNativeBridge
        private set
    lateinit var bydRawBridge: BydRawBridge
        private set
    private lateinit var cabinLinkageCoordinator: CabinLinkageCoordinator

    val touchController = TouchPassThroughController()
    internal val realCarPollCadence = RealCarPollCadenceController()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val telemetryScheduleLock = Any()
    /** 独立后台单线程池：在可见期 (onStart~onStop) 执行真车 auto 服务反射读取（500ms 高频 / P 挡静止自适应退避 1500ms），严禁阻塞 UI 主线程。 */
    private val telemetryWorker: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "dicore-byd-telemetry").apply { isDaemon = true }
        }

    @Volatile
    private var telemetrySchedule: ScheduledFuture<*>? = null

    @Volatile
    private var telemetryLoopActive = false

    @Volatile
    internal var currentTelemetryPollIntervalMs: Long = REAL_CAR_POLL_INTERVAL_MS
        private set

    @Volatile
    private var autoScheduleOnTelemetryWorker: Boolean = true
    private var hideSystemNavBar = true

    // 顶部居中长按 850ms 呼出 StudioWindow 原生逃生手势跟踪状态
    private var gestureDownX = 0f
    private var gestureDownY = 0f
    private var gestureArmed = false
    private var gestureTriggered = false
    private val triggerStudioEscapeRunnable = Runnable {
        if (gestureArmed && !studioWindow.isVisibleWindow()) {
            gestureTriggered = true
            studioWindow.showStudio()
        }
    }
    private val bootMusicAutoResumeRunnable = Runnable {
        if (currentlyResumed) {
            SodaMusicController.triggerGentleBootAutoResume(applicationContext)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 若存在旧实例则先释放其虚拟屏，确保全局唯一桌面实例
        activeRef?.get()?.takeIf { it !== this }?.let { prev ->
            prev.layer0PipHost.releaseVirtualDisplay()
            prev.finish()
        }
        activeRef = WeakReference(this)

        // 1. 初始化 BYD 硬件反射探针与 Rust 微内核（自动绑定 filesDir 持久化存储）
        bydRawBridge = BydRawBridge(applicationContext)
        bydRawBridge.initialize()

        // 2. 首次启动将 APK 内全部 14 个 core-* 内置插件原子解包至 files/plugins/
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(applicationContext)

        // 3. 应用默认横屏或用户自定义自适应旋转策略（ui.force_land 默认 "true"）
        applyConfiguredOrientation()
        hideSystemNavBar = RustCoreBridge.getKv("ui.virtual_navbar", "1") != "0"

        // 4. 组装双层视图栈（Layer 0 画中画 + Layer 1 透明 WebView + StudioWindow 受信层）
        layer0PipHost = PipDisplayHost(this).apply {
            onVisibilityChanged = { visible ->
                dispatchEventToJs("pip.visibility", JSONObject().put("visible", visible).toString())
            }
        }

        carOsBridge = CarOSNativeBridge(
            context = applicationContext,
            bydRawBridge = bydRawBridge,
            pipHostProvider = { layer0PipHost },
            emitter = this
        )
        cabinLinkageCoordinator = CabinLinkageCoordinator(
            context = applicationContext,
            emitter = this,
            seatActionExecutor = { action, level ->
                val res = carOsBridge.bydDelegate.actionFor(
                    "__dashboard__",
                    action,
                    JSONObject().put("level", level).toString()
                )
                runCatching { JSONObject(res).optBoolean("ok", false) }.getOrDefault(false)
            }
        )

        layer1DashboardWeb = CarDashboardWebView(
            context = this,
            touchController = touchController,
            isMapDisplayingProvider = { layer0PipHost.isDisplayingMap() },
            onDashboardPageReady = { pushInitialDashboardSnapshots() }
        ).apply {
            onPageSessionReset = { carOsBridge.resetRuntimeSession() }
            hotReloadTicketIssuer = { pluginId -> carOsBridge.issueHostHotReloadTicket(pluginId) }
        }
        layer1DashboardWeb.addJavascriptInterface(carOsBridge, "CarOSNative")

        studioWindow = StudioWindow(
            context = this,
            touchController = touchController,
            networkDelegateProvider = { carOsBridge.networkDelegate },
            hotReloadInvoker = { pluginId, cb ->
                layer1DashboardWeb.requestPluginHotReload(pluginId, cb)
            },
            pluginRevocationHook = { pluginId ->
                carOsBridge.revokeHostPluginContext(pluginId)
            }
        )

        rootStack = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A101D"))
            addView(
                layer0PipHost,
                FrameLayout.LayoutParams(1200, 720, Gravity.TOP or Gravity.START).apply {
                    leftMargin = 16
                    topMargin = 56
                }
            )
            addView(
                layer1DashboardWeb,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                studioWindow,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        setContentView(rootStack)
        applyImmersiveSystemUi()
        layer1DashboardWeb.loadDashboardHome()
        mainHandler.postDelayed(bootMusicAutoResumeRunnable, BOOT_MUSIC_AUTO_RESUME_DELAY_MS)
    }

    override fun onStart() {
        super.onStart()
        RustCoreBridge.setTelemetryActive(true)
        startBackgroundTelemetryLoop()
    }

    private fun startBackgroundTelemetryLoop() {
        synchronized(telemetryScheduleLock) {
            telemetryLoopActive = true
            realCarPollCadence.resetToFast()
            val intervalMs = if (bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION) {
                realCarPollCadence.currentIntervalMs
            } else {
                SIM_CAR_POLL_INTERVAL_MS
            }
            rescheduleTelemetryLocked(initialDelayMs = 0L, intervalMs = intervalMs)
        }
    }

    private fun rescheduleTelemetryLocked(initialDelayMs: Long, intervalMs: Long) {
        telemetrySchedule?.cancel(false)
        if (!telemetryLoopActive) {
            telemetrySchedule = null
            return
        }
        currentTelemetryPollIntervalMs = intervalMs
        if (!autoScheduleOnTelemetryWorker) {
            telemetrySchedule = null
            return
        }
        telemetrySchedule = runCatching {
            telemetryWorker.scheduleWithFixedDelay(
                { executeSingleTelemetryPollTick() },
                initialDelayMs,
                intervalMs,
                TimeUnit.MILLISECONDS
            )
        }.getOrNull()
    }

    /**
     * 执行单拍后台车况遥测增量轮询，并在真车反射模式下驱动 `500ms <-> 1500ms` 驻车静止自适应退避与增量即时唤醒。
     */
    internal fun executeSingleTelemetryPollTick() {
        if (!telemetryLoopActive) return
        val isRealReflection =
            bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION

        // 后台线程执行 Rust 语义指纹增量短路：P 挡静止无变化时直接返回 null，
        // 不向 UI 主线程 post、不调 evaluateJavascript、也不在主线程做任何 JSONObject 二次解析
        val delta = runCatching {
            if (isRealReflection) {
                bydRawBridge.sampleRealTelemetryDeltaOnWorker(force = false)
            } else {
                RustCoreBridge.pollTelemetryIfChanged(force = false)
            }
        }.getOrNull()

        if (isRealReflection) {
            val parkedIdle = bydRawBridge.isCurrentlyParkedIdle()
            synchronized(telemetryScheduleLock) {
                if (telemetryLoopActive) {
                    val targetIntervalMs = realCarPollCadence.recordSampleAndResolveIntervalMs(
                        hasDelta = delta != null,
                        isParkedIdle = parkedIdle
                    )
                    if (targetIntervalMs != currentTelemetryPollIntervalMs) {
                        rescheduleTelemetryLocked(
                            initialDelayMs = targetIntervalMs,
                            intervalMs = targetIntervalMs
                        )
                    }
                }
            }
        }

        if (delta != null) {
            mainHandler.post {
                if (telemetryLoopActive) {
                    emitTelemetryDelta(delta)
                }
            }
        }
    }

    /** 仅供 L3 单元测试替换真车反射模式 [BydRawBridge] 并控制后台线程自动调度开关。 */
    internal fun replaceBydRawBridgeForTesting(
        bridge: BydRawBridge,
        autoScheduleWorker: Boolean = false
    ) {
        synchronized(telemetryScheduleLock) {
            autoScheduleOnTelemetryWorker = autoScheduleWorker
            bydRawBridge = bridge
            if (telemetryLoopActive) {
                realCarPollCadence.resetToFast()
                val intervalMs = if (bridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION) {
                    REAL_CAR_POLL_INTERVAL_MS
                } else {
                    SIM_CAR_POLL_INTERVAL_MS
                }
                rescheduleTelemetryLocked(initialDelayMs = 0L, intervalMs = intervalMs)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        activeRef = WeakReference(this)
        currentlyResumed = true
        GlobalBarService.syncWithHostVisibility(applicationContext, hostInForeground = true)
        ScreenRotationCoordinator.onHostResumed(this)
        restoreFastRealCarPollingOnWakeup()
        CarAccessibilityService.notifyHostResumed(packageName)
        if (::layer0PipHost.isInitialized) {
            layer0PipHost.reembedFromFullscreenIfNeeded()
        }
        applyImmersiveSystemUi()
        dispatchEventToJs("host.resumed", "{}")
        dispatchEventToJs("music.state", MediaNotificationService.latestMusicStateJson())
    }

    override fun onPause() {
        currentlyResumed = false
        super.onPause()
    }

    /** 宿主 `onResume` 或外部遥测唤醒时，若真车轮询处于 `1500ms` 驻车退避态则立即切回 `500ms` 高频采样。 */
    internal fun restoreFastRealCarPollingOnWakeup() {
        if (!::bydRawBridge.isInitialized) return
        synchronized(telemetryScheduleLock) {
            if (telemetryLoopActive &&
                bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION
            ) {
                val wasBackedOff = realCarPollCadence.resetToFast()
                if (wasBackedOff || currentTelemetryPollIntervalMs != REAL_CAR_POLL_INTERVAL_MS) {
                    rescheduleTelemetryLocked(
                        initialDelayMs = 0L,
                        intervalMs = REAL_CAR_POLL_INTERVAL_MS
                    )
                }
            }
        }
    }

    override fun onStop() {
        currentlyResumed = false
        synchronized(telemetryScheduleLock) {
            telemetryLoopActive = false
            telemetrySchedule?.cancel(false)
            telemetrySchedule = null
        }
        mainHandler.removeCallbacks(triggerStudioEscapeRunnable)
        if (::cabinLinkageCoordinator.isInitialized) {
            runCatching { cabinLinkageCoordinator.onBeforeHostStandby() }
        }
        RustCoreBridge.setTelemetryActive(false)
        // 切入后台或车机 STR 熄火待机前立即同步刷盘所有待防抖落盘的 KV 键值，确保零丢数据
        runCatching { RustCoreBridge.flushStorage() }
        GlobalBarService.syncWithHostVisibility(applicationContext, hostInForeground = false)
        super.onStop()
    }

    override fun onDestroy() {
        currentlyResumed = false
        synchronized(telemetryScheduleLock) {
            telemetryLoopActive = false
            telemetrySchedule?.cancel(true)
            telemetrySchedule = null
        }
        runCatching { telemetryWorker.shutdownNow() }
        runCatching { RustCoreBridge.flushStorage() }
        mainHandler.removeCallbacksAndMessages(null)
        if (::cabinLinkageCoordinator.isInitialized) {
            runCatching { cabinLinkageCoordinator.release() }
        }
        if (::carOsBridge.isInitialized) {
            runCatching { carOsBridge.shutdown() }
        }
        if (::studioWindow.isInitialized) {
            runCatching { studioWindow.releaseResources() }
        }
        if (::layer1DashboardWeb.isInitialized) {
            if (::rootStack.isInitialized) {
                runCatching { rootStack.removeView(layer1DashboardWeb) }
            }
            runCatching { layer1DashboardWeb.stopLoading() }
            runCatching { layer1DashboardWeb.removeJavascriptInterface("CarOSNative") }
            runCatching { layer1DashboardWeb.webChromeClient = null }
            runCatching { layer1DashboardWeb.destroy() }
        }
        if (::layer0PipHost.isInitialized) {
            runCatching { layer0PipHost.releaseVirtualDisplay() }
        }
        if (activeRef?.get() === this) activeRef = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        dispatchEventToJs("system.appearance", "{}")
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val cats = intent?.categories.orEmpty()
        val fromIntercept = intent?.getBooleanExtra(CarAccessibilityService.EXTRA_FROM_HOME_INTERCEPT, false) == true
        if (Intent.CATEGORY_HOME in cats || "android.intent.category.HOME_ONLY" in cats || fromIntercept) {
            if (studioWindow.isVisibleWindow()) studioWindow.hideStudio()
            dispatchEventToJs("nav.home", "{}")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (studioWindow.isVisibleWindow()) {
            studioWindow.hideStudio()
        } else {
            dispatchEventToJs("nav.back", "{}")
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        val event = ev ?: return super.dispatchTouchEvent(ev)
        val density = resources.displayMetrics.density.coerceAtLeast(1f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gestureTriggered = false
                val centerOffset = abs(event.x - rootStack.width / 2f)
                if (!studioWindow.isVisibleWindow() &&
                    event.y < 34f * density &&
                    centerOffset < 110f * density
                ) {
                    gestureDownX = event.x
                    gestureDownY = event.y
                    gestureArmed = true
                    mainHandler.removeCallbacks(triggerStudioEscapeRunnable)
                    mainHandler.postDelayed(triggerStudioEscapeRunnable, STUDIO_ESCAPE_HOLD_MS)
                } else {
                    gestureArmed = false
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (gestureArmed &&
                    hypot(event.x - gestureDownX, event.y - gestureDownY) > 12f * density
                ) {
                    gestureArmed = false
                    mainHandler.removeCallbacks(triggerStudioEscapeRunnable)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                gestureArmed = false
                mainHandler.removeCallbacks(triggerStudioEscapeRunnable)
                if (gestureTriggered) {
                    gestureTriggered = false
                    val cancelEv = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancelEv)
                    cancelEv.recycle()
                    return true
                }
            }
        }
        if (gestureTriggered) return true
        return super.dispatchTouchEvent(event)
    }

    // ==================== HostEventEmitter 宿主事件与双层对齐实现 ====================

    override fun dispatchEventToJs(type: String, payloadJson: String) {
        layer1DashboardWeb.emitEventToJs(type, payloadJson)
    }

    override fun showToast(message: String) {
        mainHandler.post { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
    }

    override fun updateMapHoleCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {
        val density = resources.displayMetrics.density
        val holePx = touchController.updateMapHoleRectFromCss(leftCss, topCss, rightCss, bottomCss, density)
        mainHandler.post {
            layer0PipHost.applyHoleRectLayout(holePx)
        }
    }

    override fun updatePipActionButtonCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {
        val density = resources.displayMetrics.density
        touchController.updatePipOverlayActionRectFromCss(leftCss, topCss, rightCss, bottomCss, density)
    }

    override fun updateMapPassThrough(enabled: Boolean) {
        touchController.setBasePassThrough(enabled)
    }

    override fun updateImmersiveNavHidden(hidden: Boolean) {
        hideSystemNavBar = hidden
        mainHandler.post { applyImmersiveSystemUi() }
    }

    override fun performSystemNav(action: String) {
        mainHandler.post {
            when (action.trim().lowercase()) {
                "back" -> dispatchEventToJs("nav.back", "{}")
                "home" -> dispatchEventToJs("nav.home", "{}")
                "orientation" -> applyConfiguredOrientation()
                "rotate_screen", "toggle_rotation" -> {
                    ScreenRotationCoordinator.toggleScreenRotation(this)
                }
                "sync_capsule" -> {
                    GlobalBarService.syncWithHostVisibility(applicationContext, hostInForeground = currentlyResumed)
                }
                "recent", "recents" -> {
                    if (!CarAccessibilityService.performRecents()) {
                        showToast("请先开启「迪核无障碍服务」以呼出系统最近任务")
                    }
                }
            }
        }
    }

    override fun openStudioWindow() {
        studioWindow.showStudio()
    }

    override fun syncStudioTheme(themeJson: String) {
        studioWindow.updateThemeJson(themeJson)
    }

    override fun isTelemetryDispatchActive(): Boolean = telemetryLoopActive

    override fun onVehicleControlDispatched() {
        restoreFastRealCarPollingOnWakeup()
        if (!::bydRawBridge.isInitialized) return
        synchronized(telemetryScheduleLock) {
            if (telemetryLoopActive &&
                autoScheduleOnTelemetryWorker &&
                bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION
            ) {
                runCatching {
                    telemetryWorker.schedule(
                        { executeSingleTelemetryPollTick() },
                        REAL_CAR_CONTROL_FOLLOWUP_DELAY_MS,
                        TimeUnit.MILLISECONDS
                    )
                }
            }
        }
    }

    override fun rebootHostApp() {
        mainHandler.post {
            val launch = packageManager?.getLaunchIntentForPackage(packageName) ?: return@post
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            startActivity(launch)
            finish()
        }
    }

    private fun pushInitialDashboardSnapshots() {
        dispatchEventToJs(
            "pip.visibility",
            JSONObject().put("visible", layer0PipHost.isDisplayingMap()).toString()
        )
        val initialDelta = RustCoreBridge.pollTelemetryIfChanged(force = true)
        if (initialDelta != null) {
            emitTelemetryDelta(initialDelta)
        } else {
            val fallbackJson = RustCoreBridge.getBydTelemetry()
            if (::cabinLinkageCoordinator.isInitialized) {
                cabinLinkageCoordinator.onTelemetryUpdated(fallbackJson)
            }
            dispatchEventToJs("car.telemetry", fallbackJson)
            dispatchEventToJs("car.peripherals", fallbackJson)
        }
        dispatchEventToJs("music.state", MediaNotificationService.latestMusicStateJson())
    }

    private fun emitTelemetryDelta(delta: TelemetryPollDelta) {
        MapDayNightSyncHelper.onTelemetryUpdated(applicationContext, delta.telemetryJson)
        if (::cabinLinkageCoordinator.isInitialized) {
            cabinLinkageCoordinator.onTelemetryUpdated(delta.telemetryJson)
        }
        dispatchEventToJs("car.telemetry", delta.telemetryJson)
        if (delta.peripheralChanged) {
            dispatchEventToJs("car.peripherals", delta.telemetryJson)
        }
    }

    private fun applyConfiguredOrientation() {
        val forceLand = RustCoreBridge.getKv("ui.force_land", "true")
        requestedOrientation = if (forceLand.equals("false", ignoreCase = true)) {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } else {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveSystemUi() {
        var flags = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        if (hideSystemNavBar) {
            flags = flags or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
        window?.decorView?.systemUiVisibility = flags
    }
}
