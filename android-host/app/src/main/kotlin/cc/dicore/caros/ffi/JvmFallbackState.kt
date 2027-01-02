package cc.dicore.caros.ffi

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 宿主机纯 JVM / Robolectric L3 无头单测环境离线状态镜像（仅在未加载 ARM `libdicore_jni.so` 时启用）。
 *
 * 车机真机与 ARM 模拟器运行时 100% 走原生 Rust 微内核（`isNativeLoaded == true`）；
 * 在 x86_64 CI Runner 执行 `./gradlew testDebugUnitTest` 时，本镜像提供与 Rust 微内核契约一致的文件与内存行为，
 * 确保 `CarOSNative`、`SimDebugReceiver` 与 14 个内置插件解包流程可在无头 JVM 中完成端到端契约验证。
 */
internal object JvmFallbackState {

    /** 桌面顶层宿主显式受信主体固定标识（与 Rust `TRUSTED_DASHBOARD_SUBJECT_ID` 严格一致）。 */
    const val TRUSTED_DASHBOARD_SUBJECT_ID: String = "__dashboard__"

    private val ALL_CAPABILITY_DOMAINS = listOf(
        "byd.read",
        "byd.write",
        "car.provider",
        "sys.control",
        "sys.shell",
        "net.access",
        "plugin.manage"
    )
    private val TRUSTED_DASHBOARD_DOMAINS = setOf("byd.read", "byd.write", "car.provider", "net.access")
    private val DEFAULT_READONLY_DOMAINS = setOf("byd.read", "car.provider")
    private val ALWAYS_EMITTED_REAL_CAR_FIELDS = setOf(
        "bydSdk",
        "controlChannel",
        "controlRestricted",
        "controlAccess",
        "featureCount",
        "ts",
        "tripId",
        "tripSeconds",
        "tripSource",
        "wifiSsid",
        "brightnessPct",
        "memUsedPct",
        "altitudeM",
        "headingDeg",
        "channelStatus",
        "screenOn",
        "tyreFL",
        "tyreFR",
        "tyreRL",
        "tyreRR"
    )

    @Volatile
    var telemetryActive: Boolean = true

    @Volatile
    var useMockSource: Boolean = true

    @Volatile
    private var boundFilesDir: File? = null

    private val kvMap = ConcurrentHashMap<String, String>()
    @Volatile
    private var kvDirty: Boolean = false
    private val configObj = JSONObject()
    private var apiKeySecret: String = ""
    private var apiKeyOrigin: String = ""
    private var speechKeySecret: String = ""
    private var speechKeyOrigin: String = ""
    private var simTelemetry = buildDefaultTelemetry()
    private val realObservedFields = HashSet<String>()
    private val permOverrides = ConcurrentHashMap<String, String>()
    private val reflectedFids = ConcurrentHashMap<String, Int>()
    private var sessionBaseTotalKm: Double? = null
    private var sessionBaseHevKm: Double? = null
    private var sessionBaseElecKwh: Double? = null
    private var sessionBaseFuelL: Double? = null
    private var prevObservedSoc: Double? = null
    private var accumSocDropPct: Double = 0.0
    private var prevObservedFuelPct: Double? = null
    private var accumFuelDropPct: Double = 0.0
    private var lastPushedSemanticSig: String? = null
    private var lastPushedPeripheralSig: String = ""

    init {
        resetDefaults()
    }

