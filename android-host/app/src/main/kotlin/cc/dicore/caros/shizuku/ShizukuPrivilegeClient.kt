package cc.dicore.caros.shizuku

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.Looper
import android.os.ParcelFileDescriptor
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import moe.shizuku.server.IShizukuService
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shizuku 13.x (API v23+) 原生 Binder 特权客户端封装器。
 *
 * 核心职责：
 * 1. 检测车机是否已安装 `moe.shizuku.privileged.api` 管理器、探测 Binder 存活态（`pingBinder`）与授权态（`checkSelfPermission`）；
 * 2. 统一监听 `OnBinderReceivedListener`、`OnBinderDeadListener` 与 `OnRequestPermissionResultListener`：
 *    用户点击「允许」授权后立即在后台幂等执行 `getOneClickAuthorizeScript()` 自授权脚本，并广播 `host.resumed` 与最新 `car.telemetry`；
 * 3. 基于公开 AIDL 接口 `IShizukuService.Stub.asInterface(Shizuku.getBinder()).newProcess(...)` 封装带超时强杀与双管道并发排空的
 *    `UID 2000` 特权命令执行器，零隐藏 API 反射；
 * 4. 暴露无侵入 [Backend] 注入钩子，供 L3 Robolectric 无头单元测试覆盖全部连接、授权回调与命令超时场景。
 */
object ShizukuPrivilegeClient {

    /** Shizuku 官方管理器固定应用包名。 */
    const val SHIZUKU_MANAGER_PACKAGE: String = "moe.shizuku.privileged.api"

    /** 默认 Shizuku 动态授权请求码。 */
    const val DEFAULT_REQUEST_CODE: Int = 4206

    /** 单次特权命令回显最大保留字符数（对齐 `LocalADB` 32KB 有界输出上限）。 */
    private const val MAX_OUTPUT_CHARS: Int = 32_000

    /** 可替换的底层 Shizuku 交互后端契约（生产环境默认走真实 Binder，L3 单测可注入内存模拟桩）。 */
    internal interface Backend {
        fun isManagerInstalled(context: Context): Boolean
        fun pingBinder(): Boolean
        fun isPreV11(): Boolean = false
        fun checkSelfPermission(): Int
        fun shouldShowRequestPermissionRationale(): Boolean = false
        fun requestPermission(requestCode: Int)
        fun execRemoteShell(cmd: String, timeoutMs: Int): JSONObject
    }

    private object RealShizukuBackend : Backend {
        override fun isManagerInstalled(context: Context): Boolean {
            val pm = context.packageManager ?: return false
            @Suppress("DEPRECATION")
            val pkgInfo = runCatching { pm.getPackageInfo(SHIZUKU_MANAGER_PACKAGE, 0) }.getOrNull()
            if (pkgInfo != null) return true
            return runCatching { pm.getLaunchIntentForPackage(SHIZUKU_MANAGER_PACKAGE) != null }.getOrDefault(false)
        }

        override fun pingBinder(): Boolean =
            runCatching { Shizuku.pingBinder() }.getOrDefault(false)

        override fun isPreV11(): Boolean =
            runCatching { Shizuku.isPreV11() }.getOrDefault(false)

        override fun checkSelfPermission(): Int =
            runCatching { Shizuku.checkSelfPermission() }.getOrDefault(PackageManager.PERMISSION_DENIED)

        override fun shouldShowRequestPermissionRationale(): Boolean =
            runCatching { Shizuku.shouldShowRequestPermissionRationale() }.getOrDefault(false)

        override fun requestPermission(requestCode: Int) {
            Shizuku.requestPermission(requestCode)
        }

