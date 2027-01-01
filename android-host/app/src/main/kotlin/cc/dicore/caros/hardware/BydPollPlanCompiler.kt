package cc.dicore.caros.hardware

/**
 * 构造期预编译的单组特征批量反射描述符（轮询期零二次数组拷贝）。
 */
internal class CompiledPollBatch(
    val group: String,
    val deviceType: Int,
    val floats: Boolean,
    val names: Array<String>,
    val keys: IntArray
)

/**
 * 比亚迪 `auto` 服务 20 组特征批量采样的不可变预编译执行计划。
 */
internal class CompiledPollPlan(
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
) {
    /** 统计包含有效非零 FeatureId 的活跃采样批次数量（排除 `tyres0` 备用回退批次）。 */
    fun activePrimaryBatchCount(): Int = listOf(
        light, headlight, maintenance, belt, gear, slope,
        doors, windows, wiper, drive, tyres1007, seats,
        climate, energy, distance, consumption, range, rpm, journey
    ).count { it.keys.isNotEmpty() }
}

/**
 * 比亚迪 `BYDAutoFeatureIds` 采样分组预编译器（将静态特征映射构建与 [BydAutoPoller] 运行期采样解耦）。
 */
internal object BydPollPlanCompiler {

    fun compile(featureIds: Map<String, Int>): CompiledPollPlan {
        val steeringFid = (featureIds["BODYWORK_STEERING_WHEEL_ANGEL"]
            ?: featureIds["BODYWORK_STEERING_WHEEL_ANGLE"])?.takeIf { it != 0 }
        val tyrePairs = arrayOf(
            "tyreFL", "TYRE_PRESSURE_VALUE_LEFT_FRONT",
            "tyreFR", "TYRE_PRESSURE_VALUE_RIGHT_FRONT",
            "tyreRL", "TYRE_PRESSURE_VALUE_LEFT_REAR",
            "tyreRR", "TYRE_PRESSURE_VALUE_RIGHT_REAR"
        )
        return CompiledPollPlan(
            featureCountSnapshot = featureIds.size,
            steeringKeys = steeringFid?.let { intArrayOf(it) },
            light = compileBatch(
                featureIds, "light", 0, false,
                "lowBeam", "LIGHT_LOW_BEAM_LIGHT",
                "drlOn", "LIGHT_DAY_RUNNING_LIGHT_AUTO_STATE"
            ),
            headlight = compileBatch(
                featureIds, "headlight", 0, false,
                "headlightLevel", "SET_CMD_HEADLAMP_HEIGHT_LEVEL",
                "headlightLeft", "SET_CMD_LEFT_HEAD_LIGHT_LEVEL",
                "headlightRight", "SET_CMD_RIGHT_HEAD_LIGHT_LEVEL"
            ),
            maintenance = compileBatch(
                featureIds, "maintenance", 0, false,
                "maintRemainKm", "INSTRUMENT_MAINTENANCE_MILEAGE",
                "maintRemainDays", "INSTRUMENT_MAINTENANCE_TIME"
            ),
            belt = compileBatch(featureIds, "belt", 0, false, "belt", "SAFETY_BELT_COMMAND_AREA_MAIN"),
            gear = compileBatch(featureIds, "gear", 0, false, "gear", "GEARBOX_AUTO_MODE_TYPE"),
            slope = compileBatch(featureIds, "slope", 0, false, "slope", "SENSOR_AUTO_SLOPE"),
            doors = compileBatch(
                featureIds, "doors", 0, false,
                "doorFL", "INSTRUMENT_DD_LEFT_FRONT_DOOR_STATE",
                "doorFR", "INSTRUMENT_DD_RIGHT_FRONT_DOOR_STATE",
                "doorRL", "INSTRUMENT_DD_LEFT_REAR_DOOR_STATE",
                "doorRR", "INSTRUMENT_DD_RIGHT_REAR_DOOR_STATE"
            ),
            windows = compileBatch(
                featureIds, "windows", 0, false,
                "windowFL", "BODYWORK_WINDOW_LEFT_FRONT_PERCENT",
                "windowFR", "BODYWORK_WINDOW_RIGHT_FRONT_PERCENT",
                "windowRL", "BODYWORK_WINDOW_LEFT_REAR_PERCENT",
                "windowRR", "BODYWORK_WINDOW_RIGHT_REAR_PERCENT"
            ),
            wiper = compileBatch(
                featureIds, "wiper", 0, false,
                "wiperLevel", "WIPER_FRONT_WIPER_LEVEL",
                "wiperState", "WIPER_AREA_FRONT_STATE"
            ),
            drive = compileBatch(
                featureIds, "drive", 0, true,
                "speed", "SPEED_AUTO_SPEED",
                "soc", "STATISTIC_ELEC_PERCENTAGE"
            ),
            tyres1007 = compileBatch(featureIds, "tyres", 1007, false, *tyrePairs),
            tyres0 = compileBatch(featureIds, "tyres", 0, false, *tyrePairs),
            seats = compileBatch(
                featureIds, "seats", 0, false,
                "driverSeatHeat", "SET_DRIVER_SEAT_HEATING_STATE",
                "passengerSeatHeat", "SET_PASSENGER_SEAT_HEATING_STATE",
                "driverSeatVent", "SET_DRIVER_SEAT_VENTILATING_STATE",
                "passengerSeatVent", "SET_PASSENGER_SEAT_VENTILATING_STATE"
            ),
            climate = compileBatch(
                featureIds, "climate", 0, false,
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
                featureIds, "energy", 0, false,
                "socTarget", "SET_DR_SOC_TARGET",
                "socMode", "CHARGING_SOC_SAVE_SWITCH",
                "regenMode", "SET_DR_ENERGY_FB"
            ),
            distance = compileBatch(
                featureIds, "distance", 0, false,
                "totalKm", "STATISTIC_TOTAL_MILEAGE",
                "hevKm", "STATISTIC_MILEAGE_HEV",
                "evKm", "STATISTIC_MILEAGE_EV"
            ),
            consumption = compileBatch(
                featureIds, "consumption", 0, true,
                "totalElecKwh", "STATISTIC_TOTAL_ELEC_CONSUMPTION",
                "totalFuelL", "STATISTIC_TOTAL_FUEL_CONSUMPTION",
                "totalElecPhm", "STATISTIC_TOTAL_ELEC_CON_PHM",
                "totalFuelPhm", "STATISTIC_TOTAL_FUEL_CON_PHM",
                "last50ElecPhm", "STATISTIC_LAST_ELEC_CON_PHM",
                "last50FuelPhm", "STATISTIC_LAST_FUEL_CON_PHM"
            ),
            range = compileBatch(
                featureIds, "range", 0, false,
                "evRange", "STATISTIC_ELEC_DRIVING_RANGE",
                "fuelRange", "STATISTIC_FUEL_DRIVING_RANGE",
                "fuelPercent", "STATISTIC_FUEL_PERCENTAGE"
            ),
            rpm = compileBatch(
                featureIds, "rpm", 0, false,
                "engineRpm", "ENGINE_SPEED",
                "backupRpm", "ENGINE_SPEED_GB",
                "motorRpm", "ENGINE_FRONT_MOTOR_SPEED",
                "rearRpm", "ENGINE_REAR_MOTOR_SPEED"
            ),
            journey = compileBatch(
                featureIds, "journey", 0, true,
                "journeyKm", "INSTRUMENT_2IN1_CURRENT_JOURNEY_DRIVE_MILEAGE"
            )
        )
    }

    private fun compileBatch(
        featureIds: Map<String, Int>,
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
}
