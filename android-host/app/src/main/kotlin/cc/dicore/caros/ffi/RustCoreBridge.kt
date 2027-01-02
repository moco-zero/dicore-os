package cc.dicore.caros.ffi

import cc.dicore.caros.adb.AdbChallengeSigner
import cc.dicore.caros.adb.AndroidKeyStoreAdbSigner
import org.json.JSONObject

/**
 * 后台遥测增量采样帧（仅当车况发生业务语义变化或显式强制刷新时返回，无变化时直接返回 `null` 短路）。
 */
data class TelemetryPollDelta(
    /** 已序列化的完整标准 `car.telemetry` JSON 字符串。 */
    val telemetryJson: String,
    /** 本帧是否同时包含 `car.peripherals` 关注的外设摘要变更。 */
    val peripheralChanged: Boolean
)

/**
 * DiCore Kotlin <-> Rust JNI 唯一跨语言安全桥接门面（v2.0 全域契约版）。
 *
 * 1. 真机与 ARM 模拟器运行时加载 `libdicore_jni.so`，将车况解码/仿真、插件管理、7 域权限网关、
 *    核心配置/KV/API 脱敏、本机 `127.0.0.1:5555` ADB 协议栈与 LRC/方控规则全部交由 Rust 微内核执行；
 * 2. 宿主机纯 JVM / Robolectric L3 无头单测环境下自动回退至 [JvmFallbackState] 文件与内存镜像。
 */
object RustCoreBridge {

