package cc.dicore.caros.bridge

import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BridgeOperatingMode
import cc.dicore.caros.hardware.BydRawBridge
import org.json.JSONArray
import org.json.JSONObject

/**
 * 比亚迪车况遥测、特征检索、27 项快捷车控与单点/批量原始特征读写委托器。
 *
 * 职责边界：将车控微内核预检（7 域 `byd.read` / `byd.write` 鉴权 + 底盘禁写防火墙）、
 * 真车 `auto` 服务反射调度与增量遥测唤醒从 [CarOSNativeBridge] 门面中独立解耦。
 */
class BydBridgeDelegate(
    private val bydRawBridge: BydRawBridge,
    private val emitter: HostEventEmitter,
    private val submitIo: (() -> Unit) -> Unit,
    private val telemetryEnricher: (String) -> String = { it }
) {

    /** 构造标准 `bydCapabilities` 诊断 JSON。 */
    fun capabilities(privilegeCoreJson: String): String =
        RustCoreBridge.getBydCapabilities(privilegeCoreJson)

    /** 读取最新 45+ 项标准 `car.telemetry` 快照 JSON（自动注入顶层 Shizuku/特权状态字段）。 */
    fun telemetry(): String = telemetryEnricher(RustCoreBridge.getBydTelemetry())

    /** 多关键词 `|` 检索 `BYDAutoFeatureIds`。 */
    fun searchFids(keyword: String, limit: Int): String =
        RustCoreBridge.searchBydFids(keyword, limit)

    private fun dispatchImmediateRealTelemetryDelta() {
        if (!emitter.isTelemetryDispatchActive()) return
        val delta = bydRawBridge.sampleRealTelemetryDeltaOnWorker(force = true)
        if (delta != null && emitter.isTelemetryDispatchActive()) {
            val enriched = telemetryEnricher(delta.telemetryJson)
            emitter.dispatchEventToJs("car.telemetry", enriched)
            if (delta.peripheralChanged) {
                emitter.dispatchEventToJs("car.peripherals", enriched)
            }
        }
    }

    /** 执行经 `byd.write` 与白名单编排校验的快捷车控，并推送增量遥测更新。 */
    fun actionFor(pluginId: String, action: String, paramsJson: String): String {
        val isRealCar = bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION
        val outStr = RustCoreBridge.executeBydActionFor(pluginId, action, paramsJson, isRealCar)
        val rustObj = runCatching { JSONObject(outStr) }.getOrNull() ?: return outStr
        if (!rustObj.optBoolean("ok", false)) {
            return outStr
        }
        if (isRealCar) {
            val hwOut = bydRawBridge.controller.executeQuickAction(action, paramsJson, rustObj, submitIo)
            if (hwOut.optBoolean("ok", false)) {
                emitter.onVehicleControlDispatched()
                submitIo { dispatchImmediateRealTelemetryDelta() }
            } else if (hwOut.optString("error").contains("-403")) {
                submitIo { dispatchImmediateRealTelemetryDelta() }
            }
            return hwOut.toString()
        }
        val delta = RustCoreBridge.pollTelemetryIfChanged(force = true)
        val rawSnap = delta?.telemetryJson
            ?: rustObj.optJSONObject("telemetry")?.toString()
            ?: RustCoreBridge.getBydTelemetry()
        val snap = telemetryEnricher(rawSnap)
        emitter.dispatchEventToJs("car.telemetry", snap)
        if (delta?.peripheralChanged == true) {
            emitter.dispatchEventToJs("car.peripherals", snap)
        }
        return outStr
    }

    /** 执行经 `byd.read` 预检的底层特征单点读取（仅获授 `sys.shell` 主体允许回退特权 `LocalADB` `dumpsys auto`）。 */
    fun readFor(pluginId: String, device: String, fid: String, kind: String): String {
        val preStr = RustCoreBridge.bydReadFor(pluginId, device, fid)
        if (bydRawBridge.operatingMode != BridgeOperatingMode.BYD_HARDWARE_REFLECTION) {
            return preStr
        }
        val preObj = runCatching { JSONObject(preStr) }.getOrNull() ?: return preStr
        if (!preObj.optBoolean("ok", false)) {
            return preStr
        }
        val canUseSysShell = runCatching {
            JSONObject(RustCoreBridge.checkPluginDomain(pluginId, "sys.shell")).optBoolean("ok", false)
        }.getOrDefault(false)
        return bydRawBridge.controller.readFeature(
            deviceAlias = device,
            featureKeyOrHex = fid,
            preResolvedFid = preObj.optInt("fid", 0),
            kind = kind,
            allowPrivilegedAdbFallback = canUseSysShell
        ).toString()
    }

    /** 执行经 `byd.write` 与底盘禁写防火墙预检的底层特征单点写入。 */
    fun writeFor(pluginId: String, device: String, fid: String, value: Int): String {
        val preStr = RustCoreBridge.bydWriteFor(pluginId, device, fid, value)
        if (bydRawBridge.operatingMode != BridgeOperatingMode.BYD_HARDWARE_REFLECTION) {
            return preStr
        }
        val preObj = runCatching { JSONObject(preStr) }.getOrNull() ?: return preStr
        if (!preObj.optBoolean("ok", false)) {
            return preStr
        }
        val hwOut = bydRawBridge.controller.writeFeature(
            deviceAlias = device,
            featureKeyOrHex = fid,
            preResolvedFid = preObj.optInt("fid", 0),
            value = value
        )
        if (hwOut.optBoolean("ok", false)) {
            emitter.onVehicleControlDispatched()
            submitIo { dispatchImmediateRealTelemetryDelta() }
        } else if (hwOut.optString("error").contains("-403")) {
            submitIo { dispatchImmediateRealTelemetryDelta() }
        }
        return hwOut.toString()
    }

    /** 逐项执行 `byd.write` 与底盘禁写特征码硬防火墙预检后批量写入特征数组。 */
    fun writeArrayFor(pluginId: String, device: String, fidsJson: String, valuesJson: String): String {
        val fids = runCatching { JSONArray(fidsJson) }.getOrNull() ?: JSONArray()
        val vals = runCatching { JSONArray(valuesJson) }.getOrNull() ?: JSONArray()
        if (fids.length() == 0 || fids.length() != vals.length()) {
            return """{"ok":false,"error":"特征数组与数值数组长度不匹配"}"""
        }
        val fidInts = IntArray(fids.length())
        val valInts = IntArray(vals.length())

        for (i in 0 until fids.length()) {
            val fidKey = fids.optString(i, "")
            val itemVal = vals.optInt(i, 0)
            val preStr = RustCoreBridge.bydWriteFor(pluginId, device, fidKey, itemVal)
            val preObj = runCatching { JSONObject(preStr) }.getOrNull() ?: return preStr
            if (!preObj.optBoolean("ok", false)) {
                return preStr
            }
            fidInts[i] = preObj.optInt("fid", 0)
            valInts[i] = itemVal
        }

        if (bydRawBridge.operatingMode == BridgeOperatingMode.BYD_HARDWARE_REFLECTION) {
            val hwOut = bydRawBridge.controller.writeFeatureArray(device, fidInts, valInts)
            if (hwOut.optBoolean("ok", false)) {
                emitter.onVehicleControlDispatched()
                submitIo { dispatchImmediateRealTelemetryDelta() }
            } else if (hwOut.optString("error").contains("-403")) {
                submitIo { dispatchImmediateRealTelemetryDelta() }
            }
            return hwOut.toString()
        }
        return JSONObject()
            .put("device", device)
            .put("count", fids.length())
            .put("ok", true)
            .put("simulated", true)
            .put("channel", "Sim")
            .toString()
    }
}
