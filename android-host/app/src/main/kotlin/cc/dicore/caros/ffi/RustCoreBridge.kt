package cc.dicore.caros.ffi

/**
 * DiCore Kotlin <-> Rust JNI 唯一跨语言安全桥接门面。
 *
 * 职责说明：
 * 1. 在车机 Android 运行时加载 `libdicore_jni.so` 动态库并转发所有状态/指令至 Rust 微内核；
 * 2. 在宿主机纯 JVM / Robolectric L3 单测环境（未加载 ARM `.so`）下自动识别并提供无崩溃离线模拟回退，
 *    确保宿主 UI 组件与降级逻辑可在任意 CI 节点独立做无头验证。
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
    @Volatile
    var jvmFallbackTelemetryActive: Boolean = true
        private set

    /**
     * 初始化微内核（配置 60ms 增量节流时间窗、是否启用模拟车况源与联动阈值）。
     */
    fun initKernel(useMockSource: Boolean, throttleWindowMs: Int = 60): String {
        val cfgJson = """{"throttle_window_ms":$throttleWindowMs,"use_mock_source":$useMockSource}"""
        return if (isNativeLoaded) {
            nativeInit(cfgJson)
        } else {
            jvmFallbackTelemetryActive = true
            """{"ok":true,"data":{"protocol_version":"1.0.0","use_mock_source":$useMockSource,"jvm_fallback":true}}"""
        }
    }

    /**
     * 切换遥测活跃或低功耗挂起状态（切后台、息屏或 STR 休眠时置为 `false`，确保待机 CPU `< 1%`）。
     */
    fun setTelemetryActive(active: Boolean): String {
        return if (isNativeLoaded) {
            nativeSetTelemetryActive(active)
        } else {
            jvmFallbackTelemetryActive = active
            """{"ok":true,"data":{"telemetry_active":$active}}"""
        }
    }

    /**
     * 向 Rust 总线注入一条来自比亚迪硬件反射层的原始特征采样（含 `-10013` 双类型回退浮点值）。
     */
    fun injectRawSignal(
        featureCode: Int,
        rawInt: Int,
        doubleVal: Double = 0.0,
        hasDouble: Boolean = false
    ): String {
        return if (isNativeLoaded) {
            nativeInjectRawSignal(featureCode, rawInt, doubleVal, hasDouble)
        } else {
            """{"ok":true,"data":[]}"""
        }
    }

    /**
     * 在模拟车况源模式下推进一个节流周期并拉取合并后的增量车况快照与联动动作。
     */
    fun tickMockAndAuto(deltaMs: Long): String {
        return if (isNativeLoaded) {
            nativeTickMockAndAuto(deltaMs)
        } else {
            if (!jvmFallbackTelemetryActive) {
                """{"ok":true,"data":{"actions":[],"standby_suspended":true}}"""
            } else {
                """{"ok":true,"data":{"state_diff":{"speed_kmh":46.5,"soc_percent":87.2,"timestamp_ms":$deltaMs},"actions":[],"standby_suspended":false}}"""
            }
        }
    }

    /**
     * 执行带 7 域细粒度权限校验与底盘安全防火墙保护的插件指令。
     */
    fun executePluginCommand(requestJson: String): String {
        return if (isNativeLoaded) {
            nativeExecutePluginCommand(requestJson)
        } else {
            """{"ok":true,"data":{"accepted":true}}"""
        }
    }

    /**
     * 按 60ms 时间窗合并策略拉取增量状态快照。
     */
    fun pollStateDiff(): String {
        return if (isNativeLoaded) {
            nativePollStateDiff()
        } else {
            """{"ok":true,"data":{"actions":[],"standby_suspended":${!jvmFallbackTelemetryActive}}}"""
        }
    }

    /**
     * 触发受控 Panic 自检探针（验证 Rust FFI `catch_unwind` 防火墙 100% 隔离异常不闪退）。
     */
    fun simulatePanicForTest(shouldPanic: Boolean): String {
        return if (isNativeLoaded) {
            nativeSimulatePanicForTest(shouldPanic)
        } else if (shouldPanic) {
            """{"ok":false,"error_code":"FFI_PANIC_ISOLATED","message":"JVM 离线桩模拟隔离"}"""
        } else {
            """{"ok":true,"data":"healthy"}"""
        }
    }

    @JvmStatic
    private external fun nativeInit(configJson: String): String

    @JvmStatic
    private external fun nativeSetTelemetryActive(active: Boolean): String

    @JvmStatic
    private external fun nativeInjectRawSignal(
        featureCode: Int,
        rawInt: Int,
        doubleVal: Double,
        hasDouble: Boolean
    ): String

    @JvmStatic
    private external fun nativeTickMockAndAuto(deltaMs: Long): String

    @JvmStatic
    private external fun nativeExecutePluginCommand(requestJson: String): String

    @JvmStatic
    private external fun nativePollStateDiff(): String

    @JvmStatic
    private external fun nativeSimulatePanicForTest(shouldPanic: Boolean): String
}