    @Synchronized
    fun init(mock: Boolean, filesDirPath: String) {
        telemetryActive = true
        useMockSource = mock
        resetDefaults()
        if (filesDirPath.isNotBlank()) {
            val dir = File(filesDirPath)
            dir.mkdirs()
            boundFilesDir = dir
            val simFile = File(dir, "sim_car.json")
            // 真车模式严禁混入磁盘 sim_car.json 模拟假数据存档
            if (mock && simFile.isFile) {
                runCatching {
                    val disk = JSONObject(simFile.readText(Charsets.UTF_8))
                    val keys = disk.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        simTelemetry.put(k, disk.get(k))
                    }
                }
            }
        }
    }

    @Synchronized
    private fun resetDefaults() {
        kvMap.clear()
        kvDirty = false
        kvMap["theme.slot"] = "5"
        kvMap["ui.force_land"] = "true"
        kvMap["ui.auto_rotate_portrait_apps"] = "false"
        kvMap["ui.virtual_navbar"] = "1"
        kvMap["ui.anim_on"] = "true"
        kvMap["overlay.global_capsule"] = "true"
        kvMap["launcher.boot"] = "false"
        kvMap["nav.intercept_oem_home"] = "false"
        kvMap["nav.auto_pip"] = "false"
        kvMap["music.auto_resume_boot"] = "false"
        kvMap["car.energy_type"] = "hev"
        kvMap["car.ev_capacity"] = "18.3"
        kvMap["car.fuel_capacity"] = "48"
        kvMap["weather.city"] = "西安"
        kvMap["keys.master_enabled"] = "false"
        kvMap["linkage.seasonal_seat_auto"] = "false"
        kvMap["linkage.r_gear_duck_vol"] = "true"
        kvMap["linkage.p_window_alert"] = "true"

        apiKeySecret = ""
        apiKeyOrigin = ""
        speechKeySecret = ""
        speechKeyOrigin = ""
        for (k in configObj.keys().asSequence().toList()) configObj.remove(k)
        configObj.put("base_url", "https://api.deepseek.com")
        configObj.put("default_base_url", "https://api.deepseek.com")
        configObj.put("api_key_set", false)
        configObj.put("chat_model", "deepseek-flash")
        configObj.put("default_chat_model", "deepseek-flash")
        configObj.put("phone_model", "deepseek-flash")
        configObj.put("builder_model", "deepseek-flash")
        configObj.put("volc_tts_speaker", "zh_female_vv_uranus_bigtts")
        configObj.put("volc_tts_rate", 0)
        configObj.put("volc_speech_base", "https://openspeech.bytedance.com")
        configObj.put("default_volc_speech_base", "https://openspeech.bytedance.com")
        configObj.put("volc_speech_key_set", false)
        configObj.put("wake_word", "你好小迪")
        configObj.put("vad_threshold", 950)
        configObj.put("wake_enabled", true)
        configObj.put("barge_in_enabled", true)
        configObj.put("oem_voice_auto", false)
        configObj.put("voice_keycode", 304)
        configObj.put("phone_keycode", 0)
        configObj.put("home_address", "")
        configObj.put("company_address", "")
        configObj.put("nav_map", "amap")
        configObj.put("theme_mode", "light")
        configObj.put("phone_persona", "你是用户的专属车载语音电话陪伴助手。")

        simTelemetry = buildDefaultTelemetry()
        configureTelemetryHardwareModeLocked(!useMockSource)
        permOverrides.clear()
        reflectedFids.clear()
        sessionBaseTotalKm = null
        lastPushedSemanticSig = null
        lastPushedPeripheralSig = ""
    }

    private fun buildDefaultChannelStatus(realCar: Boolean): JSONObject {
        val label = if (realCar) "等待读取" else "模拟车机"
        return JSONObject().apply {
            for (grp in listOf(
                "drive", "tyres", "seats", "climate", "energy", "distance", "range",
                "rpm", "body", "light", "headlight", "maintenance", "consumption", "journey"
            )) {
                put(grp, label)
            }
        }
    }

    private fun configureTelemetryHardwareModeLocked(bydSdk: Boolean) {
        realObservedFields.clear()
        sessionBaseTotalKm = null
        sessionBaseHevKm = null
        sessionBaseElecKwh = null
        sessionBaseFuelL = null
        prevObservedSoc = null
        accumSocDropPct = 0.0
        prevObservedFuelPct = null
        accumFuelDropPct = 0.0
        simTelemetry.put("bydSdk", bydSdk)
        if (bydSdk) {
            simTelemetry.put("tyreFL", "--")
            simTelemetry.put("tyreFR", "--")
            simTelemetry.put("tyreRL", "--")
            simTelemetry.put("tyreRR", "--")
            simTelemetry.put("tripKm", 0.0)
            simTelemetry.put("tripHevKm", 0.0)
            simTelemetry.put("tripElecKwh", 0.0)
            simTelemetry.put("tripFuelL", 0.0)
            simTelemetry.put("tripSource", "等待读取")
            simTelemetry.remove("memUsedPct")
            simTelemetry.remove("altitudeM")
            simTelemetry.remove("headingDeg")
            simTelemetry.put("controlChannel", "SDK")
            simTelemetry.put("controlRestricted", true)
            simTelemetry.put(
                "controlAccess",
                JSONObject().put("ac", false).put("setting", false).put("charging", false).put("vehicle", false)
            )
            simTelemetry.put("channelStatus", buildDefaultChannelStatus(realCar = true))
        } else {
            simTelemetry.put("controlChannel", "Sim")
            simTelemetry.put("controlRestricted", false)
            simTelemetry.put(
                "controlAccess",
                JSONObject().put("ac", true).put("setting", true).put("charging", true).put("vehicle", true)
            )
            simTelemetry.put("channelStatus", buildDefaultChannelStatus(realCar = false))
        }
    }

    private fun buildDefaultTelemetry(): JSONObject = JSONObject().apply {
        put("speed", 0)
        put("gear", "P")
        put("engineRpm", 0)
        put("motorRpm", 0)
        put("steeringAngleDeg", 0.0)
        put("slope", 0)
        put("regenMode", "high")
        put("socMode", "force")
        put("socTarget", 25)
        put("soc", 78)
        put("evRange", 30)
        put("fuelRange", 248)
        put("fuelPercent", 18)
        put("vtolOn", false)
        put("totalKm", 66729.0)
        put("hevKm", 29160)
        put("evKm", 37569)
        put("journeyKm", 0.0)
        put("tripKm", 0.0)
        put("tripHevKm", 0.0)
        put("tripElecKwh", 0.0)
        put("tripFuelL", 0.0)
        put("totalElecKwh", 4210.5)
        put("totalFuelL", 1280.4)
        put("totalElecPhm", 14.2)
        put("totalFuelPhm", 4.1)
        put("last50ElecPhm", 13.6)
        put("last50FuelPhm", 3.8)
        put("maintRemainKm", 5265)
        put("maintRemainHevKm", 4818)
        put("maintRemainDays", 293)
        put("tyreFL", "2.15bar")
        put("tyreFR", "2.12bar")
        put("tyreRL", "2.22bar")
        put("tyreRR", "2.22bar")
        put("acOn", true)
        put("acCool", true)
        put("acCycleInner", true)
        put("acWind", 3)
        put("acWindMode", "face")
        put("acTemp", 24)
        put("acPassTemp", 24)
        put("innerTemp", 22)
        put("outerTemp", 12)
        put("frontDefrost", false)
        put("mirrorHeat", false)
        put("driverSeatHeat", 0)
        put("driverSeatVent", 0)
        put("passengerSeatHeat", 0)
        put("passengerSeatVent", 0)
        put("belt", true)
        put("doorOpen", false)
        put("doorFL", false)
        put("doorFR", false)
        put("doorRL", false)
        put("doorRR", false)
        put("windows", JSONArray(listOf(0, 0, 0, 0)))
        put("lowBeam", false)
        put("drlOn", true)
        put("hmaOn", false)
        put("headlightLevel", 0.0)
        put("wiperOn", false)
        put("tsrOn", false)
        put("screenOn", true)
        put("bydSdk", false)
        put("controlChannel", "Sim")
        put("controlRestricted", false)
        put(
            "controlAccess",
            JSONObject().put("ac", true).put("setting", true).put("charging", true).put("vehicle", true)
        )
        put("featureCount", 66)
        put("ts", System.currentTimeMillis())
        put("tripId", "1000")
        put("tripSeconds", 0)
        put("tripSource", "模拟车机")
        put("wifiSsid", "未连接 WiFi")
        put("brightnessPct", 50)
        put("channelStatus", buildDefaultChannelStatus(realCar = false))
    }

    @Synchronized
    fun getBydCapabilitiesJson(privilegeCoreJson: String): String {
        val privObj = runCatching { JSONObject(privilegeCoreJson) }.getOrNull() ?: JSONObject()
        val bydSdk = !useMockSource
        val uid2000Ready = privObj.optBoolean("uid2000Ready", false)
        val snapRestricted = simTelemetry.optBoolean("controlRestricted", bydSdk)
        val chStatus = simTelemetry.optJSONObject("channelStatus") ?: JSONObject()
        var hasAnyReadChannel = false
        val chKeys = chStatus.keys()
        while (chKeys.hasNext()) {
            val st = chStatus.optString(chKeys.next(), "").trim()
            if (st == "可读" || st == "无有效值") {
                hasAnyReadChannel = true
                break
            }
        }
        val sdkControlReady = !snapRestricted
        // LocalADB 仅支持 readFeature 只读回退，严禁在 snapRestricted == true 时虚报 genericWriteReady 或清除 controlRestricted
        val genericReadReady = !bydSdk || uid2000Ready || sdkControlReady || hasAnyReadChannel
        val genericWriteReady = !bydSdk || sdkControlReady
        val controlRestricted = if (bydSdk) snapRestricted else false
        val controlChannel = if (!bydSdk) "Sim" else simTelemetry.optString("controlChannel", "SDK")
        return JSONObject()
            .put("bydSdk", bydSdk)
            .put("featureCount", simTelemetry.optInt("featureCount", 66))
            .put("genericReadReady", genericReadReady)
            .put("genericWriteReady", genericWriteReady)
            .put("controlRestricted", controlRestricted)
            .put("controlChannel", controlChannel)
            .put(
                "controlAccess",
                simTelemetry.optJSONObject("controlAccess")
                    ?: JSONObject().put("ac", !bydSdk).put("setting", !bydSdk).put("charging", !bydSdk).put("vehicle", !bydSdk)
            )
            .put("channelStatus", chStatus)
            .put("privilegeCore", privObj)
            .put("windows", simTelemetry.optJSONArray("windows") ?: JSONArray(listOf(0, 0, 0, 0)))
            .put("tsrOn", simTelemetry.optBoolean("tsrOn", false))
            .put("screenOn", simTelemetry.optBoolean("screenOn", true))
            .toString()
    }

    @Synchronized
    fun getTelemetryJson(): String {
        simTelemetry.put("ts", System.currentTimeMillis())
        if (!simTelemetry.optBoolean("bydSdk", false)) {
            return simTelemetry.toString()
        }
        val filtered = JSONObject()
        val it = simTelemetry.keys()
        while (it.hasNext()) {
            val k = it.next()
            if (k in ALWAYS_EMITTED_REAL_CAR_FIELDS || k in realObservedFields) {
                filtered.put(k, simTelemetry.get(k))
            }
        }
        return filtered.toString()
    }

    @Synchronized
    fun pollTelemetryDelta(force: Boolean): TelemetryPollDelta? {
        val currentSig = buildSemanticTelemetrySignature(simTelemetry)
        if (!force && currentSig == lastPushedSemanticSig) {
            return null
        }
        val periphSig = buildPeripheralSignature(simTelemetry)
        val peripheralChanged = (force && lastPushedPeripheralSig.isEmpty()) || periphSig != lastPushedPeripheralSig
        if (peripheralChanged) {
            lastPushedPeripheralSig = periphSig
        }
        lastPushedSemanticSig = currentSig
        return TelemetryPollDelta(
            telemetryJson = getTelemetryJson(),
            peripheralChanged = peripheralChanged
        )
    }

    @Synchronized
    fun applyRealSignalsPatchDelta(signalsJson: String, force: Boolean): TelemetryPollDelta? {
        mergeRealSignalsIntoState(signalsJson)
        return pollTelemetryDelta(force)
    }

    private fun buildSemanticTelemetrySignature(t: JSONObject): String {
        val isParkedIdle = t.optString("gear").equals("P", ignoreCase = true) &&
            t.optInt("speed", 0) == 0
        val bydSdk = t.optBoolean("bydSdk", false)
        val keys = t.keys().asSequence()
            .filter { k -> k != "ts" && (!bydSdk || k in ALWAYS_EMITTED_REAL_CAR_FIELDS || k in realObservedFields) }
            .sorted()
            .toList()
        val sb = StringBuilder(320)
        for (k in keys) {
            sb.append(k).append('=')
            if (k == "tripSeconds" && isParkedIdle) {
                sb.append('0')
            } else {
                sb.append(t.opt(k)?.toString().orEmpty())
            }
            sb.append(';')
        }
        if (bydSdk) {
            sb.append("#obs=").append(realObservedFields.sorted().joinToString(","))
        }
        return sb.toString()
    }

    private fun buildPeripheralSignature(t: JSONObject): String = listOf(
        t.optString("tyreFL"),
        t.optString("tyreFR"),
        t.optString("tyreRL"),
        t.optString("tyreRR"),
        t.optString("acWindMode"),
        t.optInt("acTemp").toString(),
        t.optInt("acPassTemp").toString(),
        t.optInt("acWind").toString(),
        t.optBoolean("mirrorHeat").toString(),
        t.optString("wifiSsid")
    ).joinToString(",")

    @Synchronized
    fun applySimOp(op: String, arg1: String, arg2: String): String {
        when (op.trim()) {
            "reset" -> simTelemetry = buildDefaultTelemetry()
            "patch" -> runCatching {
                val patch = JSONObject(arg1)
                val it = patch.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    applyCoercedField(k, patch.get(k))
                }
            }
            "set" -> applyCoercedField(arg1.trim(), arg2)
        }
        boundFilesDir?.let { dir ->
            runCatching { File(dir, "sim_car.json").writeText(simTelemetry.toString(2), Charsets.UTF_8) }
        }
        return getTelemetryJson()
    }

    @Synchronized
    fun loadReflectedFids(fidsJson: String): String {
        reflectedFids.clear()
        runCatching {
            val obj = JSONObject(fidsJson)
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                reflectedFids[k] = obj.optInt(k, 0)
            }
        }
        val count = if (reflectedFids.isNotEmpty()) reflectedFids.size else 66
        simTelemetry.put("featureCount", count)
        return JSONObject().put("ok", true).put("count", count).toString()
    }

    fun resolveFid(keyOrHex: String): Int? {
        val k = keyOrHex.trim()
        if (k.isEmpty()) return null
        if (k.startsWith("0x") || k.startsWith("0X")) return k.substring(2).toLongOrNull(16)?.toInt()
        k.toIntOrNull()?.let { return it }
        reflectedFids[k]?.let { return it }
        val up = k.uppercase()
        reflectedFids.entries.firstOrNull { it.key.uppercase() == up }?.value?.let { return it }
        val defaults = LinkedHashMap<String, Int>()
        cc.dicore.caros.hardware.BydSignalDecoder.populateFallbackFeaturesIfEmpty(defaults)
        return defaults[k] ?: defaults.entries.firstOrNull { it.key.uppercase() == up }?.value
    }

    @Synchronized
    fun applyRealSignalsPatch(signalsJson: String): String {
        mergeRealSignalsIntoState(signalsJson)
        return getTelemetryJson()
    }

    private fun markRealFieldObservedLocked(key: String) {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) return
        if (trimmed !in ALWAYS_EMITTED_REAL_CAR_FIELDS || trimmed.startsWith("tyre")) {
            realObservedFields.add(trimmed)
        }
        if (trimmed in setOf("doorFL", "doorFR", "doorRL", "doorRR")) {
            realObservedFields.add("doorOpen")
        }
    }

    private fun mergeRealSignalsIntoState(signalsJson: String) {
        var hasExplicitChannel = false
        var hasExplicitAccess = false
        var hasExplicitRestricted = false
        runCatching {
            val patch = JSONObject(signalsJson)
            hasExplicitChannel = patch.has("controlChannel")
            hasExplicitAccess = patch.has("controlAccess")
            hasExplicitRestricted = patch.has("controlRestricted")
            val it = patch.keys()
            while (it.hasNext()) {
                val k = it.next()
                val raw = patch.get(k)
                when {
                    k == "channelStatus" && raw is JSONObject -> simTelemetry.put("channelStatus", raw)
                    k == "controlAccess" && raw is JSONObject -> applyControlAccessField(raw)
                    k == "windows" && raw is JSONArray && raw.length() == 4 -> {
                        simTelemetry.put("windows", raw)
                        markRealFieldObservedLocked("windows")
                    }
                    k == "memUsedPct" -> raw.toString().toIntOrNull()?.takeIf { it in 1..99 }?.let { v ->
                        simTelemetry.put("memUsedPct", v)
                    }
                    else -> {
                        if (applyCoercedField(k, raw)) {
                            markRealFieldObservedLocked(k)
                        }
                    }
                }
            }
        }
        simTelemetry.put("bydSdk", true)
        if (!hasExplicitChannel) {
            simTelemetry.put("controlChannel", "SDK")
        }
        if (!hasExplicitAccess) {
            deriveRealControlAccessLocked()
        }
        if (!hasExplicitRestricted) {
            val ca = simTelemetry.optJSONObject("controlAccess")
            val allDenied = ca == null || !(ca.optBoolean("ac") || ca.optBoolean("setting") ||
                ca.optBoolean("charging") || ca.optBoolean("vehicle"))
            simTelemetry.put("controlRestricted", allDenied)
        }
        if (reflectedFids.isNotEmpty()) {
            simTelemetry.put("featureCount", reflectedFids.size)
        }

        val evCap = kvMap["car.ev_capacity"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 18.3
        val fuelCap = kvMap["car.fuel_capacity"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 48.0

        if ("soc" in realObservedFields) {
            val socNow = simTelemetry.optInt("soc", -1).toDouble()
            if (socNow in 0.0..100.0) {
                prevObservedSoc?.let { prev -> if (socNow < prev) accumSocDropPct += (prev - socNow) }
                prevObservedSoc = socNow
            }
        }
        if ("fuelPercent" in realObservedFields) {
            val fuelNow = simTelemetry.optInt("fuelPercent", -1).toDouble()
            if (fuelNow in 0.0..100.0) {
                prevObservedFuelPct?.let { prev -> if (fuelNow < prev) accumFuelDropPct += (prev - fuelNow) }
                prevObservedFuelPct = fuelNow
            }
        }

        val totalObserved = "totalKm" in realObservedFields
        val journeyObserved = "journeyKm" in realObservedFields
        val totalKm = simTelemetry.optDouble("totalKm", Double.NaN)
        val journeyKm = simTelemetry.optDouble("journeyKm", 0.0)
        if (totalObserved && totalKm.isFinite() && totalKm >= 0.0) {
            val base = sessionBaseTotalKm ?: totalKm.also { sessionBaseTotalKm = it }
            val delta = (totalKm - base).coerceAtLeast(0.0)
            if (delta >= 0.1) {
                simTelemetry.put("tripKm", kotlin.math.round(delta * 10.0) / 10.0)
                simTelemetry.put("tripSource", "原车里程")
            } else if (journeyObserved && journeyKm > 0.0) {
                simTelemetry.put("tripKm", kotlin.math.round(journeyKm * 10.0) / 10.0)
                simTelemetry.put("tripSource", "仪表行程")
            } else {
                simTelemetry.put("tripKm", 0.0)
                simTelemetry.put("tripSource", "原车里程")
            }
            markRealFieldObservedLocked("tripKm")
        } else if (journeyObserved && journeyKm > 0.0) {
            simTelemetry.put("tripKm", kotlin.math.round(journeyKm * 10.0) / 10.0)
            simTelemetry.put("tripSource", "仪表行程")
            markRealFieldObservedLocked("tripKm")
        }

        if ("hevKm" in realObservedFields) {
            val hevNow = simTelemetry.optInt("hevKm", -1).toDouble()
            if (hevNow >= 0.0) {
                val baseHev = sessionBaseHevKm ?: hevNow.also { sessionBaseHevKm = it }
                simTelemetry.put("tripHevKm", kotlin.math.round((hevNow - baseHev).coerceAtLeast(0.0) * 10.0) / 10.0)
                markRealFieldObservedLocked("tripHevKm")
            }
        }
        if ("totalElecKwh" in realObservedFields) {
            val elecNow = simTelemetry.optDouble("totalElecKwh", Double.NaN)
            if (elecNow.isFinite() && elecNow >= 0.0) {
                val baseE = sessionBaseElecKwh ?: elecNow.also { sessionBaseElecKwh = it }
                val diff = (elecNow - baseE).coerceAtLeast(0.0)
                val valKwh = if (diff > 0.0) diff else if (accumSocDropPct > 0.0) accumSocDropPct / 100.0 * evCap else 0.0
                simTelemetry.put("tripElecKwh", kotlin.math.round(valKwh * 100.0) / 100.0)
                markRealFieldObservedLocked("tripElecKwh")
            }
        } else if ("soc" in realObservedFields && prevObservedSoc != null) {
            val valKwh = if (accumSocDropPct > 0.0) accumSocDropPct / 100.0 * evCap else 0.0
            simTelemetry.put("tripElecKwh", kotlin.math.round(valKwh * 100.0) / 100.0)
            markRealFieldObservedLocked("tripElecKwh")
        }
        if ("totalFuelL" in realObservedFields) {
            val fuelNow = simTelemetry.optDouble("totalFuelL", Double.NaN)
            if (fuelNow.isFinite() && fuelNow >= 0.0) {
                val baseF = sessionBaseFuelL ?: fuelNow.also { sessionBaseFuelL = it }
                val diff = (fuelNow - baseF).coerceAtLeast(0.0)
                val valL = if (diff > 0.0) diff else if (accumFuelDropPct > 0.0) accumFuelDropPct / 100.0 * fuelCap else 0.0
                simTelemetry.put("tripFuelL", kotlin.math.round(valL * 100.0) / 100.0)
                markRealFieldObservedLocked("tripFuelL")
            }
        } else if ("fuelPercent" in realObservedFields && prevObservedFuelPct != null) {
            val valL = if (accumFuelDropPct > 0.0) accumFuelDropPct / 100.0 * fuelCap else 0.0
            simTelemetry.put("tripFuelL", kotlin.math.round(valL * 100.0) / 100.0)
            markRealFieldObservedLocked("tripFuelL")
        }
    }

    private fun deriveRealControlAccessLocked() {
        val ch = simTelemetry.optJSONObject("channelStatus") ?: JSONObject()
        fun isHardDenied(st: String): Boolean = st == "未授权" || st == "无服务" || st == "无接口"
        fun isValidSampled(st: String): Boolean = st == "可读" || st == "无有效值"
        fun domainOk(groups: List<String>): Boolean {
            var valid = false
            for (g in groups) {
                val st = ch.optString(g, "").trim()
                if (isHardDenied(st)) return false
                if (isValidSampled(st)) valid = true
            }
            return valid
        }
        fun settingOk(): Boolean {
            val seats = ch.optString("seats", "").trim()
            val headlight = ch.optString("headlight", "").trim()
            if (isHardDenied(seats) || isHardDenied(headlight)) return false
            if (isValidSampled(seats) || isValidSampled(headlight)) return true
            if ((seats.isEmpty() || seats == "无字段") && (headlight.isEmpty() || headlight == "无字段")) {
                val energy = ch.optString("energy", "").trim()
                if (!isHardDenied(energy) && energy == "可读") return true
            }
            return false
        }
        val ac = domainOk(listOf("climate"))
        val setting = settingOk()
        val charging = domainOk(listOf("energy"))
        val vehicle = domainOk(listOf("doors", "light", "drive"))
        simTelemetry.put(
            "controlAccess",
            JSONObject().put("ac", ac).put("setting", setting).put("charging", charging).put("vehicle", vehicle)
        )
        simTelemetry.put("controlRestricted", !(ac || setting || charging || vehicle))
    }

    private fun applyControlAccessField(raw: JSONObject) {
        val cur = simTelemetry.optJSONObject("controlAccess")
            ?: JSONObject().put("ac", true).put("setting", true).put("charging", true).put("vehicle", true)
        for (field in listOf("ac", "setting", "charging", "vehicle")) {
            if (raw.has(field)) {
                cur.put(field, raw.optBoolean(field, false))
            }
        }
        simTelemetry.put("controlAccess", cur)
        simTelemetry.put(
            "controlRestricted",
            !(cur.optBoolean("ac") || cur.optBoolean("setting") || cur.optBoolean("charging") || cur.optBoolean("vehicle"))
        )
    }

    private fun applyCoercedField(key: String, raw: Any?): Boolean {
        if (raw == null || raw === JSONObject.NULL) return false
        when (key) {
            "altitudeM" -> {
                val v = raw.toString().trim().toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it in -500.0..10_000.0 }
                    ?: return false
                simTelemetry.put("altitudeM", kotlin.math.round(v * 2.0) / 2.0)
                return true
            }
            "headingDeg" -> {
                val v = raw.toString().trim().toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it in 0.0..360.0 }
                    ?: return false
                simTelemetry.put("headingDeg", ((kotlin.math.round(v) % 360.0) + 360.0) % 360.0)
                return true
            }
            "controlChannel" -> {
                val ch = raw.toString().trim()
                if (ch in setOf("Sim", "SDK", "Shizuku", "LocalADB")) {
                    simTelemetry.put("controlChannel", ch)
                    return true
                }
                return false
            }
            "controlAccess" -> {
                val obj = when (raw) {
                    is JSONObject -> raw
                    else -> runCatching { JSONObject(raw.toString()) }.getOrNull()
                } ?: return false
                applyControlAccessField(obj)
                return true
            }
        }
        if (!simTelemetry.has(key)) return false
        val cur = simTelemetry.opt(key)
        var updated = false
        when (cur) {
            is Int -> raw.toString().trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()?.let {
                simTelemetry.put(key, it)
                updated = true
            }
            is Double -> raw.toString().trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.let {
                simTelemetry.put(key, it)
                updated = true
            }
            is Boolean -> {
                val s = raw.toString().trim().lowercase()
                if (s == "true" || s == "1") {
                    simTelemetry.put(key, true)
                    updated = true
                } else if (s == "false" || s == "0") {
                    simTelemetry.put(key, false)
                    updated = true
                }
            }
            is String -> {
                simTelemetry.put(key, raw.toString().trim())
                updated = true
            }
            else -> {
                simTelemetry.put(key, raw)
                updated = true
            }
        }
        if (updated && key.startsWith("door") && key != "doorOpen") {
            val anyOpen = simTelemetry.optBoolean("doorFL") || simTelemetry.optBoolean("doorFR") ||
                simTelemetry.optBoolean("doorRL") || simTelemetry.optBoolean("doorRR")
            simTelemetry.put("doorOpen", anyOpen)
        }
        return updated
    }

    @Synchronized
    fun getConfigJson(): String {
        val curLlmOrigin = cc.dicore.caros.bridge.NetworkAiDelegate.extractNormalizedOrigin(
            configObj.optString("base_url", "https://api.deepseek.com")
        ).orEmpty()
        val curSpeechOrigin = cc.dicore.caros.bridge.NetworkAiDelegate.extractNormalizedOrigin(
            configObj.optString("volc_speech_base", "https://openspeech.bytedance.com")
        ).orEmpty()
        configObj.put("api_key_set", apiKeySecret.isNotEmpty() && curLlmOrigin == apiKeyOrigin)
        configObj.put("volc_speech_key_set", speechKeySecret.isNotEmpty() && curSpeechOrigin == speechKeyOrigin)
        return configObj.toString()
    }

    @Synchronized
    fun getHostLlmCredentialsJson(): String {
        val base = configObj.optString("base_url", "https://api.deepseek.com").trim().trimEnd('/')
        val curOrigin = cc.dicore.caros.bridge.NetworkAiDelegate.extractNormalizedOrigin(base).orEmpty()
        val key = if (apiKeySecret.isNotEmpty() && curOrigin == apiKeyOrigin) apiKeySecret else ""
        val models = JSONArray().apply {
            put("$base/models")
            if (!base.endsWith("/v1")) put("$base/v1/models")
        }
        return JSONObject()
            .put("ok", true)
            .put("baseUrl", base)
            .put("chatEndpoint", "$base/chat/completions")
            .put("modelsEndpoints", models)
            .put("apiKey", key)
            .put("config", JSONObject(getConfigJson()))
            .toString()
    }

    private fun isLoopbackEndpointHost(rawHost: String): Boolean {
        val h = rawHost.trim().lowercase()
        if (h == "localhost" || h == "::1" || h == "[::1]") return true
        val parts = h.split('.')
        return parts.size == 4 && parts[0] == "127" && parts.all { it.toIntOrNull() in 0..255 }
    }

    private fun validateAndNormalizeEndpoint(rawUrl: String, allowWs: Boolean): Pair<String, String>? {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty() || trimmed.length > 2048) return null
        if (!trimmed.all { it.code in 0x21..0x7E }) return null
        if (trimmed.contains('?') || trimmed.contains('#') || trimmed.contains('@') ||
            trimmed.contains("/../") || trimmed.endsWith("/..")
        ) {
            return null
        }
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val allowed = if (allowWs) scheme in setOf("https", "http", "wss", "ws") else scheme in setOf("https", "http")
        if (!allowed) return null
        val host = uri.host?.lowercase() ?: return null
        val secure = scheme == "https" || scheme == "wss"
        if (!secure && !isLoopbackEndpointHost(host)) return null
        val origin = cc.dicore.caros.bridge.NetworkAiDelegate.extractNormalizedOrigin(trimmed) ?: return null
        return trimmed to origin
    }

    private fun validateApiKeyCandidate(baseUrl: String, key: String): String? {
        if (key.isEmpty()) return null
        if (key.length > 4096) return "密钥过长"
        if (!key.all { it.code in 0x21..0x7E }) {
            return "密钥只能包含英文、数字和符号，不能有空格、中文或换行"
        }
        val host = runCatching { java.net.URI(baseUrl).host.orEmpty() }.getOrDefault("")
        if (host.equals("api.deepseek.com", ignoreCase = true) && (!key.startsWith("sk-") || key.length <= 3)) {
            return "DeepSeek 官方接口密钥必须以 sk- 开头"
        }
        return null
    }

    @Synchronized
    fun saveAiApiSettings(payloadJson: String): String {
        val payload = runCatching { JSONObject(payloadJson) }.getOrNull()
            ?: return """{"ok":false,"error":"解析 AI 设置表单 JSON 失败"}"""
        val draftConfig = JSONObject(configObj.toString())
        var draftApiKey = apiKeySecret
        var draftApiOrigin = apiKeyOrigin
        var draftSpeechKey = speechKeySecret
        var draftSpeechOrigin = speechKeyOrigin

        val llmObj = payload.optJSONObject("llm")
        val speechObj = payload.optJSONObject("speech")
        val topReset = payload.optBoolean("reset", false)

        if (llmObj?.optBoolean("reset", false) == true || (topReset && llmObj == null && speechObj == null)) {
            draftConfig.put("base_url", "https://api.deepseek.com")
            draftConfig.put("chat_model", "deepseek-flash")
            draftApiKey = ""
            draftApiOrigin = ""
        } else {
            val rawBase = (llmObj?.optString("base", "") ?: payload.optString("base_url", "")).trim()
            val rawKey = (llmObj?.optString("key", "") ?: payload.optString("api_key", "")).trim()
            if (rawBase.isNotEmpty()) {
                val (normBase, newOrigin) = validateAndNormalizeEndpoint(rawBase, allowWs = false)
                    ?: return """{"ok":false,"error":"无效或不安全的大模型接口地址（非本机回环强制要求 HTTPS）"}"""
                if (rawKey.isEmpty() && draftApiKey.isNotEmpty() && draftApiOrigin != newOrigin) {
                    return """{"ok":false,"error":"更换大模型接口地址后，请填写新地址对应的密钥（或点击恢复默认）"}"""
                }
                draftConfig.put("base_url", normBase)
            }
            if (rawKey.isNotEmpty()) {
                val curBase = draftConfig.optString("base_url", "https://api.deepseek.com")
                val keyErr = validateApiKeyCandidate(curBase, rawKey)
                if (keyErr != null) return JSONObject().put("ok", false).put("error", keyErr).toString()
                draftApiKey = rawKey
                draftApiOrigin = cc.dicore.caros.bridge.NetworkAiDelegate.extractNormalizedOrigin(curBase).orEmpty()
            }
            val rawModel = (llmObj?.optString("model", "") ?: payload.optString("chat_model", "")).trim()
            if (rawModel.isNotEmpty()) draftConfig.put("chat_model", rawModel)
        }

        if (speechObj?.optBoolean("reset", false) == true) {
            draftConfig.put("volc_speech_base", "https://openspeech.bytedance.com")
            draftSpeechKey = ""
            draftSpeechOrigin = ""
        } else {
            val rawSb = (speechObj?.optString("base", "") ?: payload.optString("volc_speech_base", "")).trim()
            val rawSk = (speechObj?.optString("key", "") ?: payload.optString("volc_speech_key", "")).trim()
            if (rawSb.isNotEmpty()) {
                val (normSb, newOrigin) = validateAndNormalizeEndpoint(rawSb, allowWs = true)
                    ?: return """{"ok":false,"error":"无效或不安全的语音接口地址（非本机回环强制要求 HTTPS/WSS）"}"""
                if (rawSk.isEmpty() && draftSpeechKey.isNotEmpty() && draftSpeechOrigin != newOrigin) {
                    return """{"ok":false,"error":"更换语音接口地址后，请填写新地址对应的密钥（或点击恢复默认）"}"""
                }
                draftConfig.put("volc_speech_base", normSb)
            }
            if (rawSk.isNotEmpty()) {
                val curSb = draftConfig.optString("volc_speech_base", "https://openspeech.bytedance.com")
                val keyErr = validateApiKeyCandidate(curSb, rawSk)
                if (keyErr != null) return JSONObject().put("ok", false).put("error", keyErr).toString()
                draftSpeechKey = rawSk
                draftSpeechOrigin = cc.dicore.caros.bridge.NetworkAiDelegate.extractNormalizedOrigin(curSb).orEmpty()
            }
        }

        for (auxKey in listOf("phone_model", "builder_model", "volc_tts_speaker", "wake_word", "phone_persona")) {
            if (payload.has(auxKey)) {
                val v = payload.optString(auxKey, "").trim()
                if (auxKey == "wake_word" && v.isEmpty()) continue
                draftConfig.put(auxKey, if (auxKey == "phone_persona" && v.isEmpty()) "你是用户的专属车载语音电话陪伴助手。" else v)
            }
        }

        // 全部校验通过后一次性原子提交草稿至内存主状态
        for (k in configObj.keys().asSequence().toList()) configObj.remove(k)
        for (k in draftConfig.keys().asSequence().toList()) configObj.put(k, draftConfig.get(k))
        apiKeySecret = draftApiKey
        apiKeyOrigin = draftApiOrigin
        speechKeySecret = draftSpeechKey
        speechKeyOrigin = draftSpeechOrigin
        return JSONObject().put("ok", true).put("config", JSONObject(getConfigJson())).toString()
    }

    @Synchronized
    fun setConfig(key: String, value: String): String {
        val k = key.trim()
        if (k in setOf("api_key", "volc_speech_key", "base_url", "volc_speech_base")) {
            return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("permission", "config.secret_or_gateway_locked")
                .put("error", "禁止通过 setConfig 直接写入密钥或网关地址: $k")
                .toString()
        }
        return setConfigInternal(k, value)
    }

    @Synchronized
    private fun setConfigInternal(key: String, value: String): String {
        val v = value.trim()
        when (key) {
            "api_key" -> {
                apiKeySecret = v
                apiKeyOrigin = if (v.isEmpty()) "" else cc.dicore.caros.bridge.NetworkAiDelegate.extractNormalizedOrigin(
                    configObj.optString("base_url", "https://api.deepseek.com")
                ).orEmpty()
            }
            "volc_speech_key" -> {
                speechKeySecret = v
                speechKeyOrigin = if (v.isEmpty()) "" else cc.dicore.caros.bridge.NetworkAiDelegate.extractNormalizedOrigin(
                    configObj.optString("volc_speech_base", "https://openspeech.bytedance.com")
                ).orEmpty()
            }
            "wake_enabled", "barge_in_enabled", "oem_voice_auto" ->
                configObj.put(key, v.equals("true", true) || v == "1")
            "vad_threshold", "voice_keycode", "phone_keycode", "volc_tts_rate" ->
                v.toIntOrNull()?.let { configObj.put(key, it) }
            else -> if (configObj.has(key)) configObj.put(key, v)
        }
        return """{"ok":true}"""
    }

    fun getKv(key: String, defVal: String): String = kvMap[key] ?: defVal

    fun setKv(key: String, value: String): String {
        if (key.isNotBlank()) {
            kvMap[key.trim()] = value
            kvDirty = true
        }
        return """{"ok":true}"""
    }

    @Synchronized
    fun flushStorage(): String {
        if (!kvDirty) return """{"ok":true}"""
        boundFilesDir?.let { dir ->
            runCatching {
                val obj = JSONObject(kvMap as Map<*, *>)
                File(dir, "kv_store.json").writeText(obj.toString(2), Charsets.UTF_8)
                kvDirty = false
            }
        }
        return """{"ok":true}"""
    }

    private fun pluginsDir(): File {
        val base = boundFilesDir ?: File(System.getProperty("java.io.tmpdir"), "dicore_jvm_test")
        return File(base, "plugins").apply { mkdirs() }
    }

    private fun validateFlatPluginFileName(rawFile: String): String? {
        val f = rawFile.trim()
        if (f.isEmpty() || f.length > 120 || f == "." || f == ".." ||
            f.contains("..") || f.contains('/') || f.contains('\\') || f.contains('\u0000')
        ) {
            return null
        }
        return f
    }

    @Synchronized
    fun ensureBuiltinUnpacked(pluginId: String, filesJson: String): String {
        val cleanId = pluginId.trim()
        val idErr = validateWritablePluginId(cleanId, forbidAllCorePrefix = false)
        if (idErr != null) {
            return JSONObject().put("ok", false).put("denied", true).put("error", idErr).toString()
        }
        val pDir = File(pluginsDir(), cleanId)
        if (File(pDir, "manifest.json").isFile) {
            return """{"ok":true,"id":"$cleanId","unpacked":false}"""
        }
        val obj = runCatching { JSONObject(filesJson) }.getOrNull()
            ?: return """{"ok":false,"error":"内置插件文件清单 JSON 非法"}"""
        val stagedFiles = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val fname = keys.next()
            val safeName = validateFlatPluginFileName(fname)
                ?: return JSONObject()
                    .put("ok", false)
                    .put("denied", true)
                    .put("error", "非法插件文件名(禁止子目录或路径穿越): $fname")
                    .toString()
            stagedFiles[safeName] = obj.optString(fname, "")
        }
        pDir.mkdirs()
        for ((safeName, content) in stagedFiles) {
            File(pDir, safeName).writeText(content, Charsets.UTF_8)
        }
        return """{"ok":true,"id":"$cleanId","unpacked":true}"""
    }

    private fun isReservedOrSpoofedPluginDir(rawName: String): Boolean {
        val name = rawName.trim()
        if (name.isEmpty() || name.startsWith(".") || name == TRUSTED_DASHBOARD_SUBJECT_ID || name.startsWith("__")) {
            return true
        }
        val hasCorePrefix = name.startsWith("core-", ignoreCase = true)
        return hasCorePrefix && name !in cc.dicore.caros.bridge.PluginAssetUnpacker.CORE_BUILTIN_IDS
    }

    @Synchronized
    fun pluginsListJson(): String {
        val root = pluginsDir()
        val dirs = root.listFiles()
            ?.filter { it.isDirectory && !isReservedOrSpoofedPluginDir(it.name) && File(it, "manifest.json").isFile }
            ?.sortedWith(
                compareBy<File> { it.name !in cc.dicore.caros.bridge.PluginAssetUnpacker.CORE_BUILTIN_IDS }
                    .thenBy { it.name.lowercase() }
            )
            .orEmpty()
        val arr = JSONArray()
        for (d in dirs) {
            runCatching {
                val m = JSONObject(File(d, "manifest.json").readText(Charsets.UTF_8))
                val id = d.name
                m.put("id", id)
                val files = d.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".tmp") && !it.name.endsWith(".bak") }
                    ?.map { it.name }
                    ?.sorted()
                    .orEmpty()
                val backupCount = d.listFiles()?.count { it.isFile && it.name.endsWith(".bak") } ?: 0
                m.put("files", JSONArray(files))
                m.put("backupCount", backupCount)
                m.put("hasDex", false)
                val bundled = id in cc.dicore.caros.bridge.PluginAssetUnpacker.CORE_BUILTIN_IDS
                m.put("builtin", bundled)
                m.put("bundledBuiltin", bundled)
                val perms = ALL_CAPABILITY_DOMAINS.filter { isDomainGrantedInternal(id, it) }
                m.put("grantedPermissions", JSONArray(perms))
                arr.put(m)
            }
        }
        return arr.toString()
    }

    @Synchronized
    fun pluginRead(id: String, file: String): String {
        val cleanId = id.trim()
        if (validateWritablePluginId(cleanId, forbidAllCorePrefix = false) != null) return ""
        val safeFile = validateFlatPluginFileName(file) ?: return ""
        val f = File(File(pluginsDir(), cleanId), safeFile)
        return if (f.isFile) f.readText(Charsets.UTF_8) else ""
    }

    private fun validateWritablePluginId(rawId: String, forbidAllCorePrefix: Boolean): String? {
        val id = rawId.trim()
        if (id.isEmpty() || id.length > 120 || id.contains("..") || id.contains('/') || id.contains('\\')) {
            return "非法插件标识: $rawId"
        }
        if (id == TRUSTED_DASHBOARD_SUBJECT_ID || id.startsWith("__")) {
            return "安全沙箱禁止读写或抢注系统保留主体标识: $id"
        }
        val hasCorePrefix = id.startsWith("core-", ignoreCase = true)
        val isBundled = id in cc.dicore.caros.bridge.PluginAssetUnpacker.CORE_BUILTIN_IDS
        if (hasCorePrefix && (forbidAllCorePrefix || !isBundled)) {
            return "安全沙箱禁止第三方创建或抢注核心内置插件前缀: $id"
        }
        return null
    }

    @Synchronized
    fun pluginCreate(specJson: String): String {
        val spec = runCatching { JSONObject(specJson) }.getOrNull()
            ?: return """{"ok":false,"error":"插件创建参数 JSON 解析失败"}"""
        val id = spec.optString("id", "").trim()
        val idErr = validateWritablePluginId(id, forbidAllCorePrefix = true)
        if (idErr != null) {
            return JSONObject().put("ok", false).put("denied", true).put("error", idErr).toString()
        }
        val dir = File(pluginsDir(), id)
        if (dir.exists()) {
            return JSONObject().put("ok", false).put("error", "插件 '$id' 已存在").toString()
        }
        dir.mkdirs()
        val manifest = JSONObject()
            .put("id", id)
            .put("name", spec.optString("name", id).ifBlank { id })
            .put("version", "1.0.0")
            .put("slot", spec.optString("slot", "extra-cards").ifBlank { "extra-cards" })
            .put("enabled", true)
            .put("builtin", false)
            .put("entry", "plugin.js")
        File(dir, "manifest.json").writeText(manifest.toString(2), Charsets.UTF_8)
        File(dir, "plugin.js").writeText(spec.optString("code", "return {};"), Charsets.UTF_8)
        return JSONObject().put("ok", true).put("id", id).put("manifest", manifest).toString()
    }

    @Synchronized
    fun pluginWrite(id: String, file: String, content: String): String {
        val cleanId = id.trim()
        val idErr = validateWritablePluginId(cleanId, forbidAllCorePrefix = false)
        if (idErr != null) {
            return JSONObject().put("ok", false).put("denied", true).put("error", idErr).toString()
        }
        val safeFile = validateFlatPluginFileName(file)
            ?: return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("error", "非法插件文件名(禁止子目录或路径穿越): $file")
                .toString()
        if (safeFile == "manifest.json") {
            val parsed = runCatching { JSONObject(content) }.getOrNull()
                ?: return """{"ok":false,"error":"manifest.json 格式无效"}"""
            if (parsed.optString("id", "") != cleanId) {
                return """{"ok":false,"error":"清单 ID 必须和插件目录一致"}"""
            }
        }
        val dir = File(pluginsDir(), cleanId).apply { mkdirs() }
        val target = File(dir, safeFile)
        val manifestFile = File(dir, "manifest.json")
        val shouldSnapshot = target.isFile || manifestFile.isFile
        if (shouldSnapshot) {
            if (target.isFile) {
                File(dir, "$safeFile.bak").writeText(target.readText(Charsets.UTF_8), Charsets.UTF_8)
            } else if (manifestFile.isFile) {
                File(dir, "manifest.json.bak").writeText(manifestFile.readText(Charsets.UTF_8), Charsets.UTF_8)
            }
        }
        target.writeText(content, Charsets.UTF_8)
        val backupCount = dir.listFiles()?.count { it.isFile && it.name.endsWith(".bak") } ?: 0
        return JSONObject().put("ok", true).put("id", cleanId).put("file", safeFile).put("bytes", content.length).put("backupCount", backupCount).toString()
    }

    @Synchronized
    fun pluginRollback(id: String): String {
        val cleanId = id.trim()
        val idErr = validateWritablePluginId(cleanId, forbidAllCorePrefix = false)
        if (idErr != null) {
            return JSONObject().put("ok", false).put("denied", true).put("error", idErr).toString()
        }
        val dir = File(pluginsDir(), cleanId)
        val bak = File(dir, "plugin.js.bak")
        if (!bak.isFile) return """{"ok":false,"error":"暂无历史备份"}"""
        File(dir, "plugin.js").writeText(bak.readText(Charsets.UTF_8), Charsets.UTF_8)
        bak.delete()
        return JSONObject().put("ok", true).put("id", cleanId).put("restoredSnapshot", "latest").put("remainingBackups", 0).toString()
    }

    @Synchronized
    fun pluginResetBuiltin(id: String, stockFilesJson: String): String {
        val cleanId = id.trim()
        if (cleanId !in cc.dicore.caros.bridge.PluginAssetUnpacker.CORE_BUILTIN_IDS) {
            return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("permission", "core.builtin.only")
                .put("error", "安全沙箱拒绝将非内置插件恢复出厂: $cleanId")
                .toString()
        }
        val obj = runCatching { JSONObject(stockFilesJson) }.getOrNull()
            ?: return """{"ok":false,"error":"内置插件出厂文件清单 JSON 非法"}"""
        if (obj.length() == 0) {
            return JSONObject().put("ok", false).put("error", "插件 '$cleanId' 不是可恢复出厂的内置插件").toString()
        }
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val res = JSONObject(pluginWrite(cleanId, k, obj.optString(k, "")))
            if (!res.optBoolean("ok", false)) return res.toString()
        }
        return JSONObject().put("ok", true).put("id", cleanId).toString()
    }

    @Synchronized
    fun pluginDelete(id: String): String {
        val cleanId = id.trim()
        if (cleanId == TRUSTED_DASHBOARD_SUBJECT_ID || cleanId.startsWith("__")) {
            return JSONObject().put("ok", false).put("denied", true).put("error", "安全沙箱禁止操作系统保留主体标识: $cleanId").toString()
        }
        if (cleanId.startsWith("core-", ignoreCase = true)) return """{"ok":false,"error":"核心内置插件受保护"}"""
        val dir = File(pluginsDir(), cleanId)
        if (!dir.exists()) return """{"ok":false,"error":"插件不存在"}"""
        dir.deleteRecursively()
        val prefix = "$cleanId::"
        permOverrides.keys.removeIf { it.startsWith(prefix) }
        return JSONObject().put("ok", true).put("id", cleanId).toString()
    }

    @Synchronized
    fun pluginSetEnabled(id: String, enabled: Boolean): String {
        val cleanId = id.trim()
        val idErr = validateWritablePluginId(cleanId, forbidAllCorePrefix = false)
        if (idErr != null) {
            return JSONObject().put("ok", false).put("denied", true).put("error", idErr).toString()
        }
        val manifestFile = File(File(pluginsDir(), cleanId), "manifest.json")
        if (manifestFile.isFile) {
            runCatching {
                val obj = JSONObject(manifestFile.readText(Charsets.UTF_8))
                obj.put("enabled", enabled)
                manifestFile.writeText(obj.toString(2), Charsets.UTF_8)
            }
        }
        return JSONObject().put("ok", true).put("id", cleanId).put("enabled", enabled).toString()
    }

    private fun declaredPermissionsOf(id: String): Set<String> {
        if (id.isEmpty() || id == TRUSTED_DASHBOARD_SUBJECT_ID) return emptySet()
        val manifestFile = File(File(pluginsDir(), id), "manifest.json")
        if (!manifestFile.isFile) return emptySet()
        return runCatching {
            val arr = JSONObject(manifestFile.readText(Charsets.UTF_8)).optJSONArray("permissions") ?: return emptySet()
            buildSet {
                for (i in 0 until arr.length()) {
                    val p = arr.optString(i, "").trim().lowercase()
                    if (p.isNotEmpty()) add(p)
                }
            }
        }.getOrDefault(emptySet())
    }

    private fun isDomainGrantedInternal(pluginId: String, domain: String): Boolean {
        val id = pluginId.trim()
        val normDomain = domain.trim().lowercase()
        if (normDomain !in ALL_CAPABILITY_DOMAINS) return false
        when (permOverrides["$id::$normDomain"]) {
            "allow" -> return true
            "deny" -> return false
        }
        if (id == "core-settings-studio") return true
        if (id in cc.dicore.caros.bridge.PluginAssetUnpacker.CORE_BUILTIN_IDS) {
            return normDomain != "sys.shell" && normDomain != "plugin.manage"
        }
        if (id == TRUSTED_DASHBOARD_SUBJECT_ID) {
            return normDomain in TRUSTED_DASHBOARD_DOMAINS
        }
        if (id.isEmpty()) {
            return normDomain in DEFAULT_READONLY_DOMAINS
        }
        return when (normDomain) {
            in DEFAULT_READONLY_DOMAINS -> true
            "byd.write", "sys.control", "net.access" -> normDomain in declaredPermissionsOf(id)
            else -> false
        }
    }

    fun checkDomain(pluginId: String, domain: String): String {
        val id = pluginId.trim()
        val normDomain = domain.trim().lowercase()
        return if (isDomainGrantedInternal(id, normDomain)) {
            """{"ok":true,"granted":true}"""
        } else {
            JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("pluginId", id)
                .put("permission", normDomain)
                .put("error", "插件 [$id] 未获授 ($normDomain) 权限")
                .toString()
        }
    }

    fun privilegeStatus(pluginId: String, privilegeCoreJson: String = "{}"): String {
        val id = pluginId.trim()
        val declared = declaredPermissionsOf(id).toList()
        val granted = ALL_CAPABILITY_DOMAINS.filter { isDomainGrantedInternal(id, it) }
        val privCore = runCatching { JSONObject(privilegeCoreJson) }.getOrNull() ?: JSONObject()
        return JSONObject()
            .put("ok", true)
            .put("id", id)
            .put("pluginId", id)
            .put("builtin", id.startsWith("core-"))
            .put("declared", JSONArray(declared))
            .put("granted", JSONArray(granted))
            .put("privilegeCore", privCore)
            .toString()
    }

    fun privilegeMatrix(callerPluginId: String, privilegeCoreJson: String = "{}"): String {
        val chk = JSONObject(checkDomain(callerPluginId, "plugin.manage"))
        if (!chk.optBoolean("ok", false)) return chk.toString()
        val privCore = runCatching { JSONObject(privilegeCoreJson) }.getOrNull() ?: JSONObject()
        return JSONObject()
            .put("ok", true)
            .put("privilegeCore", privCore)
            .put("schema", JSONArray())
            .put("plugins", JSONArray(pluginsListJson()))
            .toString()
    }

    private val VALID_OVERRIDE_TARGET_ID_REGEX = Regex("^[A-Za-z0-9_-][A-Za-z0-9._-]{0,119}$")

    @Synchronized
    fun setPluginPermission(
        callerPluginId: String,
        targetPluginId: String,
        perm: String,
        mode: String
    ): String {
        val chk = JSONObject(checkDomain(callerPluginId, "plugin.manage"))
        if (!chk.optBoolean("ok", false)) return chk.toString()
        val target = targetPluginId.trim()
        if (target.isEmpty() || target.contains("..")) {
            return JSONObject().put("ok", false).put("error", "非法插件或快照标识: '$targetPluginId'").toString()
        }
        if (target == TRUSTED_DASHBOARD_SUBJECT_ID || target.startsWith("__")) {
            return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("permission", "plugin.id.reserved_subject")
                .put("error", "安全沙箱禁止对系统保留主体设置权限覆盖: $target")
                .toString()
        }
        if (!VALID_OVERRIDE_TARGET_ID_REGEX.matches(target)) {
            return JSONObject().put("ok", false).put("error", "非法插件标识: '$target'").toString()
        }
        val normPerm = perm.trim().lowercase()
        if (normPerm !in ALL_CAPABILITY_DOMAINS) {
            return JSONObject().put("ok", false).put("error", "未知权限域: $perm").toString()
        }
        val normMode = when (mode.trim().lowercase()) {
            "allow" -> "allow"
            "deny" -> "deny"
            "default", "" -> "default"
            else -> return JSONObject().put("ok", false).put("error", "不支持的权限覆盖模式: $mode").toString()
        }
        if (target == "core-settings-studio" && normPerm == "plugin.manage" && normMode == "deny") {
            return JSONObject()
                .put("ok", false)
                .put("denied", true)
                .put("permission", "plugin.manage.self_lock_guard")
                .put("error", "禁止将 core-settings-studio 的 plugin.manage 设为 deny 以防权限管理面板永久自锁")
                .toString()
        }
        val key = "$target::$normPerm"
        if (normMode == "default") permOverrides.remove(key) else permOverrides[key] = normMode
        return JSONObject()
            .put("ok", true)
            .put("id", target)
            .put("permission", normPerm)
            .put("mode", normMode)
            .put("granted", isDomainGrantedInternal(target, normPerm))
            .toString()
    }

    /** JVM 无头单测离线版方控按键槽位与绑定动作解析（1:1 对齐 `dicore-auto/src/steering_keys.rs`）。 */
    @Synchronized
    fun resolveSteeringKey(keyCode: Int, gesture: String): String {
        if (keyCode in setOf(291, 292, 26, 24, 25, 4, 3)) {
            return """{"matched":false}"""
        }
        val customVoice = configObj.optInt("voice_keycode", 304)
        val customPhone = configObj.optInt("phone_keycode", 0)
        val customRotate = getKv("keys.rotate_keycode", "0").toIntOrNull() ?: 0
        val (slot, dedicatedLong) = when {
            customRotate > 0 && keyCode == customRotate -> "Rotate" to false
            customVoice > 0 && keyCode == customVoice -> "Voice" to false
            customPhone > 0 && keyCode == customPhone -> "Phone" to false
            keyCode == 306 -> "Rotate" to true
            keyCode == 303 -> "Pre" to true
            keyCode == 302 -> "Next" to true
            keyCode == 312 -> "Voice" to true
            keyCode == 301 -> "Blank" to true
            keyCode == 503 -> "Rm" to true
            keyCode in setOf(288, 305) -> "Rotate" to false
            keyCode == 289 -> "Mode" to false
            keyCode == 88 -> "Pre" to false
            keyCode == 87 -> "Next" to false
            keyCode in setOf(304, 231, 290) -> "Voice" to false
            keyCode in setOf(311, 313, 5) -> "Phone" to false
            keyCode == 300 -> "Blank" to false
            keyCode in setOf(317, 293, 164, 85) -> "Center" to false
            keyCode in setOf(294, 351, 502) -> "Rm" to false
            else -> return """{"matched":false}"""
        }
        val effGesture = if (dedicatedLong) {
            "long"
        } else {
            gesture.trim().takeIf { it in setOf("single", "double", "long") } ?: "single"
        }
        val bindingsRaw = getKv("keys.bindings", "{}")
        val bindingsObj = runCatching { JSONObject(bindingsRaw) }.getOrNull()
        fun readNonNoneAction(prefix: String): String =
            bindingsObj?.optString("$prefix$slot", "")?.trim()
                ?.takeIf { it.isNotEmpty() && it != "none" }
                .orEmpty()
        val hasAnyBound = if (dedicatedLong) {
            readNonNoneAction("long").isNotEmpty()
        } else {
            listOf("single", "double", "long").any { readNonNoneAction(it).isNotEmpty() }
        }
        val boundAct = readNonNoneAction(effGesture)
        return JSONObject()
            .put("matched", true)
            .put("slot", slot)
            .put("dedicatedLongPress", dedicatedLong)
            .put("hasAnyBoundAction", hasAnyBound)
            .put("boundAction", boundAct)
            .toString()
    }

    private val SAFE_STEERING_PREF_KEYS = setOf(
        "keys.master_enabled",
        "keys.vol_click_play",
        "keys.bindings",
        "keys.ctrl_notice",
        "keys.speed_vol",
        "keys.avc_link",
        "keys.ac_link"
    )

    private fun isSensitiveKvKeyInternal(key: String): Boolean {
        if (key in SAFE_STEERING_PREF_KEYS) return false
        val low = key.lowercase()
        return low.contains("key") || low.contains("token") || low.contains("secret") || low.contains("password")
    }

    @Synchronized
    fun exportSafeKvJson(): String {
        val out = JSONObject()
        for ((k, v) in kvMap.entries.sortedBy { it.key }) {
            if (isSensitiveKvKeyInternal(k)) continue
            out.put(k, v)
        }
        return out.toString()
    }

    @Synchronized
    fun importSafeKvJson(rawJson: String): String {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull()
            ?: return """{"ok":false,"error":"备份 KV JSON 格式无效"}"""
        var imported = 0
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next().trim()
            if (k.isEmpty() || k.length > 160 || k.contains("..") || isSensitiveKvKeyInternal(k)) continue
            val v = obj.opt(k)
            if (v is String && v.length <= 512_000) {
                kvMap[k] = v
                imported++
            }
        }
        if (imported > 0) kvDirty = true
        flushStorage()
        return JSONObject().put("ok", true).put("importedCount", imported).toString()
    }

    fun otaGetPubkeyHex(): String = JvmOtaFallback.activePubkeyHex()

    fun otaVerifyAndEvaluateManifest(
        manifestJson: String,
        currentVersionCode: Int,
        currentIsBydDirect: Boolean,
        uid2000Ready: Boolean,
        preferStandardLauncher: Boolean
    ): String = JvmOtaFallback.verifyAndEvaluateManifest(
        manifestJson = manifestJson,
        currentVersionCode = currentVersionCode,
        currentIsBydDirect = currentIsBydDirect,
        uid2000Ready = uid2000Ready,
        preferStandardLauncher = preferStandardLauncher
    )

    fun otaVerifyApkFile(
        apkPath: String,
        expectedSize: Long,
        expectedSha256Hex: String
    ): String = JvmOtaFallback.verifyApkFile(apkPath, expectedSize, expectedSha256Hex)

    fun otaEvaluateParkGate(gear: String, speedKmh: Double): String =
        JvmOtaFallback.evaluateParkGate(gear, speedKmh)
}
