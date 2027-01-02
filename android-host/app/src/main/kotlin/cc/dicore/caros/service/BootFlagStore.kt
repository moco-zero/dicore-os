package cc.dicore.caros.service

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject
import java.io.File

/**
 * 设备加密保护区（DE 区，`DeviceProtectedStorageContext`）开机与桌面状态关键标记同步存储器。
 *
 * 核心职责：
 * 1. Android 10 文件级加密（FBE）车机冷启动触发 `LOCKED_BOOT_COMPLETED` 时，常规凭据加密区（CE 区 `filesDir/kv_store.json`）尚未解锁不可读；
 * 2. 微内核 `kv_store.json` 采用 `800ms` 防抖异步落盘，使用 DE 区 `SharedPreferences("dicore_boot_flags")` 同步 `commit()` 双写确保断电不丢；
 * 3. `nav.intercept_oem_home` 与 `launcher.boot` 出厂默认值统一严格保持 `false`，且仅在显式写入 `"true"` 或 `"1"` 时才判定为真，杜绝空字符串误判。
 */
object BootFlagStore {

    private const val PREFS_NAME = "dicore_boot_flags"
    private const val KEY_LAUNCHER_BOOT = "launcher.boot"
    private const val KEY_LAUNCHER_BOOT_EXPLICIT = "launcher.boot.explicit"
    private const val KEY_INTERCEPT_OEM_HOME = "nav.intercept_oem_home"
    private const val KEY_INTERCEPT_OEM_HOME_EXPLICIT = "nav.intercept_oem_home.explicit"
    private const val KEY_USER_STAYING_ON_OEM_HOME = "nav.user_staying_on_oem_home"