        override fun execRemoteShell(cmd: String, timeoutMs: Int): JSONObject {
            val binder = runCatching { Shizuku.getBinder() }.getOrNull()
                ?: return JSONObject()
                    .put("ok", false)
                    .put("mode", "shizuku")
                    .put("channel", "Shizuku")
                    .put("binderDead", true)
                    .put("exitCode", -1)
                    .put("error", "Shizuku Binder 未连接")

            val service = runCatching { IShizukuService.Stub.asInterface(binder) }.getOrNull()
                ?: return JSONObject()
                    .put("ok", false)
                    .put("mode", "shizuku")
                    .put("channel", "Shizuku")
                    .put("binderDead", true)
                    .put("exitCode", -1)
                    .put("error", "IShizukuService 接口转换失败")

            val remoteProc = try {
                service.newProcess(arrayOf("sh", "-c", cmd), null, null)
            } catch (dead: DeadObjectException) {
                return JSONObject()
                    .put("ok", false)
                    .put("mode", "shizuku")
                    .put("channel", "Shizuku")
                    .put("binderDead", true)
                    .put("exitCode", -1)
                    .put("error", "Shizuku 服务连接已断开: ${dead.message}")
            } catch (t: Throwable) {
                return JSONObject()
                    .put("ok", false)
                    .put("mode", "shizuku")
                    .put("channel", "Shizuku")
                    .put("exitCode", -1)
                    .put("error", "启动 Shizuku 特权子进程失败: ${t.message}")
            } ?: return JSONObject()
                .put("ok", false)
                .put("mode", "shizuku")
                .put("channel", "Shizuku")
                .put("exitCode", -1)
                .put("error", "Shizuku newProcess 返回空句柄")

            // 立即关闭远端 stdin 防止命令挂起等待标准输入 EOF
            runCatching { remoteProc.outputStream?.close() }

            val stdoutBuf = StringBuilder()
            val stderrBuf = StringBuilder()
            val stdoutThread = drainDescriptorAsync(
                pfd = runCatching { remoteProc.inputStream }.getOrNull(),
                sink = stdoutBuf,
                threadName = "dicore-sz-stdout"
            )
            val stderrThread = drainDescriptorAsync(
                pfd = runCatching { remoteProc.errorStream }.getOrNull(),
                sink = stderrBuf,
                threadName = "dicore-sz-stderr"
            )

            val exitHolder = AtomicInteger(-1)
            val waitLatch = CountDownLatch(1)
            Thread({
                try {
                    val rc = remoteProc.waitFor()
                    exitHolder.set(rc)
                } catch (_: Throwable) {
                    runCatching { exitHolder.set(remoteProc.exitValue()) }
                } finally {
                    waitLatch.countDown()
                }
            }, "dicore-sz-wait").apply {
                isDaemon = true
                start()
            }

            val safeTimeoutMs = timeoutMs.coerceIn(500, 120_000).toLong()
            val finished = runCatching { waitLatch.await(safeTimeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!finished) {
                runCatching { remoteProc.destroy() }
                runCatching { stdoutThread?.join(150) }
                runCatching { stderrThread?.join(150) }
                return JSONObject()
                    .put("ok", false)
                    .put("mode", "shizuku")
                    .put("channel", "Shizuku")
                    .put("timedOut", true)
                    .put("exitCode", -1)
                    .put("output", mergeBoundedOutput(stdoutBuf, stderrBuf))
                    .put("error", "Shizuku 特权命令执行超时 (${safeTimeoutMs}ms)")
            }

            runCatching { stdoutThread?.join(300) }
            runCatching { stderrThread?.join(300) }

            val rc = exitHolder.get()
            val combined = mergeBoundedOutput(stdoutBuf, stderrBuf)
            val out = JSONObject()
                .put("ok", rc == 0)
                .put("mode", "shizuku")
                .put("channel", "Shizuku")
                .put("exitCode", rc)
                .put("output", combined)
            if (rc != 0) {
                val errDetail = stderrBuf.toString().trim().ifEmpty {
                    combined.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty()
                }
                out.put("error", errDetail.ifEmpty { "Shizuku 命令返回非零退出码 ($rc)" })
            }
            return out
        }

        private fun drainDescriptorAsync(
            pfd: ParcelFileDescriptor?,
            sink: StringBuilder,
            threadName: String
        ): Thread? {
            if (pfd == null) return null
            return Thread({
                runCatching {
                    ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader(Charsets.UTF_8).use { reader ->
                        val chunk = CharArray(2048)
                        while (true) {
                            val n = reader.read(chunk)
                            if (n <= 0) break
                            synchronized(sink) {
                                val room = (MAX_OUTPUT_CHARS - sink.length).coerceAtLeast(0)
                                if (room > 0) {
                                    sink.append(chunk, 0, minOf(n, room))
                                }
                            }
                        }
                    }
                }
            }, threadName).apply {
                isDaemon = true
                start()
            }
        }

        private fun mergeBoundedOutput(stdout: StringBuilder, stderr: StringBuilder): String {
            val outStr = synchronized(stdout) { stdout.toString().trimEnd() }
            val errStr = synchronized(stderr) { stderr.toString().trimEnd() }
            val merged = when {
                outStr.isEmpty() -> errStr
                errStr.isEmpty() -> outStr
                else -> "$outStr\n$errStr"
            }
            return merged.take(MAX_OUTPUT_CHARS)
        }
    }

