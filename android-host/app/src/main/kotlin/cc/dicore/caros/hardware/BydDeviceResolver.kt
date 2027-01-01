package cc.dicore.caros.hardware

import android.content.Context
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.Locale
import kotlin.math.abs

/**
 * 比亚迪 DiLink 车机设备组编号（`deviceType`）、`BYDAuto*Device` 实例缓存与反射 `Method` 缓存调用器。
 */
internal class BydDeviceResolver(
    private val appContext: Context,
    private val classResolver: (String) -> Class<*>
) {

    private val deviceCache = HashMap<String, Any>()
    private val methodCacheLock = Any()
    /** 缓存反射查找到的 `Method`（包含未找到方法的负缓存 `null`），消除每次车控/单点读取重复反射开销。 */
    private val methodCache = HashMap<String, Method?>()

    internal fun cachedMethodEntryCount(): Int = synchronized(methodCacheLock) { methodCache.size }

    private fun resolveCachedMethod(targetClass: Class<*>, methodName: String, vararg paramTypes: Class<*>?): Method? {
        val sig = buildString {
            append(targetClass.name)
            append('#')
            append(methodName)
            for (pt in paramTypes) {
                append(':')
                append(pt?.name ?: "void")
            }
        }
        synchronized(methodCacheLock) {
            if (methodCache.containsKey(sig)) {
                return methodCache[sig]
            }
        }
        val resolved = runCatching { targetClass.getMethod(methodName, *paramTypes) }.getOrNull()
        synchronized(methodCacheLock) {
            methodCache[sig] = resolved
        }
        return resolved
    }

    fun invokeAutoSetInt(auto: Any?, deviceType: Int, fid: Int, value: Int): Int {
        if (auto == null) return -1
        return try {
            val m = resolveCachedMethod(
                auto.javaClass,
                "setInt",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ) ?: return -1
            parseReturnCode(m.invoke(auto, deviceType, fid, value))
        } catch (t: Throwable) {
            if (unwrapCause(t) is SecurityException) -403 else -1
        }
    }

    fun invokeAutoSetIntArray(auto: Any?, deviceType: Int, fids: IntArray, values: IntArray): Int {
        if (auto == null) return -1
        return try {
            val m = resolveCachedMethod(
                auto.javaClass,
                "setIntArray",
                Int::class.javaPrimitiveType,
                IntArray::class.java,
                IntArray::class.java
            ) ?: return -1
            parseReturnCode(m.invoke(auto, deviceType, fids, values))
        } catch (t: Throwable) {
            if (unwrapCause(t) is SecurityException) -403 else -1
        }
    }

    fun invokeSpecificDeviceMethod(className: String, methodName: String, value: Int): Int {
        return try {
            val cls = classResolver(className)
            val getInst = resolveCachedMethod(cls, "getInstance", Context::class.java) ?: return -1
            val dev = getInst.invoke(null, appContext) ?: return -1
            val method = resolveCachedMethod(dev.javaClass, methodName, Int::class.javaPrimitiveType) ?: return -1
            val res = method.invoke(dev, value)
            if (res == null) 0 else parseReturnCode(res)
        } catch (t: Throwable) {
            if (unwrapCause(t) is SecurityException) -403 else -1
        }
    }

    fun tryAutoInt(auto: Any, deviceType: Int, fid: Int): Int? {
        runCatching {
            val m = resolveCachedMethod(auto.javaClass, "getIntArray", Int::class.javaPrimitiveType, IntArray::class.java)
            if (m != null) {
                val r = m.invoke(auto, deviceType, intArrayOf(fid))
                if (r is IntArray && r.size == 1 && r[0] != Int.MIN_VALUE && r[0] != Int.MAX_VALUE) return r[0]
            }
        }
        runCatching {
            val m = resolveCachedMethod(auto.javaClass, "getInt", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            if (m != null) {
                val v = (m.invoke(auto, deviceType, fid) as? Number)?.toInt()
                if (v != null && v != Int.MIN_VALUE && v != Int.MAX_VALUE) return v
            }
        }
        return null
    }

    fun tryAutoDouble(auto: Any, deviceType: Int, fid: Int): Double? {
        for (name in arrayOf("getDoubleArray", "getFloatArray")) {
            runCatching {
                val m = resolveCachedMethod(auto.javaClass, name, Int::class.javaPrimitiveType, IntArray::class.java)
                    ?: return@runCatching
                val r = m.invoke(auto, deviceType, intArrayOf(fid))
                val v = when {
                    r is DoubleArray && r.size == 1 -> r[0]
                    r is FloatArray && r.size == 1 -> r[0].toDouble()
                    else -> Double.NaN
                }
                if (v.isFinite() && abs(v) < 1e12) return v
            }
        }
        for (name in arrayOf("getDouble", "getFloat")) {
            runCatching {
                val m = resolveCachedMethod(auto.javaClass, name, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    ?: return@runCatching
                val v = (m.invoke(auto, deviceType, fid) as? Number)?.toDouble() ?: Double.NaN
                if (v.isFinite() && abs(v) < 1e12) return v
            }
        }
        return null
    }

    @Synchronized
    fun getOrCreateBydDevice(alias: String): Any? {
        val clsName = resolveDeviceClassName(alias)
        if (deviceCache.containsKey(clsName)) return deviceCache[clsName]
        return runCatching {
            val cls = classResolver(clsName)
            val getInst = resolveCachedMethod(cls, "getInstance", Context::class.java) ?: return null
            val inst = getInst.invoke(null, appContext)
            if (inst != null) deviceCache[clsName] = inst
            inst
        }.getOrNull()
    }

    fun invokeDeviceGet(dev: Any, devType: Int, fid: Int): Int? {
        for (mn in arrayOf("get", "getInt", "getValue")) {
            runCatching {
                val m2 = resolveCachedMethod(dev.javaClass, mn, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                if (m2 != null) {
                    (m2.invoke(dev, devType, fid) as? Number)?.toInt()?.let { return it }
                }
            }
            runCatching {
                val m1 = resolveCachedMethod(dev.javaClass, mn, Int::class.javaPrimitiveType)
                if (m1 != null) {
                    (m1.invoke(dev, fid) as? Number)?.toInt()?.let { return it }
                }
            }
        }
        return null
    }

    fun invokeDeviceSet(dev: Any, devType: Int, fid: Int, value: Int): Boolean {
        for (mn in arrayOf("set", "setInt", "setValue")) {
            runCatching {
                val m3 = resolveCachedMethod(
                    dev.javaClass,
                    mn,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                if (m3 != null && parseReturnCode(m3.invoke(dev, devType, fid, value)) == 0) return true
            }
            runCatching {
                val m2 = resolveCachedMethod(dev.javaClass, mn, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                if (m2 != null && parseReturnCode(m2.invoke(dev, fid, value)) == 0) return true
            }
        }
        return false
    }

    fun resolveDeviceType(alias: String): Int {
        val raw = alias.trim().lowercase(Locale.ROOT)
        if (raw.isEmpty() || raw == "auto" || raw == "all" || raw == "any" || raw == "0") return 0
        if (raw.startsWith("0x")) raw.substring(2).toIntOrNull(16)?.let { return it }
        raw.toIntOrNull()?.let { return it }
        return when (raw) {
            "ac" -> 1000
            "bodywork", "body" -> 1001
            "engine" -> 1002
            "gearbox" -> 1003
            "light" -> 1004
            "energy" -> 1006
            "instrument" -> 1007
            "charging", "charge" -> 1009
            "motor" -> 1010
            "power" -> 1011
            "belt", "safetybelt" -> 1012
            "sensor" -> 1013
            "speed" -> 1014
            "statistic" -> 1015
            "tyre" -> 1016
            "wiper" -> 1017
            "multimedia" -> 1018
            "setting" -> 1023
            "adas" -> 1038
            else -> 0
        }
    }

    private fun resolveDeviceClassName(alias: String): String {
        val s = alias.trim()
        if (s.contains(".")) return s
        return when (resolveDeviceType(s)) {
            1000 -> "android.hardware.bydauto.ac.BYDAutoAcDevice"
            1001 -> "android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice"
            1002 -> "android.hardware.bydauto.engine.BYDAutoEngineDevice"
            1003 -> "android.hardware.bydauto.gearbox.BYDAutoGearboxDevice"
            1004 -> "android.hardware.bydauto.light.BYDAutoLightDevice"
            1006 -> "android.hardware.bydauto.energy.BYDAutoEnergyDevice"
            1007 -> "android.hardware.bydauto.instrument.BYDAutoInstrumentDevice"
            1009 -> "android.hardware.bydauto.charging.BYDAutoChargingDevice"
            1010 -> "android.hardware.bydauto.motor.BYDAutoMotorDevice"
            1011 -> "android.hardware.bydauto.power.BYDAutoPowerDevice"
            1012 -> "android.hardware.bydauto.safetybelt.BYDAutoSafetyBeltDevice"
            1013 -> "android.hardware.bydauto.sensor.BYDAutoSensorDevice"
            1014 -> "android.hardware.bydauto.speed.BYDAutoSpeedDevice"
            1015 -> "android.hardware.bydauto.statistic.BYDAutoStatisticDevice"
            1016 -> "android.hardware.bydauto.tyre.BYDAutoTyreDevice"
            1017 -> "android.hardware.bydauto.wiper.BYDAutoWiperDevice"
            1023 -> "android.hardware.bydauto.setting.BYDAutoSettingDevice"
            1038 -> "android.hardware.bydauto.adas.BYDAutoAdasDevice"
            else -> "android.hardware.bydauto.setting.BYDAutoSettingDevice"
        }
    }

    private fun parseReturnCode(result: Any?): Int = when (result) {
        is Boolean -> if (result) 0 else -1
        is Number -> {
            val c = result.toInt()
            if (c == 0) 0 else if (c < 0) c else -1
        }
        else -> -1
    }

    private fun unwrapCause(t: Throwable): Throwable {
        var cur = t
        while (cur is InvocationTargetException && cur.cause != null) cur = cur.cause!!
        return cur
    }
}
