package cc.dicore.caros

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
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
import cc.dicore.caros.service.BootFlagStore
import cc.dicore.caros.service.BootReceiver
import cc.dicore.caros.service.CarAccessibilityService
import cc.dicore.caros.service.MediaNotificationService
import cc.dicore.caros.service.SodaMusicController
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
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
        /** 车况遥测轮询周期（真车高频 500ms / P 挡静止满 3s 自适应退避 1500ms / 后台跨应用保活 1500ms / 模拟态 1500ms，STR 熄屏立即零功耗挂起）。 */
        internal const val REAL_CAR_POLL_INTERVAL_MS = RealCarPollCadenceController.FAST_POLL_INTERVAL_MS
        internal const val REAL_CAR_PARKED_BACKOFF_INTERVAL_MS =
            RealCarPollCadenceController.PARKED_IDLE_POLL_INTERVAL_MS
        /** 退至后台（如挂 R 挡弹原车 360、全屏高德、汽水音乐）且存在原生消费方时的固定低频零 WebView 开销遥测周期。 */
        internal const val BACKGROUND_KEEPALIVE_POLL_INTERVAL_MS = 1500L
        /** 真车车控指令下发后用于捕捉 CAN/LIN ECU（80~300ms）回传状态的延迟增量补采样窗口。 */
        internal const val REAL_CAR_CONTROL_FOLLOWUP_DELAY_MS = 220L
        internal const val SIM_CAR_POLL_INTERVAL_MS = 1500L
        /** 上车冷启动进桌面温和自动续播默认音乐的延迟时间窗（3.5 秒）。 */
        internal const val BOOT_MUSIC_AUTO_RESUME_DELAY_MS = 3500L
        private const val STUDIO_ESCAPE_HOLD_MS = 850L

        private val storageFlushExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dicore-storage-flusher").apply { isDaemon = true }
        }

        /** 将 KV 持久化落盘异步投递至独立后台单线程执行器，严禁在 UI 主线程同步抢占 Rust 全局锁执行 `sync_all()`。 */
        internal fun flushStorageAsync() {
            runCatching {
                storageFlushExecutor.execute {
                    runCatching { RustCoreBridge.flushStorage() }
                }
            }
        }

        @Volatile
        private var activeRef: WeakReference<MainActivity>? = null

        @Volatile
        private var currentlyResumed: Boolean = false

        /** 仅供 L3 单元测试模拟分屏多窗态（`true` = 分屏，`false` = 全屏，`null` = 读取系统真实 `isInMultiWindowMode`）。 */
        @Volatile
        internal var multiWindowOverrideForTest: Boolean? = null

        fun hasActiveInstance(): Boolean = activeRef?.get() != null

        /** 查询桌面宿主当前是否正处于前台可见交互态（`onResume` ~ `onPause`）。 */
        fun isCurrentlyResumed(): Boolean = currentlyResumed && activeRef?.get() != null

        /**
         * 查询宿主是否正处于「分屏多窗模式且前台可见」：
         * 仅在分屏多窗共存态下跳过无障碍原车桌面重拉起；常规全屏态即使 `onPause` 晚到数毫秒也不漏拦主页键。
         */
        fun isResumedInMultiWindowMode(): Boolean {
            if (!isCurrentlyResumed()) return false
            multiWindowOverrideForTest?.let { return it }
            val act = activeRef?.get() ?: return false
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && act.isInMultiWindowMode
        }

        /** 仅供 L3 单元测试重置静态前台标记使用。 */
        internal fun resetResumedStateForTest() {
            currentlyResumed = false
            multiWindowOverrideForTest = null
        }

        /** 查询当前活跃桌面宿主的底层画中画虚拟屏是否正内嵌投射（或挂起投射）指定包名且未展开至主屏全屏。 */
        fun isPackageEmbeddedInActivePip(rawPkg: String): Boolean {
            val clean = rawPkg.trim()
            if (clean.isEmpty()) return false
            val act = activeRef?.get() ?: return false
            if (!act.isPipHostInitialized()) return false
            val pip = act.layer0PipHost
            return !pip.expandedToFullscreen && pip.currentActiveMapPackage() == clean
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
            if (active::carOsBridge.isInitialized) {
                active.carOsBridge.otaCoordinator.onTelemetryUpdated(telemetryJson)
            }
            val delta = RustCoreBridge.pollTelemetryIfChanged(force = true)
            if (delta != null) {
                active.emitTelemetryDelta(delta)
            } else {
                active.dispatchEventToJs("car.telemetry", telemetryJson)
            }
        }

        /** 供 Shizuku 动态授权完成、Binder 连接变更或无线 ADB 授信状态切换后实时刷新桌面与设置面板。 */
        fun notifyPrivilegeStateChanged() {
            val active = activeRef?.get() ?: return
            active.mainHandler.post {
                if (active.isFinishing) return@post
                active.dispatchEventToJs("host.resumed", "{}")
                active.flushLatestTelemetryToWebViewForce()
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
    internal lateinit var cabinLinkageCoordinator: CabinLinkageCoordinator

    val touchController = TouchPassThroughController()
    internal val realCarPollCadence = RealCarPollCadenceController()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val telemetryScheduleLock = Any()
    /** 独立后台单线程池：前台执行 500ms/1500ms 自适应采样，退后台存在原生消费方时执行 1500ms 零 WebView 开销保活采样，STR 熄屏立即停采。 */
    private val telemetryWorker: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "dicore-byd-telemetry").apply { isDaemon = true }
        }

    @Volatile
    private var telemetrySchedule: ScheduledFuture<*>? = null

    @Volatile
    private var telemetryLoopActive = false

    @Volatile
    private var hostInForegroundWindow = false

    @Volatile
    private var hostScreenInteractive = true

    @Volatile
    internal var isBackgroundKeepAliveActive = false
        private set

    @Volatile
    private var wasStoppedToBackground = false

    @Volatile
    private var pendingForegroundTelemetryFlush = false

    @Volatile
    private var pendingNavHomeOnResume = false

    private val pendingJsReconcileLock = Any()
    private val pendingRpcResultsOnResume = ArrayDeque<String>()
    private var pendingPluginsChangedPayload: String? = null
    private var pendingOtaStatePayload: String? = null
    private var pendingReportsUpdatedOnResume: Boolean = false

    private var screenReceiverRegistered = false

    @Volatile
    internal var currentTelemetryPollIntervalMs: Long = REAL_CAR_POLL_INTERVAL_MS
        private set

    @Volatile
    private var autoScheduleOnTelemetryWorker: Boolean = true
    private var hideSystemNavBar = true

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> handleScreenInteractiveChanged(interactive = false)
                Intent.ACTION_SCREEN_ON -> handleScreenInteractiveChanged(interactive = true)
            }
        }
    }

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

        // 1. 初始化 BYD 硬件反射探针、DE 区开机标记对账、Shizuku 13.x Binder 生命周期监听与 Rust 微内核
        bydRawBridge = BydRawBridge(applicationContext)
        bydRawBridge.initialize()
        BootFlagStore.reconcileWithKernelOnHostCreate(applicationContext)
        ShizukuPrivilegeClient.registerHostListeners()

        // 2. 首次启动将 APK 内全部 14 个 core-* 内置插件原子解包至 files/plugins/
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(applicationContext)

        // 3. 应用默认横屏或用户自定义自适应旋转策略（ui.force_land 默认 "true"）
        applyConfiguredOrientation()
        hideSystemNavBar = RustCoreBridge.getKv("ui.virtual_navbar", "1") != "0"

        // 4. 组装双层视图栈（Layer 0 画中画 + Layer 1 透明 WebView + StudioWindow 受信层）
        layer0PipHost = PipDisplayHost(this).apply {
            toastNotifier = { msg -> showToast(msg) }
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
        hostScreenInteractive = runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isInteractive ?: true
        }.getOrDefault(true)
        registerScreenInteractiveReceiver()
        applyImmersiveSystemUi()
        layer1DashboardWeb.loadDashboardHome()
        mainHandler.postDelayed(bootMusicAutoResumeRunnable, BOOT_MUSIC_AUTO_RESUME_DELAY_MS)
    }

    override fun onStart() {
        super.onStart()
        hostInForegroundWindow = true
        isBackgroundKeepAliveActive = false
        if (wasStoppedToBackground) {
            wasStoppedToBackground = false
            pendingForegroundTelemetryFlush = true
        }
        RustCoreBridge.setTelemetryActive(true)
        if (autoScheduleOnTelemetryWorker && ::carOsBridge.isInitialized) {
            runCatching {
                telemetryWorker.execute {
                    carOsBridge.systemDelegate.refreshPrivilegeReadinessOnWorker()
                }
            }
        }
        if (hostScreenInteractive) {
            startBackgroundTelemetryLoop()
        }
    }

    private fun startBackgroundTelemetryLoop() {
        synchronized(telemetryScheduleLock) {
            telemetryLoopActive = true
            isBackgroundKeepAliveActive = false
            realCarPollCadence.resetToFast()
            val intervalMs = if (bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION) {
                realCarPollCadence.currentIntervalMs
            } else {
                SIM_CAR_POLL_INTERVAL_MS
            }
            rescheduleTelemetryLocked(initialDelayMs = 0L, intervalMs = intervalMs)
        }
    }

    /**
     * 退至后台（`onStop` 后未 `onDestroy` 且屏幕点亮）时切换至固定 `1500ms` 零 WebView 开销原生保活采样模式。
     */
    private fun startLowFreqBackgroundKeepAliveTelemetry() {
        RustCoreBridge.setTelemetryActive(true)
        synchronized(telemetryScheduleLock) {
            telemetryLoopActive = true
            isBackgroundKeepAliveActive = true
            rescheduleTelemetryLocked(
                initialDelayMs = BACKGROUND_KEEPALIVE_POLL_INTERVAL_MS,
                intervalMs = BACKGROUND_KEEPALIVE_POLL_INTERVAL_MS
            )
        }
    }

    private fun stopTelemetryLoopCompletely() {
        synchronized(telemetryScheduleLock) {
            telemetryLoopActive = false
            isBackgroundKeepAliveActive = false
            telemetrySchedule?.cancel(false)
            telemetrySchedule = null
        }
        RustCoreBridge.setTelemetryActive(false)
    }

    internal fun isPipHostInitialized(): Boolean = ::layer0PipHost.isInitialized

    /** 查询遥测调度循环当前是否处于活跃态（仅供 L3 单元测试验证后台保活与熄屏停采）。 */
    internal fun isTelemetryLoopRunningForTest(): Boolean = telemetryLoopActive

    /**
     * 判断宿主退至后台时是否存在需要 `1500ms` 低频遥测驱动的原生侧消费方：
     * 1. 全局悬浮灵动返回胶囊开启且已授悬浮窗权限（实时车速与挡位）；
     * 2. 冬夏自动座椅温控 / 挂 R 挡倒车降音 / P 挡解带未关窗提醒任一联动开启；
     * 3. 大灯高德日夜联动未锁定纯白昼/纯黑夜。
     */
    internal fun hasBackgroundTelemetryConsumers(): Boolean {
        val capsuleActive = GlobalBarService.isCapsuleShowing() ||
            GlobalBarService.isGlobalCapsuleEnabledAndPermitted(applicationContext)
        val seasonalSeat = isKvTruthy("linkage.seasonal_seat_auto", false)
        val rGearDuck = isKvTruthy("linkage.r_gear_duck_vol", true)
        val pWinAlert = isKvTruthy("linkage.p_window_alert", true)
        val viewMode = RustCoreBridge.getKv("ui.view_mode", "").trim().lowercase()
        val headlightSync = viewMode != "white" && viewMode != "black" &&
            isKvTruthy("ui.light_delay", true)
        return capsuleActive || seasonalSeat || rGearDuck || pWinAlert || headlightSync
    }

    private fun isKvTruthy(key: String, defaultVal: Boolean): Boolean {
        val raw = RustCoreBridge.getKv(key, if (defaultVal) "true" else "false").trim()
        return raw.equals("true", ignoreCase = true) || raw == "1"
    }

    private fun registerScreenInteractiveReceiver() {
        if (screenReceiverRegistered) return
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(screenStateReceiver, filter)
            screenReceiverRegistered = true
        }
    }

    private fun unregisterScreenInteractiveReceiver() {
        if (!screenReceiverRegistered) return
        screenReceiverRegistered = false
        runCatching { unregisterReceiver(screenStateReceiver) }
    }

    /**
     * 响应车机熄屏 STR 休眠 (`ACTION_SCREEN_OFF`) 与亮屏唤醒 (`ACTION_SCREEN_ON`)：
     * - 熄屏前立即执行一次驻车未关窗兜底检查与 KV 同步刷盘，随后彻底停止 `telemetrySchedule` 归零功耗；
     * - 亮屏后按当前所处前后台状态恢复 `500ms` 前台轮询或 `1500ms` 后台原生保活。
     */
    internal fun handleScreenInteractiveChanged(interactive: Boolean) {
        if (!interactive) {
            hostScreenInteractive = false
            if (::cabinLinkageCoordinator.isInitialized) {
                runCatching { cabinLinkageCoordinator.onBeforeHostStandby() }
            }
            flushStorageAsync()
            stopTelemetryLoopCompletely()
            return
        }
        hostScreenInteractive = true
        if (isFinishing) return
        if (hostInForegroundWindow) {
            RustCoreBridge.setTelemetryActive(true)
            startBackgroundTelemetryLoop()
        } else {
            if (hasBackgroundTelemetryConsumers()) {
                startLowFreqBackgroundKeepAliveTelemetry()
            }
            BootReceiver.handleStrScreenOn(applicationContext)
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

        if (isRealReflection && hostInForegroundWindow && !isBackgroundKeepAliveActive) {
            val parkedIdle = bydRawBridge.isCurrentlyParkedIdle()
            synchronized(telemetryScheduleLock) {
                if (telemetryLoopActive && hostInForegroundWindow && !isBackgroundKeepAliveActive) {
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
        hostInForegroundWindow = true
        isBackgroundKeepAliveActive = false
        GlobalBarService.syncWithHostVisibility(applicationContext, hostInForeground = true)
        ScreenRotationCoordinator.onHostResumed(this)
        restoreFastRealCarPollingOnWakeup()
        BootFlagStore.setUserStayingOnOemHome(applicationContext, false)
        CarAccessibilityService.notifyHostResumed(packageName)
        if (::layer0PipHost.isInitialized) {
            layer0PipHost.reembedFromFullscreenIfNeeded()
        }
        applyImmersiveSystemUi()
        reconcileDeferredBackgroundJsEventsOnResume()
        if (::carOsBridge.isInitialized) {
            carOsBridge.lanCompanionServer.onHostResumed(this)
            carOsBridge.otaCoordinator.onHostResumed(this)
        }
        BootFlagStore.consumePendingOtaUpgradeToast(
            context = applicationContext,
            requireCurrentVersionMatch = BuildConfig.VERSION_NAME
        )?.let { msg ->
            showToast(msg)
        }
        if (pendingNavHomeOnResume) {
            pendingNavHomeOnResume = false
            if (studioWindow.isVisibleWindow()) studioWindow.hideStudio()
            dispatchEventToJs("nav.home", "{}")
        }
        if (pendingForegroundTelemetryFlush) {
            pendingForegroundTelemetryFlush = false
            flushLatestTelemetryToWebViewForce()
        }
        dispatchEventToJs("host.resumed", "{}")
        dispatchEventToJs("music.state", MediaNotificationService.latestMusicStateJson())
    }

    override fun onPause() {
        currentlyResumed = false
        super.onPause()
    }

    /** 宿主 `onResume` 或外部遥测唤醒时，若处于前台真车轮询且在 `1500ms` 驻车退避态则立即切回 `500ms` 高频采样。 */
    internal fun restoreFastRealCarPollingOnWakeup() {
        if (!::bydRawBridge.isInitialized) return
        synchronized(telemetryScheduleLock) {
            if (telemetryLoopActive &&
                hostInForegroundWindow &&
                !isBackgroundKeepAliveActive &&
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
        hostInForegroundWindow = false
        wasStoppedToBackground = true
        mainHandler.removeCallbacks(triggerStudioEscapeRunnable)
        // 切入后台时投递至独立后台单线程异步刷盘，严禁在切出外部应用的 UI 主线程同步抢占 Rust 全局锁执行 sync_all()
        flushStorageAsync()
        GlobalBarService.syncWithHostVisibility(applicationContext, hostInForeground = false)
        if (!isFinishing && hostScreenInteractive && hasBackgroundTelemetryConsumers()) {
            startLowFreqBackgroundKeepAliveTelemetry()
        } else {
            stopTelemetryLoopCompletely()
        }
        super.onStop()
    }

    override fun onDestroy() {
        currentlyResumed = false
        hostInForegroundWindow = false
        unregisterScreenInteractiveReceiver()
        synchronized(telemetryScheduleLock) {
            telemetryLoopActive = false
            isBackgroundKeepAliveActive = false
            telemetrySchedule?.cancel(true)
            telemetrySchedule = null
        }
        runCatching { telemetryWorker.shutdownNow() }
        flushStorageAsync()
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
        if (activeRef?.get() === this) {
            runCatching { SodaMusicController.releaseHostResourcesOnDestroy() }
            activeRef = null
        }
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
        if (!currentlyResumed) {
            when (type) {
                "nav.home" -> pendingNavHomeOnResume = true
                "car.telemetry", "car.peripherals" -> pendingForegroundTelemetryFlush = true
                "rpc.result" -> synchronized(pendingJsReconcileLock) {
                    if (pendingRpcResultsOnResume.size >= 32) {
                        pendingRpcResultsOnResume.removeFirst()
                    }
                    pendingRpcResultsOnResume.addLast(payloadJson)
                }
                "plugins.changed" -> synchronized(pendingJsReconcileLock) {
                    pendingPluginsChangedPayload = payloadJson
                }
                "ota.state" -> synchronized(pendingJsReconcileLock) {
                    pendingOtaStatePayload = payloadJson
                }
                "reports.updated" -> synchronized(pendingJsReconcileLock) {
                    pendingReportsUpdatedOnResume = true
                }
            }
            // 后台非前台可见态严禁向 WebView 发起 evaluateJavascript，确保跨应用期间 WebView 0 开销
            return
        }
        val effectivePayload = if ((type == "car.telemetry" || type == "car.peripherals") &&
            ::carOsBridge.isInitialized
        ) {
            carOsBridge.systemDelegate.enrichTelemetryJson(payloadJson, allowBlockingProbe = false)
        } else {
            payloadJson
        }
        layer1DashboardWeb.emitEventToJs(type, effectivePayload)
    }

    /**
     * 在回到前台 `onResume()`（`currentlyResumed == true`）后统一补发后台零 WebView 开销期间挂起的 RPC 回包、
     * 快传插件/报表变更通知，并显式对账一次当前真实 `"pip.visibility"` 状态（彻底消除 `surfaceDestroyed` 后的镂空失步）。
     */
    private fun reconcileDeferredBackgroundJsEventsOnResume() {
        val rpcBatch: List<String>
        val pluginsPayload: String?
        val otaPayload: String?
        val reportsUpdated: Boolean
        synchronized(pendingJsReconcileLock) {
            rpcBatch = pendingRpcResultsOnResume.toList()
            pendingRpcResultsOnResume.clear()
            pluginsPayload = pendingPluginsChangedPayload
            pendingPluginsChangedPayload = null
            otaPayload = pendingOtaStatePayload
            pendingOtaStatePayload = null
            reportsUpdated = pendingReportsUpdatedOnResume
            pendingReportsUpdatedOnResume = false
        }
        for (rpcJson in rpcBatch) {
            dispatchEventToJs("rpc.result", rpcJson)
        }
        if (pluginsPayload != null) {
            dispatchEventToJs("plugins.changed", pluginsPayload)
        }
        if (otaPayload != null) {
            dispatchEventToJs("ota.state", otaPayload)
        }
        if (reportsUpdated) {
            dispatchEventToJs("reports.updated", "{}")
        }
        if (::layer0PipHost.isInitialized) {
            dispatchEventToJs(
                "pip.visibility",
                JSONObject().put("visible", layer0PipHost.isDisplayingMap()).toString()
            )
        }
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

    override fun updatePipSecondaryActionButtonCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {
        val density = resources.displayMetrics.density
        touchController.updatePipSecondaryActionRectFromCss(leftCss, topCss, rightCss, bottomCss, density)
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

    override fun isTelemetryDispatchActive(): Boolean = telemetryLoopActive && currentlyResumed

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

    private fun flushLatestTelemetryToWebViewForce() {
        val forced = RustCoreBridge.pollTelemetryIfChanged(force = true)
        val snapJson = forced?.telemetryJson ?: RustCoreBridge.getBydTelemetry()
        dispatchEventToJs("car.telemetry", snapJson)
        dispatchEventToJs("car.peripherals", snapJson)
    }

    private fun emitTelemetryDelta(delta: TelemetryPollDelta) {
        MapDayNightSyncHelper.onTelemetryUpdated(applicationContext, delta.telemetryJson)
        if (::cabinLinkageCoordinator.isInitialized) {
            cabinLinkageCoordinator.onTelemetryUpdated(delta.telemetryJson)
        }
        if (::carOsBridge.isInitialized) {
            carOsBridge.otaCoordinator.onTelemetryUpdated(delta.telemetryJson)
        }
        GlobalBarService.notifyContentUpdatedIfShowing()
        if (currentlyResumed) {
            dispatchEventToJs("car.telemetry", delta.telemetryJson)
            if (delta.peripheralChanged) {
                dispatchEventToJs("car.peripherals", delta.telemetryJson)
            }
        } else {
            pendingForegroundTelemetryFlush = true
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
