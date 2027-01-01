package cc.dicore.caros.hardware

import java.util.Locale
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * 比亚迪 DiLink 总线原始特征值物理区间校验、单位解码与标准特征码默认表。
 *
 * 100% 对齐原版 `VehicleSignals.valid()`、`decode()`、`floating()` 与 `odometer()` 纯函数规则。
 */
internal object BydSignalDecoder {

    private val AC_WIND_MODES = arrayOf(
        "", "face", "face_feet", "feet", "feet_glass", "glass", "all", "face_glass"
    )

    /** 标准常用 `BYDAutoFeatureIds` 兜底映射（当无头测试注入模拟 `auto` 服务但无系统 `BYDAutoFeatureIds` 类时使用）。 */
    private val DEFAULT_FEATURE_IDS: Map<String, Int> = mapOf(
        "SPEED_AUTO_SPEED" to 0x10010001,
        "GEARBOX_AUTO_MODE_TYPE" to 0x10020001,
        "STATISTIC_ELEC_PERCENTAGE" to 0x10030001,
        "STATISTIC_ELEC_DRIVING_RANGE" to 0x10030002,
        "STATISTIC_FUEL_DRIVING_RANGE" to 0x10030003,
        "STATISTIC_FUEL_PERCENTAGE" to 0x10030004,
        "STATISTIC_TOTAL_MILEAGE" to 0x10030010,
        "STATISTIC_MILEAGE_HEV" to 0x10030011,
        "STATISTIC_MILEAGE_EV" to 0x10030012,
        "STATISTIC_TOTAL_ELEC_CONSUMPTION" to 0x10030020,
        "STATISTIC_TOTAL_FUEL_CONSUMPTION" to 0x10030021,
        "STATISTIC_TOTAL_ELEC_CON_PHM" to 0x10030022,
        "STATISTIC_TOTAL_FUEL_CON_PHM" to 0x10030023,
        "STATISTIC_LAST_ELEC_CON_PHM" to 0x10030024,
        "STATISTIC_LAST_FUEL_CON_PHM" to 0x10030025,
        "TYRE_PRESSURE_VALUE_LEFT_FRONT" to 0x10040001,
        "TYRE_PRESSURE_VALUE_RIGHT_FRONT" to 0x10040002,
        "TYRE_PRESSURE_VALUE_LEFT_REAR" to 0x10040003,
        "TYRE_PRESSURE_VALUE_RIGHT_REAR" to 0x10040004,
        "AC_POWER_STATE" to 0x1DE00001,
        "AC_POWER_STATE_SET" to 0x1DE00002,
        "AC_TEMP_MAIN" to 0x1DE00003,
        "AC_TEMP_MAIN_SET" to 0x1DE00004,
        "AC_TEMP_DEPUTY" to 0x1DE00005,
        "AC_TEMP_DEPUTY_SET" to 0x1DE00006,
        "AC_WIND_LEVEL" to 0x1DE00007,
        "AC_WIND_LEVEL_SET" to 0x1DE00008,
        "AC_WIND_MODE" to 0x1DE00009,
        "AC_WIND_MODE_SET" to 0x1DE0000A,
        "AC_COMPRESSOR_MODE" to 0x1DE0000B,
        "AC_COMPRESSOR_MODE_SET" to 0x1DE0000C,
        "AC_CYCLE_MODE" to 0x1DE0000D,
        "AC_CYCLE_MODE_SET" to 0x1DE0000E,
        "AC_TEMP_INSIDE" to 0x3D800030,
        "AC_TEMP_OUT" to 0x40400038,
        "AC_DEFROST_FRONT_STATE" to 0x1DE0001A,
        "AC_DEFROST_FRONT_STATE_SET" to 0x1DE0001B,
        "AC_DEFROST_REAR_STATE" to 0x1DE0001C,
        "AC_DEFROST_REAR_STATE_SET" to 0x1DE0001D,
        "AC_CTRL_SOURCE_SET" to 0x1DE00040,
        "SET_DRIVER_SEAT_HEATING_STATE" to 0x4E300010,
        "SET_DRIVER_SEAT_HEATING_STATE_SET" to 0x4E300011,
        "SET_DRIVER_SEAT_VENTILATING_STATE" to 0x4E300012,
        "SET_DRIVER_SEAT_VENTILATING_STATE_SET" to 0x4E300013,
        "SET_PASSENGER_SEAT_HEATING_STATE" to 0x4E300014,
        "SET_PASSENGER_SEAT_HEATING_STATE_SET" to 0x4E300015,
        "SET_PASSENGER_SEAT_VENTILATING_STATE" to 0x4E300016,
        "SET_PASSENGER_SEAT_VENTILATING_STATE_SET" to 0x4E300017,
        "SET_DR_ENERGY_FB" to 0x4E300024,
        "SET_DR_ENERGY_FB_SET" to 0x4E300025,
        "SET_DR_SOC_TARGET" to 0x4E300037,
        "SET_DR_SOC_TARGET_SET" to 0x4E300038,
        "CHARGING_SOC_SAVE_SWITCH" to 0x2EA00007,
        "CHARGING_SOC_SAVE_SWITCH_SET" to 0x2EA00008,
        "CHARGING_VTOL_DISCHARGE_SWITCH_SET" to 0x2EA0000B,
        "ADAS_HMA_SWITCH_SET" to 0x38500020,
        "SET_CMD_HEADLAMP_HEIGHT_LEVEL" to 0x43100023,
        "SET_CMD_HEADLAMP_HEIGHT_LEVEL_SET" to 0x43100024,
        "LIGHT_LOW_BEAM_LIGHT" to 0x43100010,
        "LIGHT_DAY_RUNNING_LIGHT_AUTO_STATE" to 0x43100045,
        "LIGHT_DAY_RUNNING_LIGHT_AUTO_STATE_SET" to 0x43100046,
        "BODYWORK_STEERING_WHEEL_ANGEL" to 0x10050080,
        "BODYWORK_WINDOW_LEFT_FRONT_PERCENT" to 0x10050021,
        "BODYWORK_WINDOW_RIGHT_FRONT_PERCENT" to 0x10050022,
        "BODYWORK_WINDOW_LEFT_REAR_PERCENT" to 0x10050023,
        "BODYWORK_WINDOW_RIGHT_REAR_PERCENT" to 0x10050024,
        "INSTRUMENT_DD_LEFT_FRONT_DOOR_STATE" to 0x10050011,
        "INSTRUMENT_DD_RIGHT_FRONT_DOOR_STATE" to 0x10050012,
        "INSTRUMENT_DD_LEFT_REAR_DOOR_STATE" to 0x10050013,
        "INSTRUMENT_DD_RIGHT_REAR_DOOR_STATE" to 0x10050014,
        "INSTRUMENT_MAINTENANCE_MILEAGE" to 0x10070031,
        "INSTRUMENT_MAINTENANCE_TIME" to 0x10070032,
        "INSTRUMENT_2IN1_CURRENT_JOURNEY_DRIVE_MILEAGE" to 0x10070040,
        "ENGINE_SPEED" to 0x10020010,
        "ENGINE_FRONT_MOTOR_SPEED" to 0x10020012,
        "ENGINE_REAR_MOTOR_SPEED" to 0x10020013,
        "WIPER_FRONT_WIPER_LEVEL" to 0x10170001,
        "WIPER_AREA_FRONT_STATE" to 0x10170002,
        "SAFETY_BELT_COMMAND_AREA_MAIN" to 0x10120001,
        "SENSOR_AUTO_SLOPE" to 0x10130001
    )

