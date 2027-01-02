package cc.dicore.caros.shizuku

import android.os.Looper
import cc.dicore.caros.adb.AndroidKeyStoreAdbSigner
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * `Shizuku` 优先、`LocalADB (127.0.0.1:5555)` 自动热备的双擎 `UID 2000` 统一调度器与遥测状态注入器。
 *
 * 调度优先级：
 * 1. 当 [ShizukuPrivilegeClient.isAuthorized] 为 `true` 时，优先走零网络开销的 Shizuku Binder 特权进程（`channel = "Shizuku"`）；
 *    若执行途中遭遇 `binderDead` 且本机无线 ADB 已授信在线，自动无缝热切至 `LocalADB`；
 * 2. 当 Shizuku 未安装或未授权时，自动检测已通过 `CMD_AUTH` 校验的 `LocalADB 127.0.0.1:5555`（`channel = "LocalADB"`）；
 * 3. 统一为前端 `car.telemetry` 动态注入原版 `core-settings-studio` 所需的 `shizukuActive`、`shizukuWritable`、`shizukuState` 字段。
 */
object Uid2000PrivilegeEngine {

    /** 可选测试桩：供画中画、冷启动音乐、局域网快传与开机接收器 L3 单测直接模拟双擎 `UID 2000` 命令执行。 */
    internal interface TestOverride {
        val isReady: Boolean
        val channel: String get() = "Shizuku"
        fun execute(cmd: String, timeoutMs: Int): JSONObject
    }

    @Volatile
    internal var testOverride: TestOverride? = null

    /** 可注入本机 ADB 端口探测、零弹窗鉴权与命令执行测试钩子（供 L3 单测覆盖冷启动工作线程握手实链路）。 */
    @Volatile
    internal var localAdbProberForTest: (() -> Boolean)? = null

    @Volatile
    internal var localAdbAuthVerifierForTest: (() -> String)? = null

    @Volatile
    internal var localAdbExecutorForTest: ((cmd: String, timeoutMs: Int, allowEnroll: Boolean) -> String)? = null

    /** 由 [cc.dicore.caros.bridge.SystemMediaDelegate] 同步的最新本机 ADB `CMD_AUTH` 授信状态镜像（主线程零阻塞读取）。 */
    @Volatile
    private var syncedLocalAdbVerified: Boolean = false