    @Volatile
    private var backendOverride: Backend? = null

    @Volatile
    private var listenersRegistered: Boolean = false

    /** 供 L3 单测捕获或同步等待后台自授权任务的钩子（非空时同步回调）。 */
    @Volatile
    internal var syncWorkerForTest: Boolean = false

    private val authGrantedListeners = CopyOnWriteArrayList<() -> Unit>()

    private val privilegeWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dicore-shizuku-worker").apply { isDaemon = true }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        handleBinderReceived()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        handleBinderDead()
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            handlePermissionResult(requestCode, grantResult)
        }

    private fun activeBackend(): Backend = backendOverride ?: RealShizukuBackend

    /** 注册 Shizuku 全局 Binder 生命周期与动态授权结果监听（幂等，仅注册一次）。 */
    @Synchronized
    fun registerHostListeners() {
        if (listenersRegistered) return
        listenersRegistered = true
        runCatching { Shizuku.addBinderReceivedListenerSticky(binderReceivedListener) }
        runCatching { Shizuku.addBinderDeadListener(binderDeadListener) }
        runCatching { Shizuku.addRequestPermissionResultListener(permissionResultListener) }
    }

    /** 订阅 Shizuku 授权通过事件（如画中画等待授权后自动重试跨屏投射）。 */
    fun addAuthorizationGrantedListener(listener: () -> Unit) {
        authGrantedListeners.add(listener)
    }

    /** 移除已订阅的 Shizuku 授权通过监听器。 */
    fun removeAuthorizationGrantedListener(listener: () -> Unit) {
        authGrantedListeners.remove(listener)
    }

    /** 检测车机是否已安装 `moe.shizuku.privileged.api` 管理器应用。 */
    fun isManagerInstalled(context: Context): Boolean =
        runCatching { activeBackend().isManagerInstalled(context) }.getOrDefault(false)

    /** 检测 Shizuku 后台特权 Binder 服务当前是否存活在线。 */
    fun isBinderAlive(): Boolean =
        runCatching { activeBackend().pingBinder() }.getOrDefault(false)

