package cc.dicore.caros.hardware

import android.content.Context
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * L3 Android 宿主组件单元测试（v0.2.2 DiLink 4.0 真车 `auto` 系统服务反射遥测与车控专项）：
 * 1. 验证 `BydRawBridge` 扫描 `BYDAutoFeatureIds`（自动补齐 `AC_TEMP_INSIDE` `0x3d800030` / `AC_TEMP_OUT` `0x40400038`）、
 *    `getDoubleArray -> getFloatArray` 回退、`deviceType=1007 -> 0` 胎压回退、`SecurityException` 60 秒分组冷却与会话 `tripKm` 合并；
 * 2. 验证真车模式下 `CarOSNativeBridge` 的 `bydAction` 16+ 项硬件写、`VehicleReader.setInt` 日行灯设备回退、`bydReadFor`/`bydWriteFor` 及底盘安全硬拦截。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BydRealAutoPollerAndControllerTest {

    /** 模拟真车 `android.hardware.bydauto.BYDAutoFeatureIds`（故意省略内外温常量以验证 0x3d800030/0x40400038 自动补齐）。 */
    @Suppress("unused")
    class FakeBydFeatureIds {
        companion object {
            const val SPEED_AUTO_SPEED: Int = 0x10010001
            const val STATISTIC_ELEC_PERCENTAGE: Int = 0x10030001
            const val GEARBOX_AUTO_MODE_TYPE: Int = 0x10020001
            const val BODYWORK_STEERING_WHEEL_ANGEL: Int = 0x10050080
            const val TYRE_PRESSURE_VALUE_LEFT_FRONT: Int = 0x10040001
            const val TYRE_PRESSURE_VALUE_RIGHT_FRONT: Int = 0x10040002
            const val TYRE_PRESSURE_VALUE_LEFT_REAR: Int = 0x10040003
            const val TYRE_PRESSURE_VALUE_RIGHT_REAR: Int = 0x10040004
            const val AC_POWER_STATE: Int = 0x1DE00001
            const val AC_POWER_STATE_SET: Int = 0x1DE00002
            const val AC_TEMP_MAIN: Int = 0x1DE00003
            const val AC_TEMP_MAIN_SET: Int = 0x1DE00004
            const val AC_WIND_LEVEL: Int = 0x1DE00007
            const val AC_WIND_LEVEL_SET: Int = 0x1DE00008
            const val AC_WIND_MODE: Int = 0x1DE00009
            const val AC_WIND_MODE_SET: Int = 0x1DE0000A
            const val SET_DRIVER_SEAT_VENTILATING_STATE: Int = 0x4E300012
            const val SET_DRIVER_SEAT_VENTILATING_STATE_SET: Int = 0x4E300013
            const val SET_DR_SOC_TARGET: Int = 0x4E300037
            const val SET_DR_SOC_TARGET_SET: Int = 0x4E300038
            const val CHARGING_SOC_SAVE_SWITCH: Int = 0x2EA00007
            const val CHARGING_SOC_SAVE_SWITCH_SET: Int = 0x2EA00008
            const val STATISTIC_TOTAL_MILEAGE: Int = 0x10030010
            const val STATISTIC_MILEAGE_HEV: Int = 0x10030011
            const val STATISTIC_MILEAGE_EV: Int = 0x10030012
            const val ENGINE_SPEED: Int = 0x10020010
            const val ENGINE_FRONT_MOTOR_SPEED: Int = 0x10020012
            const val INSTRUMENT_MAINTENANCE_MILEAGE: Int = 0x10070031
            const val BODYWORK_WINDOW_LEFT_FRONT_PERCENT: Int = 0x10050021
            const val BODYWORK_WINDOW_RIGHT_FRONT_PERCENT: Int = 0x10050022
            const val BODYWORK_WINDOW_LEFT_REAR_PERCENT: Int = 0x10050023
            const val BODYWORK_WINDOW_RIGHT_REAR_PERCENT: Int = 0x10050024
            const val LIGHT_DAY_RUNNING_LIGHT_AUTO_STATE_SET: Int = 0x43100046
        }
    }

    /** 模拟 `android.hardware.bydauto.light.BYDAutoLightDevice` 单例，验证日行灯专属设备回退。 */
    class FakeBydAutoLightDevice {
        companion object {
            var lastDayTimeLightArg: Int = -1

            @JvmStatic
            fun getInstance(@Suppress("UNUSED_PARAMETER") ctx: Context): FakeBydAutoLightDevice =
                FakeBydAutoLightDevice()
        }

        @Suppress("unused")
        fun setDayTimeLightState(state: Int): Int {
            lastDayTimeLightArg = state
            return 0
        }
    }

    /** 模拟 DiLink 4.0 `context.getSystemService("auto")` 隐藏系统服务（仅提供 `getFloatArray` 以同时覆盖浮点方法回退）。 */
    class FakeDiLinkAutoService {
        var rawTotalMileageTenths: Int = 185204 // 18520.4 km (ev 11000 + hev 7520)
        var maintenanceSecurityCalls: Int = 0
        val writes = mutableListOf<Triple<Int, Int, Int>>()

        @Suppress("unused")
        fun getIntArray(deviceType: Int, keys: IntArray): IntArray {
            if (keys.contains(FakeBydFeatureIds.INSTRUMENT_MAINTENANCE_MILEAGE)) {
                maintenanceSecurityCalls++
                throw SecurityException("BYDAUTO_INSTRUMENT_GET signature required")
            }
            // 模拟宋PLUS DM-i 上 deviceType=1007 胎压通道返回无效 0，迫使 Poller 自动回退至 deviceType=0
            if (deviceType == 1007 && keys.contains(FakeBydFeatureIds.TYRE_PRESSURE_VALUE_LEFT_FRONT)) {
                return IntArray(keys.size) { 0 }
            }
            return IntArray(keys.size) { idx ->
                when (keys[idx]) {
                    FakeBydFeatureIds.GEARBOX_AUTO_MODE_TYPE -> 4 // "D"
                    FakeBydFeatureIds.TYRE_PRESSURE_VALUE_LEFT_FRONT -> 236 // "2.36bar"
                    FakeBydFeatureIds.TYRE_PRESSURE_VALUE_RIGHT_FRONT -> 234 // "2.34bar"
                    FakeBydFeatureIds.TYRE_PRESSURE_VALUE_LEFT_REAR -> 242 // "2.42bar"
                    FakeBydFeatureIds.TYRE_PRESSURE_VALUE_RIGHT_REAR -> 241 // "2.41bar"
                    FakeBydFeatureIds.AC_POWER_STATE -> 1
                    FakeBydFeatureIds.AC_TEMP_MAIN -> 22
                    FakeBydFeatureIds.AC_WIND_LEVEL -> 4
                    FakeBydFeatureIds.AC_WIND_MODE -> 2 // "face_feet"
                    0x3D800030 -> 25 // 补齐的 AC_TEMP_INSIDE
                    0x40400038 -> 17 // 补齐的 AC_TEMP_OUT
                    FakeBydFeatureIds.SET_DRIVER_SEAT_VENTILATING_STATE -> 3 // raw 3 -> 2 挡
                    FakeBydFeatureIds.SET_DR_SOC_TARGET -> 30
                    FakeBydFeatureIds.CHARGING_SOC_SAVE_SWITCH -> 2 // "force"
                    FakeBydFeatureIds.STATISTIC_TOTAL_MILEAGE -> rawTotalMileageTenths
                    FakeBydFeatureIds.STATISTIC_MILEAGE_EV -> 11000
                    FakeBydFeatureIds.STATISTIC_MILEAGE_HEV -> 7520
                    FakeBydFeatureIds.ENGINE_SPEED -> 1450
                    FakeBydFeatureIds.ENGINE_FRONT_MOTOR_SPEED -> -4680 // 负数转正 -> 4680
                    FakeBydFeatureIds.BODYWORK_WINDOW_LEFT_FRONT_PERCENT -> 0
                    FakeBydFeatureIds.BODYWORK_WINDOW_RIGHT_FRONT_PERCENT -> 0
                    FakeBydFeatureIds.BODYWORK_WINDOW_LEFT_REAR_PERCENT -> 25
                    FakeBydFeatureIds.BODYWORK_WINDOW_RIGHT_REAR_PERCENT -> 25
                    else -> 65535
                }
            }
        }

        @Suppress("unused")
        fun getFloatArray(@Suppress("UNUSED_PARAMETER") deviceType: Int, keys: IntArray): FloatArray =
            FloatArray(keys.size) { idx ->
                when (keys[idx]) {
                    FakeBydFeatureIds.SPEED_AUTO_SPEED -> 82.4f
                    FakeBydFeatureIds.STATISTIC_ELEC_PERCENTAGE -> 74.0f
                    FakeBydFeatureIds.BODYWORK_STEERING_WHEEL_ANGEL -> -36.56f
                    else -> Float.NaN
                }
            }

        @Suppress("unused")
        fun setInt(deviceType: Int, fid: Int, value: Int): Int {
            // 模拟日行灯在 auto.setInt 上返回失败 -1，验证 BYDAutoLightDevice.setDayTimeLightState 回退
            if (fid == FakeBydFeatureIds.LIGHT_DAY_RUNNING_LIGHT_AUTO_STATE_SET) {
                return -1
            }
            writes.add(Triple(deviceType, fid, value))
            return 0
        }
    }

    private object NoopEmitter : HostEventEmitter {
        override fun dispatchEventToJs(type: String, payloadJson: String) {}
        override fun showToast(message: String) {}
        override fun updateMapHoleCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {}
        override fun updateMapPassThrough(enabled: Boolean) {}
        override fun updateImmersiveNavHidden(hidden: Boolean) {}
        override fun performSystemNav(action: String) {}
        override fun openStudioWindow() {}
        override fun syncStudioTheme(themeJson: String) {}
        override fun rebootHostApp() {}
    }

    @Test
    fun testRealAutoBatchPollingCooldownTyreFallbackAndTripMerge() {
        val context: Context = RuntimeEnvironment.getApplication()
        val fakeAuto = FakeDiLinkAutoService()
        val rawBridge = BydRawBridge(
            appContext = context,
            autoServiceProvider = { fakeAuto },
            classResolver = { clsName ->
                when (clsName) {
                    BydRawBridge.BYD_FEATURE_IDS_CLASS -> FakeBydFeatureIds::class.java
                    "android.hardware.bydauto.light.BYDAutoLightDevice" -> FakeBydAutoLightDevice::class.java
                    else -> throw ClassNotFoundException(clsName)
                }
            }
        )

        assertEquals(BridgeOperatingMode.BYD_HARDWARE_REFLECTION, rawBridge.initialize())
        assertTrue("应自动补齐 AC_TEMP_INSIDE/OUT 2 项特征常量", rawBridge.reflectedFeatureCount >= 35)

        // 第 1 次后台采样（t = 10s）
        val snap1 = JSONObject(rawBridge.sampleRealTelemetryOnWorker(elapsedMs = 10_000L))
        assertTrue(snap1.getBoolean("bydSdk"))
        assertEquals("SDK", snap1.getString("controlChannel"))
        assertFalse(snap1.getBoolean("controlRestricted"))
        val ca1 = snap1.getJSONObject("controlAccess")
        assertTrue(ca1.getBoolean("ac"))
        assertTrue(ca1.getBoolean("setting"))
        assertTrue(ca1.getBoolean("charging"))
        assertTrue(ca1.getBoolean("vehicle"))
        assertEquals(82, snap1.getInt("speed"))
        assertEquals(74, snap1.getInt("soc"))
        assertEquals("D", snap1.getString("gear"))
        assertEquals(-36.6, snap1.getDouble("steeringAngleDeg"), 0.01)
        assertEquals("2.36bar", snap1.getString("tyreFL"))
        assertEquals("2.41bar", snap1.getString("tyreRR"))
        assertEquals(22, snap1.getInt("acTemp"))
        assertEquals(25, snap1.getInt("innerTemp"))
        assertEquals(17, snap1.getInt("outerTemp"))
        assertEquals("face_feet", snap1.getString("acWindMode"))
        assertEquals(2, snap1.getInt("driverSeatVent"))
        assertEquals(1450, snap1.getInt("engineRpm"))
        assertEquals(4680, snap1.getInt("motorRpm"))
        assertEquals(18520.4, snap1.getDouble("totalKm"), 0.01)
        assertEquals(25, snap1.getJSONArray("windows").getInt(2))
        assertEquals(1, fakeAuto.maintenanceSecurityCalls)
        assertEquals("未授权", snap1.getJSONObject("channelStatus").getString("maintenance"))

        // 第 2 次后台采样（t = 25s，距上次 15s < 60s 冷却窗口，且行驶了 4.8 km）
        fakeAuto.rawTotalMileageTenths = 185252 // 18525.2 km (+4.8 km)
        val snap2 = JSONObject(rawBridge.sampleRealTelemetryOnWorker(elapsedMs = 25_000L))
        assertEquals("60 秒分组冷却期内不得重复触发 SecurityException Binder 调用", 1, fakeAuto.maintenanceSecurityCalls)
        assertEquals(18525.2, snap2.getDouble("totalKm"), 0.01)
        assertEquals(4.8, snap2.getDouble("tripKm"), 0.01)
        assertEquals("原车里程", snap2.getString("tripSource"))
    }

    @Test
    fun testRealCarQuickActionsDrlDeviceFallbackAndGenericReadWrite() {
        val context: Context = RuntimeEnvironment.getApplication()
        val fakeAuto = FakeDiLinkAutoService()
        FakeBydAutoLightDevice.lastDayTimeLightArg = -1

        val rawBridge = BydRawBridge(
            appContext = context,
            autoServiceProvider = { fakeAuto },
            classResolver = { clsName ->
                when (clsName) {
                    BydRawBridge.BYD_FEATURE_IDS_CLASS -> FakeBydFeatureIds::class.java
                    "android.hardware.bydauto.light.BYDAutoLightDevice" -> FakeBydAutoLightDevice::class.java
                    else -> throw ClassNotFoundException(clsName)
                }
            }
        )
        rawBridge.initialize()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, NoopEmitter)
        val seatPluginToken = bridge.issueHostPluginContext("core-quick-seats")

        // 0. 未绑定宿主句柄直传明文 "__dashboard__" 或无参调用必须被伪造 caller 防线硬拦截
        assertTrue(JSONObject(bridge.bydAction("ac_temp", """{"value":21}""")).optBoolean("forgedCaller", false))
        assertTrue(JSONObject(bridge.bydWriteFor("__dashboard__", "setting", "SET_DR_SOC_TARGET_SET", 40)).optBoolean("forgedCaller", false))

        // 1. 空调温度与主驾座椅通风真车写入（使用宿主真实绑定的插件上下文句柄）
        val acRes = JSONObject(bridge.bydActionFor(seatPluginToken, "ac_temp", """{"value":21}"""))
        assertTrue(acRes.getBoolean("ok"))
        assertFalse(acRes.getBoolean("simulated"))
        assertTrue(fakeAuto.writes.contains(Triple(1000, FakeBydFeatureIds.AC_TEMP_MAIN_SET, 21)))

        val seatRes = JSONObject(bridge.bydActionFor(seatPluginToken, "driver_seat_vent", """{"enabled":true,"level":3}"""))
        assertTrue(seatRes.getBoolean("ok"))
        assertTrue(fakeAuto.writes.contains(Triple(1023, FakeBydFeatureIds.SET_DRIVER_SEAT_VENTILATING_STATE_SET, 4)))

        // 2. 日间行车灯 auto.setInt 返回 -1 时自动回退 BYDAutoLightDevice.setDayTimeLightState(1)
        val drlRes = JSONObject(bridge.bydActionFor(seatPluginToken, "drl", """{"enabled":true}"""))
        assertTrue(drlRes.getBoolean("ok"))
        assertEquals("BYDAutoLightDevice", drlRes.optString("channel"))
        assertEquals(1, FakeBydAutoLightDevice.lastDayTimeLightArg)

        // 3. bydReadFor / bydWriteFor 真车读写与底盘危险特征硬拦截
        val readRes = JSONObject(bridge.bydReadFor(seatPluginToken, "ac", "AC_TEMP_MAIN", "int"))
        assertTrue(readRes.getBoolean("ok"))
        assertEquals(22, readRes.getInt("value"))
        assertEquals("auto", readRes.getString("source"))

        val writeRes = JSONObject(bridge.bydWriteFor(seatPluginToken, "setting", "SET_DR_SOC_TARGET_SET", 40))
        assertTrue(writeRes.getBoolean("ok"))
        assertTrue(fakeAuto.writes.contains(Triple(1023, FakeBydFeatureIds.SET_DR_SOC_TARGET_SET, 40)))

        val blockedChassis = JSONObject(bridge.bydWriteFor(seatPluginToken, "adas", "0x90010001", 1))
        assertFalse("底盘制动危险特征码必须被 100% 拦截", blockedChassis.getBoolean("ok"))
        bridge.shutdown()
    }

    @Test
    fun testP1Hw1ReadFeatureAdbFallbackRequiresSysShellAndSystemActionsRequireSysControlAsync() {
        val context: Context = RuntimeEnvironment.getApplication()
        cc.dicore.caros.ffi.RustCoreBridge.initKernel(useMockSource = false, filesDir = context.filesDir.absolutePath)
        cc.dicore.caros.bridge.PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)
        cc.dicore.caros.ffi.RustCoreBridge.pluginWrite(
            "tp-zero-reader",
            "manifest.json",
            """{"id":"tp-zero-reader","name":"只读无Shell插件","version":"1.0.0","enabled":true,"permissions":[]}"""
        )
        cc.dicore.caros.ffi.RustCoreBridge.pluginWrite(
            "tp-only-byd-write",
            "manifest.json",
            """{"id":"tp-only-byd-write","name":"仅车控写插件","version":"1.0.0","enabled":true,"permissions":["byd.write"]}"""
        )
        cc.dicore.caros.ffi.RustCoreBridge.pluginWrite(
            "tp-full-sysctrl",
            "manifest.json",
            """{"id":"tp-full-sysctrl","name":"车控+系统控制插件","version":"1.0.0","enabled":true,"permissions":["byd.write","sys.control"]}"""
        )

        // 1. 直接验证 BydAutoController：未获授 sys.shell 时绝不触达 LocalADB；获授 sys.shell 时超时收敛 <= 1500ms；screen 经 asyncIoDispatcher 异步下发零阻塞调用线程
        val adbCalls = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Int>>()
        val screenDone = java.util.concurrent.CountDownLatch(1)
        val callerThreadId = Thread.currentThread().id
        val adbWorkerThreadId = java.util.concurrent.atomic.AtomicLong(-1L)

        val controller = BydAutoController(
            appContext = context,
            featureIds = mapOf("UNKNOWN_UNMAPPED_TEST" to 0x77770001),
            autoServiceProvider = { null },
            classResolver = { throw ClassNotFoundException(it) },
            localAdbProber = { true },
            localAdbExecutor = { cmd, timeoutMs ->
                adbWorkerThreadId.set(Thread.currentThread().id)
                adbCalls.add(cmd to timeoutMs)
                if (cmd.startsWith("input keyevent")) {
                    Thread.sleep(220)
                    screenDone.countDown()
                    """{"ok":true,"exitCode":0,"output":""}"""
                } else {
                    """{"ok":true,"exitCode":0,"output":"0x77770001 = 42 (dumpsys)"}"""
                }
            }
        )

        val unprivRead = controller.readFeature("setting", "UNKNOWN_UNMAPPED_TEST", 0x77770001, "auto", allowPrivilegedAdbFallback = false)
        assertFalse("无 sys.shell 权限时 auto 服务未命中不得回退 LocalADB", unprivRead.optBoolean("ok", true))
        assertEquals("无 sys.shell 权限时 LocalADB 调用次数必须为 0", 0, adbCalls.size)

        val shellRead = controller.readFeature("setting", "UNKNOWN_UNMAPPED_TEST", 0x77770001, "auto", allowPrivilegedAdbFallback = true)
        assertTrue("获授 sys.shell 时应允许回退 LocalADB", shellRead.optBoolean("ok", false))
        assertEquals("LocalADB", shellRead.optString("source"))
        assertEquals(1, adbCalls.size)
        assertTrue("LocalADB dumpsys 回退超时必须 <= 1500ms", adbCalls[0].second <= 1500)

        val ioPool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val t0 = System.nanoTime()
            val screenRes = controller.executeQuickAction(
                rawAction = "screen",
                paramsJson = """{"enabled":false}""",
                rustValidatedResult = JSONObject().put("ok", true),
                asyncIoDispatcher = { task -> ioPool.execute(task) }
            )
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue(screenRes.optBoolean("ok", false))
            assertTrue("screen 动作在异步分发模式下不得阻塞调用方桥接线程（实际耗时 ${elapsedMs}ms）", elapsedMs < 150L)
            assertTrue("后台线程池应在合理时间内执行完 input keyevent 223", screenDone.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("input keyevent 必须在后台线程执行而非同步桥接线程", adbWorkerThreadId.get() != callerThreadId)
            assertTrue(adbCalls.any { it.first == "input keyevent 223" && it.second <= 1500 })
        } finally {
            ioPool.shutdownNow()
        }

        // 2. 验证 CarOSNativeBridge / RustCoreBridge：__dashboard__ 与仅含 byd.write 的插件调 wifi/bluetooth/screen 100% 拒绝 sys.control
        val fakeAuto = FakeDiLinkAutoService()
        val rawBridge = BydRawBridge(
            appContext = context,
            autoServiceProvider = { fakeAuto },
            classResolver = { clsName ->
                if (clsName == BydRawBridge.BYD_FEATURE_IDS_CLASS) FakeBydFeatureIds::class.java
                else throw ClassNotFoundException(clsName)
            }
        )
        rawBridge.initialize()
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, NoopEmitter)
        try {
            val dashToken = bridge.issueHostPluginContext("__dashboard__")
            val onlyBydWriteToken = bridge.issueHostPluginContext("tp-only-byd-write")
            val fullSysCtrlToken = bridge.issueHostPluginContext("tp-full-sysctrl")
            val voiceToken = bridge.issueHostPluginContext("core-ai-voice")

            // 仅含 byd.write 的插件可正常调空调舒适动作，但调 wifi / bluetooth / screen 必须被 sys.control 拦截
            assertTrue(JSONObject(bridge.bydActionFor(onlyBydWriteToken, "ac_temp", """{"value":23}""")).optBoolean("ok", false))
            for (sysAct in listOf("wifi", "bluetooth", "screen")) {
                for (tok in listOf(dashToken, onlyBydWriteToken)) {
                    val denied = JSONObject(bridge.bydActionFor(tok, sysAct, """{"enabled":false}"""))
                    assertFalse("无 sys.control 的主体调 $sysAct 必须被拒", denied.optBoolean("ok", true))
                    assertTrue(denied.optBoolean("denied", false))
                    assertEquals("sys.control", denied.optString("permission"))
                }
                assertTrue(JSONObject(bridge.bydActionFor(fullSysCtrlToken, sysAct, """{"enabled":true}""")).optBoolean("ok", false))
                assertTrue(JSONObject(bridge.bydActionFor(voiceToken, sysAct, """{"enabled":true}""")).optBoolean("ok", false))
            }
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testP1Car1RealCarControlAccessNoServiceZeroFalsePositive403DemotionAltitudeHeadingAndWakeup() {
        val context: Context = RuntimeEnvironment.getApplication()
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
        val shadowLm = org.robolectric.Shadows.shadowOf(lm)
        val gpsLoc = android.location.Location(android.location.LocationManager.GPS_PROVIDER).apply {
            latitude = 34.2658
            longitude = 108.9541
            altitude = 415.74
            bearing = 268.6f
            time = System.currentTimeMillis()
        }
        shadowLm.setLastKnownLocation(android.location.LocationManager.GPS_PROVIDER, gpsLoc)

        var currentAutoSvc: Any? = null
        var acWriteCode = 0
        val autoWithToggle403 = object {
            @Suppress("unused")
            fun getIntArray(@Suppress("UNUSED_PARAMETER") deviceType: Int, keys: IntArray): IntArray =
                IntArray(keys.size) { idx ->
                    when (keys[idx]) {
                        FakeBydFeatureIds.AC_POWER_STATE -> 1
                        FakeBydFeatureIds.AC_TEMP_MAIN -> 23
                        FakeBydFeatureIds.SET_DRIVER_SEAT_VENTILATING_STATE -> 2
                        FakeBydFeatureIds.SET_DR_SOC_TARGET -> 25
                        FakeBydFeatureIds.CHARGING_SOC_SAVE_SWITCH -> 2
                        FakeBydFeatureIds.GEARBOX_AUTO_MODE_TYPE -> 1
                        else -> 0
                    }
                }

            @Suppress("unused")
            fun getFloatArray(@Suppress("UNUSED_PARAMETER") deviceType: Int, keys: IntArray): FloatArray =
                FloatArray(keys.size) { idx ->
                    when (keys[idx]) {
                        FakeBydFeatureIds.SPEED_AUTO_SPEED -> 0.0f
                        FakeBydFeatureIds.STATISTIC_ELEC_PERCENTAGE -> 80.0f
                        else -> 0.0f
                    }
                }

            @Suppress("unused")
            fun setInt(@Suppress("UNUSED_PARAMETER") deviceType: Int, fid: Int, @Suppress("UNUSED_PARAMETER") value: Int): Int =
                if (fid == FakeBydFeatureIds.AC_TEMP_MAIN_SET) acWriteCode else 0

            @Suppress("unused")
            fun setIntArray(@Suppress("UNUSED_PARAMETER") deviceType: Int, @Suppress("UNUSED_PARAMETER") fids: IntArray, @Suppress("UNUSED_PARAMETER") vals: IntArray): Int =
                acWriteCode
        }

        val rawBridge = BydRawBridge(
            appContext = context,
            autoServiceProvider = { currentAutoSvc },
            classResolver = { clsName ->
                if (clsName == BydRawBridge.BYD_FEATURE_IDS_CLASS) FakeBydFeatureIds::class.java
                else throw ClassNotFoundException(clsName)
            }
        )
        assertEquals(BridgeOperatingMode.BYD_HARDWARE_REFLECTION, rawBridge.initialize())

        // 1. autoService == null 全组“无服务”时严禁产生假阳：四域全 false，controlRestricted == true，但海拔航向只读缓存正常提取
        val noSvcSnap = JSONObject(rawBridge.sampleRealTelemetryOnWorker(elapsedMs = 5_000L))
        assertTrue(noSvcSnap.getBoolean("bydSdk"))
        assertEquals("SDK", noSvcSnap.getString("controlChannel"))
        assertTrue(noSvcSnap.getBoolean("controlRestricted"))
        val noSvcCa = noSvcSnap.getJSONObject("controlAccess")
        assertFalse(noSvcCa.getBoolean("ac"))
        assertFalse(noSvcCa.getBoolean("setting"))
        assertFalse(noSvcCa.getBoolean("charging"))
        assertFalse(noSvcCa.getBoolean("vehicle"))
        assertEquals(415.5, noSvcSnap.getDouble("altitudeM"), 0.001)
        assertEquals(269.0, noSvcSnap.getDouble("headingDeg"), 0.001)

        val restrictedCaps = JSONObject(cc.dicore.caros.ffi.RustCoreBridge.getBydCapabilities("""{"uid2000Ready":false}"""))
        assertTrue(restrictedCaps.getBoolean("controlRestricted"))
        assertFalse(restrictedCaps.getBoolean("genericReadReady"))
        assertFalse(restrictedCaps.getBoolean("genericWriteReady"))
        val adbFallbackCaps = JSONObject(cc.dicore.caros.ffi.RustCoreBridge.getBydCapabilities("""{"uid2000Ready":true}"""))
        assertTrue("LocalADB 仅提供只读 dumpsys 回退，不得在 controlRestricted=true 时虚报解除限制", adbFallbackCaps.getBoolean("controlRestricted"))
        assertTrue(adbFallbackCaps.getBoolean("genericReadReady"))
        assertFalse(adbFallbackCaps.getBoolean("genericWriteReady"))
        assertEquals("SDK", adbFallbackCaps.getString("controlChannel"))

        // P1-CAR2: autoService == null 未采样时严禁泄露 SimCar 默认假数据（66729.0 / 5265 / 78% / 2.15bar）
        assertEquals("--", noSvcSnap.getString("tyreFL"))
        assertEquals("等待读取", noSvcSnap.getString("tripSource"))
        for (absentKey in listOf("totalKm", "soc", "maintRemainKm", "maintRemainHevKm", "maintRemainDays", "acTemp", "speed")) {
            assertFalse("真车未采样时严禁向前端回显模拟假字段: $absentKey", noSvcSnap.has(absentKey))
        }

        // 2. autoService 恢复在线后四域正常放行，且执行车控写入触发 onVehicleControlDispatched 高频唤醒
        currentAutoSvc = autoWithToggle403
        val readySnap = JSONObject(rawBridge.sampleRealTelemetryOnWorker(elapsedMs = 6_000L))
        assertFalse(readySnap.getBoolean("controlRestricted"))
        assertTrue(readySnap.getJSONObject("controlAccess").getBoolean("ac"))

        val wakeupCount = java.util.concurrent.atomic.AtomicInteger(0)
        val trackingEmitter = object : HostEventEmitter {
            override fun dispatchEventToJs(type: String, payloadJson: String) {}
            override fun showToast(message: String) {}
            override fun updateMapHoleCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {}
            override fun updateMapPassThrough(enabled: Boolean) {}
            override fun updateImmersiveNavHidden(hidden: Boolean) {}
            override fun performSystemNav(action: String) {}
            override fun openStudioWindow() {}
            override fun syncStudioTheme(themeJson: String) {}
            override fun rebootHostApp() {}
            override fun onVehicleControlDispatched() {
                wakeupCount.incrementAndGet()
            }
        }
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, trackingEmitter)
        try {
            val navToken = bridge.issueHostPluginContext("core-virtual-navbar")
            val okAc = JSONObject(bridge.bydActionFor(navToken, "ac_temp", """{"value":24}"""))
            assertTrue(okAc.getBoolean("ok"))
            assertEquals(1, wakeupCount.get())

            val okWrite = JSONObject(bridge.bydWriteFor(navToken, "setting", "SET_DR_SOC_TARGET_SET", 30))
            assertTrue(okWrite.getBoolean("ok"))
            assertEquals(2, wakeupCount.get())

            // 3. 当硬件对空调域返回 -403 写拒绝时，后续采样立即将 controlAccess.ac 降级为 false（其余三域仍保持 true）
            acWriteCode = -403
            val deniedAc = JSONObject(bridge.bydActionFor(navToken, "ac_temp", """{"value":20}"""))
            assertFalse(deniedAc.getBoolean("ok"))
            assertEquals("失败写不得误触发成功唤醒计数", 2, wakeupCount.get())

            val after403Snap = JSONObject(rawBridge.sampleRealTelemetryOnWorker(elapsedMs = 7_000L))
            val ca403 = after403Snap.getJSONObject("controlAccess")
            assertFalse("触发 -403 的空调域必须立即降级为只读", ca403.getBoolean("ac"))
            assertTrue(ca403.getBoolean("setting"))
            assertTrue(ca403.getBoolean("charging"))
            assertTrue(ca403.getBoolean("vehicle"))
            assertFalse(after403Snap.getBoolean("controlRestricted"))
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testP1Car2ZeroFakeDataTripBaselineInvalidResponseRejectAndConcurrentPollSerialization() {
        val context: Context = RuntimeEnvironment.getApplication()
        java.io.File(context.filesDir, "sim_car.json").writeText(
            """{"totalKm":66729.0,"soc":78,"maintRemainKm":5265,"tyreFL":"2.15bar"}""",
            Charsets.UTF_8
        )

        // 1. 构造一个首拍返回错误数组长度("响应无效")且未提供 distance 里程的 auto 服务
        val inFlight = java.util.concurrent.atomic.AtomicInteger(0)
        val maxConcurrent = java.util.concurrent.atomic.AtomicInteger(0)
        val returnInvalidLength = java.util.concurrent.atomic.AtomicBoolean(true)
        val reportMileage = java.util.concurrent.atomic.AtomicBoolean(false)
        val rawMileageTenths = java.util.concurrent.atomic.AtomicInteger(420000) // 42000.0 km (< 66729.0)

        val stagedAutoSvc = object {
            @Suppress("unused")
            fun getIntArray(@Suppress("UNUSED_PARAMETER") deviceType: Int, keys: IntArray): IntArray {
                val cur = inFlight.incrementAndGet()
                maxConcurrent.updateAndGet { prev -> maxOf(prev, cur) }
                try {
                    Thread.sleep(6L)
                    if (returnInvalidLength.get()) return IntArray(0) // 触发 "响应无效"
                    return IntArray(keys.size) { idx ->
                        when (keys[idx]) {
                            FakeBydFeatureIds.AC_POWER_STATE -> 1
                            FakeBydFeatureIds.AC_TEMP_MAIN -> 24
                            FakeBydFeatureIds.GEARBOX_AUTO_MODE_TYPE -> 1 // "P"
                            FakeBydFeatureIds.STATISTIC_TOTAL_MILEAGE -> if (reportMileage.get()) rawMileageTenths.get() else 65535
                            else -> 65535
                        }
                    }
                } finally {
                    inFlight.decrementAndGet()
                }
            }

            @Suppress("unused")
            fun getFloatArray(@Suppress("UNUSED_PARAMETER") deviceType: Int, keys: IntArray): FloatArray {
                if (returnInvalidLength.get()) return FloatArray(0)
                return FloatArray(keys.size) { idx ->
                    when (keys[idx]) {
                        FakeBydFeatureIds.SPEED_AUTO_SPEED -> 0.0f
                        else -> Float.NaN
                    }
                }
            }
        }

        val rawBridge = BydRawBridge(
            appContext = context,
            autoServiceProvider = { stagedAutoSvc },
            classResolver = { clsName ->
                if (clsName == BydRawBridge.BYD_FEATURE_IDS_CLASS) FakeBydFeatureIds::class.java
                else throw ClassNotFoundException(clsName)
            }
        )
        assertEquals(BridgeOperatingMode.BYD_HARDWARE_REFLECTION, rawBridge.initialize())

        // 阶段 A："响应无效" 时严禁产生 controlAccess 假阳，且严禁读入磁盘 sim_car.json 的 66729.0km / 5265km
        val invalidSnap = JSONObject(rawBridge.sampleRealTelemetryOnWorker(elapsedMs = 1_000L))
        assertTrue("响应无效时 controlRestricted 必须保持 true", invalidSnap.getBoolean("controlRestricted"))
        val invalidCa = invalidSnap.getJSONObject("controlAccess")
        assertFalse(invalidCa.getBoolean("ac"))
        assertFalse(invalidCa.getBoolean("setting"))
        assertFalse(invalidCa.getBoolean("charging"))
        assertFalse(invalidCa.getBoolean("vehicle"))
        assertFalse(invalidSnap.has("totalKm"))
        assertFalse(invalidSnap.has("maintRemainKm"))
        assertEquals("--", invalidSnap.getString("tyreFL"))

        // 阶段 B：恢复正常数组长度但首拍仍无里程（仅 speed=0, gear=P, acTemp=24）-> 产出增量帧且不锁定 66729 假基线
        returnInvalidLength.set(false)
        val firstValidDelta = rawBridge.sampleRealTelemetryDeltaOnWorker(elapsedMs = 2_000L, force = false)
        assertTrue("首次观测到 speed=0/gear=P/acTemp=24 必须触发增量推送", firstValidDelta != null)
        val firstObj = JSONObject(firstValidDelta!!.telemetryJson)
        assertEquals(0, firstObj.getInt("speed"))
        assertEquals("P", firstObj.getString("gear"))
        assertEquals(24, firstObj.getInt("acTemp"))
        assertFalse(firstObj.has("totalKm"))
        assertFalse(firstObj.has("tripKm"))

        // 阶段 C：真实总里程 42000.0 km 到达后推进至 42005.2 km -> tripKm 精确等于 5.2 km（零 13271km 暴增、零 <66729 死锁）
        reportMileage.set(true)
        rawBridge.sampleRealTelemetryDeltaOnWorker(elapsedMs = 3_000L, force = false)
        rawMileageTenths.set(420052)
        val movedDelta = rawBridge.sampleRealTelemetryDeltaOnWorker(elapsedMs = 4_000L, force = false)
        assertTrue(movedDelta != null)
        val movedObj = JSONObject(movedDelta!!.telemetryJson)
        assertEquals(42005.2, movedObj.getDouble("totalKm"), 0.01)
        assertEquals(5.2, movedObj.getDouble("tripKm"), 0.01)
        assertEquals("原车里程", movedObj.getString("tripSource"))

        // 阶段 D：双线程并发触发 sampleRealTelemetryOnWorker 与 sampleRealTelemetryDeltaOnWorker -> 必须严格串行（maxConcurrent == 1）
        maxConcurrent.set(0)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val f1 = pool.submit { repeat(4) { rawBridge.sampleRealTelemetryOnWorker(elapsedMs = 5_000L + it) } }
            val f2 = pool.submit { repeat(4) { rawBridge.sampleRealTelemetryDeltaOnWorker(elapsedMs = 6_000L + it, force = true) } }
            f1.get(5, java.util.concurrent.TimeUnit.SECONDS)
            f2.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("ioExecutor 与 telemetryWorker 并发采样必须经 realTelemetrySampleLock 严格串行化", 1, maxConcurrent.get())
        } finally {
            pool.shutdownNow()
        }
    }
}
