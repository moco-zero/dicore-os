package cc.dicore.caros.hardware

import android.content.Context
import android.os.SystemClock
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.ffi.TelemetryPollDelta
import org.json.JSONObject
import java.lang.reflect.Modifier

/**
 * 比亚迪车况桥接运行模式枚举。
 */
enum class BridgeOperatingMode {
    /** 已成功识别比亚迪 `BYDAutoFeatureIds` 或连接 `context.getSystemService("auto")` 真车总线服务。 */
    BYD_HARDWARE_REFLECTION,

    /** 非比亚迪设备、模拟器或缺少系统硬件接口，已安全降级至 Rust `SimCar` / `MockVehicleEngine` 模拟车况源。 */
    RUST_MOCK_FALLBACK
}

/**
 * 比亚迪 DiLink 4.0 真车总线协调器（负责反射扫描 2860+ 项 `BYDAutoFeatureIds`、托管 [BydAutoPoller] 与 [BydAutoController]）。
 *
 * 设计要点：
 * 1. 初始化时扫描 `android.hardware.bydauto.BYDAutoFeatureIds` 全量静态 `int` 常量（自动补齐 `AC_TEMP_INSIDE`/`AC_TEMP_OUT`），
 *    调用 [RustCoreBridge.loadReflectedFids] 注入 Rust 特征索引，并探测 `appContext.getSystemService("auto")`；
 * 2. 只要 `auto != null` 或 `fids.isNotEmpty()` 即进入 [BridgeOperatingMode.BYD_HARDWARE_REFLECTION] 真车模式；
 * 3. 非比亚迪环境下 100% 捕获异常并安全降级至 [BridgeOperatingMode.RUST_MOCK_FALLBACK]，杜绝在手机/平板/无头单测中崩溃。
 */