    /** 标记当前进程是否已成功加载原生 `libdicore_jni.so` 动态库。 */
    val isNativeLoaded: Boolean = try {
        System.loadLibrary("dicore_jni")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    /** JVM 无头单测离线兜底时记录的遥测激活状态。 */
    val jvmFallbackTelemetryActive: Boolean
        get() = JvmFallbackState.telemetryActive

    /** 初始化微内核并可选挂载 Android `<filesDir>` 持久化根目录。 */
    fun initKernel(
        useMockSource: Boolean,
        throttleWindowMs: Int = 60,
        filesDir: String = ""
    ): String {
        val cfg = JSONObject().apply {
            put("throttle_window_ms", throttleWindowMs)
            put("use_mock_source", useMockSource)
            if (filesDir.isNotBlank()) put("files_dir", filesDir)
        }.toString()
        return if (isNativeLoaded) {
            nativeInit(cfg)
        } else {
            JvmFallbackState.init(useMockSource, filesDir)
            """{"ok":true,"data":{"protocol_version":"2.0.0","use_mock_source":$useMockSource,"jvm_fallback":true}}"""
        }
    }

    fun setTelemetryActive(active: Boolean): String = if (isNativeLoaded) {
        nativeSetTelemetryActive(active)
    } else {
        JvmFallbackState.telemetryActive = active
        """{"ok":true,"data":{"telemetry_active":$active}}"""
    }

    fun injectRawSignal(
        featureCode: Int,
        rawInt: Int,
        doubleVal: Double = 0.0,
        hasDouble: Boolean = false
    ): String = if (isNativeLoaded) {
        nativeInjectRawSignal(featureCode, rawInt, doubleVal, hasDouble)
    } else {
        """{"ok":true,"data":[]}"""
    }

    fun tickMockAndAuto(deltaMs: Long): String = if (isNativeLoaded) {
        nativeTickMockAndAuto(deltaMs)
    } else if (!JvmFallbackState.telemetryActive) {
        """{"ok":true,"data":{"actions":[],"standby_suspended":true}}"""
    } else {
        """{"ok":true,"data":{"state_diff":{"speed_kmh":46.5,"soc_percent":87.2,"timestamp_ms":$deltaMs},"actions":[],"standby_suspended":false}}"""
    }

    fun executePluginCommand(requestJson: String): String = if (isNativeLoaded) {
        nativeExecutePluginCommand(requestJson)
    } else {
        """{"ok":true,"data":{"accepted":true}}"""
    }

    fun pollStateDiff(): String = if (isNativeLoaded) {
        nativePollStateDiff()
    } else {
        """{"ok":true,"data":{"actions":[],"standby_suspended":${!JvmFallbackState.telemetryActive}}}"""
    }

    fun simulatePanicForTest(shouldPanic: Boolean): String = if (isNativeLoaded) {
        nativeSimulatePanicForTest(shouldPanic)
    } else if (shouldPanic) {
        """{"ok":false,"error_code":"FFI_PANIC_ISOLATED","message":"JVM 离线桩模拟隔离"}"""
    } else {
        """{"ok":true,"data":"healthy"}"""
    }

    // ==================== 车况遥测 / SimCar 仿真 / BYD 特征检索与车控 ====================

    fun getBydTelemetry(): String = if (isNativeLoaded) {
        nativeGetBydTelemetry()
    } else {
        JvmFallbackState.getTelemetryJson()
    }

    /**
     * 后台轮询专用增量读取通道：P 挡静止且车况无变化时直接返回 `null`，消除 UI 主线程 `post`、`evaluateJavascript` 与二次 `JSONObject` 解析。
     */
    fun pollTelemetryIfChanged(force: Boolean = false): TelemetryPollDelta? = if (isNativeLoaded) {
        decodeWireTelemetryDelta(nativePollTelemetryIfChanged(force))
    } else {
        JvmFallbackState.pollTelemetryDelta(force)
    }

    fun getBydCapabilities(privilegeCoreJson: String = "{}"): String = if (isNativeLoaded) {
        nativeGetBydCapabilities(privilegeCoreJson)
    } else {
        JvmFallbackState.getBydCapabilitiesJson(privilegeCoreJson)
    }

    fun loadReflectedFids(fidsJson: String): String = if (isNativeLoaded) {
        nativeLoadReflectedFids(fidsJson)
    } else {
        JvmFallbackState.loadReflectedFids(fidsJson)
    }

    fun searchBydFids(keyword: String, limit: Int): String = if (isNativeLoaded) {
        nativeSearchBydFids(keyword, limit)
    } else {
        """[{"key":"AC_TEMP_MAIN_SET","hex":"0x1de00004","id":501219332}]"""
    }

    fun executeBydActionFor(
        pluginId: String,
        action: String,
        paramsJson: String,
        isRealCar: Boolean
    ): String {
        if (isNativeLoaded) {
            return nativeExecuteBydActionFor(pluginId, action, paramsJson, isRealCar)
        }
        val caller = pluginId.trim()
        val chk = JSONObject(JvmFallbackState.checkDomain(caller, "byd.write"))
        if (!chk.optBoolean("ok", false)) return chk.toString()
        val normAction = action.trim().lowercase()
        if (normAction == "wifi" || normAction == "bluetooth" || normAction == "screen") {
            val sysChk = JSONObject(JvmFallbackState.checkDomain(caller, "sys.control"))
            if (!sysChk.optBoolean("ok", false)) return sysChk.toString()
        }
        val params = runCatching { JSONObject(paramsJson) }.getOrNull() ?: JSONObject()
        when (normAction) {
            "ac_temp" -> JvmFallbackState.applySimOp("set", "acTemp", params.optInt("value", 24).toString())
            "ac_power" -> JvmFallbackState.applySimOp("set", "acOn", params.optBoolean("enabled", true).toString())
            "ac_wind" -> JvmFallbackState.applySimOp("set", "acWind", params.optInt("value", 3).toString())
            "driver_seat_vent" -> JvmFallbackState.applySimOp("set", "driverSeatVent", params.optInt("level", 2).toString())
            "driver_seat_heat" -> JvmFallbackState.applySimOp("set", "driverSeatHeat", params.optInt("level", 2).toString())
            "screen" -> if (!isRealCar) JvmFallbackState.applySimOp("set", "screenOn", params.optBoolean("enabled", true).toString())
        }
        return JSONObject()
            .put("ok", true)
            .put("action", action)
            .put("acknowledged", true)
            .put("simulated", !isRealCar)
            .put("message", "OK")
            .put("telemetry", JSONObject(JvmFallbackState.getTelemetryJson()))
            .toString()
    }

    fun bydReadFor(pluginId: String, device: String, fidOrKey: String): String {
        if (isNativeLoaded) {
            return nativeBydReadFor(pluginId, device, fidOrKey)
        }
        val caller = pluginId.trim()
        val chk = JSONObject(JvmFallbackState.checkDomain(caller, "byd.read"))
        if (!chk.optBoolean("ok", false)) return chk.toString()
        val fid = JvmFallbackState.resolveFid(fidOrKey)
            ?: return JSONObject()
                .put("device", device)
                .put("feature", fidOrKey)
                .put("ok", false)
                .put("error", "未找到 FeatureId: $fidOrKey")
                .toString()
        val sim = JvmFallbackState.useMockSource
        return JSONObject()
            .put("device", device)
            .put("feature", fidOrKey)
            .put("fid", fid)
            .put("fidHex", "0x" + Integer.toHexString(fid))
            .put("ok", true)
            .put("simulated", sim)
            .put("source", if (sim) "Sim" else "SDK")
            .put("value", 0)
            .toString()
    }

    fun bydWriteFor(pluginId: String, device: String, fidOrKey: String, value: Int): String {
        if (isNativeLoaded) {
            return nativeBydWriteFor(pluginId, device, fidOrKey, value)
        }
        val caller = pluginId.trim()
        val chk = JSONObject(JvmFallbackState.checkDomain(caller, "byd.write"))
        if (!chk.optBoolean("ok", false)) return chk.toString()
        val fid = JvmFallbackState.resolveFid(fidOrKey)
            ?: return JSONObject()
                .put("device", device)
                .put("feature", fidOrKey)
                .put("value", value)
                .put("ok", false)
                .put("error", "未找到 FeatureId: $fidOrKey")
                .toString()
        val forbidden = setOf(0x90010001L.toInt(), 0x90020001L.toInt(), 0x90030001L.toInt())
        if (fid in forbidden) {
            return JSONObject()
                .put("device", device)
                .put("feature", fidOrKey)
                .put("fid", fid)
                .put("value", value)
                .put("ok", false)
                .put("error", "安全防火墙已硬拦截底盘制动/转向/动力域写入请求")
                .toString()
        }
        val sim = JvmFallbackState.useMockSource
        return JSONObject()
            .put("device", device)
            .put("feature", fidOrKey)
            .put("fid", fid)
            .put("fidHex", "0x" + Integer.toHexString(fid))
            .put("value", value)
            .put("ok", true)
            .put("simulated", sim)
            .put("channel", if (sim) "Sim" else "SDK")
            .toString()
    }

    fun simApplyCommand(op: String, keyOrState: String, valueStr: String = ""): String =
        if (isNativeLoaded) {
            nativeSimApplyCommand(op, keyOrState, valueStr)
        } else {
            JvmFallbackState.applySimOp(op, keyOrState, valueStr)
        }

    fun applyRealSignalsPatch(signalsJson: String): String = if (isNativeLoaded) {
        nativeApplyRealSignalsPatch(signalsJson)
    } else {
        JvmFallbackState.applyRealSignalsPatch(signalsJson)
    }

    /**
     * 真车后台轮询专用增量补丁合并通道：合并反射信号并比对语义指纹，无变化时直接返回 `null` 短路。
     */
    fun applyRealSignalsPatchIfChanged(
        signalsJson: String,
        force: Boolean = false
    ): TelemetryPollDelta? = if (isNativeLoaded) {
        decodeWireTelemetryDelta(nativeApplyRealSignalsPatchIfChanged(signalsJson, force))
    } else {
        JvmFallbackState.applyRealSignalsPatchDelta(signalsJson, force)
    }

    private fun decodeWireTelemetryDelta(rawWire: String): TelemetryPollDelta? {
        if (rawWire.length < 4 || rawWire[1] != '\n') return null
        val periphChanged = rawWire[0] == '1'
        val jsonBody = rawWire.substring(2)
        if (!jsonBody.startsWith("{")) return null
        return TelemetryPollDelta(telemetryJson = jsonBody, peripheralChanged = periphChanged)
    }

    fun parseLrcWindow(lrcRaw: String, posMs: Long): String = if (isNativeLoaded) {
        nativeParseLrcWindow(lrcRaw, posMs)
    } else {
        """{"ok":true,"count":0,"index":0,"lyricPrev":"","lyricCurr":"","lyricNext":""}"""
    }

    fun resolveSteeringKey(keyCode: Int, gesture: String = "single"): String = if (isNativeLoaded) {
        nativeResolveSteeringKey(keyCode, gesture)
    } else {
        JvmFallbackState.resolveSteeringKey(keyCode, gesture)
    }

    // ==================== 插件生命周期、7 域权限矩阵与诊断缓冲区 ====================

    fun ensureBuiltinUnpacked(pluginId: String, filesJson: String): String = if (isNativeLoaded) {
        nativeEnsureBuiltinUnpacked(pluginId, filesJson)
    } else {
        JvmFallbackState.ensureBuiltinUnpacked(pluginId, filesJson)
    }

    fun pluginsList(): String = if (isNativeLoaded) {
        nativePluginsList()
    } else {
        JvmFallbackState.pluginsListJson()
    }

    fun pluginRead(pluginId: String, fileName: String): String = if (isNativeLoaded) {
        nativePluginRead(pluginId, fileName)
    } else {
        JvmFallbackState.pluginRead(pluginId, fileName)
    }

    fun pluginReadResult(pluginId: String, fileName: String): String = if (isNativeLoaded) {
        nativePluginReadResult(pluginId, fileName)
    } else {
        val text = JvmFallbackState.pluginRead(pluginId, fileName)
        if (text.isNotEmpty()) JSONObject().put("ok", true).put("data", text).toString()
        else """{"ok":false,"error":"插件文件不存在"}"""
    }

    fun pluginWrite(pluginId: String, fileName: String, content: String): String =
        if (isNativeLoaded) {
            nativePluginWrite(pluginId, fileName, content)
        } else {
            JvmFallbackState.pluginWrite(pluginId, fileName, content)
        }

    fun pluginWriteFor(
        callerPluginId: String,
        pluginId: String,
        fileName: String,
        content: String
    ): String = if (isNativeLoaded) {
        nativePluginWriteFor(callerPluginId, pluginId, fileName, content)
    } else {
        val chk = JSONObject(JvmFallbackState.checkDomain(callerPluginId, "plugin.manage"))
        if (!chk.optBoolean("ok", false)) chk.toString()
        else JvmFallbackState.pluginWrite(pluginId, fileName, content)
    }

    fun pluginReplaceIfCurrent(
        pluginId: String,
        fileName: String,
        original: String,
        updated: String
    ): String = if (isNativeLoaded) {
        nativePluginReplaceIfCurrent(pluginId, fileName, original, updated)
    } else {
        val cur = JvmFallbackState.pluginRead(pluginId, fileName)
        if (cur != original) """{"ok":false,"error":"源文件已改变，请重新读取后合并修改"}"""
        else JvmFallbackState.pluginWrite(pluginId, fileName, updated)
    }

    fun pluginPatchOnce(pluginId: String, fileName: String, before: String, after: String): String =
        if (isNativeLoaded) nativePluginPatchOnce(pluginId, fileName, before, after)
        else """{"ok":false,"error":"unsupported in fallback"}"""

    fun pluginCreate(specJson: String): String = if (isNativeLoaded) {
        nativePluginCreate(specJson)
    } else {
        JvmFallbackState.pluginCreate(specJson)
    }

    fun pluginCreateFor(callerPluginId: String, specJson: String): String = if (isNativeLoaded) {
        nativePluginCreateFor(callerPluginId, specJson)
    } else {
        val chk = JSONObject(JvmFallbackState.checkDomain(callerPluginId, "plugin.manage"))
        if (!chk.optBoolean("ok", false)) chk.toString()
        else JvmFallbackState.pluginCreate(specJson)
    }

    fun pluginSetEnabled(pluginId: String, enabled: Boolean): String = if (isNativeLoaded) {
        nativePluginSetEnabled(pluginId, enabled)
    } else {
        JvmFallbackState.pluginSetEnabled(pluginId, enabled)
    }

    fun pluginSetEnabledFor(callerPluginId: String, pluginId: String, enabled: Boolean): String =
        if (isNativeLoaded) {
            nativePluginSetEnabledFor(callerPluginId, pluginId, enabled)
        } else {
            val chk = JSONObject(JvmFallbackState.checkDomain(callerPluginId, "plugin.manage"))
            if (!chk.optBoolean("ok", false)) chk.toString()
            else JvmFallbackState.pluginSetEnabled(pluginId, enabled)
        }

    fun pluginRollback(pluginId: String, snapshotName: String = ""): String = if (isNativeLoaded) {
        nativePluginRollback(pluginId, snapshotName)
    } else {
        JvmFallbackState.pluginRollback(pluginId)
    }

    fun pluginRollbackFor(
        callerPluginId: String,
        pluginId: String,
        snapshotName: String = ""
    ): String = if (isNativeLoaded) {
        nativePluginRollbackFor(callerPluginId, pluginId, snapshotName)
    } else {
        val chk = JSONObject(JvmFallbackState.checkDomain(callerPluginId, "plugin.manage"))
        if (!chk.optBoolean("ok", false)) chk.toString()
        else JvmFallbackState.pluginRollback(pluginId)
    }

    fun pluginResetBuiltin(pluginId: String, stockFilesJson: String): String = if (isNativeLoaded) {
        nativePluginResetBuiltin(pluginId, stockFilesJson)
    } else {
        JvmFallbackState.pluginResetBuiltin(pluginId, stockFilesJson)
    }

    fun pluginResetBuiltinFor(
        callerPluginId: String,
        pluginId: String,
        stockFilesJson: String
    ): String = if (isNativeLoaded) {
        nativePluginResetBuiltinFor(callerPluginId, pluginId, stockFilesJson)
    } else {
        val chk = JSONObject(JvmFallbackState.checkDomain(callerPluginId, "plugin.manage"))
        if (!chk.optBoolean("ok", false)) chk.toString()
        else JvmFallbackState.pluginResetBuiltin(pluginId, stockFilesJson)
    }

    fun pluginDelete(pluginId: String): String = if (isNativeLoaded) {
        nativePluginDelete(pluginId)
    } else {
        JvmFallbackState.pluginDelete(pluginId)
    }

    fun pluginDeleteFor(callerPluginId: String, pluginId: String): String = if (isNativeLoaded) {
        nativePluginDeleteFor(callerPluginId, pluginId)
    } else {
        val chk = JSONObject(JvmFallbackState.checkDomain(callerPluginId, "plugin.manage"))
        if (!chk.optBoolean("ok", false)) chk.toString()
        else JvmFallbackState.pluginDelete(pluginId)
    }

    fun checkPluginDomain(pluginId: String, domainStr: String): String = if (isNativeLoaded) {
        nativeCheckPluginDomain(pluginId, domainStr)
    } else {
        JvmFallbackState.checkDomain(pluginId, domainStr)
    }

    fun privilegeStatus(pluginId: String, privilegeCoreJson: String = "{}"): String =
        if (isNativeLoaded) {
            nativePrivilegeStatus(pluginId, privilegeCoreJson)
        } else {
            JvmFallbackState.privilegeStatus(pluginId, privilegeCoreJson)
        }

    fun privilegeMatrix(callerPluginId: String, privilegeCoreJson: String = "{}"): String =
        if (isNativeLoaded) {
            nativePrivilegeMatrix(callerPluginId, privilegeCoreJson)
        } else {
            JvmFallbackState.privilegeMatrix(callerPluginId, privilegeCoreJson)
        }

    fun setPluginPermission(
        callerPluginId: String,
        targetPluginId: String,
        perm: String,
        mode: String
    ): String = if (isNativeLoaded) {
        nativeSetPluginPermission(callerPluginId, targetPluginId, perm, mode)
    } else {
        JvmFallbackState.setPluginPermission(callerPluginId, targetPluginId, perm, mode)
    }

    fun reportPluginDiagnostics(
        pluginId: String,
        phase: String,
        mounted: Boolean,
        error: String
    ): String = if (isNativeLoaded) {
        nativeReportPluginDiagnostics(pluginId, phase, mounted, error)
    } else {
        """{"ok":true}"""
    }

    fun recordConsoleLog(level: String, message: String, source: String): String =
        if (isNativeLoaded) nativeRecordConsoleLog(level, message, source) else """{"ok":true}"""

    fun getDiagnosticsSnapshot(): String = if (isNativeLoaded) {
        nativeGetDiagnosticsSnapshot()
    } else {
        """{"mounted":{},"errors":[],"console":[]}"""
    }

    // ==================== 核心配置 / 持久化 KV / Studio 模型配置 ====================

    fun getConfig(): String = if (isNativeLoaded) nativeGetConfig() else JvmFallbackState.getConfigJson()

    fun setConfig(key: String, value: String): String =
        if (isNativeLoaded) nativeSetConfig(key, value) else JvmFallbackState.setConfig(key, value)

    fun saveAiApiSettings(payloadJson: String): String =
        if (isNativeLoaded) nativeSaveAiApiSettings(payloadJson)
        else JvmFallbackState.saveAiApiSettings(payloadJson)

    fun getHostLlmCredentials(): String = if (isNativeLoaded) {
        nativeGetHostLlmCredentials()
    } else {
        JvmFallbackState.getHostLlmCredentialsJson()
    }

    fun getKv(key: String, defVal: String): String =
        if (isNativeLoaded) nativeGetKv(key, defVal) else JvmFallbackState.getKv(key, defVal)

    fun setKv(key: String, value: String): String =
        if (isNativeLoaded) nativeSetKv(key, value) else JvmFallbackState.setKv(key, value)

    /** 立即同步刷盘所有待防抖合并写入的持久化 KV 数据（供 `MainActivity.onStop()` / `onDestroy()` 调用）。 */
    fun flushStorage(): String =
        if (isNativeLoaded) nativeFlushStorage() else JvmFallbackState.flushStorage()

    /** 导出全量非敏感常规 KV 快照 JSON（供局域网手机扫码备份导出使用）。 */
    fun exportSafeKvJson(): String =
        if (isNativeLoaded) nativeExportSafeKvJson() else JvmFallbackState.exportSafeKvJson()

    /** 从备份 JSON 恢复非敏感常规 KV 快照（自动过滤任何敏感密钥键并同步刷盘）。 */
    fun importSafeKvJson(kvJson: String): String =
        if (isNativeLoaded) nativeImportSafeKvJson(kvJson) else JvmFallbackState.importSafeKvJson(kvJson)

    fun studioModel(): String = if (isNativeLoaded) {
        nativeStudioModel()
    } else {
        """{"url":"https://api.deepseek.com","model":"deepseek-chat","defaultModel":"deepseek-chat","officialDeepSeekModel":"deepseek-chat","builtinUrl":"https://api.deepseek.com","hasKey":false,"privileged":false}"""
    }

    fun studioStageKey(url: String, key: String): String =
        if (isNativeLoaded) nativeStudioStageKey(url, key) else """{"ok":true}"""

    fun studioDiscardKey(): String =
        if (isNativeLoaded) nativeStudioDiscardKey() else """{"ok":true}"""

    fun studioKeyState(url: String): String =
        if (isNativeLoaded) nativeStudioKeyState(url) else """{"length":0,"changed":false,"valid":true}"""

    fun studioConfigure(url: String, model: String, privileged: Boolean): String =
        if (isNativeLoaded) nativeStudioConfigure(url, model, privileged) else ""

    fun studioCredentials(): String = if (isNativeLoaded) {
        nativeStudioCredentials()
    } else {
        """{"ok":true,"url":"https://api.deepseek.com","chatEndpoint":"https://api.deepseek.com/chat/completions","model":"deepseek-chat","apiKey":"","privileged":false}"""
    }

    // ==================== 本机 127.0.0.1:5555 ADB 协议栈与一键授权脚本 ====================

    fun probeLocalAdb(addr: String = "127.0.0.1:5555", timeoutMs: Int = 350): Boolean =
        if (isNativeLoaded) nativeProbeLocalAdb(addr, timeoutMs) else false

    fun verifyLocalAdbAuth(
        addr: String = "127.0.0.1:5555",
        timeoutMs: Int = 1200,
        signer: AdbChallengeSigner = AndroidKeyStoreAdbSigner
    ): String = if (isNativeLoaded) {
        nativeVerifyLocalAdbAuth(addr, timeoutMs, signer)
    } else {
        """{"ok":false,"mode":"local_adb","verified":false,"error":"native library not loaded"}"""
    }

    fun execLocalAdb(
        command: String,
        timeoutMs: Int = 10000,
        addr: String = "127.0.0.1:5555",
        allowEnroll: Boolean = false,
        signer: AdbChallengeSigner = AndroidKeyStoreAdbSigner
    ): String = if (isNativeLoaded) {
        nativeExecLocalAdb(addr, command, timeoutMs, allowEnroll, signer)
    } else {
        """{"ok":false,"mode":"local_adb","exitCode":-1,"error":"native library not loaded","output":""}"""
    }

    fun getOneClickAuthorizeScript(): String = if (isNativeLoaded) {
        nativeGetOneClickAuthorizeScript()
    } else {
        "rc=0; pm grant cc.dicore.caros android.permission.RECORD_AUDIO || rc=\$?; " +
            "appops set cc.dicore.caros SYSTEM_ALERT_WINDOW allow || rc=\$?; " +
            "cmd deviceidle whitelist +cc.dicore.caros >/dev/null 2>&1 || true; " +
            "appops set cc.dicore.caros RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true; " +
            "appops set cc.dicore.caros RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true; " +
            "if [ \"\$rc\" -eq 0 ]; then echo AUTH_DONE; else echo \"AUTH_FAILED:\$rc\" >&2; exit \"\$rc\"; fi"
    }

    fun getToggleWirelessAdbScript(enable: Boolean): String = if (isNativeLoaded) {
        nativeGetToggleWirelessAdbScript(enable)
    } else if (enable) {
        "rc=0; settings put global adb_enabled 1 || rc=\$?; setprop service.adb.tcp.port 5555 || rc=\$?; " +
            "if [ \"\$rc\" -eq 0 ]; then (stop adbd; start adbd) >/dev/null 2>&1 & echo ADB_ON; " +
            "else echo \"ADB_TOGGLE_FAILED:\$rc\" >&2; exit \"\$rc\"; fi"
    } else {
        "rc=0; setprop service.adb.tcp.port -1 || rc=\$?; " +
            "if [ \"\$rc\" -eq 0 ]; then (stop adbd; start adbd) >/dev/null 2>&1 & echo ADB_OFF; " +
            "else echo \"ADB_TOGGLE_FAILED:\$rc\" >&2; exit \"\$rc\"; fi"
    }

    // ==================== 纯手动主动在线升级（OTA）验签、选包与驻车安全门禁 ====================

    /** 读取当前微内核固化的 64 位小写 hex Ed25519 升级验签公钥。 */
    fun otaGetPubkeyHex(): String = if (isNativeLoaded) {
        nativeOtaGetPubkeyHex()
    } else {
        JvmFallbackState.otaGetPubkeyHex()
    }

    /** 校验 `latest.json` 清单的 Ed25519 数字签名、防降级版本边界并智能选定目标变体安装包。 */
    fun otaVerifyAndEvaluateManifest(
        manifestJson: String,
        currentVersionCode: Int,
        currentIsBydDirect: Boolean,
        uid2000Ready: Boolean,
        preferStandardLauncher: Boolean
    ): String = if (isNativeLoaded) {
        nativeOtaVerifyAndEvaluateManifest(
            manifestJson,
            currentVersionCode,
            currentIsBydDirect,
            uid2000Ready,
            preferStandardLauncher
        )
    } else {
        JvmFallbackState.otaVerifyAndEvaluateManifest(
            manifestJson,
            currentVersionCode,
            currentIsBydDirect,
            uid2000Ready,
            preferStandardLauncher
        )
    }

    /** 流式校验已下载 APK 文件的 ZIP 魔数头、精确字节长度与恒定时间 SHA-256 哈希。 */
    fun otaVerifyApkFile(
        apkPath: String,
        expectedSize: Long,
        expectedSha256Hex: String
    ): String = if (isNativeLoaded) {
        nativeOtaVerifyApkFile(apkPath, expectedSize, expectedSha256Hex)
    } else {
        JvmFallbackState.otaVerifyApkFile(apkPath, expectedSize, expectedSha256Hex)
    }

    /** 校验当前车辆挡位与车速是否满足 P 挡驻车覆盖安装门禁。 */
    fun otaEvaluateParkGate(gear: String, speedKmh: Double): String = if (isNativeLoaded) {
        nativeOtaEvaluateParkGate(gear, speedKmh)
    } else {
        JvmFallbackState.otaEvaluateParkGate(gear, speedKmh)
    }

    // ==================== JNI Native 外部符号声明 ====================

    @JvmStatic private external fun nativeInit(configJson: String): String
    @JvmStatic private external fun nativeSetTelemetryActive(active: Boolean): String
    @JvmStatic private external fun nativeInjectRawSignal(featureCode: Int, rawInt: Int, doubleVal: Double, hasDouble: Boolean): String
    @JvmStatic private external fun nativeTickMockAndAuto(deltaMs: Long): String
    @JvmStatic private external fun nativeExecutePluginCommand(requestJson: String): String
    @JvmStatic private external fun nativePollStateDiff(): String
    @JvmStatic private external fun nativeSimulatePanicForTest(shouldPanic: Boolean): String

    @JvmStatic private external fun nativeGetBydTelemetry(): String
    @JvmStatic private external fun nativePollTelemetryIfChanged(force: Boolean): String
    @JvmStatic private external fun nativeGetBydCapabilities(privilegeCoreJson: String): String
    @JvmStatic private external fun nativeLoadReflectedFids(fidsJson: String): String
    @JvmStatic private external fun nativeSearchBydFids(keyword: String, limit: Int): String
    @JvmStatic private external fun nativeExecuteBydActionFor(pluginId: String, action: String, paramsJson: String, isRealCar: Boolean): String
    @JvmStatic private external fun nativeBydReadFor(pluginId: String, device: String, fidOrKey: String): String
    @JvmStatic private external fun nativeBydWriteFor(pluginId: String, device: String, fidOrKey: String, value: Int): String
    @JvmStatic private external fun nativeSimApplyCommand(op: String, keyOrState: String, valueStr: String): String
    @JvmStatic private external fun nativeApplyRealSignalsPatch(signalsJson: String): String
    @JvmStatic private external fun nativeApplyRealSignalsPatchIfChanged(signalsJson: String, force: Boolean): String
    @JvmStatic private external fun nativeParseLrcWindow(lrcRaw: String, posMs: Long): String
    @JvmStatic private external fun nativeResolveSteeringKey(keyCode: Int, gesture: String): String

    @JvmStatic private external fun nativeEnsureBuiltinUnpacked(pluginId: String, filesJson: String): String
    @JvmStatic private external fun nativePluginsList(): String
    @JvmStatic private external fun nativePluginRead(pluginId: String, fileName: String): String
    @JvmStatic private external fun nativePluginReadResult(pluginId: String, fileName: String): String
    @JvmStatic private external fun nativePluginWrite(pluginId: String, fileName: String, content: String): String
    @JvmStatic private external fun nativePluginWriteFor(callerPluginId: String, pluginId: String, fileName: String, content: String): String
    @JvmStatic private external fun nativePluginReplaceIfCurrent(pluginId: String, fileName: String, original: String, updated: String): String
    @JvmStatic private external fun nativePluginPatchOnce(pluginId: String, fileName: String, before: String, after: String): String
    @JvmStatic private external fun nativePluginCreate(specJson: String): String
    @JvmStatic private external fun nativePluginCreateFor(callerPluginId: String, specJson: String): String
    @JvmStatic private external fun nativePluginSetEnabled(pluginId: String, enabled: Boolean): String
    @JvmStatic private external fun nativePluginSetEnabledFor(callerPluginId: String, pluginId: String, enabled: Boolean): String
    @JvmStatic private external fun nativePluginRollback(pluginId: String, snapshotName: String): String
    @JvmStatic private external fun nativePluginRollbackFor(callerPluginId: String, pluginId: String, snapshotName: String): String
    @JvmStatic private external fun nativePluginResetBuiltin(pluginId: String, stockFilesJson: String): String
    @JvmStatic private external fun nativePluginResetBuiltinFor(callerPluginId: String, pluginId: String, stockFilesJson: String): String
    @JvmStatic private external fun nativePluginDelete(pluginId: String): String
    @JvmStatic private external fun nativePluginDeleteFor(callerPluginId: String, pluginId: String): String
    @JvmStatic private external fun nativeCheckPluginDomain(pluginId: String, domainStr: String): String
    @JvmStatic private external fun nativePrivilegeStatus(pluginId: String, privilegeCoreJson: String): String
    @JvmStatic private external fun nativePrivilegeMatrix(callerPluginId: String, privilegeCoreJson: String): String
    @JvmStatic private external fun nativeSetPluginPermission(callerPluginId: String, targetPluginId: String, perm: String, mode: String): String
    @JvmStatic private external fun nativeReportPluginDiagnostics(pluginId: String, phase: String, mounted: Boolean, error: String): String
    @JvmStatic private external fun nativeRecordConsoleLog(level: String, message: String, source: String): String
    @JvmStatic private external fun nativeGetDiagnosticsSnapshot(): String

    @JvmStatic private external fun nativeGetConfig(): String
    @JvmStatic private external fun nativeSetConfig(key: String, value: String): String
    @JvmStatic private external fun nativeSaveAiApiSettings(payloadJson: String): String
    @JvmStatic private external fun nativeGetHostLlmCredentials(): String
    @JvmStatic private external fun nativeGetKv(key: String, defVal: String): String
    @JvmStatic private external fun nativeSetKv(key: String, value: String): String
    @JvmStatic private external fun nativeFlushStorage(): String
    @JvmStatic private external fun nativeExportSafeKvJson(): String
    @JvmStatic private external fun nativeImportSafeKvJson(kvJson: String): String
    @JvmStatic private external fun nativeStudioModel(): String
    @JvmStatic private external fun nativeStudioStageKey(url: String, key: String): String
    @JvmStatic private external fun nativeStudioDiscardKey(): String
    @JvmStatic private external fun nativeStudioKeyState(url: String): String
    @JvmStatic private external fun nativeStudioConfigure(url: String, model: String, privileged: Boolean): String
    @JvmStatic private external fun nativeStudioCredentials(): String

    @JvmStatic private external fun nativeProbeLocalAdb(addr: String, timeoutMs: Int): Boolean
    @JvmStatic private external fun nativeVerifyLocalAdbAuth(
        addr: String,
        timeoutMs: Int,
        signer: AdbChallengeSigner
    ): String
    @JvmStatic private external fun nativeExecLocalAdb(
        addr: String,
        command: String,
        timeoutMs: Int,
        allowEnroll: Boolean,
        signer: AdbChallengeSigner
    ): String
    @JvmStatic private external fun nativeGetOneClickAuthorizeScript(): String
    @JvmStatic private external fun nativeGetToggleWirelessAdbScript(enable: Boolean): String

    @JvmStatic private external fun nativeOtaGetPubkeyHex(): String
    @JvmStatic private external fun nativeOtaVerifyAndEvaluateManifest(
        manifestJson: String,
        currentVersionCode: Int,
        currentIsBydDirect: Boolean,
        uid2000Ready: Boolean,
        preferStandardLauncher: Boolean
    ): String
    @JvmStatic private external fun nativeOtaVerifyApkFile(
        apkPath: String,
        expectedSize: Long,
        expectedSha256Hex: String
    ): String
    @JvmStatic private external fun nativeOtaEvaluateParkGate(
        gear: String,
        speedKmh: Double
    ): String
}
