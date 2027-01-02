package cc.dicore.caros.hardware

import cc.dicore.caros.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * [RealCarPollCadenceController]、[BydRawBridge.isCurrentlyParkedIdle] 与 [MainActivity] 真车反射模式自适应驻车退避 L3 单元测试。
 *
 * 覆盖契约：
 * 1. 行驶态（如 `D` 挡或车速 `> 0`）或产生遥测语义增量时，始终维持 `500ms` 高频采样，即使连续 `> 6` 次无增量也不降频；
 * 2. `P` 挡驻车静止（`gear == "P" && speed == 0`）连续 `< 6` 次返回 `null` 时维持 `500ms`，达到第 `6` 次（累计 3 秒）立即退避至 `1500ms`；
 * 3. 退避至 `1500ms` 期间，一旦产生任意遥测增量（如空调温度变化、切入 `D` 挡）或宿主触发 `onStart` / `onResume` 唤醒，立即切回 `500ms`；
 * 4. 真实 `ScheduledExecutorService` 后台线程调度集成验证：进入退避后底层 `auto` 服务 Binder 反射采样周期真实降频为 `1500ms`。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class RealCarPollCadenceControllerTest {

    /** 可动态切换挡位、车速与空调温度并统计底层 Binder 反射调用轮次的模拟 `auto` 服务。 */
    class CountingAdjustableAutoService {
        @Volatile
        var rawGear: Int = 1 // 1 -> "P", 4 -> "D"

        @Volatile
        var speedKmh: Float = 0.0f

        @Volatile
        var acTempMain: Int = 22

        val gearBatchPolls = AtomicInteger(0)

        @Suppress("unused")
        fun getIntArray(@Suppress("UNUSED_PARAMETER") deviceType: Int, keys: IntArray): IntArray {
            if (keys.contains(0x10020001)) {
                gearBatchPolls.incrementAndGet()
            }
            return IntArray(keys.size) { idx ->
                when (keys[idx]) {
                    0x10020001 -> rawGear     // GEARBOX_AUTO_MODE_TYPE
                    0x1DE00001 -> 1           // AC_POWER_STATE
                    0x1DE00003 -> acTempMain  // AC_TEMP_MAIN
                    else -> 65535
                }
            }
        }

        @Suppress("unused")
        fun getFloatArray(@Suppress("UNUSED_PARAMETER") deviceType: Int, keys: IntArray): FloatArray =
            FloatArray(keys.size) { idx ->
                when (keys[idx]) {
                    0x10010001 -> speedKmh    // SPEED_AUTO_SPEED
                    0x10030001 -> 80.0f       // STATISTIC_ELEC_PERCENTAGE
                    else -> Float.NaN
                }
            }
    }

    @Test
    fun testCadenceControllerStateMachineTransitionsAndDrivingExemption() {
        val controller = RealCarPollCadenceController()
        assertEquals(500L, controller.currentIntervalMs)
        assertFalse(controller.isBackedOff)

        // 1. D 挡行驶或等红灯（isParkedIdle = false）即使连续 12 次无增量，也绝不退避，恒为 500ms
        repeat(12) {
            val next = controller.recordSampleAndResolveIntervalMs(hasDelta = false, isParkedIdle = false)
            assertEquals(500L, next)
            assertEquals(0, controller.consecutiveParkedIdleNulls)
            assertFalse(controller.isBackedOff)
        }

        // 2. P 挡静止前 5 次无增量维持 500ms，第 6 次（满 3 秒）精确切换为 1500ms
        for (tick in 1..5) {
            val next = controller.recordSampleAndResolveIntervalMs(hasDelta = false, isParkedIdle = true)
            assertEquals("第 $tick 次 P 挡空采样尚未满 6 次阈值，应保持 500ms", 500L, next)
            assertEquals(tick, controller.consecutiveParkedIdleNulls)
            assertFalse(controller.isBackedOff)
        }
        val sixth = controller.recordSampleAndResolveIntervalMs(hasDelta = false, isParkedIdle = true)
        assertEquals(1500L, sixth)
        assertEquals(6, controller.consecutiveParkedIdleNulls)
        assertTrue(controller.isBackedOff)

        // 3. 退避态下产生任意遥测增量（如 P 挡原地调空调温度 hasDelta = true）立即切回 500ms
        val afterDelta = controller.recordSampleAndResolveIntervalMs(hasDelta = true, isParkedIdle = true)
        assertEquals(500L, afterDelta)
        assertEquals(0, controller.consecutiveParkedIdleNulls)
        assertFalse(controller.isBackedOff)

        // 4. 再次累计 6 次进入 1500ms 退避态后，调用 resetToFast (对应 onStart/onResume) 立即恢复 500ms
        repeat(6) {
            controller.recordSampleAndResolveIntervalMs(hasDelta = false, isParkedIdle = true)
        }
        assertTrue(controller.isBackedOff)
        assertEquals(1500L, controller.currentIntervalMs)
        assertTrue(controller.resetToFast())
        assertFalse(controller.isBackedOff)
        assertEquals(0, controller.consecutiveParkedIdleNulls)
        assertEquals(500L, controller.currentIntervalMs)
    }

    @Test
    fun testMainActivityRealReflectionAdaptiveBackoffAndDeltaOrLifecycleRecovery() {
        val appContext = RuntimeEnvironment.getApplication()
        val autoSvc = CountingAdjustableAutoService()
        val realBridge = BydRawBridge(
            appContext = appContext,
            autoServiceProvider = { autoSvc }
        ).apply { initialize() }
        assertEquals(BridgeOperatingMode.BYD_HARDWARE_REFLECTION, realBridge.operatingMode)

        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = controller.get()
        try {
            // 注入真车反射模式 BydRawBridge，采用单步确定性节拍推进验证完整状态机
            activity.replaceBydRawBridgeForTesting(realBridge, autoScheduleWorker = false)
            assertEquals(500L, activity.currentTelemetryPollIntervalMs)

            // 首拍：从默认快照同步至 autoSvc 初始状态，产出首次增量（保持 500ms）
            activity.executeSingleTelemetryPollTick()
            assertTrue(realBridge.isCurrentlyParkedIdle())
            assertEquals(500L, activity.currentTelemetryPollIntervalMs)
            assertEquals(0, activity.realCarPollCadence.consecutiveParkedIdleNulls)

            // 连续 5 拍 P 挡静止且无任何状态变化 -> sampleRealTelemetryDeltaOnWorker 返回 null，仍保持 500ms
            repeat(5) {
                activity.executeSingleTelemetryPollTick()
            }
            assertEquals(5, activity.realCarPollCadence.consecutiveParkedIdleNulls)
            assertEquals(500L, activity.currentTelemetryPollIntervalMs)

            // 第 6 拍 P 挡静止无增量（满 3 秒）-> 自动将轮询周期退避至 1500ms
            activity.executeSingleTelemetryPollTick()
            assertEquals(6, activity.realCarPollCadence.consecutiveParkedIdleNulls)
            assertTrue(activity.realCarPollCadence.isBackedOff)
            assertEquals(1500L, activity.currentTelemetryPollIntervalMs)

            // 场景 A：P 挡静止期间用户调高主驾空调温度 (22 -> 24°C) 产生遥测增量 -> 立即恢复 500ms 高频轮询
            autoSvc.acTempMain = 24
            activity.executeSingleTelemetryPollTick()
            assertFalse(activity.realCarPollCadence.isBackedOff)
            assertEquals(0, activity.realCarPollCadence.consecutiveParkedIdleNulls)
            assertEquals(500L, activity.currentTelemetryPollIntervalMs)

            // 再次连续 6 拍 P 挡静止无增量 -> 重新进入 1500ms 退避
            repeat(6) {
                activity.executeSingleTelemetryPollTick()
            }
            assertEquals(1500L, activity.currentTelemetryPollIntervalMs)

            // 场景 B：宿主触发 onResume 唤醒或真车车控指令下发唤醒 -> 立即从 1500ms 切回 500ms 高频采样
            activity.restoreFastRealCarPollingOnWakeup()
            assertFalse(activity.realCarPollCadence.isBackedOff)
            assertEquals(500L, activity.currentTelemetryPollIntervalMs)

            repeat(6) {
                activity.executeSingleTelemetryPollTick()
            }
            assertEquals(1500L, activity.currentTelemetryPollIntervalMs)
            activity.onVehicleControlDispatched()
            assertFalse("真车车控指令下发必须立即解除 1500ms 驻车退避恢复 500ms 高频采样", activity.realCarPollCadence.isBackedOff)
            assertEquals(500L, activity.currentTelemetryPollIntervalMs)

            // 再次连续 6 拍 P 挡静止无增量 -> 进入 1500ms 退避，随后执行 onStop -> onStart 生命周期唤醒 -> 切回 500ms
            repeat(6) {
                activity.executeSingleTelemetryPollTick()
            }
            assertEquals(1500L, activity.currentTelemetryPollIntervalMs)
            controller.stop()
            controller.start()
            assertEquals(500L, activity.currentTelemetryPollIntervalMs)
            assertFalse(activity.realCarPollCadence.isBackedOff)

            // 场景 C：挂入 D 挡等红灯或行驶（rawGear=4 -> "D"），即使连续 10 拍无状态变化也保持 500ms 不退避
            autoSvc.rawGear = 4
            autoSvc.speedKmh = 0.0f
            activity.executeSingleTelemetryPollTick() // P -> D 挡位变化帧
            assertFalse(realBridge.isCurrentlyParkedIdle())
            repeat(10) {
                activity.executeSingleTelemetryPollTick()
            }
            assertEquals(0, activity.realCarPollCadence.consecutiveParkedIdleNulls)
            assertEquals(500L, activity.currentTelemetryPollIntervalMs)
        } finally {
            controller.stop().destroy()
        }
    }

    @Test
    fun testRealBackgroundWorkerAutomaticallyThrottlesBinderReflectionAfterThreeSecondsParked() {
        val appContext = RuntimeEnvironment.getApplication()
        val autoSvc = CountingAdjustableAutoService()
        val realBridge = BydRawBridge(
            appContext = appContext,
            autoServiceProvider = { autoSvc }
        ).apply { initialize() }
        // 预先完成首帧对齐，使后续后台定时采样直接进入 P 挡静止无增量观察窗
        realBridge.sampleRealTelemetryDeltaOnWorker(force = true)

        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = controller.get()
        try {
            autoSvc.gearBatchPolls.set(0)
            activity.replaceBydRawBridgeForTesting(realBridge, autoScheduleWorker = true)

            // 等待约 3.2 秒（覆盖 0ms..2500ms 共 6 拍 500ms 空采样），确认后台调度器真实切换至 1500ms
            val deadline = System.currentTimeMillis() + 4_500L
            while (System.currentTimeMillis() < deadline && !activity.realCarPollCadence.isBackedOff) {
                Thread.sleep(80L)
            }
            assertTrue("真实后台线程连续 6 拍 P 挡无增量后必须自动进入退避态", activity.realCarPollCadence.isBackedOff)
            assertEquals(1500L, activity.currentTelemetryPollIntervalMs)

            // 进入 1500ms 退避态后统计 1100ms 窗口内的底层 Binder 反射次数：最多不超过 1 次（若是未退避 500ms 则会有 2~3 次）
            val countAtBackoff = autoSvc.gearBatchPolls.get()
            Thread.sleep(1_100L)
            val pollsDuringBackoffWindow = autoSvc.gearBatchPolls.get() - countAtBackoff
            assertTrue(
                "1500ms 退避窗口 1.1s 内 Binder 反射轮询不得超过 1 次，实际=$pollsDuringBackoffWindow",
                pollsDuringBackoffWindow <= 1
            )

            // P 挡 1500ms 退避期间下发真车车控：必须立即恢复 500ms 并在 ~220ms 窗口内触发延迟增量采样（无需苦等 1.5s）
            val countBeforeControl = autoSvc.gearBatchPolls.get()
            autoSvc.acTempMain = 26
            activity.onVehicleControlDispatched()
            assertEquals(500L, activity.currentTelemetryPollIntervalMs)
            Thread.sleep(360L)
            val pollsWithin360ms = autoSvc.gearBatchPolls.get() - countBeforeControl
            assertTrue(
                "驻车退避态下发车控后 360ms 内必须完成唤醒与 220ms 延迟补采样，实际采样次数=$pollsWithin360ms",
                pollsWithin360ms >= 2
            )
        } finally {
            controller.stop().destroy()
        }
    }
}