    private val asyncPrivilegeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dicore-uid2000-async").apply { isDaemon = true }
    }

    /** 同步更新本机无线 ADB 握手授信状态镜像。 */
    internal fun updateSyncedLocalAdbVerified(verified: Boolean) {
        syncedLocalAdbVerified = verified
    }

    private fun isOnUiMainThread(): Boolean =
        runCatching { Looper.getMainLooper() != null && Looper.myLooper() == Looper.getMainLooper() }
            .getOrDefault(false)

    /**
     * 查询当前是否具备立即可用的 `UID 2000` 特权通道（`Shizuku` 已授权或 `LocalADB` 已授信）。
     *
     * @param allowBlockingAdbProbe 允许在非 UI 主线程的工作线程上按需发起一次 `127.0.0.1:5555` 零弹窗握手核验；UI 主线程强制 0 阻塞。
     */
    fun isUid2000Ready(allowBlockingAdbProbe: Boolean = false): Boolean {
        testOverride?.let { return it.isReady }
        if (ShizukuPrivilegeClient.isAuthorized()) return true
        if (syncedLocalAdbVerified) return true
        if (!allowBlockingAdbProbe) return false
        if (isOnUiMainThread() && localAdbAuthVerifierForTest == null) return false
        return verifyLocalAdbOnWorkerNow()
    }

    /** 返回当前生效的特权通道标识（`"Shizuku"` | `"LocalADB"` | `"App"`）。 */
    fun activePrivilegeChannel(allowBlockingAdbProbe: Boolean = false): String {
        testOverride?.let { return if (it.isReady) it.channel else "App" }
        if (ShizukuPrivilegeClient.isAuthorized()) return "Shizuku"
        val canProbe = allowBlockingAdbProbe && (!isOnUiMainThread() || localAdbAuthVerifierForTest != null)
        if (syncedLocalAdbVerified || (canProbe && verifyLocalAdbOnWorkerNow())) {
            return "LocalADB"
        }
        return "App"
    }

    /**
     * 纯异步非阻塞执行 `UID 2000` 特权命令（零 `future.get` 同步等待，供 UI 主线程或桥接线程安全投递）。
     */
    fun execPrivilegedCommandAsync(
        cmd: String,
        timeoutMs: Int = 8_000,
        allowAdbEnroll: Boolean = false,
        onComplete: ((JSONObject) -> Unit)? = null
    ) {
        val task = Runnable {
            val res = runCatching {
                execPrivilegedCommand(cmd, timeoutMs, allowAdbEnroll)
            }.getOrElse { t ->
                JSONObject().put("ok", false).put("exitCode", -1).put("error", t.message ?: "异步特权执行异常")
            }
            onComplete?.invoke(res)
        }
        if (ShizukuPrivilegeClient.syncWorkerForTest || testOverride != null) {
            task.run()
        } else {
            asyncPrivilegeExecutor.execute(task)
        }
    }

    /**
     * 按「`Shizuku` 优先 → `LocalADB` 自动热备」执行 `UID 2000` 特权 Shell 命令（必须在后台线程调用，或使用内置工作线程包装）。
     */
    fun execPrivilegedCommand(
        cmd: String,
        timeoutMs: Int = 8_000,
        allowAdbEnroll: Boolean = false
    ): JSONObject {
        if (cmd.isBlank()) {
            return JSONObject().put("ok", false).put("exitCode", -1).put("error", "命令不能为空")
        }
        testOverride?.let { hook ->
            if (!hook.isReady) {
                return JSONObject().put("ok", false).put("exitCode", -1).put("error", "UID 2000 未就绪")
            }
            return hook.execute(cmd, timeoutMs)
        }

        if (ShizukuPrivilegeClient.isAuthorized()) {
            val szOut = ShizukuPrivilegeClient.execCommand(cmd, timeoutMs)
            if (!szOut.optBoolean("binderDead", false)) {
                return szOut
            }
            // Binder 意外断开时若本机无线 ADB 在线，无缝故障转移至 LocalADB
            if (!probeLocalAdbInternal()) {
                return szOut
            }
        }

        if (!probeLocalAdbInternal()) {
            syncedLocalAdbVerified = false
            return JSONObject()
                .put("ok", false)
                .put("mode", "local_adb")
                .put("exitCode", -1)
                .put("error", "Shizuku 与本机无线 ADB (127.0.0.1:5555) 均未就绪")
        }

        val rawAdb = execLocalAdbInternal(cmd, timeoutMs = timeoutMs, allowEnroll = allowAdbEnroll)
        val parsed = runCatching { JSONObject(rawAdb) }.getOrNull()
            ?: return JSONObject()
                .put("ok", false)
                .put("mode", "local_adb")
                .put("exitCode", -1)
                .put("error", "本机 ADB 执行结果解析失败")
        if (parsed.optBoolean("ok", false) ||
            (parsed.optString("error_code", "").isEmpty() && parsed.optInt("exitCode", -1) >= 0)
        ) {
            syncedLocalAdbVerified = true
        }
        if (!parsed.has("channel")) {
            parsed.put("channel", "LocalADB")
        }
        return parsed
    }

    /**
     * 为输出给前端的 `car.telemetry` JSON 动态注入原版 `core-settings-studio` `updateReader` / `shizukuCardTitle` 所需的标准字段：
     * - `uid2000Ready == true`：`shizukuActive = true`, `shizukuWritable = true`, `shizukuState = "已授权"`, `controlChannel = "Shizuku"`
     * - `shizukuRunning == true`（未授权）：`shizukuActive = false`, `shizukuWritable = false`, `shizukuState = "等待授权"`
     * - `shizukuInstalled == true`（未启动服务）：`shizukuActive = false`, `shizukuWritable = false`, `shizukuState = "服务未连接"`
     * - 其他：`shizukuActive = false`, `shizukuWritable = false`, `shizukuState = "等待连接"`（端口可达）或 `"未连接"`
     */
    fun enrichTelemetryWithPrivilegeState(
        rawTelemetryJson: String,
        uid2000Ready: Boolean,
        shizukuRunning: Boolean,
        shizukuInstalled: Boolean,
        localAdbReady: Boolean
    ): String {
        val trimmed = rawTelemetryJson.trim()
        if (!trimmed.startsWith("{")) return rawTelemetryJson
        val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return rawTelemetryJson
        // 若为网关拒绝 JSON（`denied == true`），严禁混入任何业务状态字段
        if (obj.optBoolean("denied", false)) return rawTelemetryJson

        when {
            uid2000Ready -> {
                obj.put("shizukuActive", true)
                obj.put("shizukuWritable", true)
                obj.put("shizukuState", "已授权")
                obj.put("controlChannel", "Shizuku")
            }
            shizukuRunning -> {
                obj.put("shizukuActive", false)
                obj.put("shizukuWritable", false)
                obj.put("shizukuState", "等待授权")
            }
            shizukuInstalled -> {
                obj.put("shizukuActive", false)
                obj.put("shizukuWritable", false)
                obj.put("shizukuState", "服务未连接")
            }
            else -> {
                obj.put("shizukuActive", false)
                obj.put("shizukuWritable", false)
                obj.put("shizukuState", if (localAdbReady) "等待连接" else "未连接")
            }
        }
        return obj.toString()
    }

    private fun probeLocalAdbInternal(): Boolean =
        localAdbProberForTest?.invoke() ?: RustCoreBridge.probeLocalAdb()

    private fun verifyLocalAdbAuthInternal(): String =
        localAdbAuthVerifierForTest?.invoke() ?: RustCoreBridge.verifyLocalAdbAuth()

    private fun execLocalAdbInternal(cmd: String, timeoutMs: Int, allowEnroll: Boolean): String =
        localAdbExecutorForTest?.invoke(cmd, timeoutMs, allowEnroll)
            ?: RustCoreBridge.execLocalAdb(cmd, timeoutMs = timeoutMs, allowEnroll = allowEnroll)

    private fun verifyLocalAdbOnWorkerNow(): Boolean {
        if (!probeLocalAdbInternal()) {
            syncedLocalAdbVerified = false
            return false
        }
        if (!AndroidKeyStoreAdbSigner.hasExistingIdentity()) {
            syncedLocalAdbVerified = false
            return false
        }
        val verified = runCatching {
            val obj = JSONObject(verifyLocalAdbAuthInternal())
            obj.optBoolean("ok", false) && obj.optBoolean("verified", false)
        }.getOrDefault(false)
        syncedLocalAdbVerified = verified
        return verified
    }

    internal fun resetForTest() {
        testOverride = null
        localAdbProberForTest = null
        localAdbAuthVerifierForTest = null
        localAdbExecutorForTest = null
        syncedLocalAdbVerified = false
        ShizukuPrivilegeClient.resetForTest()
    }
}
