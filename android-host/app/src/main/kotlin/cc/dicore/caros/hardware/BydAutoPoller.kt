package cc.dicore.caros.hardware

import android.app.ActivityManager
import android.content.Context
import android.net.wifi.WifiManager
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * 比亚迪 DiLink 4.0 真车 `context.getSystemService("auto")` 后台 14+ 组零分配批量遥测采样器。
 *
 * v0.2.3 零抖动性能优化：
 * 1. **构造期预编译批次**：在构造阶段一次性编译全部固定采样分组的 `(group, deviceType, floats, names, keys)` 数组，
 *    彻底消除每 `500ms` 轮询重复分配 `ArrayList`、`IntArray` 与 `copyOf()` 引发的 GC 抖动；
 * 2. **宿主环境 IPC `15_000ms` 缓存节流**：对 `ActivityManager`、`WifiManager`、`Settings.System` 跨进程 Binder 查询实施
 *    15 秒时间窗缓存复用，消除每 `500ms` 跨进程系统服务锁争用；
 * 3. 保留分组 `SecurityException` 60 秒静默冷却、`getDoubleArray -> getFloatArray` 回退以及 `deviceType=1007 -> 0` 胎压双通道回退。
 */
class BydAutoPoller(
    private val appContext: Context,
    private val featureIds: Map<String, Int>
) {

    /** 构造期预编译的单组特征批量反射描述符（轮询期零二次数组拷贝）。 */
    internal class CompiledPollBatch(
        val group: String,
        val deviceType: Int,
        val floats: Boolean,
        val names: Array<String>,
        val keys: IntArray
    )

    private class CompiledPlan(
        val featureCountSnapshot: Int,
        val steeringKeys: IntArray?,
        val light: CompiledPollBatch,
        val headlight: CompiledPollBatch,
        val maintenance: CompiledPollBatch,
        val belt: CompiledPollBatch,
        val gear: CompiledPollBatch,
        val slope: CompiledPollBatch,
        val doors: CompiledPollBatch,
        val windows: CompiledPollBatch,
        val wiper: CompiledPollBatch,
        val drive: CompiledPollBatch,
        val tyres1007: CompiledPollBatch,
        val tyres0: CompiledPollBatch,
        val seats: CompiledPollBatch,
        val climate: CompiledPollBatch,
        val energy: CompiledPollBatch,
        val distance: CompiledPollBatch,
        val consumption: CompiledPollBatch,
        val range: CompiledPollBatch,
        val rpm: CompiledPollBatch,
        val journey: CompiledPollBatch
    )

    companion object {
        const val GROUP_DENIED_COOLDOWN_MS = 60_000L
        /** 宿主系统环境指标（内存占用 / Wi-Fi SSID / 屏幕亮度）跨进程 Binder 查询缓存有效期（15,000 ms）。 */
        const val HOST_ENV_CACHE_TTL_MS = 15_000L
        private val DOOR_WINDOW_SIDES = arrayOf("FL", "FR", "RL", "RR")
    }

    private val deniedUntilMs = HashMap<String, Long>()
    private val methodCache = HashMap<String, Method>()
    private var cachedServiceInstance: Any? = null

    /** 构造期预编译的固定采样批次计划。 */
    private var compiledPlan: CompiledPlan = buildCompiledPlan()

    // 宿主环境 Binder IPC 15 秒缓存状态
    private val reusableMemoryInfo = ActivityManager.MemoryInfo()
    private var lastEnvSampleAtMs: Long = Long.MIN_VALUE
    private var cachedMemUsedPct: Int? = null
    private var cachedWifiSsid: String? = null
    private var cachedBrightnessPct: Int? = null

    /** 记录实际触发底层系统服务环境刷新的累计次数（供 L3 15s 节流单元测试精确断言）。 */
    internal var envBinderSampleCount: Int = 0
        private set

    /** 返回构造期已预编译的有效采样批次数量（供 L3 零分配批次单元测试核验）。 */
    internal fun precompiledActiveBatchCount(): Int {
        val p = ensureCompiledPlan()
        return listOf(
            p.light, p.headlight, p.maintenance, p.belt, p.gear, p.slope,
            p.doors, p.windows, p.wiper, p.drive, p.tyres1007, p.seats,
            p.climate, p.energy, p.distance, p.consumption, p.range, p.rpm, p.journey
        ).count { it.keys.isNotEmpty() }
    }

    /**
     * 在后台工作线程对 `auto` 系统服务执行 14+ 分组零分配批量采样，产出供 `RustCoreBridge` 消费的 JSON 补丁。
     */
    @Synchronized
    fun pollBatchSignals(autoService: Any?, elapsedMs: Long): JSONObject {
        if (cachedServiceInstance !== autoService) {
            cachedServiceInstance = autoService
            methodCache.clear()
            deniedUntilMs.clear()
        }
        val plan = ensureCompiledPlan()

        val status = LinkedHashMap<String, String>(20)
        val data = LinkedHashMap<String, Any>(48)

        readSteeringAngle(autoService, elapsedMs, plan.steeringKeys, status)?.let {
            data["steeringAngleDeg"] = it
        }

        batchReadCompiled(data, status, autoService, elapsedMs, plan.light)
        batchReadCompiled(data, status, autoService, elapsedMs, plan.headlight)
        val hlLeft = data.remove("headlightLeft")
        val hlRight = data.remove("headlightRight")
        if (!data.containsKey("headlightLevel")) {
            if (hlLeft != null) data["headlightLevel"] = hlLeft
            else if (hlRight != null) data["headlightLevel"] = hlRight
        }

        batchReadCompiled(data, status, autoService, elapsedMs, plan.maintenance)
        batchReadCompiled(data, status, autoService, elapsedMs, plan.belt)
        batchReadCompiled(data, status, autoService, elapsedMs, plan.gear)
        batchReadCompiled(data, status, autoService, elapsedMs, plan.slope)
        batchReadCompiled(data, status, autoService, elapsedMs, plan.doors)
        batchReadCompiled(data, status, autoService, elapsedMs, plan.windows)
        mergeDoorsAndWindows(data)

        batchReadCompiled(data, status, autoService, elapsedMs, plan.wiper)
        val wiperLv = data.remove("wiperLevel") as? Int
        val wiperSt = data.remove("wiperState") as? Int
        if (wiperLv != null && wiperSt != null) data["wiperOn"] = (wiperLv in 2..9) || wiperSt > 0

        batchReadCompiled(data, status, autoService, elapsedMs, plan.drive)

        // 胎压优先走 deviceType=1007 预编译批次，未读出有效胎压且未触发权限拒绝时回退 deviceType=0 预编译批次
        batchReadCompiled(data, status, autoService, elapsedMs, plan.tyres1007)
        if (!hasAnyTyreReading(data) && deniedUntilMs["tyres"]?.let { it > elapsedMs } != true) {
            batchReadCompiled(data, status, autoService, elapsedMs, plan.tyres0)
        }

        batchReadCompiled(data, status, autoService, elapsedMs, plan.seats)
        batchReadCompiled(data, status, autoService, elapsedMs, plan.climate)
        batchReadCompiled(data, status, autoService, elapsedMs, plan.energy)
        batchReadCompiled(data, status, autoService, elapsedMs, plan.distance)
        (data["totalKm"] as? Int)?.let { rawTotal ->
            val reconciled = BydSignalDecoder.reconcileOdometer(
                rawTotal,
                data["evKm"] as? Int,
                data["hevKm"] as? Int
            )
            data["totalKm"] = reconciled
            if ((data["hevKm"] as? Int)?.let { it > reconciled } == true) data.remove("hevKm")
        }

        batchReadCompiled(data, status, autoService, elapsedMs, plan.consumption)
        batchReadCompiled(data, status, autoService, elapsedMs, plan.range)
        batchReadCompiled(data, status, autoService, elapsedMs, plan.rpm)
        val backupRpm = data.remove("backupRpm")
        val rearRpm = data.remove("rearRpm")
        if (!data.containsKey("engineRpm") && backupRpm != null) data["engineRpm"] = backupRpm
        if (!data.containsKey("motorRpm") && rearRpm != null) data["motorRpm"] = rearRpm

        batchReadCompiled(data, status, autoService, elapsedMs, plan.journey)

        collectHostEnvironmentFields(data, elapsedMs)

        val out = JSONObject()
        for ((k, v) in data) out.put(k, v)
        out.put("channelStatus", JSONObject(status as Map<*, *>))
        return out
    }

    private fun ensureCompiledPlan(): CompiledPlan {
        if (compiledPlan.featureCountSnapshot != featureIds.size) {
            compiledPlan = buildCompiledPlan()
        }
        return compiledPlan
    }

    private fun buildCompiledPlan(): CompiledPlan {
        val steeringFid = (featureIds["BODYWORK_STEERING_WHEEL_ANGEL"]
            ?: featureIds["BODYWORK_STEERING_WHEEL_ANGLE"])?.takeIf { it != 0 }
        val tyrePairs = arrayOf(
            "tyreFL", "TYRE_PRESSURE_VALUE_LEFT_FRONT",
            "tyreFR", "TYRE_PRESSURE_VALUE_RIGHT_FRONT",
            "tyreRL", "TYRE_PRESSURE_VALUE_LEFT_REAR",
            "tyreRR", "TYRE_PRESSURE_VALUE_RIGHT_REAR"
        )
        return CompiledPlan(
            featureCountSnapshot = featureIds.size,
            steeringKeys = steeringFid?.let { intArrayOf(it) },
            light = compileBatch(
                "light", 0, false,
                "lowBeam", "LIGHT_LOW_BEAM_LIGHT",
                "drlOn", "LIGHT_DAY_RUNNING_LIGHT_AUTO_STATE"
            ),
            headlight = compileBatch(
                "headlight", 0, false,
                "headlightLevel", "SET_CMD_HEADLAMP_HEIGHT_LEVEL",
                "headlightLeft", "SET_CMD_LEFT_HEAD_LIGHT_LEVEL",
                "headlightRight", "SET_CMD_RIGHT_HEAD_LIGHT_LEVEL"
            ),
            maintenance = compileBatch(
                "maintenance", 0, false,
                "maintRemainKm", "INSTRUMENT_MAINTENANCE_MILEAGE",
                "maintRemainDays", "INSTRUMENT_MAINTENANCE_TIME"
            ),
            belt = compileBatch("belt", 0, false, "belt", "SAFETY_BELT_COMMAND_AREA_MAIN"),
            gear = compileBatch("gear", 0, false, "gear", "GEARBOX_AUTO_MODE_TYPE"),
            slope = compileBatch("slope", 0, false, "slope", "SENSOR_AUTO_SLOPE"),
            doors = compileBatch(
                "doors", 0, false,
                "doorFL", "INSTRUMENT_DD_LEFT_FRONT_DOOR_STATE",
                "doorFR", "INSTRUMENT_DD_RIGHT_FRONT_DOOR_STATE",
                "doorRL", "INSTRUMENT_DD_LEFT_REAR_DOOR_STATE",
                "doorRR", "INSTRUMENT_DD_RIGHT_REAR_DOOR_STATE"
            ),
            windows = compileBatch(
                "windows", 0, false,
                "windowFL", "BODYWORK_WINDOW_LEFT_FRONT_PERCENT",
                "windowFR", "BODYWORK_WINDOW_RIGHT_FRONT_PERCENT",
                "windowRL", "BODYWORK_WINDOW_LEFT_REAR_PERCENT",
                "windowRR", "BODYWORK_WINDOW_RIGHT_REAR_PERCENT"
            ),
            wiper = compileBatch(
                "wiper", 0, false,
                "wiperLevel", "WIPER_FRONT_WIPER_LEVEL",
                "wiperState", "WIPER_AREA_FRONT_STATE"
            ),
            drive = compileBatch(
                "drive", 0, true,
                "speed", "SPEED_AUTO_SPEED",
                "soc", "STATISTIC_ELEC_PERCENTAGE"
            ),
            tyres1007 = compileBatch("tyres", 1007, false, *tyrePairs),
            tyres0 = compileBatch("tyres", 0, false, *tyrePairs),
            seats = compileBatch(
                "seats", 0, false,
                "driverSeatHeat", "SET_DRIVER_SEAT_HEATING_STATE",
                "passengerSeatHeat", "SET_PASSENGER_SEAT_HEATING_STATE",
                "driverSeatVent", "SET_DRIVER_SEAT_VENTILATING_STATE",
                "passengerSeatVent", "SET_PASSENGER_SEAT_VENTILATING_STATE"
            ),
            climate = compileBatch(
                "climate", 0, false,
                "acOn", "AC_POWER_STATE",
                "acCool", "AC_COMPRESSOR_MODE",
                "acCycleInner", "AC_CYCLE_MODE",
                "acWind", "AC_WIND_LEVEL",
                "acWindMode", "AC_WIND_MODE",
                "acTemp", "AC_TEMP_MAIN",
                "acPassTemp", "AC_TEMP_DEPUTY",
                "innerTemp", "AC_TEMP_INSIDE",
                "outerTemp", "AC_TEMP_OUT",
                "frontDefrost", "AC_DEFROST_FRONT_STATE",
                "mirrorHeat", "AC_DEFROST_REAR_STATE"
            ),
            energy = compileBatch(
                "energy", 0, false,
                "socTarget", "SET_DR_SOC_TARGET",
                "socMode", "CHARGING_SOC_SAVE_SWITCH",
                "regenMode", "SET_DR_ENERGY_FB"
            ),
            distance = compileBatch(
                "distance", 0, false,
                "totalKm", "STATISTIC_TOTAL_MILEAGE",
                "hevKm", "STATISTIC_MILEAGE_HEV",
                "evKm", "STATISTIC_MILEAGE_EV"
            ),
            consumption = compileBatch(
                "consumption", 0, true,
                "totalElecKwh", "STATISTIC_TOTAL_ELEC_CONSUMPTION",
                "totalFuelL", "STATISTIC_TOTAL_FUEL_CONSUMPTION",
                "totalElecPhm", "STATISTIC_TOTAL_ELEC_CON_PHM",
                "totalFuelPhm", "STATISTIC_TOTAL_FUEL_CON_PHM",
                "last50ElecPhm", "STATISTIC_LAST_ELEC_CON_PHM",
                "last50FuelPhm", "STATISTIC_LAST_FUEL_CON_PHM"
            ),
            range = compileBatch(
                "range", 0, false,
                "evRange", "STATISTIC_ELEC_DRIVING_RANGE",
                "fuelRange", "STATISTIC_FUEL_DRIVING_RANGE",
                "fuelPercent", "STATISTIC_FUEL_PERCENTAGE"
            ),
            rpm = compileBatch(
                "rpm", 0, false,
                "engineRpm", "ENGINE_SPEED",
                "backupRpm", "ENGINE_SPEED_GB",
                "motorRpm", "ENGINE_FRONT_MOTOR_SPEED",
                "rearRpm", "ENGINE_REAR_MOTOR_SPEED"
            ),
            journey = compileBatch(
                "journey", 0, true,
                "journeyKm", "INSTRUMENT_2IN1_CURRENT_JOURNEY_DRIVE_MILEAGE"
            )
        )
    }

    private fun compileBatch(
        group: String,
        deviceType: Int,
        floats: Boolean,
        vararg pairs: String
    ): CompiledPollBatch {
        val namesList = ArrayList<String>(pairs.size / 2)
        val keysBuf = IntArray(pairs.size / 2)
        var i = 0
        while (i + 1 < pairs.size) {
            val fid = featureIds[pairs[i + 1]]
            if (fid != null && fid != 0) {
                keysBuf[namesList.size] = fid
                namesList.add(pairs[i])
            }
            i += 2
        }
        return CompiledPollBatch(
            group = group,
            deviceType = deviceType,
            floats = floats,
            names = namesList.toTypedArray(),
            keys = keysBuf.copyOf(namesList.size)
        )
    }

    private fun mergeDoorsAndWindows(data: MutableMap<String, Any>) {
        var anyOpen = false
        var doorCount = 0
        var winCount = 0
        val winArr = JSONArray()
        for (side in DOOR_WINDOW_SIDES) {
            val d = data["door$side"]
            if (d is Boolean) {
                doorCount++
                anyOpen = anyOpen || d
            }
            val w = data.remove("window$side")
            if (w is Int) {
                winArr.put(w)
                winCount++
            }
        }
        if (anyOpen || doorCount == 4) data["doorOpen"] = anyOpen
        if (winCount == 4) data["windows"] = winArr
    }

    private fun readSteeringAngle(
        service: Any?,
        nowMs: Long,
        steeringKeys: IntArray?,
        status: MutableMap<String, String>
    ): Double? {
        val keys = steeringKeys ?: return null
        val raw = requestArray(service, "steering", "getDoubleArray", 0, keys, nowMs, status) ?: return null
        val deg = when (raw) {
            is DoubleArray -> raw.firstOrNull() ?: Double.NaN
            is FloatArray -> raw.firstOrNull()?.toDouble() ?: Double.NaN
            else -> Double.NaN
        }
        if (!deg.isFinite() || abs(deg) > 1080.0) return null
        status["steering"] = "可读"
        return round(deg * 10.0) / 10.0
    }

    private fun batchReadCompiled(
        out: MutableMap<String, Any>,
        status: MutableMap<String, String>,
        service: Any?,
        nowMs: Long,
        batch: CompiledPollBatch
    ) {
        if (batch.keys.isEmpty()) {
            status[batch.group] = "无字段"
            return
        }
        val raw = requestArray(
            service = service,
            group = batch.group,
            methodName = if (batch.floats) "getDoubleArray" else "getIntArray",
            deviceType = batch.deviceType,
            keys = batch.keys,
            nowMs = nowMs,
            status = status
        ) ?: return

        val names = batch.names
        for (idx in names.indices) {
            val name = names[idx]
            val decoded: Any? = when {
                batch.floats && raw is DoubleArray -> raw[idx]
                    .takeIf { BydSignalDecoder.isValidSignal(name, it) }
                    ?.let { BydSignalDecoder.quantizeFloatField(name, it) }
                batch.floats && raw is FloatArray -> raw[idx].toDouble()
                    .takeIf { BydSignalDecoder.isValidSignal(name, it) }
                    ?.let { BydSignalDecoder.quantizeFloatField(name, it) }
                !batch.floats && raw is IntArray -> BydSignalDecoder.decodeIntField(name, raw[idx])
                else -> null
            }
            if (decoded != null) {
                out[name] = decoded
                status[batch.group] = "可读"
            }
        }
    }

    private fun requestArray(
        service: Any?,
        group: String,
        methodName: String,
        deviceType: Int,
        keys: IntArray,
        nowMs: Long,
        status: MutableMap<String, String>
    ): Any? {
        if (service == null) {
            status[group] = "无服务"
            return null
        }
        if (deniedUntilMs[group]?.let { it > nowMs } == true) {
            status[group] = "未授权"
            return null
        }
        return try {
            val m = methodCache.getOrPut(methodName) {
                try {
                    service.javaClass.getMethod(methodName, Int::class.javaPrimitiveType, IntArray::class.java)
                } catch (nsm: NoSuchMethodException) {
                    if (methodName != "getDoubleArray") throw nsm
                    service.javaClass.getMethod("getFloatArray", Int::class.javaPrimitiveType, IntArray::class.java)
                }
            }
            val res = m.invoke(service, deviceType, keys)
            if (res == null || ReflectArray.getLength(res) != keys.size) {
                status[group] = "响应无效"
                null
            } else {
                status[group] = "无有效值"
                res
            }
        } catch (t: Throwable) {
            val root = if (t is InvocationTargetException && t.cause != null) t.cause!! else t
            if (root is SecurityException) {
                deniedUntilMs[group] = nowMs + GROUP_DENIED_COOLDOWN_MS
                status[group] = "未授权"
            } else {
                status[group] = if (root is NoSuchMethodException) "无接口" else "读取失败"
            }
            null
        }
    }

    private fun hasAnyTyreReading(data: Map<String, Any>): Boolean =
        data.containsKey("tyreFL") || data.containsKey("tyreFR") ||
            data.containsKey("tyreRL") || data.containsKey("tyreRR")

    /**
     * 采集宿主环境指标（RAM 占用率 / Wi-Fi SSID / 屏幕亮度），在 [HOST_ENV_CACHE_TTL_MS]（15 秒）窗口内直接复用内存缓存，
     * 消除每 `500ms` 跨进程调用 `ActivityManager` / `WifiManager` / `Settings.System` 的 Binder 争用。
     */
    @Synchronized
    internal fun collectHostEnvironmentFields(out: MutableMap<String, Any>, nowMs: Long) {
        val cacheValid = lastEnvSampleAtMs != Long.MIN_VALUE &&
            nowMs >= lastEnvSampleAtMs &&
            (nowMs - lastEnvSampleAtMs) < HOST_ENV_CACHE_TTL_MS

        if (!cacheValid) {
            envBinderSampleCount++
            lastEnvSampleAtMs = nowMs

            var sampledMem: Int? = null
            runCatching {
                val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                if (am != null) {
                    am.getMemoryInfo(reusableMemoryInfo)
                    if (reusableMemoryInfo.totalMem > 0L) {
                        sampledMem = (((reusableMemoryInfo.totalMem - reusableMemoryInfo.availMem) * 100.0) /
                            reusableMemoryInfo.totalMem).roundToInt().coerceIn(1, 99)
                    }
                }
            }
            cachedMemUsedPct = sampledMem

            var sampledWifi: String? = null
            runCatching {
                val wm = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val s = wm?.connectionInfo?.ssid?.replace("\"", "")?.trim().orEmpty()
                if (s.isNotEmpty() && !s.equals("<unknown ssid>", ignoreCase = true)) {
                    sampledWifi = s
                }
            }
            cachedWifiSsid = sampledWifi

            var sampledBrightness: Int? = null
            runCatching {
                val b = Settings.System.getInt(appContext.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
                if (b in 0..255) {
                    sampledBrightness = ((b * 100.0) / 255.0).roundToInt().coerceIn(1, 100)
                }
            }
            cachedBrightnessPct = sampledBrightness
        }

        cachedMemUsedPct?.let { out["memUsedPct"] = it }
        cachedWifiSsid?.let { out["wifiSsid"] = it }
        cachedBrightnessPct?.let { out["brightnessPct"] = it }
    }
}
