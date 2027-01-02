package cc.dicore.caros.lan

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import cc.dicore.caros.BuildConfig
import cc.dicore.caros.MainActivity
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.PluginAssetUnpacker
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.service.BootFlagStore
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 手机扫码局域网快传与桌面配置备份轻量 HTTP 服务（纯 Kotlin `ServerSocket`，零第三方库依赖）。
 *
 * 严格安全边界：
 * 1. **默认完全关闭（0 监听端口）**：仅当持有 `sys.control` 的设置页主动调用 [startSession] 时按需开启；
 * 2. **10 分钟空闲超时自动销毁 + 宿主 `onDestroy` 强制关闭**：杜绝后台常驻暴露面；
 * 3. **128-bit `SecureRandom` 一次性会话路径令牌 + `MessageDigest.isEqual` 常量时间核验**：任何未携带或令牌不匹配请求一律返回 `403 Forbidden`；
 * 4. **严格有界流式传输**：配置 JSON `<= 1 MB`、插件 `.zip` `<= 4 MB`、安装包 `.apk` `<= 250 MB`（`16 KB` 分块直写磁盘，零内存堆积，上传完成后车机端弹窗确认才调起系统安装器）。
 */
class LanCompanionServer(
    private val context: Context,
    private val emitter: HostEventEmitter,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val bindHostOverrideForTest: String? = null,
    private val apkConfirmHookForTest: ((apkFile: File) -> Unit)? = null
) {

    /**
     * 车机网卡候选快照（抽离纯数据模型以便针对高通 5G `rmnet_data*` / `ccmni*` 与 `ap0` / `wlan0` 多网卡环境做确定性评分单测）。
     */
    data class LanNicCandidate(
        val ifaceName: String,
        val ipv4: String,
        val isUp: Boolean = true,
        val isLoopback: Boolean = false,
        val isVirtual: Boolean = false,
        val isPointToPoint: Boolean = false
    )

    companion object {
        /** 默认 10 分钟无活跃请求自动关闭服务。 */
        const val DEFAULT_IDLE_TIMEOUT_MS = 10L * 60L * 1_000L

        /** JSON 配置与备份恢复请求最大允许字节数（1 MB）。 */
        const val MAX_JSON_BODY_BYTES = 1 * 1024 * 1024

        /** 插件 `.zip` 上传最大允许字节数（4 MB）。 */
        const val MAX_PLUGIN_ZIP_BYTES = 4 * 1024 * 1024

        /** 车机应用 `.apk` 流式上传最大允许字节数（250 MB）。 */
        const val MAX_APK_UPLOAD_BYTES = 250L * 1024L * 1024L

        /** `UID 2000` 特权静默安装（`pm install -r -d`）固定中转路径（规避 SELinux `system_server` 读取 `/sdcard` 限制）。 */
        const val PRIVILEGED_STAGE_APK_PATH = "/data/local/tmp/dicore_upload.apk"

        private val EXCLUDED_CELLULAR_OR_TUNNEL_PREFIXES = arrayOf(
            "rmnet",
            "r_rmnet",
            "ccmni",
            "wwan",
            "pdp",
            "tun",
            "tap",
            "ppp",
            "clat",
            "v4-rmnet",
            "v4-ccmni",
            "v4-wwan",
            "dummy",
            "sit",
            "ip6tnl",
            "epdg",
            "ims"
        )

        private val SAFE_BACKUP_CONFIG_KEYS = setOf(
            "chat_model",
            "phone_model",
            "builder_model",
            "volc_tts_speaker",
            "volc_tts_rate",
            "wake_word",
            "vad_threshold",
            "wake_enabled",
            "barge_in_enabled",
            "oem_voice_auto",
            "voice_keycode",
            "phone_keycode",
            "home_address",
            "company_address",
            "nav_map",
            "theme_mode",
            "phone_persona"
        )

        /**
         * 判断指定网卡名称是否属于高通/联发科 5G 蜂窝数据专网、VPN 隧道或虚拟回环接口（必须硬排除，防止 `10.x.x.x` 车联网专网抢占二维码 IP）。
         */
        fun isExcludedCellularOrTunnelInterface(rawIfaceName: String): Boolean {
            val low = rawIfaceName.trim().lowercase(Locale.ROOT)
            if (low.isEmpty() || low == "lo") return true
            return EXCLUDED_CELLULAR_OR_TUNNEL_PREFIXES.any { prefix -> low.startsWith(prefix) }
        }

        /**
         * 从多网卡候选集中优选最适合手机同热点/同局域网扫码直连的 IPv4 地址：
         * 1. 硬排除 `rmnet*`、`ccmni*`、`wwan*`、`pdp*`、`tun*`、`ppp*`、`clat*`、`dummy*`、`lo` 等蜂窝/隧道/回环接口；
         * 2. 接口优先级：车载热点接口（`ap*`/`softap*`/`wlan1`/`swlan*`） > Wi-Fi/以太网（`wlan0`/`wlan*`/`eth*`） > 其他非蜂窝局域网接口；
         * 3. 网段优先级：`192.168.*` > `172.16-31.*` > `10.*`（非私网、链路本地 `169.254.*` 与回环 `127.*` 一律排除）。
         */
        fun selectPreferredLanIpv4(candidates: Iterable<LanNicCandidate>): String? {
            var bestIp: String? = null
            var bestScore = Int.MIN_VALUE
            for (cand in candidates) {
                if (!cand.isUp || cand.isLoopback || cand.isPointToPoint) continue
                if (isExcludedCellularOrTunnelInterface(cand.ifaceName)) continue
                val cleanIp = cand.ipv4.trim()
                val subnetScore = parsePrivateLanSubnetScore(cleanIp)
                if (subnetScore < 0) continue
                val ifaceScore = scoreLanInterfaceTier(cand.ifaceName)
                val virtualBonus = if (!cand.isVirtual) 5 else 0
                val totalScore = ifaceScore + subnetScore + virtualBonus
                if (totalScore > bestScore) {
                    bestScore = totalScore
                    bestIp = cleanIp
                }
            }
            return bestIp
        }

        /** 枚举本机真实活跃网卡并按 5G 防抢占评分选出最优局域网 IPv4。 */
        fun resolveBestLanIpv4OrNull(): String? {
            return try {
                val nics = NetworkInterface.getNetworkInterfaces() ?: return null
                val candidates = ArrayList<LanNicCandidate>(8)
                while (nics.hasMoreElements()) {
                    val ni = nics.nextElement() ?: continue
                    val ifaceName = ni.name.orEmpty()
                    val up = runCatching { ni.isUp }.getOrDefault(false)
                    val lo = runCatching { ni.isLoopback }.getOrDefault(false)
                    val p2p = runCatching { ni.isPointToPoint }.getOrDefault(false)
                    val virt = runCatching { ni.isVirtual }.getOrDefault(false)
                    if (!up || lo || p2p) continue
                    val addrs = ni.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress?.trim().orEmpty()
                            if (ip.isNotEmpty()) {
                                candidates.add(
                                    LanNicCandidate(
                                        ifaceName = ifaceName,
                                        ipv4 = ip,
                                        isUp = up,
                                        isLoopback = lo,
                                        isVirtual = virt,
                                        isPointToPoint = p2p
                                    )
                                )
                            }
                        }
                    }
                }
                selectPreferredLanIpv4(candidates)
            } catch (_: Throwable) {
                null
            }
        }

        private fun scoreLanInterfaceTier(rawIfaceName: String): Int {
            val low = rawIfaceName.trim().lowercase(Locale.ROOT)
            return when {
                low.startsWith("ap") ||
                    low.startsWith("softap") ||
                    low == "wlan1" ||
                    low.startsWith("swlan") ||
                    low.startsWith("wifi_ap") -> 300
                low == "wlan0" ||
                    low.startsWith("wlan") ||
                    low.startsWith("eth") -> 200
                else -> 100
            }
        }

        private fun parsePrivateLanSubnetScore(ipv4: String): Int {
            val parts = ipv4.split('.')
            if (parts.size != 4) return -1
            val o0 = parts[0].toIntOrNull() ?: return -1
            val o1 = parts[1].toIntOrNull() ?: return -1
            val o2 = parts[2].toIntOrNull() ?: return -1
            val o3 = parts[3].toIntOrNull() ?: return -1
            if (o0 !in 0..255 || o1 !in 0..255 || o2 !in 0..255 || o3 !in 0..255) return -1
            return when {
                o0 == 192 && o1 == 168 -> 30
                o0 == 172 && o1 in 16..31 -> 20
                o0 == 10 -> 10
                else -> -1
            }
        }
    }

    private val lock = Any()
    private val secureRandom = SecureRandom()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var serverSocket: ServerSocket? = null
    private var sessionToken: String = ""
    private var boundHost: String = ""
    private var boundPort: Int = 0
    private var lastActivityAtMs: Long = 0L
    private var watchdogScheduler: ScheduledExecutorService? = null
    private var watchdogFuture: ScheduledFuture<*>? = null
    private var lastUploadedApkFile: File? = null
    private var pendingInstallAfterPermApk: File? = null
    private var deferredPromptApk: File? = null

    /** 可注入单调时钟（供 L3 单元测试精确验证 10 分钟空闲超时自动关闭）。 */
    internal var clockMsProvider: () -> Long = { SystemClock.uptimeMillis() }

    /** 可注入宿主前台交互态探针（供 L3 单元测试覆盖后台上传挂起与回前台补弹确认双分支）。 */
    internal var hostResumedChecker: () -> Boolean = { MainActivity.isCurrentlyResumed() }

    /** 累计在车机端真实弹出 APK 安装确认对话框的次数（仅供 L3 单元测试断言）。 */
    @Volatile
    internal var shownInstallDialogCountForTest: Int = 0
        private set

    internal fun hasPendingInstallAfterPermForTest(): Boolean =
        synchronized(lock) { pendingInstallAfterPermApk != null }

    internal fun hasDeferredPromptApkForTest(): Boolean =
        synchronized(lock) { deferredPromptApk != null }

    /** 可注入「允许安装未知应用」权限探针（供 L3 单元测试覆盖 Android 8.0+ 未授权引导与已授权 `content://` 安装双分支）。 */
    internal var canRequestPackageInstallsChecker: (Context) -> Boolean = { ctx ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { ctx.packageManager?.canRequestPackageInstalls() != false }.getOrDefault(true)
        } else {
            true
        }
    }

    /** 可注入离线 APK 包名解析钩子（供 L3 单元测试分别验证第三方应用静默安装与 `cc.dicore.caros` 自身免拦截直升 `standard-launcher`）。 */
    internal var archivePackageResolverForTest: ((File) -> String?)? = null

    private val privilegedInstallWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dicore-lan-pm-install").apply { isDaemon = true }
    }

    /** 查询局域网快传服务当前是否正在监听。 */
    fun isRunning(): Boolean = synchronized(lock) {
        val sock = serverSocket
        sock != null && !sock.isClosed && sessionToken.isNotEmpty()
    }

    /**
     * 启动全新的一次性令牌局域网快传会话，返回含 `url` 与纯矢量 `qrSvg` 的状态 JSON。
     */
    fun startSession(): JSONObject {
        stopSession()
        val hostIp = bindHostOverrideForTest ?: resolveLanIpv4OrNull()
            ?: return JSONObject()
                .put("ok", false)
                .put("running", false)
                .put("error", "车机当前未连接 Wi-Fi 或手机热点局域网，请先连接同一热点后再开启扫码快传")

        return try {
            val tokenBytes = ByteArray(16)
            secureRandom.nextBytes(tokenBytes)
            val freshToken = tokenBytes.joinToString("") { "%02x".format(it) }
            val bindAddr = InetAddress.getByName(hostIp)
            val sock = ServerSocket(0, 16, bindAddr)
            val actualPort = sock.localPort
            val url = "http://$hostIp:$actualPort/s/$freshToken"
            val qrSvg = QrSvgGenerator.generateSvg(url)

            val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "dicore-lan-watchdog").apply { isDaemon = true }
            }

            synchronized(lock) {
                serverSocket = sock
                sessionToken = freshToken
                boundHost = hostIp
                boundPort = actualPort
                lastActivityAtMs = clockMsProvider()
                watchdogScheduler = scheduler
                watchdogFuture = scheduler.scheduleWithFixedDelay(
                    { checkIdleTimeoutAndCloseIfExpired() },
                    15_000L,
                    15_000L,
                    TimeUnit.MILLISECONDS
                )
            }

            Thread({ acceptLoop(sock) }, "dicore-lan-accept-$actualPort").apply {
                isDaemon = true
                start()
            }

            JSONObject()
                .put("ok", true)
                .put("running", true)
                .put("host", hostIp)
                .put("port", actualPort)
                .put("url", url)
                .put("qrSvg", qrSvg)
                .put("idleTimeoutSec", (idleTimeoutMs / 1000L).toInt())
        } catch (t: Throwable) {
            stopSession()
            JSONObject()
                .put("ok", false)
                .put("running", false)
                .put("error", "启动局域网快传服务失败: ${t.message}")
        }
    }

    /** 查询当前快传会话状态（未启动时零端口、零令牌返回 `running: false`）。 */
    fun statusJson(): JSONObject = synchronized(lock) {
        val sock = serverSocket
        if (sock == null || sock.isClosed || sessionToken.isEmpty()) {
            JSONObject().put("ok", true).put("running", false)
        } else {
            val url = "http://$boundHost:$boundPort/s/$sessionToken"
            val elapsedMs = (clockMsProvider() - lastActivityAtMs).coerceAtLeast(0L)
            val remainSec = ((idleTimeoutMs - elapsedMs).coerceAtLeast(0L) / 1000L).toInt()
            JSONObject()
                .put("ok", true)
                .put("running", true)
                .put("host", boundHost)
                .put("port", boundPort)
                .put("url", url)
                .put("qrSvg", QrSvgGenerator.generateSvg(url))
                .put("remainSec", remainSec)
        }
    }

    /** 立即关闭 `ServerSocket` 并销毁一次性会话令牌（0 残留监听端口）。 */
    fun stopSession(): JSONObject {
        val sockToClose: ServerSocket?
        val schedToStop: ScheduledExecutorService?
        synchronized(lock) {
            sockToClose = serverSocket
            schedToStop = watchdogScheduler
            watchdogFuture?.cancel(false)
            watchdogFuture = null
            watchdogScheduler = null
            serverSocket = null
            sessionToken = ""
            boundHost = ""
            boundPort = 0
            lastUploadedApkFile = null
            pendingInstallAfterPermApk = null
            deferredPromptApk = null
        }
        runCatching { sockToClose?.close() }
        runCatching { schedToStop?.shutdownNow() }
        return JSONObject().put("ok", true).put("running", false)
    }

    /** 触发一次空闲超时检查（供后台守护定时器与 L3 单元测试调用）。 */
    internal fun checkIdleTimeoutAndCloseIfExpired(): Boolean {
        val expired = synchronized(lock) {
            val sock = serverSocket
            sock != null && !sock.isClosed && (clockMsProvider() - lastActivityAtMs) >= idleTimeoutMs
        }
        if (expired) {
            stopSession()
            emitter.showToast("手机局域网快传已空闲满 10 分钟，自动安全关闭")
            return true
        }
        return false
    }

    private fun acceptLoop(sock: ServerSocket) {
        while (!sock.isClosed) {
            val client = try {
                sock.accept()
            } catch (_: Throwable) {
                break
            }
            Thread({ handleClientConnection(client) }, "dicore-lan-req").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleClientConnection(socket: Socket) {
        socket.use { client ->
            runCatching {
                client.soTimeout = 30_000
                val rawIn = BufferedInputStream(client.getInputStream())
                val rawOut = client.getOutputStream()

                val requestLine = readAsciiHeaderLine(rawIn, maxLen = 2048) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeJsonResponse(rawOut, 400, "Bad Request", JSONObject().put("ok", false).put("error", "请求行非法"))
                    return
                }
                val method = parts[0].uppercase(Locale.ROOT)
                val fullTarget = parts[1]
                val rawPath = fullTarget.substringBefore('?')

                val headers = LinkedHashMap<String, String>()
                var headerCount = 0
                while (headerCount < 64) {
                    val line = readAsciiHeaderLine(rawIn, maxLen = 4096) ?: break
                    if (line.isEmpty()) break
                    headerCount++
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val hk = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                        val hv = line.substring(colon + 1).trim()
                        headers[hk] = hv
                    }
                }

                // 强制核验 /s/<128-bit-token> 一次性路径令牌（常量时间比对，不匹配一律 403）
                val (verifiedToken, subRoute) = verifyPathTokenConstantTime(rawPath)
                if (verifiedToken == null) {
                    writeJsonResponse(
                        rawOut,
                        403,
                        "Forbidden",
                        JSONObject().put("ok", false).put("denied", true).put("error", "会话令牌无效或已过期")
                    )
                    return
                }

                touchSessionActivity()
                val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
                val sessionPrefix = "/s/$verifiedToken"

                when {
                    method == "GET" && (subRoute.isEmpty() || subRoute == "/") -> {
                        val htmlBytes = LanCompanionHtmlPage.renderHtml(sessionPrefix).toByteArray(Charsets.UTF_8)
                        writeRawResponse(rawOut, 200, "OK", "text/html; charset=utf-8", htmlBytes)
                    }
                    method == "GET" && subRoute == "/api/backup-export" -> {
                        val backupBytes = buildDesktopBackupJson().toString(2).toByteArray(Charsets.UTF_8)
                        writeRawResponse(
                            rawOut,
                            200,
                            "OK",
                            "application/json; charset=utf-8",
                            backupBytes,
                            extraHeaders = mapOf("Content-Disposition" to "attachment; filename=\"dicore-caros-backup.json\"")
                        )
                    }
                    method == "POST" && subRoute == "/api/push-config" -> {
                        val bodyJson = readBoundedJsonBody(rawIn, contentLength)
                        val res = applyPushedConfig(bodyJson)
                        writeJsonResponse(rawOut, if (res.optBoolean("ok")) 200 else 400, "OK", res)
                    }
                    method == "POST" && subRoute == "/api/backup-import" -> {
                        val bodyJson = readBoundedJsonBody(rawIn, contentLength)
                        val res = applyImportedBackup(bodyJson)
                        writeJsonResponse(rawOut, if (res.optBoolean("ok")) 200 else 400, "OK", res)
                    }
                    method == "POST" && subRoute == "/api/upload-plugin" -> {
                        if (contentLength <= 0L || contentLength > MAX_PLUGIN_ZIP_BYTES) {
                            writeJsonResponse(
                                rawOut,
                                413,
                                "Payload Too Large",
                                JSONObject().put("ok", false).put("error", "插件 ZIP 体积必须 > 0 且 <= 4 MB")
                            )
                            return
                        }
                        val boundedZip = LimitedInputStream(rawIn, contentLength.coerceAtMost(MAX_PLUGIN_ZIP_BYTES.toLong()))
                        val pluginsRoot = context.filesDir?.let { File(it, "plugins") }
                        val installRes = PluginAssetUnpacker.installZipFromStream(boundedZip, pluginsRoot)
                        if (installRes.optBoolean("ok", false)) {
                            val pid = installRes.optString("id", "")
                            installRes.put("message", "已安装插件 [$pid]（默认安全停用，可在插件工作室启用）")
                            emitter.showToast("📦 已接收手机上传插件: $pid")
                            emitter.dispatchEventToJs("plugins.changed", JSONObject().put("id", pid).put("action", "installed").toString())
                        }
                        writeJsonResponse(rawOut, if (installRes.optBoolean("ok")) 200 else 400, "OK", installRes)
                    }
                    method == "POST" && subRoute == "/api/upload-apk" -> {
                        if (contentLength <= 0L || contentLength > MAX_APK_UPLOAD_BYTES) {
                            writeJsonResponse(
                                rawOut,
                                413,
                                "Payload Too Large",
                                JSONObject().put("ok", false).put("error", "APK 安装包体积必须 > 0 且 <= 250 MB")
                            )
                            return
                        }
                        val rawName = headers["x-file-name"]?.let {
                            runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
                        }.orEmpty()
                        val apkRes = streamApkUploadToDisk(rawIn, contentLength, rawName)
                        writeJsonResponse(rawOut, if (apkRes.optBoolean("ok")) 200 else 400, "OK", apkRes)
                    }
                    method == "POST" && subRoute == "/api/retrigger-apk" -> {
                        val retriggerRes = retriggerLastUploadedApkPrompt()
                        writeJsonResponse(rawOut, if (retriggerRes.optBoolean("ok")) 200 else 400, "OK", retriggerRes)
                    }
                    method == "POST" && subRoute == "/api/install-apk-privileged" -> {
                        val privRes = installLastUploadedApkViaUid2000()
                        writeJsonResponse(rawOut, if (privRes.optBoolean("ok")) 200 else 400, "OK", privRes)
                    }
                    else -> {
                        writeJsonResponse(rawOut, 404, "Not Found", JSONObject().put("ok", false).put("error", "未知端点"))
                    }
                }
            }
        }
    }

    private fun verifyPathTokenConstantTime(rawPath: String): Pair<String?, String> {
        val expectedToken = synchronized(lock) { sessionToken }
        if (expectedToken.length != 32 || !rawPath.startsWith("/s/")) {
            return null to ""
        }
        val afterPrefix = rawPath.removePrefix("/s/")
        val slashIdx = afterPrefix.indexOf('/')
        val candidateToken = if (slashIdx >= 0) afterPrefix.substring(0, slashIdx) else afterPrefix
        val subRoute = if (slashIdx >= 0) afterPrefix.substring(slashIdx) else ""
        val matched = MessageDigest.isEqual(
            expectedToken.toByteArray(Charsets.UTF_8),
            candidateToken.toByteArray(Charsets.UTF_8)
        )
        return if (matched) expectedToken to subRoute else null to ""
    }

    private fun touchSessionActivity() {
        synchronized(lock) {
            lastActivityAtMs = clockMsProvider()
        }
    }

    private fun applyPushedConfig(payload: JSONObject): JSONObject {
        val llmBase = payload.optString("llmBase", "").trim()
        val llmKey = payload.optString("llmKey", "").trim()
        val llmModel = payload.optString("llmModel", "").trim()
        val speechBase = payload.optString("speechBase", "").trim()
        val speechKey = payload.optString("speechKey", "").trim()
        val homeAddr = payload.optString("homeAddress", "").trim()
        val compAddr = payload.optString("companyAddress", "").trim()

        val updatedFields = mutableListOf<String>()

        if (llmBase.isNotEmpty() || llmKey.isNotEmpty() || llmModel.isNotEmpty() ||
            speechBase.isNotEmpty() || speechKey.isNotEmpty()
        ) {
            val curCfg = runCatching { JSONObject(RustCoreBridge.getConfig()) }.getOrElse { JSONObject() }
            val aiPayload = JSONObject().apply {
                put(
                    "llm",
                    JSONObject().apply {
                        put("base", llmBase.ifEmpty { curCfg.optString("base_url", "https://api.deepseek.com") })
                        if (llmKey.isNotEmpty()) put("key", llmKey)
                        if (llmModel.isNotEmpty()) put("model", llmModel)
                    }
                )
                put(
                    "speech",
                    JSONObject().apply {
                        put("base", speechBase.ifEmpty { curCfg.optString("volc_speech_base", "https://openspeech.bytedance.com") })
                        if (speechKey.isNotEmpty()) put("key", speechKey)
                    }
                )
            }
            val aiRes = runCatching { JSONObject(RustCoreBridge.saveAiApiSettings(aiPayload.toString())) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "保存 API 失败") }
            if (!aiRes.optBoolean("ok", false)) {
                return JSONObject().put("ok", false).put("error", aiRes.optString("error", "API 地址或密钥格式校验未通过"))
            }
            if (llmKey.isNotEmpty() || llmBase.isNotEmpty() || llmModel.isNotEmpty()) updatedFields.add("大模型API")
            if (speechKey.isNotEmpty() || speechBase.isNotEmpty()) updatedFields.add("语音API")
        }

        if (payload.has("homeAddress") && homeAddr.isNotEmpty()) {
            RustCoreBridge.setConfig("home_address", homeAddr)
            updatedFields.add("家的地址")
        }
        if (payload.has("companyAddress") && compAddr.isNotEmpty()) {
            RustCoreBridge.setConfig("company_address", compAddr)
            updatedFields.add("公司地址")
        }

        if (updatedFields.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "未填写任何待更新的配置字段")
        }

        val summary = "已同步更新：${updatedFields.joinToString("、")}"
        emitter.showToast("📱 手机快传 · $summary")
        emitter.dispatchEventToJs("host.resumed", "{}")
        return JSONObject().put("ok", true).put("message", summary)
    }

    private fun buildDesktopBackupJson(): JSONObject {
        RustCoreBridge.flushStorage()
        val fullCfg = runCatching { JSONObject(RustCoreBridge.getConfig()) }.getOrElse { JSONObject() }
        val safeCfg = JSONObject()
        for (key in SAFE_BACKUP_CONFIG_KEYS) {
            if (fullCfg.has(key)) {
                safeCfg.put(key, fullCfg.get(key))
            }
        }
        val safeKv = runCatching { JSONObject(RustCoreBridge.exportSafeKvJson()) }.getOrElse { JSONObject() }
        return JSONObject()
            .put("schema", "dicore.desktop.backup.v1")
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("exportedAtMs", System.currentTimeMillis())
            .put("config", safeCfg)
            .put("kv_store", safeKv)
    }

    private fun applyImportedBackup(backup: JSONObject): JSONObject {
        if (backup.optString("schema", "") != "dicore.desktop.backup.v1") {
            return JSONObject().put("ok", false).put("error", "备份文件 schema 标识不匹配")
        }
        var updatedCfgCount = 0
        backup.optJSONObject("config")?.let { cfg ->
            for (key in SAFE_BACKUP_CONFIG_KEYS) {
                if (cfg.has(key) && !cfg.isNull(key)) {
                    val r = runCatching { JSONObject(RustCoreBridge.setConfig(key, cfg.get(key).toString())) }.getOrNull()
                    if (r?.optBoolean("ok", false) == true) updatedCfgCount++
                }
            }
        }
        val kvObj = backup.optJSONObject("kv_store") ?: JSONObject()
        val kvRes = runCatching { JSONObject(RustCoreBridge.importSafeKvJson(kvObj.toString())) }
            .getOrElse { JSONObject().put("ok", false).put("error", "恢复 KV 失败") }
        if (!kvRes.optBoolean("ok", false)) {
            return kvRes
        }
        if (kvObj.has("launcher.boot")) {
            BootFlagStore.syncFromKvWrite(context, "launcher.boot", kvObj.optString("launcher.boot", "false"))
        }
        if (kvObj.has("nav.intercept_oem_home")) {
            BootFlagStore.syncFromKvWrite(
                context,
                "nav.intercept_oem_home",
                kvObj.optString("nav.intercept_oem_home", "true")
            )
        }
        val importedKv = kvRes.optInt("importedCount", 0)
        emitter.showToast("📱 已从手机备份恢复桌面配置与报表 ($importedKv 项)")
        emitter.dispatchEventToJs("host.resumed", "{}")
        emitter.dispatchEventToJs("reports.updated", "{}")
        return JSONObject()
            .put("ok", true)
            .put("updatedConfigCount", updatedCfgCount)
            .put("importedKvCount", importedKv)
    }

    private fun streamApkUploadToDisk(
        rawIn: InputStream,
        expectedBytes: Long,
        rawFileName: String
    ): JSONObject {
        val cleanName = sanitizeApkFileName(rawFileName)
        val downloadDir = ApkInstallFileProvider.resolvePreferredApkDownloadDir(context)
        runCatching { downloadDir.mkdirs() }
        val targetFile = File(downloadDir, cleanName)
        val tmpFile = File(downloadDir, "$cleanName.part")

        return try {
            val buffer = ByteArray(16 * 1024)
            var remaining = expectedBytes
            var totalWritten = 0L
            var checkedMagic = false

            FileOutputStream(tmpFile).use { fos ->
                while (remaining > 0L) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val n = rawIn.read(buffer, 0, toRead)
                    if (n <= 0) break
                    if (!checkedMagic) {
                        if (n < 4 || buffer[0] != 0x50.toByte() || buffer[1] != 0x4B.toByte()) {
                            throw IllegalArgumentException("上传文件不是有效的 APK (ZIP) 二进制包头")
                        }
                        checkedMagic = true
                    }
                    fos.write(buffer, 0, n)
                    remaining -= n
                    totalWritten += n
                    if (totalWritten > MAX_APK_UPLOAD_BYTES) {
                        throw IllegalArgumentException("APK 流式写入超出 250 MB 安全上限")
                    }
                }
                fos.fd.sync()
            }
            if (totalWritten <= 4L || remaining != 0L) {
                runCatching { tmpFile.delete() }
                return JSONObject().put("ok", false).put("error", "APK 传输未完整结束")
            }
            if (targetFile.exists()) runCatching { targetFile.delete() }
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }

            promptUserInstallApkOnCarScreen(targetFile)
            val uid2000Ready = Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = true) ||
                ShizukuPrivilegeClient.isAuthorized()
            val mbStr = String.format(Locale.US, "%.2f", totalWritten / 1_048_576.0)
            val tipMsg = if (uid2000Ready) {
                "已传输至车机 ($mbStr MB) · Shizuku/ADB 特权已就绪，可直接在下方点击「⚡ 特权免拦截静默安装」直升系统桌面"
            } else {
                "已传输至车机 ($mbStr MB)，请在车机屏幕点击确认安装"
            }
            JSONObject()
                .put("ok", true)
                .put("fileName", cleanName)
                .put("bytes", totalWritten)
                .put("path", targetFile.absolutePath)
                .put("uid2000Ready", uid2000Ready)
                .put("message", tipMsg)
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            JSONObject().put("ok", false).put("error", t.message ?: "APK 落盘失败")
        }
    }

    private fun retriggerLastUploadedApkPrompt(): JSONObject {
        val lastApk = synchronized(lock) { lastUploadedApkFile }
        if (lastApk == null || !lastApk.isFile) {
            return JSONObject()
                .put("ok", false)
                .put("error", "当前快传会话暂无已上传的 APK 安装包，请先选择 .apk 上传")
        }
        val resumedNow = hostResumedChecker()
        promptUserInstallApkOnCarScreen(lastApk)
        return JSONObject()
            .put("ok", true)
            .put("fileName", lastApk.name)
            .put("deferred", !resumedNow)
            .put(
                "message",
                if (resumedNow) {
                    "已在车机端重新弹出 ${lastApk.name} 安装确认框"
                } else {
                    "迪核当前在后台，已挂起 ${lastApk.name} 安装确认框，切回迪核桌面即自动弹出"
                }
            )
    }

    /**
     * 当宿主 [MainActivity.onResume] 回到前台时调用：
     * 1. 若用户刚从系统「允许安装未知应用」设置页授权返回，免重传 200MB 大包自动续调系统安装器；
     * 2. 若大体积 APK 在后台（如车主切去听汽水音乐期间）完成传输，回桌面立即补弹安装确认对话框。
     */
    fun onHostResumed(activityContext: Context? = MainActivity.getActiveActivity()): Boolean {
        val pendingPermApk = synchronized(lock) { pendingInstallAfterPermApk }
        if (pendingPermApk != null) {
            if (!pendingPermApk.isFile) {
                synchronized(lock) { pendingInstallAfterPermApk = null }
            } else {
                val targetCtx = activityContext ?: context
                if (canRequestPackageInstallsChecker(targetCtx)) {
                    synchronized(lock) {
                        pendingInstallAfterPermApk = null
                        deferredPromptApk = null
                    }
                    return launchSystemPackageInstaller(targetCtx, pendingPermApk)
                }
            }
        }
        val deferredApk = synchronized(lock) {
            val cur = deferredPromptApk
            deferredPromptApk = null
            cur
        }
        if (deferredApk != null && deferredApk.isFile) {
            presentApkInstallConfirmDialogOnMainThread(deferredApk)
            return true
        }
        return false
    }

    private fun promptUserInstallApkOnCarScreen(apkFile: File) {
        synchronized(lock) {
            lastUploadedApkFile = apkFile
        }
        val testHook = apkConfirmHookForTest
        if (testHook != null) {
            testHook.invoke(apkFile)
            return
        }
        val mbStr = String.format(Locale.US, "%.1f", apkFile.length() / 1_048_576.0)
        if (!hostResumedChecker()) {
            // 宿主当前退在后台（如车主点了「后台保持」切去汽水音乐），挂起弹窗待回 onResume 补弹，防止 Stopped Activity 丢弹窗
            synchronized(lock) {
                deferredPromptApk = apkFile
            }
            emitter.showToast("📱 ${apkFile.name} ($mbStr MB) 已在后台传输完成，返回迪核桌面即弹出安装确认")
            return
        }
        synchronized(lock) {
            deferredPromptApk = null
        }
        emitter.showToast("📱 已收到手机传来的 ${apkFile.name} ($mbStr MB)")
        presentApkInstallConfirmDialogOnMainThread(apkFile)
    }

    private fun presentApkInstallConfirmDialogOnMainThread(apkFile: File) {
        val mbStr = String.format(Locale.US, "%.1f", apkFile.length() / 1_048_576.0)
        mainHandler.post {
            val act = MainActivity.getActiveActivity()
            if (act == null || act.isFinishing) {
                synchronized(lock) {
                    deferredPromptApk = apkFile
                }
                return@post
            }
            val uid2000Ready = Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = false) ||
                ShizukuPrivilegeClient.isAuthorized()
            runCatching {
                val builder = AlertDialog.Builder(act)
                if (uid2000Ready) {
                    builder
                        .setTitle("收到手机传来的安装包（特权免拦截就绪）")
                        .setMessage(
                            "文件名：${apkFile.name}\n大小：$mbStr MB\n\n" +
                                "检测到 Shizuku / ADB (UID 2000) 已就绪，推荐点击「⚡ 特权免拦截安装」直通系统服务" +
                                "（100% 绕过车机“不支持安装桌面类应用”拦截，可将直装版无损升级为真系统级桌面）。"
                        )
                        .setNegativeButton("稍后") { dlg, _ -> dlg.dismiss() }
                        .setNeutralButton("普通安装器") { dlg, _ ->
                            dlg.dismiss()
                            launchSystemPackageInstaller(act, apkFile)
                        }
                        .setPositiveButton("⚡ 特权免拦截安装") { dlg, _ ->
                            dlg.dismiss()
                            triggerPrivilegedApkInstallFromDialog(act, apkFile)
                        }
                } else {
                    builder
                        .setTitle("收到手机传来的安装包")
                        .setMessage("文件名：${apkFile.name}\n大小：$mbStr MB\n\n是否立即调起车机系统安装器？")
                        .setNegativeButton("稍后") { dlg, _ -> dlg.dismiss() }
                        .setPositiveButton("立即安装") { dlg, _ ->
                            dlg.dismiss()
                            launchSystemPackageInstaller(act, apkFile)
                        }
                }
                builder.show()
                shownInstallDialogCountForTest++
            }
        }
    }

    private fun triggerPrivilegedApkInstallFromDialog(activityContext: Context, apkFile: File) {
        emitter.showToast("⚡ 正在通过 UID 2000 特权通道免拦截静默安装 ${apkFile.name}…")
        val task = Runnable {
            val res = installApkViaUid2000(apkFile)
            if (!res.optBoolean("ok", false)) {
                emitter.showToast("特权安装未通过（${res.optString("error", "未知原因")}），已回退系统安装器")
                mainHandler.post { launchSystemPackageInstaller(activityContext, apkFile) }
            }
        }
        if (ShizukuPrivilegeClient.syncWorkerForTest) {
            task.run()
        } else {
            privilegedInstallWorker.execute(task)
        }
    }

    private fun installLastUploadedApkViaUid2000(): JSONObject {
        val lastApk = synchronized(lock) { lastUploadedApkFile }
        if (lastApk == null || !lastApk.isFile) {
            return JSONObject()
                .put("ok", false)
                .put("error", "当前快传会话暂无已上传的 APK 安装包，请先选择 .apk 上传")
        }
        return installApkViaUid2000(lastApk)
    }

    /**
     * 通过 `UID 2000`（`Shizuku` 优先 -> `LocalADB 127.0.0.1:5555` 热备）将 APK 中转至 `/data/local/tmp/dicore_upload.apk`
     * 并执行 `pm install -r -d` 直达 `PackageManagerService`：
     * - **100% 绕过比亚迪自带 `PackageInstaller` 对含 `CATEGORY_HOME` 应用的“不支持安装桌面类应用”硬拦截**；
     * - 当检测到待安装包正是 `cc.dicore.caros` 自身（如从 `byd-direct` 无损覆盖直升 `standard-launcher`）时，
     *   自动派生脱离当前进程生命周期的 `nohup sh -c` 守护安装链，安装成功后自动锁定系统 `ROLE_HOME` 并重新拉起迪核桌面！
     */
    internal fun installApkViaUid2000(apkFile: File): JSONObject {
        if (!apkFile.isFile) {
            return JSONObject().put("ok", false).put("error", "待安装的 APK 文件不存在")
        }
        val uid2000Ready = Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = true) ||
            ShizukuPrivilegeClient.isAuthorized()
        if (!uid2000Ready) {
            return JSONObject()
                .put("ok", false)
                .put("privileged", false)
                .put("error", "当前 Shizuku 或本机无线 ADB (UID 2000) 未就绪，请先授权特权通道")
        }

        val shellReadableFile = prepareShellReadableApkSource(apkFile)
        val quotedSrc = quoteSingleForPosixSh(shellReadableFile.absolutePath)
        val archivePkg = resolveArchivePackageNameOrNull(apkFile)
        val selfPkg = context.packageName
        val isSelfUpgrade = archivePkg == selfPkg ||
            (archivePkg == null && apkFile.name.startsWith("cc.dicore.caros", ignoreCase = true))

        if (isSelfUpgrade && PipDisplayHost.isSafeShellPackageName(selfPkg)) {
            val selfUpgCmd = "STAGE='$PRIVILEGED_STAGE_APK_PATH'; " +
                "cp -f $quotedSrc \"\$STAGE\" && chmod 644 \"\$STAGE\" || exit \$?; " +
                "nohup sh -c 'sleep 0.4; pm install -r -d \"$PRIVILEGED_STAGE_APK_PATH\" >/data/local/tmp/dicore_upg.log 2>&1; " +
                "rc=\$?; rm -f \"$PRIVILEGED_STAGE_APK_PATH\" >/dev/null 2>&1 || true; " +
                "if [ \"\$rc\" -eq 0 ]; then " +
                "cmd deviceidle whitelist +$selfPkg >/dev/null 2>&1 || true; " +
                "appops set $selfPkg RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true; " +
                "appops set $selfPkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true; " +
                "cmd package set-home-activity $selfPkg/.MainActivity >/dev/null 2>&1 || true; " +
                "cmd role add-role-holder android.app.role.HOME $selfPkg >/dev/null 2>&1 || true; " +
                "am start -n $selfPkg/.MainActivity >/dev/null 2>&1 || true; " +
                "fi' >/dev/null 2>&1 & echo SELF_UPGRADE_DISPATCHED"

            val res = Uid2000PrivilegeEngine.execPrivilegedCommand(
                cmd = selfUpgCmd,
                timeoutMs = 25_000,
                allowAdbEnroll = false
            )
            if (shellReadableFile != apkFile) runCatching { shellReadableFile.delete() }
            if (!res.optBoolean("ok", false)) {
                return JSONObject()
                    .put("ok", false)
                    .put("privileged", true)
                    .put("selfUpgrade", true)
                    .put("channel", res.optString("channel", ""))
                    .put("error", res.optString("error", "中转 APK 至 /data/local/tmp 失败"))
            }
            val ch = res.optString("channel", "UID 2000")
            val msg = "⚡ 已通过 $ch 启动免拦截覆盖升级（绕过比亚迪桌面类拦截），完成后将自动锁定真系统默认桌面并重启迪核"
            emitter.showToast(msg)
            return JSONObject()
                .put("ok", true)
                .put("privileged", true)
                .put("selfUpgrade", true)
                .put("channel", ch)
                .put("fileName", apkFile.name)
                .put("message", msg)
        }

        val installCmd = "STAGE='$PRIVILEGED_STAGE_APK_PATH'; " +
            "cp -f $quotedSrc \"\$STAGE\" && chmod 644 \"\$STAGE\" && pm install -r -d \"\$STAGE\"; " +
            "rc=\$?; rm -f \"\$STAGE\" >/dev/null 2>&1 || true; exit \$rc"
        val res = Uid2000PrivilegeEngine.execPrivilegedCommand(
            cmd = installCmd,
            timeoutMs = 110_000,
            allowAdbEnroll = false
        )
        if (shellReadableFile != apkFile) runCatching { shellReadableFile.delete() }
        val rawOutput = res.optString("output", "").trim()
        val ok = res.optBoolean("ok", false) &&
            !rawOutput.contains("Failure [", ignoreCase = true)
        val ch = res.optString("channel", "UID 2000")
        return if (ok) {
            synchronized(lock) {
                deferredPromptApk = null
                pendingInstallAfterPermApk = null
            }
            val msg = "⚡ 已通过 $ch 特权免拦截静默安装完成：${apkFile.name}"
            emitter.showToast(msg)
            JSONObject()
                .put("ok", true)
                .put("privileged", true)
                .put("selfUpgrade", false)
                .put("channel", ch)
                .put("fileName", apkFile.name)
                .put("output", rawOutput)
                .put("message", msg)
        } else {
            val err = res.optString("error", "").ifEmpty {
                rawOutput.lineSequence().lastOrNull { it.isNotBlank() } ?: "pm install 执行失败"
            }
            JSONObject()
                .put("ok", false)
                .put("privileged", true)
                .put("selfUpgrade", false)
                .put("channel", ch)
                .put("error", err)
                .put("output", rawOutput)
        }
    }

    private fun prepareShellReadableApkSource(apkFile: File): File {
        runCatching { apkFile.setReadable(true, false) }
        val internalRoot = runCatching { context.filesDir?.canonicalPath }.getOrNull()
        val apkCanonical = runCatching { apkFile.canonicalPath }.getOrNull()
        if (internalRoot != null && apkCanonical != null && apkCanonical.startsWith(internalRoot)) {
            // 若落盘在 0700 私有内部目录，优先复制一份到 shell (UID 2000) 可读的外置专属缓存目录
            val extStageDir = runCatching { context.externalCacheDir ?: context.getExternalFilesDir("downloads") }.getOrNull()
            if (extStageDir != null && extStageDir.canonicalPath != apkFile.parentFile?.canonicalPath) {
                val staged = File(extStageDir, "dicore_uid2000_stage.apk")
                if (runCatching {
                        extStageDir.mkdirs()
                        apkFile.copyTo(staged, overwrite = true)
                        staged.setReadable(true, false)
                        true
                    }.getOrDefault(false)
                ) {
                    return staged
                }
            }
        }
        return apkFile
    }

    @Suppress("DEPRECATION")
    private fun resolveArchivePackageNameOrNull(apkFile: File): String? {
        archivePackageResolverForTest?.let { hook ->
            return hook.invoke(apkFile)
        }
        return runCatching {
            context.packageManager?.getPackageArchiveInfo(apkFile.absolutePath, 0)?.packageName?.trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun quoteSingleForPosixSh(raw: String): String =
        "'" + raw.replace("'", "'\\''") + "'"

    /**
     * 安全调起车机系统安装器（适配 Android 10 / `targetSdk=30`）：
     * 1. Android 8.0+ 先校验 `packageManager.canRequestPackageInstalls()`，未授权时记录 [pendingInstallAfterPermApk]、Toast 指引并跳转 `ACTION_MANAGE_UNKNOWN_APP_SOURCES`（授权返回 `onHostResumed` 自动续装）；
     * 2. 已授权时通过 [ApkInstallFileProvider.buildUriForApkFile] 构造 `content://<pkg>.fileprovider/apk/<fileName>`
     *    配合 `FLAG_GRANT_READ_URI_PERMISSION | FLAG_ACTIVITY_NEW_TASK`，彻底根治 `FileUriExposedException`。
     */
    internal fun launchSystemPackageInstaller(activityContext: Context, apkFile: File): Boolean {
        if (!canRequestPackageInstallsChecker(activityContext)) {
            synchronized(lock) {
                pendingInstallAfterPermApk = apkFile
            }
            emitter.showToast("请先开启「允许安装未知应用」权限，授权返回迪核后将自动继续安装")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    activityContext.startActivity(permIntent)
                }
            }
            return false
        }
        synchronized(lock) {
            if (pendingInstallAfterPermApk == apkFile) {
                pendingInstallAfterPermApk = null
            }
        }
        return runCatching {
            val contentUri = ApkInstallFileProvider.buildUriForApkFile(context, apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, ApkInstallFileProvider.APK_MIME_TYPE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activityContext.startActivity(installIntent)
            true
        }.onFailure {
            emitter.showToast("安装包已保存至：${apkFile.absolutePath}，可在车机文件管理中点击安装")
        }.getOrDefault(false)
    }

    private fun sanitizeApkFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val safe = base.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_").take(80)
        if (safe.isEmpty()) return "upload_${System.currentTimeMillis()}.apk"
        return if (safe.endsWith(".apk", ignoreCase = true)) safe else "$safe.apk"
    }

    private fun readBoundedJsonBody(rawIn: InputStream, contentLength: Long): JSONObject {
        if (contentLength <= 0L || contentLength > MAX_JSON_BODY_BYTES) {
            throw IllegalArgumentException("JSON 请求体体积非法 ($contentLength)")
        }
        val buf = ByteArray(contentLength.toInt())
        var offset = 0
        while (offset < buf.size) {
            val n = rawIn.read(buf, offset, buf.size - offset)
            if (n < 0) break
            offset += n
        }
        return JSONObject(String(buf, 0, offset, Charsets.UTF_8))
    }

    private fun readAsciiHeaderLine(input: InputStream, maxLen: Int): String? {
        val baos = ByteArrayOutputStream(128)
        while (baos.size() < maxLen) {
            val b = input.read()
            if (b < 0) return if (baos.size() == 0) null else baos.toString("UTF-8").trimEnd('\r')
            if (b == '\n'.code) return baos.toString("UTF-8").trimEnd('\r')
            baos.write(b)
        }
        return baos.toString("UTF-8").trimEnd('\r')
    }

    private fun writeJsonResponse(out: OutputStream, status: Int, reason: String, json: JSONObject) {
        writeRawResponse(
            out = out,
            status = status,
            reason = reason,
            contentType = "application/json; charset=utf-8",
            body = json.toString().toByteArray(Charsets.UTF_8)
        )
    }

    private fun writeRawResponse(
        out: OutputStream,
        status: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status $reason\r\n")
        sb.append("Content-Type: $contentType\r\n")
        sb.append("Content-Length: ${body.size}\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("X-Frame-Options: DENY\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) {
            sb.append("$k: $v\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    private fun resolveLanIpv4OrNull(): String? = resolveBestLanIpv4OrNull()

    private class LimitedInputStream(
        private val delegate: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = delegate.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val maxRead = minOf(len.toLong(), remaining).toInt()
            val n = delegate.read(b, off, maxRead)
            if (n > 0) remaining -= n
            return n
        }
    }
}
