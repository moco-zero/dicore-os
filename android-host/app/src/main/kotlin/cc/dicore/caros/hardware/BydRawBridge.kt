package cc.dicore.caros.hardware

import android.content.Context
import cc.dicore.caros.ffi.RustCoreBridge
import java.lang.reflect.Method

/**
 * 比亚迪车况桥接运行模式枚举。
 */
enum class BridgeOperatingMode {
    /** 已成功连接比亚迪系统 `BYDAutoDeviceManager` 隐藏硬件服务。 */
    BYD_HARDWARE_REFLECTION,

    /** 非比亚迪设备、模拟器或缺少系统签名权限，已安全降级至 Rust `MockVehicleEngine` 模拟车况源。 */
    RUST_MOCK_FALLBACK
}

/**
 * 极薄 `BYDAutoDeviceManager` 反射读写桩（自身不含任何业务判断，异常 100% 安全降级）。
 *
 * 设计要点：
 * 1. 通过可注入的 [classResolver] 动态探测 `android.hardware.bydauto.BYDAutoDeviceManager`；
 * 2. 若类不存在或反射调用抛出 `SecurityException` 等异常，立即切换为 [BridgeOperatingMode.RUST_MOCK_FALLBACK]，
 *    通知 Rust 微内核无缝启用 `MockVehicleEngine`，杜绝在平板、手机或模拟器上闪退；
 * 3. 当 `getInt` 返回 `-10013`（信号类型不匹配）时，自动回退反射调用 `getDouble` 并一并送入 Rust 脏值防火墙。
 */
class BydRawBridge(
    private val appContext: Context,
    private val classResolver: (String) -> Class<*> = { name -> Class.forName(name) }
) {

    companion object {
        /** 比亚迪车机特征设备管理类全限定名。 */
        const val BYD_MANAGER_CLASS = "android.hardware.bydauto.BYDAutoDeviceManager"

        /** 比亚迪总线类型不匹配哨兵值（触发 `getDouble` 双类型回退）。 */
        const val SENTINEL_TYPE_MISMATCH = -10013
    }

    /** 当前硬件桥实际所处的运行模式。 */
    var operatingMode: BridgeOperatingMode = BridgeOperatingMode.RUST_MOCK_FALLBACK
        private set

    /** 最近一次安全降级的中文诊断说明（便于工程调试面板查看）。 */
    var lastFallbackReason: String = "尚未初始化"
        private set

    private var managerInstance: Any? = null
    private var getIntMethod: Method? = null
    private var getDoubleMethod: Method? = null

    /**
     * 初始化比亚迪反射通道并联动初始化 Rust 微内核数据源模式。
     */
    fun initialize(): BridgeOperatingMode {
        return try {
            val clazz = classResolver(BYD_MANAGER_CLASS)
            val getInstance = clazz.getMethod("getInstance", Context::class.java)
            val instance = getInstance.invoke(null, appContext)
                ?: throw IllegalStateException("BYDAutoDeviceManager.getInstance 返回空引用")

            getIntMethod = clazz.getMethod("getInt", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            getDoubleMethod = clazz.getMethod("getDouble", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            managerInstance = instance
            operatingMode = BridgeOperatingMode.BYD_HARDWARE_REFLECTION
            lastFallbackReason = "比亚迪原生硬件总线连接成功"
            RustCoreBridge.initKernel(
                useMockSource = false,
                filesDir = appContext.filesDir?.absolutePath.orEmpty()
            )
            operatingMode
        } catch (t: Throwable) {
            degradeToMock("非比亚迪环境或权限受限(${t.javaClass.simpleName}): ${t.message ?: "已启用离线仿真引擎"}")
        }
    }

    /**
     * 采集单个特征信号并送入 Rust 微内核；若处于降级模拟模式或反射中途异常则平滑回退。
     */
    fun pollFeatureOrTickMock(deviceType: Int, featureCode: Int, deltaMs: Long): String {
        if (operatingMode == BridgeOperatingMode.RUST_MOCK_FALLBACK) {
            return RustCoreBridge.tickMockAndAuto(deltaMs)
        }

        return try {
            val mgr = managerInstance ?: return fallbackAndTick("反射实例丢失", deltaMs)
            val intFn = getIntMethod ?: return fallbackAndTick("getInt 方法句柄丢失", deltaMs)
            val rawInt = (intFn.invoke(mgr, deviceType, featureCode) as? Number)?.toInt()
                ?: SENTINEL_TYPE_MISMATCH

            if (rawInt == SENTINEL_TYPE_MISMATCH) {
                val dblFn = getDoubleMethod
                val rawDouble = (dblFn?.invoke(mgr, deviceType, featureCode) as? Number)?.toDouble() ?: Double.NaN
                RustCoreBridge.injectRawSignal(featureCode, rawInt, rawDouble, hasDouble = true)
            } else {
                RustCoreBridge.injectRawSignal(featureCode, rawInt, 0.0, hasDouble = false)
            }
        } catch (t: Throwable) {
            fallbackAndTick("运行时反射读取异常(${t.javaClass.simpleName})", deltaMs)
        }
    }

    private fun degradeToMock(reason: String): BridgeOperatingMode {
        managerInstance = null
        getIntMethod = null
        getDoubleMethod = null
        operatingMode = BridgeOperatingMode.RUST_MOCK_FALLBACK
        lastFallbackReason = reason
        RustCoreBridge.initKernel(
            useMockSource = true,
            filesDir = appContext.filesDir?.absolutePath.orEmpty()
        )
        return operatingMode
    }

    private fun fallbackAndTick(reason: String, deltaMs: Long): String {
        degradeToMock(reason)
        return RustCoreBridge.tickMockAndAuto(deltaMs)
    }
}
