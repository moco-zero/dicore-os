package cc.dicore.caros

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BridgeOperatingMode
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.ui.TransparentUiHost

/**
 * DiCore（迪核桌面）极薄双层桌面宿主主容器 Activity。
 *
 * 双层视图栈结构：
 * - **Layer 0（底层）**：[PipDisplayHost] 承载高德/百度车机导航 `VirtualDisplay` 画中画（Android 7.x 自动优雅降级）；
 * - **Layer 1（顶层）**：[TransparentUiHost] 承载全透明三栏毛玻璃卡片与 `mapHoleRectPx` 触摸空洞穿透控制器。
 *
 * 性能与零待机功耗红线：
 * - 遥测刷新严格按照 60ms 时间窗（~16.6Hz）合并拉取增量快照，杜绝逐信号 UI 抖动；
 * - 在 [onStop]（切入后台、打开全屏第三方应用或车机息屏进入 STR 休眠）时立即挂起遥测帧循环，确保静止待机 CPU `< 1%`。
 */
class MainActivity : Activity() {

    companion object {
        /** 与 Rust 微内核 `DEFAULT_THROTTLE_WINDOW_MS` 对齐的 60ms 帧合并周期（~16.6Hz）。 */
        private const val TELEMETRY_FRAME_INTERVAL_MS = 60L

        /** 比亚迪车速特征在协议层的标准编码（`0x1001_0001`）。 */
        private const val FEATURE_VEHICLE_SPEED = 0x10010001
    }

    private lateinit var rootStack: FrameLayout
    private lateinit var layer0PipHost: PipDisplayHost
    private lateinit var layer1TransparentUi: TransparentUiHost
    private lateinit var bydRawBridge: BydRawBridge

    private val mainHandler = Handler(Looper.getMainLooper())
    private var frameLoopRunning = false

    private val telemetryFrameTask = object : Runnable {
        override fun run() {
            if (!frameLoopRunning) return
            val eventJson = if (bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION) {
                bydRawBridge.pollFeatureOrTickMock(
                    deviceType = 1,
                    featureCode = FEATURE_VEHICLE_SPEED,
                    deltaMs = TELEMETRY_FRAME_INTERVAL_MS
                )
                RustCoreBridge.pollStateDiff()
            } else {
                RustCoreBridge.tickMockAndAuto(TELEMETRY_FRAME_INTERVAL_MS)
            }
            layer1TransparentUi.applyKernelEventJson(eventJson)
            mainHandler.postDelayed(this, TELEMETRY_FRAME_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        bydRawBridge = BydRawBridge(applicationContext)
        bydRawBridge.initialize()

        layer0PipHost = PipDisplayHost(this)
        layer1TransparentUi = TransparentUiHost(this)

        rootStack = FrameLayout(this).apply {
            addView(
                layer0PipHost,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                layer1TransparentUi,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        setContentView(rootStack)
    }

    override fun onStart() {
        super.onStart()
        // 桌面回到前台：唤醒 Rust 微内核遥测通道并启动 60ms 合并节流循环
        RustCoreBridge.setTelemetryActive(true)
        if (!frameLoopRunning) {
            frameLoopRunning = true
            mainHandler.post(telemetryFrameTask)
        }
    }

    override fun onStop() {
        // 桌面退至后台或息屏进入 STR 待机：立即冻结帧循环并挂起微内核遥测（零待机功耗红线）
        frameLoopRunning = false
        mainHandler.removeCallbacks(telemetryFrameTask)
        RustCoreBridge.setTelemetryActive(false)
        super.onStop()
    }

    override fun onDestroy() {
        frameLoopRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        layer0PipHost.releaseVirtualDisplay()
        super.onDestroy()
    }
}