    /** 仅当反射未扫到系统 `BYDAutoFeatureIds` 类但 `auto` 服务存在时注入标准内置特征码。 */
    fun populateFallbackFeaturesIfEmpty(target: MutableMap<String, Int>) {
        for ((k, v) in DEFAULT_FEATURE_IDS) {
            if (!target.containsKey(k)) target[k] = v
        }
    }

    /** 校验单个物理信号是否处于有效量程（自动过滤 `65535`、`2047`、`4095` 等总线无效哨兵值）。 */
    fun isValidSignal(key: String, v: Double): Boolean {
        if (key == "slope") return v.isFinite() && v in -60.0..60.0
        if (key == "innerTemp" || key == "outerTemp") return v.isFinite() && v in -45.0..90.0 && v == round(v)
        if (!v.isFinite() || v < 0.0 || v == 65535.0) return false
        return when {
            key == "drlOn" -> v == 1.0 || v == 2.0
            key == "headlightLevel" || key == "headlightLeft" || key == "headlightRight" ->
                v in 1.0..11.0 && v == round(v)
            key == "maintRemainKm" || key == "maintRemainHevKm" -> v <= 20_000.0 && v == round(v)
            key == "maintRemainDays" -> v <= 990.0 && v == round(v)
            key == "totalElecKwh" || key == "totalFuelL" -> v <= 500_000.0
            key == "totalElecPhm" || key == "totalFuelPhm" ||
                key == "last50ElecPhm" || key == "last50FuelPhm" -> v <= 99.9
            key.startsWith("window") -> v <= 100.0
            key == "gear" -> v in 1.0..4.0
            key == "wiperLevel" -> v <= 11.0
            key == "wiperState" -> v <= 2.0
            key == "speed" -> v <= 300.0
            key == "soc" -> v <= 100.0
            key == "evRange" -> v == round(v) && v <= 999.0
            key == "fuelRange" -> v == round(v) && v <= 1500.0
            key == "fuelPercent" -> v == round(v) && v <= 100.0
            key == "journeyKm" -> v < 8000.0 && v != 2047.0 && v != 4095.0
            v != round(v) -> false
            key == "engineRpm" || key == "backupRpm" -> v < 8191.0
            key == "motorRpm" || key == "rearRpm" -> v < 20_000.0 && v != 15_000.0
            key.startsWith("tyre") -> v in 50.0..600.0
            key == "acTemp" || key == "acPassTemp" -> v in 17.0..33.0
            key == "acWind" -> v in 1.0..7.0
            key == "acWindMode" -> v in 1.0..7.0
            key.contains("Seat") -> v in 1.0..4.0
            key == "socTarget" -> v in 15.0..70.0
            key == "socMode" || key == "regenMode" -> v == 1.0 || v == 2.0
            key.endsWith("Km") -> v <= 2_000_000.0
            else -> v == 0.0 || v == 1.0
        }
    }

