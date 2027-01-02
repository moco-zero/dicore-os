package cc.dicore.caros.hardware

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.net.wifi.WifiManager
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * 比亚迪 DiLink 4.0 真车 `auto` 服务车控指令编排器与通用特征读写器。
 *
 * 完整对齐 `VehicleSignals.command()` 16 项舒适域指令、`VehicleReader.setInt` 日行灯/大灯高度设备回退、
 * `AC_CTRL_SOURCE_SET` 双数组写入及 `VehicleReader.getFeature` / `LocalADB` 通用特征读写。
 */
class BydAutoController(
    private val appContext: Context,
    private val featureIds: Map<String, Int>,
    private val autoServiceProvider: () -> Any?,
    classResolver: (String) -> Class<*>,
    private val localAdbProber: () -> Boolean,
    private val localAdbExecutor: (String, Int) -> String
) {

    /** 保持与既有 3/4 参构造调用 100% JVM 字节码二进制兼容，消除跨 Flavor 增量编译缓存 ABI 漂移。 */
    constructor(
        appContext: Context,
        featureIds: Map<String, Int>,
        autoServiceProvider: () -> Any?,
        classResolver: (String) -> Class<*> = { name -> Class.forName(name) }
    ) : this(
        appContext = appContext,
        featureIds = featureIds,
        autoServiceProvider = autoServiceProvider,
        classResolver = classResolver,
        localAdbProber = {
            Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = true) ||
                RustCoreBridge.probeLocalAdb()
        },
        localAdbExecutor = { cmd, timeoutMs ->
            Uid2000PrivilegeEngine.execPrivilegedCommand(cmd, timeoutMs, allowAdbEnroll = false).toString()
        }
    )

    companion object {
        private const val LOCAL_ADB_FALLBACK_TIMEOUT_MS = 1500
        private val FORBIDDEN_CONTROL_FIDS = setOf(
            0x90010001L.toInt(),
            0x90020001L.toInt(),
            0x90030001L.toInt()
        )
        private val WIND_MODES = arrayOf(
            "", "face", "face_feet", "feet", "feet_glass", "glass", "all", "face_glass"
        )
    }

    private val resolver = BydDeviceResolver(appContext, classResolver)
    private val writeDeniedDomains: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 返回当前因真车硬件返回 `-403` 而被标记为只读受限的车控能力域快照（`"ac"|"setting"|"charging"|"vehicle"`）。 */
    fun snapshotWriteDeniedDomains(): Set<String> = HashSet(writeDeniedDomains)

    /** 清空硬件写入 `-403` 拒绝缓存（如 `auto` 服务实例重建时）。 */
    fun clearWriteDeniedDomains() {
        writeDeniedDomains.clear()
    }

    private fun recordHardwareWriteOutcome(domain: String?, rc: Int) {
        if (domain.isNullOrEmpty()) return
        if (rc == -403) {
            writeDeniedDomains.add(domain)
        } else if (rc == 0) {
            writeDeniedDomains.remove(domain)
        }
    }

    internal fun resolveControlDomainForAction(act: String): String? = when (act) {
        "ac_power", "ac_cool", "ac_cycle", "ac_wind", "ac_wind_mode",
        "ac_temp", "ac_pass_temp", "front_defrost", "mirror_heat" -> "ac"
        "driver_seat_heat", "driver_seat_vent", "passenger_seat_heat", "passenger_seat_vent",
        "soc_target", "regen_mode", "headlight_height" -> "setting"
        "soc_mode", "vtol" -> "charging"
        "drl", "hma", "tsr", "window_open", "window_half", "window_vent", "window_close" -> "vehicle"
        else -> null
    }

    internal fun resolveControlDomainForDeviceOrFeature(
        deviceType: Int,
        deviceAlias: String,
        featureKey: String
    ): String? {
        val alias = deviceAlias.trim().lowercase(Locale.ROOT)
        val fk = featureKey.trim().uppercase(Locale.ROOT)
        return when {
            deviceType == 1000 || alias == "ac" || alias == "climate" || fk.startsWith("AC_") -> "ac"
            deviceType == 1009 || alias == "charging" || alias == "energy" || fk.startsWith("CHARGING_") -> "charging"
            deviceType == 1023 || alias == "setting" || alias == "seat" || alias == "seats" || fk.startsWith("SET_") -> "setting"
            deviceType in setOf(1001, 1004, 1038) ||
                alias in setOf("body", "bodywork", "light", "adas", "door", "doors", "window", "windows") ||
                fk.startsWith("BODYWORK_") || fk.startsWith("LIGHT_") || fk.startsWith("ADAS_") -> "vehicle"
            else -> null
        }
    }

    private data class HwOpSpec(
        val deviceType: Int,
        val featureName: String,
        val fallbackHex: String?,
        val value: Int
    )

    /** 在 Rust 权限与参数校验通过后，向真车 `auto` 服务或 `BYDAuto*Device` 下发物理指令。 */
    @JvmOverloads
    fun executeQuickAction(
        rawAction: String,
        paramsJson: String,
        rustValidatedResult: JSONObject,
        asyncIoDispatcher: ((() -> Unit) -> Unit)? = null
    ): JSONObject {
        val act = rawAction.trim().lowercase(Locale.ROOT)
        val params = runCatching { JSONObject(paramsJson) }.getOrNull() ?: JSONObject()

        if (act == "wifi" || act == "bluetooth" || act == "screen") {
            return executeHostSystemEffect(act, params, asyncIoDispatcher)
        }

        val ops = extractOrBuildHardwareOps(act, params, rustValidatedResult)
        if (ops.isEmpty()) {
            return JSONObject()
                .put("ok", false)
                .put("action", act)
                .put("acknowledged", false)
                .put("simulated", false)
                .put("error", "当前车机未匹配到可执行的硬件控制特征: $act")
        }

        var lastCode = -1
        var usedChannel = "auto"
        for (op in ops) {
            val (rc, ch) = writeHardwareOp(op.deviceType, op.featureName, op.fallbackHex, op.value)
            lastCode = rc
            usedChannel = ch
            if (rc != 0) break
        }
        recordHardwareWriteOutcome(resolveControlDomainForAction(act), lastCode)

        if (lastCode != 0) {
            val errText = if (lastCode == -403) {
                "车机拒绝该项写入权限(-403)，请核对原车面板或开启无线 ADB 授权"
            } else {
                "车辆总线接口未接受请求($lastCode)，请核对原车电源状态或原车面板"
            }
            return JSONObject()
                .put("ok", false)
                .put("action", act)
                .put("acknowledged", false)
                .put("simulated", false)
                .put("error", errText)
        }

        return JSONObject()
            .put("ok", true)
            .put("action", act)
            .put("acknowledged", false)
            .put("simulated", false)
            .put("channel", usedChannel)
            .put("message", "")
    }

    /**
     * 真车通用特征读取：优先探测 `auto` 服务数组/标量接口与 `BYDAuto*Device`；
     * 仅在调用方明确获授 `sys.shell`（`allowPrivilegedAdbFallback == true`）时才允许回退特权 `LocalADB` `dumpsys auto`。
     */
    @JvmOverloads
    fun readFeature(
        deviceAlias: String,
        featureKeyOrHex: String,
        preResolvedFid: Int,
        kind: String,
        allowPrivilegedAdbFallback: Boolean = false
    ): JSONObject {
        val fid = if (preResolvedFid != 0) preResolvedFid else (resolveFeatureId(featureKeyOrHex) ?: 0)
        val out = JSONObject().put("device", deviceAlias).put("feature", featureKeyOrHex)
        if (fid == 0) return out.put("ok", false).put("error", "未找到 FeatureId: $featureKeyOrHex")
        val fidHex = "0x" + Integer.toHexString(fid)
        out.put("fid", fid).put("fidHex", fidHex).put("simulated", false)

        val mode = kind.trim().lowercase(Locale.ROOT).ifEmpty { "auto" }
        val devType = resolver.resolveDeviceType(deviceAlias)
        val candidateTypes = if (devType == 0) intArrayOf(0) else intArrayOf(devType, 0)
        val auto = runCatching { autoServiceProvider() }.getOrNull()

        if (auto != null) {
            readFromAutoService(auto, candidateTypes, fid, mode, out)?.let { return it }
        }

        val devObj = resolver.getOrCreateBydDevice(deviceAlias)
        if (devObj != null) {
            resolver.invokeDeviceGet(devObj, devType, fid)?.let { devVal ->
                return out.put("ok", true).put("type", "int").put("value", devVal).put("source", "SDK")
            }
        }

        if (allowPrivilegedAdbFallback && localAdbProber()) {
            val adbRes = runCatching {
                JSONObject(
                    localAdbExecutor(
                        "dumpsys auto 2>/dev/null | grep -i -m 1 '$fidHex'",
                        LOCAL_ADB_FALLBACK_TIMEOUT_MS
                    )
                )
            }.getOrNull()
            val line = adbRes?.optString("output", "")?.trim().orEmpty()
            if (line.isNotEmpty()) {
                return out.put("ok", true).put("type", "raw").put("value", line).put("source", "LocalADB")
            }
        }

        return out.put("ok", false).put("error", if (auto == null) "车机 auto 服务不可用" else "未读到有效特征值")
    }

    /** 真车通用单特征写入（含底盘安全硬拦截）。 */
    fun writeFeature(deviceAlias: String, featureKeyOrHex: String, preResolvedFid: Int, value: Int): JSONObject {
        val fid = if (preResolvedFid != 0) preResolvedFid else (resolveFeatureId(featureKeyOrHex) ?: 0)
        val out = JSONObject().put("device", deviceAlias).put("feature", featureKeyOrHex).put("value", value)
        if (fid == 0) return out.put("ok", false).put("error", "未找到 FeatureId: $featureKeyOrHex")
        if (fid in FORBIDDEN_CONTROL_FIDS) {
            return out.put("ok", false).put("error", "安全防火墙已硬拦截底盘制动/转向/动力域写入请求")
        }
        val devType = resolver.resolveDeviceType(deviceAlias)
        val (rc, channel) = writeHardwareOp(devType, featureKeyOrHex, "0x" + Integer.toHexString(fid), value, fid)
        recordHardwareWriteOutcome(
            resolveControlDomainForDeviceOrFeature(devType, deviceAlias, featureKeyOrHex),
            rc
        )
        return out.put("fid", fid).put("fidHex", "0x" + Integer.toHexString(fid))
            .put("ok", rc == 0).put("simulated", false).put("channel", channel).apply {
                if (rc != 0) put("error", if (rc == -403) "车机拒绝写入权限(-403)" else "车机未接受写入请求($rc)")
            }
    }

    /** 真车多特征原子数组写入。 */
    fun writeFeatureArray(deviceAlias: String, fids: IntArray, values: IntArray): JSONObject {
        if (fids.isEmpty() || fids.size != values.size) {
            return JSONObject().put("ok", false).put("error", "特征数组与数值数组长度不匹配")
        }
        if (fids.any { it in FORBIDDEN_CONTROL_FIDS }) {
            return JSONObject().put("ok", false).put("error", "安全防火墙已硬拦截底盘控制特征")
        }
        val devType = resolver.resolveDeviceType(deviceAlias)
        val auto = runCatching { autoServiceProvider() }.getOrNull()
        val rc = resolver.invokeAutoSetIntArray(auto, devType, fids, values)
        recordHardwareWriteOutcome(
            resolveControlDomainForDeviceOrFeature(devType, deviceAlias, ""),
            rc
        )
        return JSONObject().put("device", deviceAlias).put("count", fids.size)
            .put("ok", rc == 0).put("simulated", false).put("channel", "auto").apply {
                if (rc != 0) put("error", if (rc == -403) "车机拒绝数组写入权限(-403)" else "数组写入未成功($rc)")
            }
    }

    fun resolveFeatureId(keyOrHex: String): Int? {
        val k = keyOrHex.trim()
        if (k.isEmpty()) return null
        if (k.startsWith("0x") || k.startsWith("0X")) return k.substring(2).toLongOrNull(16)?.toInt()
        k.toIntOrNull()?.let { return it }
        featureIds[k]?.let { return it }
        if (k.endsWith("_SET")) featureIds[k.removeSuffix("_SET")]?.let { return it }
        val upper = k.uppercase(Locale.ROOT)
        return featureIds.entries.firstOrNull { it.key.uppercase(Locale.ROOT) == upper }?.value
    }

    private fun readFromAutoService(
        auto: Any,
        candidateTypes: IntArray,
        fid: Int,
        mode: String,
        out: JSONObject
    ): JSONObject? {
        if (mode == "double" || mode == "float") {
            for (dt in candidateTypes) {
                resolver.tryAutoDouble(auto, dt, fid)?.let { dv ->
                    return out.put("ok", true).put("type", "double").put("value", dv)
                        .put("doubleValue", dv).put("resolvedDeviceType", dt).put("source", "auto")
                }
            }
            return null
        }
        if (mode == "int") {
            for (dt in candidateTypes) {
                resolver.tryAutoInt(auto, dt, fid)?.let { iv ->
                    return out.put("ok", true).put("type", "int").put("value", iv)
                        .put("intValue", iv).put("resolvedDeviceType", dt).put("source", "auto")
                }
            }
            return null
        }
        var iv: Int? = null
        var dv: Double? = null
        var resolvedDt = candidateTypes.first()
        for (dt in candidateTypes) {
            if (iv == null) iv = resolver.tryAutoInt(auto, dt, fid)
            if (dv == null) dv = resolver.tryAutoDouble(auto, dt, fid)
            if (iv != null || dv != null) resolvedDt = dt
            if (iv != null && iv != -1 && iv != 65535 && iv != 0) break
        }
        val intOk = iv != null && iv != Int.MIN_VALUE && iv != 65535 && iv != -2147483647
        val dblOk = dv != null && dv.isFinite() && abs(dv) < 1e9 && dv != 65535.0 && dv != -2147483647.0
        if (iv != null) out.put("intValue", iv)
        if (dv != null) out.put("doubleValue", dv)
        return when {
            dblOk && (!intOk || (iv == 0 && dv != 0.0) || dv != round(dv!!)) ->
                out.put("ok", true).put("type", "double").put("value", dv).put("resolvedDeviceType", resolvedDt).put("source", "auto")
            intOk ->
                out.put("ok", true).put("type", "int").put("value", iv).put("resolvedDeviceType", resolvedDt).put("source", "auto")
            dv != null ->
                out.put("ok", true).put("type", "double").put("value", dv).put("resolvedDeviceType", resolvedDt).put("source", "auto")
            iv != null ->
                out.put("ok", true).put("type", "int").put("value", iv).put("resolvedDeviceType", resolvedDt).put("source", "auto")
            else -> null
        }
    }

    private fun writeHardwareOp(
        deviceType: Int,
        featureName: String,
        fallbackHex: String?,
        value: Int,
        explicitFid: Int = 0
    ): Pair<Int, String> {
        val fid = if (explicitFid != 0) explicitFid else {
            resolveFeatureId(featureName) ?: fallbackHex?.let { resolveFeatureId(it) } ?: 0
        }
        if (fid == 0) return -1 to "auto"
        val auto = runCatching { autoServiceProvider() }.getOrNull()
        var code = if (auto != null) resolver.invokeAutoSetInt(auto, deviceType, fid, value) else -1
        if (code == 0) return 0 to "auto"

        if (deviceType == 1004 || fid == 0x43100046 || featureName.contains("DAY_RUNNING_LIGHT")) {
            val lightRc = resolver.invokeSpecificDeviceMethod(
                "android.hardware.bydauto.light.BYDAutoLightDevice", "setDayTimeLightState", value
            )
            if (lightRc == 0) return 0 to "BYDAutoLightDevice"
            if (lightRc == -403) code = -403
            if (auto != null) {
                if (resolver.invokeAutoSetIntArray(auto, 1004, intArrayOf(fid), intArrayOf(value)) == 0) return 0 to "auto"
                if (resolver.invokeAutoSetInt(auto, 1023, fid, value) == 0) return 0 to "auto"
            }
        }

        if (fid == 0x43100024 || featureName.contains("HEADLAMP_HEIGHT")) {
            val hlRc = resolver.invokeSpecificDeviceMethod(
                "android.hardware.bydauto.setting.BYDAutoSettingDevice", "setHeadlampLevel", value
            )
            if (hlRc == 0) return 0 to "BYDAutoSettingDevice"
            if (hlRc == -403) code = -403
            if (auto != null && resolver.invokeAutoSetInt(auto, 1004, fid, value) == 0) return 0 to "auto"
        }

        val srcFid = featureIds["AC_CTRL_SOURCE_SET"] ?: 0
        if (auto != null && srcFid != 0 && (deviceType == 1000 || deviceType == 1023)) {
            val srcBit = if (featureName.contains("POWER") || featureName.contains("CYCLE") || featureName.contains("DEFROST_REAR")) 0 else 1
            if (resolver.invokeAutoSetIntArray(auto, deviceType, intArrayOf(fid, srcFid), intArrayOf(value, srcBit)) == 0) {
                return 0 to "auto"
            }
        }

        val devObj = resolver.getOrCreateBydDevice(deviceType.toString())
        if (devObj != null && resolver.invokeDeviceSet(devObj, deviceType, fid, value)) return 0 to "SDK"
        return code to "auto"
    }

    private fun extractOrBuildHardwareOps(act: String, params: JSONObject, rustRes: JSONObject): List<HwOpSpec> {
        val hwArr = rustRes.optJSONArray("hardwareOps")
        if (hwArr != null && hwArr.length() > 0) {
            val list = ArrayList<HwOpSpec>(hwArr.length())
            for (i in 0 until hwArr.length()) {
                val item = hwArr.optJSONObject(i) ?: continue
                list.add(
                    HwOpSpec(
                        item.optInt("deviceType", 0),
                        item.optString("featureName", ""),
                        item.optString("fallbackHex", "").ifBlank { null },
                        item.optInt("value", 0)
                    )
                )
            }
            if (list.isNotEmpty()) return list
        }

        val current = runCatching { JSONObject(RustCoreBridge.getBydTelemetry()) }.getOrNull() ?: JSONObject()
        val enabled = params.optBoolean("enabled", true)
        return when (act) {
            "driver_seat_heat", "driver_seat_vent", "passenger_seat_heat", "passenger_seat_vent" -> {
                val lv = if (!enabled) 0 else params.optInt("level", params.optInt("value", 2)).coerceIn(0, 3)
                val feat = when (act) {
                    "driver_seat_heat" -> "SET_DRIVER_SEAT_HEATING_STATE_SET"
                    "driver_seat_vent" -> "SET_DRIVER_SEAT_VENTILATING_STATE_SET"
                    "passenger_seat_heat" -> "SET_PASSENGER_SEAT_HEATING_STATE_SET"
                    else -> "SET_PASSENGER_SEAT_VENTILATING_STATE_SET"
                }
                listOf(HwOpSpec(1023, feat, null, lv + 1))
            }
            "soc_target" -> listOf(HwOpSpec(1023, "SET_DR_SOC_TARGET_SET", "0x4e300038", params.optInt("value", 25).coerceIn(15, 70)))
            "soc_mode" -> listOf(HwOpSpec(1009, "CHARGING_SOC_SAVE_SWITCH_SET", "0x2ea00008", if (params.optString("mode", "force").equals("smart", true)) 1 else 2))
            "regen_mode" -> listOf(HwOpSpec(1023, "SET_DR_ENERGY_FB_SET", "0x4e300025", if (params.optString("mode", "high").equals("standard", true)) 1 else 2))
            "ac_wind" -> listOf(HwOpSpec(1000, "AC_WIND_LEVEL_SET", null, params.optInt("value", params.optInt("level", 3)).coerceIn(1, 7)))
            "ac_wind_mode" -> {
                val reqMode = params.optString("mode", "").trim()
                val idx = WIND_MODES.indexOf(reqMode).takeIf { it >= 1 } ?: when (current.optString("acWindMode", "face")) {
                    "face" -> 3
                    "feet" -> 2
                    else -> 1
                }
                listOf(HwOpSpec(1000, "AC_WIND_MODE_SET", null, idx))
            }
            "ac_temp" -> listOf(HwOpSpec(1000, "AC_TEMP_MAIN_SET", null, params.optInt("value", 24).coerceIn(17, 33)))
            "ac_pass_temp" -> listOf(HwOpSpec(1000, "AC_TEMP_DEPUTY_SET", null, params.optInt("value", 24).coerceIn(17, 33)))
            "ac_power" -> listOf(HwOpSpec(1000, "AC_POWER_STATE_SET", null, if (enabled) 1 else 0))
            "ac_cool" -> listOf(HwOpSpec(1000, "AC_COMPRESSOR_MODE_SET", null, if (enabled) 1 else 0))
            "ac_cycle" -> {
                val curInner = current.optBoolean("acCycleInner", true)
                val inner = if (params.has("inner")) params.optBoolean("inner", !curInner) else !curInner
                listOf(HwOpSpec(1000, "AC_CYCLE_MODE_SET", null, if (inner) 1 else 0))
            }
            "front_defrost" -> listOf(HwOpSpec(1000, "AC_DEFROST_FRONT_STATE_SET", null, if (enabled) 1 else 0))
            "mirror_heat" -> listOf(HwOpSpec(1000, "AC_DEFROST_REAR_STATE_SET", "0x1de0001d", if (enabled) 1 else 0))
            "drl" -> listOf(HwOpSpec(1004, "LIGHT_DAY_RUNNING_LIGHT_AUTO_STATE_SET", "0x43100046", if (enabled) 1 else 2))
            "headlight_height" -> {
                val lv = params.optDouble("level", params.optDouble("value", 0.0)).coerceIn(0.0, 5.0)
                listOf(HwOpSpec(1023, "SET_CMD_HEADLAMP_HEIGHT_LEVEL_SET", "0x43100024", ((lv * 2.0).roundToInt() + 1).coerceIn(1, 11)))
            }
            "vtol" -> listOf(HwOpSpec(1009, "CHARGING_VTOL_DISCHARGE_SWITCH_SET", "0x2ea0000b", if (enabled) 1 else 0))
            "hma" -> listOf(HwOpSpec(1038, "ADAS_HMA_SWITCH_SET", "0x38500020", if (enabled) 1 else 0))
            "tsr" -> listOf(HwOpSpec(1038, "ADAS_TSR_SWITCH_SET", null, if (enabled) 1 else 0))
            "window_open", "window_half", "window_vent", "window_close" -> {
                val pct = if (act == "window_open") 100 else if (act == "window_half") 50 else if (act == "window_vent") 15 else 0
                listOf(
                    "BODYWORK_WINDOW_LEFT_FRONT_PERCENT", "BODYWORK_WINDOW_RIGHT_FRONT_PERCENT",
                    "BODYWORK_WINDOW_LEFT_REAR_PERCENT", "BODYWORK_WINDOW_RIGHT_REAR_PERCENT"
                ).map { HwOpSpec(1001, it, null, pct) }
            }
            else -> emptyList()
        }
    }

    private fun executeHostSystemEffect(
        act: String,
        params: JSONObject,
        asyncIoDispatcher: ((() -> Unit) -> Unit)?
    ): JSONObject {
        val on = params.optBoolean("enabled", true)
        when (act) {
            "wifi" -> runCatching {
                val wm = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                wm?.isWifiEnabled = on
            }
            "bluetooth" -> runCatching {
                @Suppress("DEPRECATION", "MissingPermission")
                val bt = BluetoothAdapter.getDefaultAdapter()
                @Suppress("MissingPermission")
                if (on) bt?.enable() else bt?.disable()
            }
            "screen" -> {
                // 移交后台有界 IO 线程池异步下发 LocalADB 息屏/亮屏按键，彻底消除 WebView @JavascriptInterface 同步 TCP 阻塞。
                val dispatchScreenKey = {
                    if (localAdbProber()) {
                        runCatching {
                            localAdbExecutor("input keyevent ${if (on) 224 else 223}", LOCAL_ADB_FALLBACK_TIMEOUT_MS)
                        }
                    }
                }
                if (asyncIoDispatcher != null) {
                    asyncIoDispatcher(dispatchScreenKey)
                } else {
                    dispatchScreenKey()
                }
            }
        }
        return JSONObject().put("ok", true).put("action", act)
            .put("acknowledged", false).put("simulated", false).put("message", "")
    }
}