    /** 检测 Shizuku 服务是否在线且已授予迪核桌面 `UID 2000` 特权。 */
    fun isAuthorized(): Boolean {
        val backend = activeBackend()
        if (!runCatching { backend.pingBinder() }.getOrDefault(false)) return false
        if (runCatching { backend.isPreV11() }.getOrDefault(false)) return false
        return runCatching {
            backend.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    /**
     * 发起 Shizuku 原生动态授权弹窗请求。
     *
     * @return `true` 表示已成功触发弹窗（或本就已获授权）；`false` 表示服务未运行或用户勾选了“不再询问”需跳转管理器手动开启。
     */
    fun requestAuthorization(requestCode: Int = DEFAULT_REQUEST_CODE): Boolean {
        val backend = activeBackend()
        if (!runCatching { backend.pingBinder() }.getOrDefault(false)) return false
        if (runCatching { backend.isPreV11() }.getOrDefault(false)) return false
        if (isAuthorized()) return true
        if (runCatching { backend.shouldShowRequestPermissionRationale() }.getOrDefault(false)) {
            return false
        }
        return runCatching {
            backend.requestPermission(requestCode)
            true
        }.getOrDefault(false)
    }

    /** 打开车机上的 Shizuku 管理器应用主界面（用于引导启动服务或解除“不再询问”）。 */
    fun openManagerApp(context: Context): Boolean {
        val pm = context.packageManager ?: return false
        val launch = runCatching { pm.getLaunchIntentForPackage(SHIZUKU_MANAGER_PACKAGE) }.getOrNull()
            ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(launch)
            true
        }.getOrDefault(false)
    }

    /**
     * 通过已授权的 Shizuku `IShizukuService.newProcess` 执行 `UID 2000` Shell 命令并返回标准化 JSON。
     */
    fun execCommand(cmd: String, timeoutMs: Int = 10_000): JSONObject {
        if (cmd.isBlank()) {
            return JSONObject()
                .put("ok", false)
                .put("mode", "shizuku")
                .put("channel", "Shizuku")
                .put("exitCode", -1)
                .put("error", "命令不能为空")
        }
        if (!isAuthorized()) {
            return JSONObject()
                .put("ok", false)
                .put("mode", "shizuku")
                .put("channel", "Shizuku")
                .put("exitCode", -1)
                .put(
                    "error",
                    if (isBinderAlive()) "Shizuku 服务运行中但尚未授予迪核特权" else "Shizuku 服务未启动或未连接"
                )
        }
        if (!syncWorkerForTest &&
            backendOverride == null &&
            runCatching { Looper.getMainLooper() != null && Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)
        ) {
            return JSONObject()
                .put("ok", false)
                .put("mode", "shizuku")
                .put("channel", "Shizuku")
                .put("exitCode", -1)
                .put("error", "严禁在 UI 主线程同步阻塞执行 Shizuku 远端子进程")
        }
        return activeBackend().execRemoteShell(cmd, timeoutMs)
    }

    /** 校验连接特权通道时自动执行的自授权脚本：严禁静默强开无障碍服务或静默锁定系统默认桌面。 */
    internal fun isSafeAutoRefreshScript(script: String): Boolean {
        val low = script.lowercase()
        return !low.contains("enabled_accessibility_services") &&
            !low.contains("accessibility_enabled") &&
            !low.contains("set-home-activity") &&
            !low.contains("add-role-holder")
    }

    /** 后台异步（测试模式下同步）执行一次幂等一键自授权脚本（不含无障碍/默认桌面篡改）并广播 `host.resumed` + `car.telemetry` 刷新。 */
    fun triggerAsyncSelfAuthorizeRefresh(onDone: ((JSONObject) -> Unit)? = null) {
        val task = {
            val script = RustCoreBridge.getOneClickAuthorizeScript()
            val res = if (isSafeAutoRefreshScript(script)) {
                execCommand(script, timeoutMs = 10_000)
            } else {
                JSONObject()
                    .put("ok", false)
                    .put("mode", "shizuku")
                    .put("channel", "Shizuku")
                    .put("exitCode", -1)
                    .put("error", "安全策略拦截：连接 Shizuku 时严禁静默强开无障碍或锁定默认桌面")
            }
            onDone?.invoke(res)
            MainActivity.notifyPrivilegeStateChanged()
        }
        if (syncWorkerForTest) {
            task()
        } else {
            privilegeWorker.execute(task)
        }
    }

    private fun handleBinderReceived() {
        if (isAuthorized()) {
            triggerAsyncSelfAuthorizeRefresh {
                notifyAuthorizationGrantedListeners()
            }
        } else {
            MainActivity.notifyPrivilegeStateChanged()
        }
    }

    private fun handleBinderDead() {
        MainActivity.notifyPrivilegeStateChanged()
    }

    private fun handlePermissionResult(@Suppress("UNUSED_PARAMETER") requestCode: Int, grantResult: Int) {
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            triggerAsyncSelfAuthorizeRefresh {
                notifyAuthorizationGrantedListeners()
            }
        } else {
            MainActivity.notifyPrivilegeStateChanged()
        }
    }

    private fun notifyAuthorizationGrantedListeners() {
        for (listener in authGrantedListeners) {
            runCatching { listener.invoke() }
        }
    }

    // ==================== L3 单元测试辅助钩子 ====================

    internal fun overrideBackendForTest(backend: Backend?) {
        backendOverride = backend
    }

    internal fun simulateBinderReceivedForTest() {
        handleBinderReceived()
    }

    internal fun simulateBinderDeadForTest() {
        handleBinderDead()
    }

    internal fun simulatePermissionResultForTest(
        requestCode: Int = DEFAULT_REQUEST_CODE,
        grantResult: Int
    ) {
        handlePermissionResult(requestCode, grantResult)
    }

    internal fun resetForTest() {
        backendOverride = null
        syncWorkerForTest = false
        authGrantedListeners.clear()
    }
}
