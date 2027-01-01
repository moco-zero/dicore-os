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
 * 比亚迪 DiLink 4.0 真车 `context.getSystemService("auto")` 后台 14 组批量遥测采样器。
 *
 * 严格运行于独立后台单线程池（`500ms` 周期），具备分组 `SecurityException` 60 秒静默冷却、
 * `getDoubleArray -> getFloatArray` 回退以及 `deviceType=1007 -> 0` 胎压双通道回退。
 */
class BydAutoPoller(
    private val appContext: Context,
    private val featureIds: Map<String, Int>
) {

    companion object {
        const val GROUP_DENIED_COOLDOWN_MS = 60_000L
    }

    private val deniedUntilMs = HashMap<String, Long>()
    private val methodCache = HashMap<String, Method>()
    private var cachedServiceInstance: Any? = null

    /**
     * 在后台工作线程对 `auto` 系统服务执行 14+ 分组批量采样，产出供 `RustCoreBridge.applyRealSignalsPatch` 消费的 JSON 补丁。
     */
    @Synchronized
    fun pollBatchSignals(autoService: Any?, elapsedMs: Long): JSONObject {
        if (cachedServiceInstance !== autoService) {
            cachedServiceInstance = autoService
            methodCache.clear()
            deniedUntilMs.clear()
        }

        val status = LinkedHashMap<String, String>()
        val data = LinkedHashMap<String, Any>()

        readSteeringAngle(autoService, elapsedMs, status)?.let { data["steeringAngleDeg"] = it }

        batchRead(data, status, autoService, elapsedMs, "light", 0, false,
            "lowBeam", "LIGHT_LOW_BEAM_LIGHT", "drlOn", "LIGHT_DAY_RUNNING_LIGHT_AUTO_STATE"
        )
        batchRead(data, status, autoService, elapsedMs, "headlight", 0, false,
            "headlightLevel", "SET_CMD_HEADLAMP_HEIGHT_LEVEL",
            "headlightLeft", "SET_CMD_LEFT_HEAD_LIGHT_LEVEL",
            "headlightRight", "SET_CMD_RIGHT_HEAD_LIGHT_LEVEL"
        )
        val hlLeft = data.remove("headlightLeft")
        val hlRight = data.remove("headlightRight")
        if (!data.containsKey("headlightLevel")) {
            if (hlLeft != null) data["headlightLevel"] = hlLeft
            else if (hlRight != null) data["headlightLevel"] = hlRight
        }

        batchRead(data, status, autoService, elapsedMs, "maintenance", 0, false,
            "maintRemainKm", "INSTRUMENT_MAINTENANCE_MILEAGE",
            "maintRemainDays", "INSTRUMENT_MAINTENANCE_TIME"
        )
        batchRead(data, status, autoService, elapsedMs, "belt", 0, false, "belt", "SAFETY_BELT_COMMAND_AREA_MAIN")
        batchRead(data, status, autoService, elapsedMs, "gear", 0, false, "gear", "GEARBOX_AUTO_MODE_TYPE")
        batchRead(data, status, autoService, elapsedMs, "slope", 0, false, "slope", "SENSOR_AUTO_SLOPE")
        batchRead(data, status, autoService, elapsedMs, "doors", 0, false,
            "doorFL", "INSTRUMENT_DD_LEFT_FRONT_DOOR_STATE", "doorFR", "INSTRUMENT_DD_RIGHT_FRONT_DOOR_STATE",
            "doorRL", "INSTRUMENT_DD_LEFT_REAR_DOOR_STATE", "doorRR", "INSTRUMENT_DD_RIGHT_REAR_DOOR_STATE"
        )
        batchRead(data, status, autoService, elapsedMs, "windows", 0, false,
            "windowFL", "BODYWORK_WINDOW_LEFT_FRONT_PERCENT", "windowFR", "BODYWORK_WINDOW_RIGHT_FRONT_PERCENT",
            "windowRL", "BODYWORK_WINDOW_LEFT_REAR_PERCENT", "windowRR", "BODYWORK_WINDOW_RIGHT_REAR_PERCENT"
        )
        mergeDoorsAndWindows(data)

        batchRead(data, status, autoService, elapsedMs, "wiper", 0, false,
            "wiperLevel", "WIPER_FRONT_WIPER_LEVEL", "wiperState", "WIPER_AREA_FRONT_STATE"
        )
        val wiperLv = data.remove("wiperLevel") as? Int
        val wiperSt = data.remove("wiperState") as? Int
        if (wiperLv != null && wiperSt != null) data["wiperOn"] = (wiperLv in 2..9) || wiperSt > 0

        batchRead(data, status, autoService, elapsedMs, "drive", 0, true,
            "speed", "SPEED_AUTO_SPEED", "soc", "STATISTIC_ELEC_PERCENTAGE"
        )

        // 胎压优先走 deviceType=1007，未读出有效胎压且未触发权限拒绝时自动回退 deviceType=0
        val tyrePairs = arrayOf(
            "tyreFL", "TYRE_PRESSURE_VALUE_LEFT_FRONT", "tyreFR", "TYRE_PRESSURE_VALUE_RIGHT_FRONT",
            "tyreRL", "TYRE_PRESSURE_VALUE_LEFT_REAR", "tyreRR", "TYRE_PRESSURE_VALUE_RIGHT_REAR"
        )
        batchRead(data, status, autoService, elapsedMs, "tyres", 1007, false, *tyrePairs)
        if (!hasAnyTyreReading(data) && deniedUntilMs["tyres"]?.let { it > elapsedMs } != true) {
            batchRead(data, status, autoService, elapsedMs, "tyres", 0, false, *tyrePairs)
        }

        batchRead(data, status, autoService, elapsedMs, "seats", 0, false,
            "driverSeatHeat", "SET_DRIVER_SEAT_HEATING_STATE",
            "passengerSeatHeat", "SET_PASSENGER_SEAT_HEATING_STATE",
            "driverSeatVent", "SET_DRIVER_SEAT_VENTILATING_STATE",
            "passengerSeatVent", "SET_PASSENGER_SEAT_VENTILATING_STATE"
        )
        batchRead(data, status, autoService, elapsedMs, "climate", 0, false,
            "acOn", "AC_POWER_STATE", "acCool", "AC_COMPRESSOR_MODE", "acCycleInner", "AC_CYCLE_MODE",
            "acWind", "AC_WIND_LEVEL", "acWindMode", "AC_WIND_MODE",
            "acTemp", "AC_TEMP_MAIN", "acPassTemp", "AC_TEMP_DEPUTY",
            "innerTemp", "AC_TEMP_INSIDE", "outerTemp", "AC_TEMP_OUT",
            "frontDefrost", "AC_DEFROST_FRONT_STATE", "mirrorHeat", "AC_DEFROST_REAR_STATE"
        )
        batchRead(data, status, autoService, elapsedMs, "energy", 0, false,
            "socTarget", "SET_DR_SOC_TARGET", "socMode", "CHARGING_SOC_SAVE_SWITCH", "regenMode", "SET_DR_ENERGY_FB"
        )
        batchRead(data, status, autoService, elapsedMs, "distance", 0, false,
            "totalKm", "STATISTIC_TOTAL_MILEAGE", "hevKm", "STATISTIC_MILEAGE_HEV", "evKm", "STATISTIC_MILEAGE_EV"
        )
        (data["totalKm"] as? Int)?.let { rawTotal ->
            val reconciled = BydSignalDecoder.reconcileOdometer(rawTotal, data["evKm"] as? Int, data["hevKm"] as? Int)
            data["totalKm"] = reconciled
            if ((data["hevKm"] as? Int)?.let { it > reconciled } == true) data.remove("hevKm")
        }

        batchRead(data, status, autoService, elapsedMs, "consumption", 0, true,
            "totalElecKwh", "STATISTIC_TOTAL_ELEC_CONSUMPTION", "totalFuelL", "STATISTIC_TOTAL_FUEL_CONSUMPTION",
            "totalElecPhm", "STATISTIC_TOTAL_ELEC_CON_PHM", "totalFuelPhm", "STATISTIC_TOTAL_FUEL_CON_PHM",
            "last50ElecPhm", "STATISTIC_LAST_ELEC_CON_PHM", "last50FuelPhm", "STATISTIC_LAST_FUEL_CON_PHM"
        )
        batchRead(data, status, autoService, elapsedMs, "range", 0, false,
            "evRange", "STATISTIC_ELEC_DRIVING_RANGE", "fuelRange", "STATISTIC_FUEL_DRIVING_RANGE",
            "fuelPercent", "STATISTIC_FUEL_PERCENTAGE"
        )
        batchRead(data, status, autoService, elapsedMs, "rpm", 0, false,
            "engineRpm", "ENGINE_SPEED", "backupRpm", "ENGINE_SPEED_GB",
            "motorRpm", "ENGINE_FRONT_MOTOR_SPEED", "rearRpm", "ENGINE_REAR_MOTOR_SPEED"
        )
        val backupRpm = data.remove("backupRpm")
        val rearRpm = data.remove("rearRpm")
        if (!data.containsKey("engineRpm") && backupRpm != null) data["engineRpm"] = backupRpm
        if (!data.containsKey("motorRpm") && rearRpm != null) data["motorRpm"] = rearRpm

        batchRead(data, status, autoService, elapsedMs, "journey", 0, true,
            "journeyKm", "INSTRUMENT_2IN1_CURRENT_JOURNEY_DRIVE_MILEAGE"
        )

        collectHostEnvironmentFields(data)

        val out = JSONObject()
        for ((k, v) in data) out.put(k, v)
        out.put("channelStatus", JSONObject(status as Map<*, *>))
        return out
    }

    private fun mergeDoorsAndWindows(data: MutableMap<String, Any>) {
        var anyOpen = false
        var count = 0
        val winList = ArrayList<Int>(4)
        for (side in arrayOf("FL", "FR", "RL", "RR")) {
            val d = data["door$side"]
            if (d is Boolean) {
                count++
                anyOpen = anyOpen || d
            }
            val w = data.remove("window$side")
            if (w is Int) winList.add(w)
        }
        if (anyOpen || count == 4) data["doorOpen"] = anyOpen
        if (winList.size == 4) data["windows"] = JSONArray(winList)
    }

    private fun readSteeringAngle(service: Any?, nowMs: Long, status: MutableMap<String, String>): Double? {
        val fid = featureIds["BODYWORK_STEERING_WHEEL_ANGEL"]
            ?: featureIds["BODYWORK_STEERING_WHEEL_ANGLE"]
            ?: return null
        if (fid == 0) return null
        val raw = requestArray(service, "steering", "getDoubleArray", 0, intArrayOf(fid), nowMs, status) ?: return null
        val deg = when (raw) {
            is DoubleArray -> raw.firstOrNull() ?: Double.NaN
            is FloatArray -> raw.firstOrNull()?.toDouble() ?: Double.NaN
            else -> Double.NaN
        }
        if (!deg.isFinite() || abs(deg) > 1080.0) return null
        status["steering"] = "可读"
        return round(deg * 10.0) / 10.0
    }

    private fun batchRead(
        out: MutableMap<String, Any>,
        status: MutableMap<String, String>,
        service: Any?,
        nowMs: Long,
        group: String,
        deviceType: Int,
        floats: Boolean,
        vararg pairs: String
    ) {
        val names = ArrayList<String>(pairs.size / 2)
        val keys = IntArray(pairs.size / 2)
        var i = 0
        while (i + 1 < pairs.size) {
            val fid = featureIds[pairs[i + 1]]
            if (fid != null && fid != 0) {
                keys[names.size] = fid
                names.add(pairs[i])
            }
            i += 2
        }
        if (names.isEmpty()) {
            status[group] = "无字段"
            return
        }
        val raw = requestArray(
            service, group, if (floats) "getDoubleArray" else "getIntArray",
            deviceType, keys.copyOf(names.size), nowMs, status
        ) ?: return

        for (idx in names.indices) {
            val name = names[idx]
            val decoded: Any? = when {
                floats && raw is DoubleArray -> raw[idx].takeIf { BydSignalDecoder.isValidSignal(name, it) }
                    ?.let { BydSignalDecoder.quantizeFloatField(name, it) }
                floats && raw is FloatArray -> raw[idx].toDouble().takeIf { BydSignalDecoder.isValidSignal(name, it) }
                    ?.let { BydSignalDecoder.quantizeFloatField(name, it) }
                !floats && raw is IntArray -> BydSignalDecoder.decodeIntField(name, raw[idx])
                else -> null
            }
            if (decoded != null) {
                out[name] = decoded
                status[group] = "可读"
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

    private fun collectHostEnvironmentFields(out: MutableMap<String, Any>) {
        runCatching {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            if (am != null) {
                am.getMemoryInfo(mi)
                if (mi.totalMem > 0L) {
                    out["memUsedPct"] = (((mi.totalMem - mi.availMem) * 100.0) / mi.totalMem).roundToInt().coerceIn(1, 99)
                }
            }
        }
        runCatching {
            val wm = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val s = wm?.connectionInfo?.ssid?.replace("\"", "")?.trim().orEmpty()
            if (s.isNotEmpty() && !s.equals("<unknown ssid>", ignoreCase = true)) out["wifiSsid"] = s
        }
        runCatching {
            val b = Settings.System.getInt(appContext.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
            if (b in 0..255) out["brightnessPct"] = ((b * 100.0) / 255.0).roundToInt().coerceIn(1, 100)
        }
    }
}
