package cc.dicore.caros.hardware

import android.app.ActivityManager
import android.content.Context
import android.location.LocationManager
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

    companion object {
        const val GROUP_DENIED_COOLDOWN_MS = 60_000L
        /** 宿主系统环境指标（内存占用 / Wi-Fi SSID / 屏幕亮度）跨进程 Binder 查询缓存有效期（15,000 ms）。 */
        const val HOST_ENV_CACHE_TTL_MS = 15_000L
        private val DOOR_WINDOW_SIDES = arrayOf("FL", "FR", "RL", "RR")
    }

    private val deniedUntilMs = HashMap<String, Long>()
    private val methodCache = HashMap<String, Method>()
    private var cachedServiceInstance: Any? = null

    /** 构造期预编译的固定采样批次计划（由 [BydPollPlanCompiler] 独立构建）。 */
    private var compiledPlan: CompiledPollPlan = BydPollPlanCompiler.compile(featureIds)

    // 宿主环境 Binder IPC 15 秒缓存状态
    private val reusableMemoryInfo = ActivityManager.MemoryInfo()
    private var lastEnvSampleAtMs: Long = Long.MIN_VALUE
    private var cachedMemUsedPct: Int? = null
    private var cachedWifiSsid: String? = null
    private var cachedBrightnessPct: Int? = null
    private var cachedAltitudeM: Double? = null
    private var cachedHeadingDeg: Double? = null

    /** 记录实际触发底层系统服务环境刷新的累计次数（供 L3 15s 节流单元测试精确断言）。 */
    internal var envBinderSampleCount: Int = 0
        private set

    /** 返回构造期已预编译的有效采样批次数量（供 L3 零分配批次单元测试核验）。 */
    internal fun precompiledActiveBatchCount(): Int =
        ensureCompiledPlan().activePrimaryBatchCount()

    /**
     * 在后台工作线程对 `auto` 系统服务执行 14+ 分组零分配批量采样，产出供 `RustCoreBridge` 消费的 JSON 补丁。
     */
    @JvmOverloads
    @Synchronized
    fun pollBatchSignals(
        autoService: Any?,
        elapsedMs: Long,
        writeDeniedDomains: Set<String> = emptySet()
    ): JSONObject {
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

        val (controlAccess, controlRestricted) = deriveRealControlAccess(
            autoService = autoService,
            status = status,
            writeDeniedDomains = writeDeniedDomains
        )
        val out = JSONObject()
        for ((k, v) in data) out.put(k, v)
        out.put("controlChannel", "SDK")
        out.put("controlRestricted", controlRestricted)
        out.put("controlAccess", controlAccess)
        out.put("channelStatus", JSONObject(status as Map<*, *>))
        return out
    }

    /**
     * 基于真实 `autoService` 存活态、分组读取授权显式白名单（仅 `"可读"` / `"无有效值"` 有效，排除 `"响应无效"` / `"读取失败"`）
     * 与 [BydAutoController] `-403` 写拒绝记录派生四域车控权限。
     */
    private fun deriveRealControlAccess(
        autoService: Any?,
        status: Map<String, String>,
        writeDeniedDomains: Set<String>
    ): Pair<JSONObject, Boolean> {
        if (autoService == null) {
            val allFalse = JSONObject()
                .put("ac", false)
                .put("setting", false)
                .put("charging", false)
                .put("vehicle", false)
            return allFalse to true
        }
        fun isHardDenied(st: String): Boolean = st == "未授权" || st == "无服务" || st == "无接口"
        fun isValidSampled(st: String): Boolean = st == "可读" || st == "无有效值"
        fun isDomainWritable(domain: String, groups: List<String>): Boolean {
            if (domain in writeDeniedDomains) return false
            var hasValidGroup = false
            for (grp in groups) {
                val st = status[grp]?.trim().orEmpty()
                if (isHardDenied(st)) return false
                if (isValidSampled(st)) hasValidGroup = true
            }
            return hasValidGroup
        }
        fun isSettingWritable(): Boolean {
            if ("setting" in writeDeniedDomains) return false
            val seats = status["seats"]?.trim().orEmpty()
            val headlight = status["headlight"]?.trim().orEmpty()
            if (isHardDenied(seats) || isHardDenied(headlight)) return false
            if (isValidSampled(seats) || isValidSampled(headlight)) return true
            if ((seats.isEmpty() || seats == "无字段") && (headlight.isEmpty() || headlight == "无字段")) {
                val energy = status["energy"]?.trim().orEmpty()
                if (!isHardDenied(energy) && energy == "可读") return true
            }
            return false
        }
        val ac = isDomainWritable("ac", listOf("climate"))
        val setting = isSettingWritable()
        val charging = isDomainWritable("charging", listOf("energy"))
        val vehicle = isDomainWritable("vehicle", listOf("doors", "light", "drive"))
        val restricted = !(ac || setting || charging || vehicle)
        val accessObj = JSONObject()
            .put("ac", ac)
            .put("setting", setting)
            .put("charging", charging)
            .put("vehicle", vehicle)
        return accessObj to restricted
    }

    private fun ensureCompiledPlan(): CompiledPollPlan {
        if (compiledPlan.featureCountSnapshot != featureIds.size) {
            compiledPlan = BydPollPlanCompiler.compile(featureIds)
        }
        return compiledPlan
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

            // 只读复用 LocationManager.getLastKnownLocation 缓存提取海拔与航向（零权限弹窗、零新线程）
            var sampledAltitudeM: Double? = null
            var sampledHeadingDeg: Double? = null
            runCatching {
                val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                if (lm != null) {
                    @Suppress("MissingPermission")
                    val loc = runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
                        ?: runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
                        ?: runCatching { lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) }.getOrNull()
                    if (loc != null) {
                        if (loc.hasAltitude()) {
                            val alt = loc.altitude
                            if (alt.isFinite() && alt in -500.0..10_000.0) {
                                sampledAltitudeM = round(alt * 2.0) / 2.0
                            }
                        }
                        if (loc.hasBearing()) {
                            val brg = loc.bearing.toDouble()
                            if (brg.isFinite() && brg in 0.0..360.0) {
                                sampledHeadingDeg = ((round(brg) % 360.0) + 360.0) % 360.0
                            }
                        }
                    }
                }
            }
            cachedAltitudeM = sampledAltitudeM
            cachedHeadingDeg = sampledHeadingDeg
        }

        cachedMemUsedPct?.let { out["memUsedPct"] = it }
        cachedWifiSsid?.let { out["wifiSsid"] = it }
        cachedBrightnessPct?.let { out["brightnessPct"] = it }
        cachedAltitudeM?.let { out["altitudeM"] = it }
        cachedHeadingDeg?.let { out["headingDeg"] = it }
    }
}