    private fun openDePrefs(context: Context): SharedPreferences? = runCatching {
        val appCtx = context.applicationContext ?: context
        val deCtx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            appCtx.createDeviceProtectedStorageContext() ?: appCtx
        } else {
            appCtx
        }
        deCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }.getOrNull()

    /** 同步 `commit()` 写入开机自启标记至 DE 存储区。 */
    fun setBootAutoLaunchEnabled(context: Context, enabled: Boolean, explicit: Boolean = true) {
        val prefs = openDePrefs(context) ?: return
        runCatching {
            prefs.edit()
                .putBoolean(KEY_LAUNCHER_BOOT, enabled)
                .putBoolean(KEY_LAUNCHER_BOOT_EXPLICIT, explicit)
                .commit()
        }
    }

    /** 同步 `commit()` 写入原车主页键偏好标记至 DE 存储区（默认 `false`）。 */
    fun setInterceptOemHomeEnabled(context: Context, enabled: Boolean, explicit: Boolean = true) {
        val prefs = openDePrefs(context) ?: return
        runCatching {
            prefs.edit()
                .putBoolean(KEY_INTERCEPT_OEM_HOME, enabled)
                .putBoolean(KEY_INTERCEPT_OEM_HOME_EXPLICIT, explicit)
                .commit()
        }
    }

    /** 记录或清除车主当前是否主动停留在原车系统桌面（防止 STR 亮屏在车主使用原车桌面期间趁亮屏抢屏）。 */
    fun setUserStayingOnOemHome(context: Context, staying: Boolean) {
        val prefs = openDePrefs(context) ?: return
        runCatching {
            prefs.edit()
                .putBoolean(KEY_USER_STAYING_ON_OEM_HOME, staying)
                .commit()
        }
    }

    /** 查询车主当前是否主动停留在原车系统桌面。 */
    fun isUserStayingOnOemHome(context: Context): Boolean {
        val prefs = openDePrefs(context) ?: return false
        return runCatching { prefs.getBoolean(KEY_USER_STAYING_ON_OEM_HOME, false) }.getOrDefault(false)
    }

    /**
     * 当宿主桥接层执行 `setKv` 或备份导入时拦截关键开机/主页标记键并执行 DE 区同步双写。
     *
     * 严格使用 [parseTruthy]（仅显式 `"true"` 或 `"1"` 为 `true`），彻底修复空字符串 `""` 误判为 `true` 的缺陷。
     */
    fun syncFromKvWrite(context: Context, rawKey: String?, rawValue: String?) {
        val key = rawKey?.trim().orEmpty()
        val value = rawValue?.trim().orEmpty()
        when (key) {
            KEY_LAUNCHER_BOOT -> {
                setBootAutoLaunchEnabled(context, parseTruthy(value), explicit = true)
            }
            KEY_INTERCEPT_OEM_HOME -> {
                setInterceptOemHomeEnabled(context, parseTruthy(value), explicit = true)
            }
        }
    }

    /**
     * 在 `MainActivity.onCreate` 微内核挂载完成后对账 DE 区与 CE 区 `kv_store.json`：
     * - 若车主上次勾选后立即断电（DE 区已 `explicit=true` 提交，但 CE 区异步防抖未落盘），自动将 DE 真实状态回填至微内核；
     * - 若首次启动（DE 区尚未初始化），将微内核当前持久化值（默认均为 `false`）同步种子化写入 DE 区。
     */
    fun reconcileWithKernelOnHostCreate(context: Context) {
        val prefs = openDePrefs(context) ?: return
        runCatching {
            if (prefs.getBoolean(KEY_LAUNCHER_BOOT_EXPLICIT, false) && prefs.contains(KEY_LAUNCHER_BOOT)) {
                val deBoot = prefs.getBoolean(KEY_LAUNCHER_BOOT, false)
                val kernelBoot = parseTruthy(RustCoreBridge.getKv(KEY_LAUNCHER_BOOT, "false"))
                if (deBoot != kernelBoot) {
                    RustCoreBridge.setKv(KEY_LAUNCHER_BOOT, if (deBoot) "true" else "false")
                }
            } else {
                val kernelBoot = parseTruthy(RustCoreBridge.getKv(KEY_LAUNCHER_BOOT, "false"))
                setBootAutoLaunchEnabled(context, kernelBoot, explicit = false)
            }

            if (prefs.getBoolean(KEY_INTERCEPT_OEM_HOME_EXPLICIT, false) && prefs.contains(KEY_INTERCEPT_OEM_HOME)) {
                val deIntercept = prefs.getBoolean(KEY_INTERCEPT_OEM_HOME, false)
                val kernelIntercept = parseTruthy(RustCoreBridge.getKv(KEY_INTERCEPT_OEM_HOME, "false"))
                if (deIntercept != kernelIntercept) {
                    RustCoreBridge.setKv(KEY_INTERCEPT_OEM_HOME, if (deIntercept) "true" else "false")
                }
            } else {
                val kernelIntercept = parseTruthy(RustCoreBridge.getKv(KEY_INTERCEPT_OEM_HOME, "false"))
                setInterceptOemHomeEnabled(context, kernelIntercept, explicit = false)
            }
        }
    }

    /**
     * 只读判定是否已开启「开机启动迪核桌面」（默认 `false`，绝不调用 `initKernel`）：
     * 1. 优先读取 DE 区已显式提交的 `dicore_boot_flags`（支持 `LOCKED_BOOT_COMPLETED` 与断电防丢）；
     * 2. 兼容回退只读解析 CE 区 `filesDir/kv_store.json` 及内存态 `RustCoreBridge.getKv`。
     */
    fun isBootAutoLaunchEnabled(context: Context): Boolean {
        val prefs = openDePrefs(context)
        if (prefs != null && prefs.contains(KEY_LAUNCHER_BOOT)) {
            val deVal = prefs.getBoolean(KEY_LAUNCHER_BOOT, false)
            if (deVal || prefs.getBoolean(KEY_LAUNCHER_BOOT_EXPLICIT, false)) {
                return deVal
            }
        }
        val kvFile = runCatching { File(context.filesDir, "kv_store.json") }.getOrNull()
        if (kvFile != null && kvFile.isFile) {
            val diskFlag = runCatching {
                JSONObject(kvFile.readText(Charsets.UTF_8)).optString(KEY_LAUNCHER_BOOT, "")
            }.getOrDefault("")
            if (diskFlag.isNotEmpty()) {
                return parseTruthy(diskFlag)
            }
        }
        return parseTruthy(RustCoreBridge.getKv(KEY_LAUNCHER_BOOT, "false"))
    }

    /** 只读判定原车主页接管标记（默认严格为 `false`，仅显式写入 `"true"` 或 `"1"` 时为 `true`）。 */
    fun isInterceptOemHomeEnabled(context: Context): Boolean {
        val prefs = openDePrefs(context)
        if (prefs != null && prefs.contains(KEY_INTERCEPT_OEM_HOME) &&
            prefs.getBoolean(KEY_INTERCEPT_OEM_HOME_EXPLICIT, false)
        ) {
            return prefs.getBoolean(KEY_INTERCEPT_OEM_HOME, false)
        }
        return parseTruthy(RustCoreBridge.getKv(KEY_INTERCEPT_OEM_HOME, "false"))
    }

    /** 清空 DE 区测试标记（仅供 L3 单元测试隔离使用）。 */
    internal fun resetForTest(context: Context?) {
        val ctx = context ?: return
        runCatching { openDePrefs(ctx)?.edit()?.clear()?.commit() }
    }

    private fun parseTruthy(raw: String): Boolean {
        val s = raw.trim()
        return s.equals("true", ignoreCase = true) || s == "1"
    }
}