class BydRawBridge(
    private val appContext: Context,
    private val autoServiceProvider: () -> Any? = {
        runCatching { appContext.getSystemService("auto") }.getOrNull()
    },
    private val classResolver: (String) -> Class<*> = { name -> Class.forName(name) }
) {

    companion object {
        /** 比亚迪车机特征 ID 常量类全限定名。 */
        const val BYD_FEATURE_IDS_CLASS = "android.hardware.bydauto.BYDAutoFeatureIds"

        /** 兼容旧版设备管理器类名。 */
        const val BYD_MANAGER_CLASS = "android.hardware.bydauto.BYDAutoDeviceManager"

        /** 比亚迪总线类型不匹配哨兵值。 */
        const val SENTINEL_TYPE_MISMATCH = -10013

        private const val FALLBACK_AC_TEMP_INSIDE = 0x3D800030
        private const val FALLBACK_AC_TEMP_OUT = 0x40400038
    }

    /** 当前硬件桥实际所处的运行模式。 */
    var operatingMode: BridgeOperatingMode = BridgeOperatingMode.RUST_MOCK_FALLBACK
        private set

    /** 最近一次初始化或安全降级的中文诊断说明。 */
    var lastFallbackReason: String = "尚未初始化"
        private set

    private val featureIdMap = LinkedHashMap<String, Int>()
    /** 串行化 `ioExecutor`（车控后即时补采样）与 `telemetryWorker`（后台定时采样）的并发批次读取与微内核合并，杜绝旧批次乱序覆写新状态。 */
    private val realTelemetrySampleLock = Any()

    @Volatile
    private var lastKnownGear: String = "P"

    @Volatile
    private var lastKnownSpeed: Int = 0

    /** 真车 14 组批量后台采样器。 */
    var poller: BydAutoPoller = BydAutoPoller(appContext, featureIdMap)
        private set

    /** 真车 16+ 项车控写入与通用特征读写器。 */
    var controller: BydAutoController = BydAutoController(appContext, featureIdMap, autoServiceProvider, classResolver)
        private set

    /** 返回当前已注册的 `BYDAutoFeatureIds` 总数（模拟模式下返回内置 66+ 特征数）。 */
    val reflectedFeatureCount: Int
        get() = if (featureIdMap.isNotEmpty()) featureIdMap.size else 66

    /** 判断最近一次采样后的车辆状态是否处于「P 挡且车速为 0」的驻车静止态。 */
    fun isCurrentlyParkedIdle(): Boolean =
        lastKnownGear.equals("P", ignoreCase = true) && lastKnownSpeed == 0

    /**
     * 初始化比亚迪特征索引与 `auto` 系统服务通道，并联动初始化 Rust 微内核数据源模式。
     */
    fun initialize(): BridgeOperatingMode {
        featureIdMap.clear()
        lastKnownGear = "P"
        lastKnownSpeed = 0
        var scanError: Throwable? = null

        try {
            val fidsClass = classResolver(BYD_FEATURE_IDS_CLASS)
            val allFields = LinkedHashSet((fidsClass.declaredFields + fidsClass.fields).toList())
            for (field in allFields) {
                if (field.type == Int::class.javaPrimitiveType && Modifier.isStatic(field.modifiers)) {
                    runCatching {
                        field.isAccessible = true
                        featureIdMap[field.name] = field.getInt(null)
                    }
                }
            }
        } catch (t: Throwable) {
            scanError = t
        }

        val autoSvc = if (scanError is SecurityException) {
            null
        } else {
            runCatching { autoServiceProvider() }.getOrNull()
        }

        if (autoSvc == null && featureIdMap.isEmpty()) {
            val cause = scanError ?: ClassNotFoundException(BYD_FEATURE_IDS_CLASS)
            return degradeToMock(
                "非比亚迪环境或权限受限(${cause.javaClass.simpleName}): ${cause.message ?: "已启用离线仿真引擎"}"
            )
        }

        val scannedCount = featureIdMap.size
        if (scannedCount == 0 && autoSvc != null) {
            // 无头单测或裁剪固件仅存在 auto 服务时，载入标准特征映射
            BydSignalDecoder.populateFallbackFeaturesIfEmpty(featureIdMap)
        }
        // 真车固件若缺失内外温常量则补齐宋PLUS DM-i / DiLink 4.0 实车固定编码
        if (!featureIdMap.containsKey("AC_TEMP_INSIDE")) featureIdMap["AC_TEMP_INSIDE"] = FALLBACK_AC_TEMP_INSIDE
        if (!featureIdMap.containsKey("AC_TEMP_OUT")) featureIdMap["AC_TEMP_OUT"] = FALLBACK_AC_TEMP_OUT

        val filesPath = appContext.filesDir?.absolutePath.orEmpty()
        RustCoreBridge.initKernel(useMockSource = false, filesDir = filesPath)
        val fidsJson = JSONObject(featureIdMap as Map<*, *>).toString()
        RustCoreBridge.loadReflectedFids(fidsJson)

        poller = BydAutoPoller(appContext, featureIdMap)
        controller = BydAutoController(appContext, featureIdMap, autoServiceProvider, classResolver)
        operatingMode = BridgeOperatingMode.BYD_HARDWARE_REFLECTION
        lastFallbackReason = "比亚迪 DiLink auto 真车总线已就绪 (features=${featureIdMap.size})"
        return operatingMode
    }

    /**
     * 在独立后台单线程工作器上执行一次真车 14 组批量反射采样，合并进 Rust 会话行程状态树并返回最新 `car.telemetry` JSON（100% 向后兼容）。
     */
    fun sampleRealTelemetryOnWorker(elapsedMs: Long = SystemClock.elapsedRealtime()): String {
        if (operatingMode != BridgeOperatingMode.BYD_HARDWARE_REFLECTION) {
            val snapJson = RustCoreBridge.getBydTelemetry()
            syncParkedIdleFromSnapshotJson(snapJson)
            return snapJson
        }
        return synchronized(realTelemetrySampleLock) {
            val autoSvc = runCatching { autoServiceProvider() }.getOrNull()
            val patchObj = poller.pollBatchSignals(autoSvc, elapsedMs, controller.snapshotWriteDeniedDomains())
            val mergedJson = RustCoreBridge.applyRealSignalsPatch(patchObj.toString())
            syncParkedIdleState(patchObj, mergedJson)
            mergedJson
        }
    }

    /**
     * 后台定时轮询专用增量采样通道：若车况较上次推送无语义变化（如 P 挡驻车静止），直接返回 `null` 短路。
     */
    fun sampleRealTelemetryDeltaOnWorker(
        elapsedMs: Long = SystemClock.elapsedRealtime(),
        force: Boolean = false
    ): TelemetryPollDelta? {
        if (operatingMode != BridgeOperatingMode.BYD_HARDWARE_REFLECTION) {
            val mockDelta = RustCoreBridge.pollTelemetryIfChanged(force)
            if (mockDelta != null) {
                syncParkedIdleFromSnapshotJson(mockDelta.telemetryJson)
            }
            return mockDelta
        }
        return synchronized(realTelemetrySampleLock) {
            val autoSvc = runCatching { autoServiceProvider() }.getOrNull()
            val patchObj = poller.pollBatchSignals(autoSvc, elapsedMs, controller.snapshotWriteDeniedDomains())
            val delta = RustCoreBridge.applyRealSignalsPatchIfChanged(patchObj.toString(), force)
            syncParkedIdleState(patchObj, delta?.telemetryJson)
            delta
        }
    }

    /**
     * 优先直接从本次反射批次补丁提取 `gear`/`speed`（零额外 JNI/JSON 开销）；仅当裁剪服务未上报挡位或车速时回退快照同步。
     */
    private fun syncParkedIdleState(patchObj: JSONObject, snapshotJson: String?) {
        val hasGear = patchObj.has("gear")
        val hasSpeed = patchObj.has("speed")
        if (hasGear) {
            lastKnownGear = patchObj.optString("gear", lastKnownGear).trim()
        }
        if (hasSpeed) {
            lastKnownSpeed = patchObj.optInt("speed", lastKnownSpeed)
        }
        if (!hasGear || !hasSpeed) {
            val fallbackJson = snapshotJson ?: RustCoreBridge.getBydTelemetry()
            runCatching {
                val snap = JSONObject(fallbackJson)
                if (!hasGear) lastKnownGear = snap.optString("gear", lastKnownGear).trim()
                if (!hasSpeed) lastKnownSpeed = snap.optInt("speed", lastKnownSpeed)
            }
        }
    }

    private fun syncParkedIdleFromSnapshotJson(snapshotJson: String) {
        runCatching {
            val snap = JSONObject(snapshotJson)
            lastKnownGear = snap.optString("gear", lastKnownGear).trim()
            lastKnownSpeed = snap.optInt("speed", lastKnownSpeed)
        }
    }

    /**
     * 兼容单特征采集或推进离线模拟引擎时钟。
     */
    fun pollFeatureOrTickMock(deviceType: Int, featureCode: Int, deltaMs: Long): String {
        if (operatingMode == BridgeOperatingMode.RUST_MOCK_FALLBACK) {
            return RustCoreBridge.tickMockAndAuto(deltaMs)
        }
        val readRes = controller.readFeature(deviceType.toString(), featureCode.toString(), featureCode, "auto")
        if (!readRes.optBoolean("ok", false)) {
            return RustCoreBridge.pollStateDiff()
        }
        return if (readRes.optString("type") == "double") {
            RustCoreBridge.injectRawSignal(
                featureCode = featureCode,
                rawInt = SENTINEL_TYPE_MISMATCH,
                doubleVal = readRes.optDouble("value", Double.NaN),
                hasDouble = true
            )
        } else {
            RustCoreBridge.injectRawSignal(
                featureCode = featureCode,
                rawInt = readRes.optInt("value", 0),
                doubleVal = 0.0,
                hasDouble = false
            )
        }
    }

    private fun degradeToMock(reason: String): BridgeOperatingMode {
        featureIdMap.clear()
        lastKnownGear = "P"
        lastKnownSpeed = 0
        operatingMode = BridgeOperatingMode.RUST_MOCK_FALLBACK
        lastFallbackReason = reason
        RustCoreBridge.initKernel(
            useMockSource = true,
            filesDir = appContext.filesDir?.absolutePath.orEmpty()
        )
        return operatingMode
    }
}