    /** 将整型原始值解码为前端 `car.telemetry` 语义字段值。 */
    fun decodeIntField(key: String, rawVal: Int): Any? {
        var v = rawVal
        if (key == "drlOn") return if (v == 1) true else if (v == 2) false else null
        if (key == "headlightLevel" || key == "headlightLeft" || key == "headlightRight") {
            return if (v in 1..11) (v - 1) / 2.0 else null
        }
        if (key == "maintRemainKm" || key == "maintRemainHevKm") return if (v in 0..20_000) v else null
        if (key == "maintRemainDays") return if (v in 0..990) v else null
        if (key == "motorRpm" || key == "rearRpm") {
            if (v <= -20_000 || v == -10011 || v == -10013 || v == -15_000) return null
            v = abs(v)
        }
        if (!isValidSignal(key, v.toDouble())) return null
        return when {
            key == "gear" -> "PRND".substring(v - 1, v)
            key == "lowBeam" || key == "belt" || key.startsWith("door") -> v == 1
            key.startsWith("tyre") -> String.format(Locale.ROOT, "%.2fbar", v / 100.0)
            key.contains("Seat") -> v - 1
            key == "acWindMode" -> AC_WIND_MODES[v]
            key == "socMode" -> if (v == 2) "force" else "smart"
            key == "regenMode" -> if (v == 2) "high" else "standard"
            key == "acOn" || key == "acCool" || key == "acCycleInner" ||
                key == "frontDefrost" || key == "mirrorHeat" -> v == 1
            else -> v
        }
    }

    /** 对齐原版 `VehicleSignals.floating()` 的浮点采样值量化规则。 */
    fun quantizeFloatField(name: String, value: Double): Number = when (name) {
        "journeyKm", "totalElecPhm", "totalFuelPhm", "last50ElecPhm", "last50FuelPhm" ->
            (value * 10.0).roundToInt() / 10.0
        "totalElecKwh", "totalFuelL" ->
            (value * 100.0).roundToInt() / 100.0
        else -> value.roundToInt()
    }

    /** 对齐原版 `VehicleSignals.odometer()` 的十分之一公里与整公里总里程对账算法。 */
    fun reconcileOdometer(raw: Int, ev: Int?, hev: Int?): Double {
        if (ev != null && hev != null) {
            val combined = ev.toLong() + hev.toLong()
            if (abs(raw - combined) <= 2L) return raw.toDouble()
            if (abs(raw / 10.0 - combined) <= 2.0) return raw / 10.0
        }
        if (hev != null && raw / 10.0 < hev) return raw.toDouble()
        return raw / 10.0
    }
}
