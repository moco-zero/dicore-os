package cc.dicore.caros.ota

import android.os.Looper
import cc.dicore.caros.BuildConfig
import cc.dicore.caros.MainActivity
import cc.dicore.caros.bridge.SafePublicHttpsTransport
import cc.dicore.caros.ffi.RustCoreBridge
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主动在线升级（OTA）受控 HTTPS 下载器（支持公网防 SSRF/防重绑定跨域 CDN 跳转、模拟器证书固定回环、`HTTP Range` 断点续传与流式 `SHA-256` 校验）。
 */
class OtaHttpsDownloader(
    private val publicTransport: SafePublicHttpsTransport = SafePublicHttpsTransport(),
    private val isSimBuildProvider: () -> Boolean = { BuildConfig.VERSION_NAME.endsWith("-sim") },
    private val isRealBydHardwareProvider: () -> Boolean = { MainActivity.isRealBydHardwareActive() },
    private val simLoopbackCertHexProvider: () -> String = {
        RustCoreBridge.getKv(KV_SIM_LOOPBACK_CERT_SHA256, "")
    }
) {

    /** 单次下载或清单拉取结果。 */
    sealed class DownloadResult<out T> {
        data class Success<T>(val value: T) : DownloadResult<T>()
        object Cancelled : DownloadResult<Nothing>()
        data class Failure(val reason: String) : DownloadResult<Nothing>()
    }

    companion object {
        /** 模拟器本地 HTTPS 回环证书 DER SHA-256 指纹存储 KV 键。 */
        const val KV_SIM_LOOPBACK_CERT_SHA256 = "ota.sim_loopback_cert_sha256"

        /** 用户或模拟器自定义升级清单 `latest.json` 地址存储 KV 键。 */
        const val KV_CUSTOM_MANIFEST_URL = "ota.custom_manifest_url"

        /** 升级清单 JSON 最大允许字节数（256 KB）。 */
        const val MAX_MANIFEST_BYTES = 256 * 1024

        /** 流式读写分块大小（16 KB）。 */
        private const val STREAM_BUFFER_BYTES = 16 * 1024

        /** 进度事件最小回调字节间隔（64 KB），避免高频刷新冲击桥接层。 */
        private const val PROGRESS_EMIT_STEP_BYTES = 64L * 1024L

        private val EXACT_TRUSTED_OTA_HOSTS = setOf(
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "raw.githubusercontent.com"
        )

        private val SUFFIX_TRUSTED_OTA_DOMAINS = listOf(
            ".githubusercontent.com",
            ".r2.dev",
            ".aliyuncs.com",
            ".myqcloud.com"
        )

        /** 校验给定主机名是否属于内置受信 OTA CDN 域名或用户保存的合法自定义公网更新源主机。 */
        fun isTrustedPublicOtaHost(rawHost: String, customAllowedHosts: Set<String> = emptySet()): Boolean {
            val clean = rawHost.trim().trim('[', ']').lowercase(Locale.ROOT)
            if (clean.isEmpty()) return false
            if (clean in EXACT_TRUSTED_OTA_HOSTS || clean in customAllowedHosts) return true
            return SUFFIX_TRUSTED_OTA_DOMAINS.any { suffix -> clean.endsWith(suffix) }
        }

        /** 提取 URL 中的规范化小写主机名。 */
        fun extractLowerHost(urlStr: String): String? =
            runCatching { URL(urlStr.trim()).host?.trim()?.trim('[', ']')?.lowercase(Locale.ROOT) }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
    }

    /** 检查当前运行环境是否满足模拟器本地回环 HTTPS 桥接启用条件（正式版与实车 100% 返回 `false`）。 */
    fun isSimLoopbackBridgeEligible(): Boolean =
        isSimBuildProvider() && !isRealBydHardwareProvider()

    /** 拉取 `latest.json` 升级清单文本（强制后台线程执行，零主线程阻塞）。 */
    fun fetchManifestJson(
        manifestUrl: String,
        customAllowedHost: String? = null
    ): DownloadResult<String> {
        if (isUiMainThread()) {
            return DownloadResult.Failure("严禁在 UI 主线程同步发起 OTA 网络请求")
        }
        val cleanUrl = manifestUrl.trim()
        if (!cleanUrl.lowercase(Locale.ROOT).startsWith("https://")) {
            return DownloadResult.Failure("升级清单地址必须使用 https:// 加密传输")
        }

        if (SimLoopbackPinnedTls.isSimLoopbackHttpsUrl(cleanUrl)) {
            return fetchLoopbackText(cleanUrl)
        }

        val allowedHosts = buildSet {
            extractLowerHost(cleanUrl)?.let { add(it) }
            customAllowedHost?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }
        val outcome = publicTransport.executeText(
            request = SafePublicHttpsTransport.SafeHttpRequest(
                url = cleanUrl,
                method = "GET",
                headers = mapOf("Accept" to "application/json", "Cache-Control" to "no-cache"),
                connectTimeoutMs = 10_000,
                readTimeoutMs = 15_000,
                maxRedirects = 5,
                allowCrossOriginRedirect = true
            ),
            maxResponseBytes = MAX_MANIFEST_BYTES
        )
        return when (outcome) {
            is SafePublicHttpsTransport.SafeStreamOutcome.Blocked ->
                DownloadResult.Failure(outcome.reason)
            is SafePublicHttpsTransport.SafeStreamOutcome.TransportError ->
                DownloadResult.Failure("获取升级清单网络失败: ${outcome.message}")
            is SafePublicHttpsTransport.SafeStreamOutcome.Success -> {
                val finalHost = extractLowerHost(outcome.finalUrl).orEmpty()
                if (!isTrustedPublicOtaHost(finalHost, allowedHosts)) {
                    DownloadResult.Failure("安全沙箱已拦截跳转至非受信更新域名: $finalHost")
                } else if (outcome.status !in 200..299) {
                    DownloadResult.Failure("升级源服务器返回异常状态码 (HTTP ${outcome.status})")
                } else if (outcome.payload.isBlank()) {
                    DownloadResult.Failure("升级源返回了空的清单内容")
                } else {
                    DownloadResult.Success(outcome.payload)
                }
            }
        }
    }

    /**
     * 按候选 `urls` 顺序执行支持 `HTTP Range` 断点续传的 `16 KB` 流式下载与 `SHA-256` 双重校验。
     *
     * - 断点临时文件路径：`otaDir/<fileName>.part`（取消下载或网络中断时保留已落盘分块以便下次续传）；
     * - 完整下载并通过流式 `SHA-256` + `RustCoreBridge.otaVerifyApkFile` 校验后原子落盘为 `otaDir/<fileName>`。
     */
    fun downloadApkWithResume(
        otaDir: File,
        fileName: String,
        expectedSize: Long,
        expectedSha256Hex: String,
        candidateUrls: List<String>,
        customAllowedHost: String? = null,
        cancelSignal: AtomicBoolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): DownloadResult<File> {
        if (isUiMainThread()) {
            return DownloadResult.Failure("严禁在 UI 主线程执行 OTA 安装包下载")
        }
        val cleanName = fileName.trim()
        if (cleanName.isEmpty() || cleanName.contains('/') || cleanName.contains('\\') ||
            cleanName.contains("..") || !cleanName.lowercase(Locale.ROOT).endsWith(".apk")
        ) {
            return DownloadResult.Failure("目标 APK 文件名非法: $cleanName")
        }
        if (expectedSize <= 4L) {
            return DownloadResult.Failure("清单声明的安装包体积非法 ($expectedSize)")
        }
        if (candidateUrls.isEmpty()) {
            return DownloadResult.Failure("升级清单未提供可用的 HTTPS 下载地址")
        }

        runCatching { otaDir.mkdirs() }
        val targetFile = File(otaDir, cleanName)
        val partFile = File(otaDir, "$cleanName.part")

        // 若目标文件已完整存在且直接通过 Rust SHA-256 校验，0 流量秒级复用
        if (targetFile.isFile && targetFile.length() == expectedSize) {
            val cachedVerify = RustCoreBridge.otaVerifyApkFile(
                targetFile.absolutePath,
                expectedSize,
                expectedSha256Hex
            )
            if (cachedVerify.contains("\"ok\":true")) {
                onProgress(expectedSize, expectedSize)
                return DownloadResult.Success(targetFile)
            }
            runCatching { targetFile.delete() }
        }

        val allowedHosts = buildSet {
            customAllowedHost?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }

        var lastError = "下载升级安装包失败"
        for (rawUrl in candidateUrls) {
            if (cancelSignal.get()) return DownloadResult.Cancelled
            val url = rawUrl.trim()
            if (!url.lowercase(Locale.ROOT).startsWith("https://")) {
                lastError = "仅允许 HTTPS 升级包下载地址: $url"
                continue
            }
            val attempt = downloadFromSingleUrl(
                url = url,
                partFile = partFile,
                targetFile = targetFile,
                expectedSize = expectedSize,
                expectedSha256Hex = expectedSha256Hex,
                allowedCustomHosts = allowedHosts,
                cancelSignal = cancelSignal,
                onProgress = onProgress
            )
            when (attempt) {
                is DownloadResult.Success -> return attempt
                is DownloadResult.Cancelled -> return DownloadResult.Cancelled
                is DownloadResult.Failure -> lastError = attempt.reason
            }
        }
        return DownloadResult.Failure(lastError)
    }

    private fun fetchLoopbackText(urlStr: String): DownloadResult<String> {
        if (!isSimLoopbackBridgeEligible()) {
            return DownloadResult.Failure("安全沙箱已拦截本机回环访问（仅 -sim 模拟包在非真车环境下允许回环调试）")
        }
        val pinnedCertBytes = SimLoopbackPinnedTls.decodeCertSha256Hex(simLoopbackCertHexProvider())
            ?: return DownloadResult.Failure("模拟器本地 HTTPS 回环未配置有效的 64 位证书 SHA-256 指纹")

        var currentUrl = urlStr
        for (hop in 0..2) {
            val parsed = runCatching { URL(currentUrl) }.getOrNull()
                ?: return DownloadResult.Failure("模拟器清单 URL 解析失败")
            val conn = try {
                SimLoopbackPinnedTls.openPinnedLoopbackConnection(
                    targetUrl = parsed,
                    expectedCertSha256Bytes = pinnedCertBytes,
                    connectTimeoutMs = 6_000,
                    readTimeoutMs = 10_000
                )
            } catch (t: Throwable) {
                return DownloadResult.Failure("模拟器回环 TLS 连接初始化失败: ${t.message}")
            }
            try {
                conn.requestMethod = "GET"
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("Connection", "close")
                val status = conn.responseCode
                if (status in setOf(301, 302, 307, 308)) {
                    val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                    val nextUrl = runCatching { URL(parsed, loc).toString() }.getOrNull().orEmpty()
                    if (!SimLoopbackPinnedTls.isSimLoopbackHttpsUrl(nextUrl)) {
                        return DownloadResult.Failure("模拟器回环禁止重定向至外部地址")
                    }
                    currentUrl = nextUrl
                    continue
                }
                if (status !in 200..299) {
                    return DownloadResult.Failure("模拟器升级源返回异常状态码 (HTTP $status)")
                }
                val text = SafePublicHttpsTransport.readBoundedUtf8(conn.inputStream, MAX_MANIFEST_BYTES)
                return if (text.isBlank()) {
                    DownloadResult.Failure("模拟器升级源返回空清单")
                } else {
                    DownloadResult.Success(text)
                }
            } catch (t: Throwable) {
                return DownloadResult.Failure("模拟器本地 HTTPS 证书校验或传输失败: ${t.message}")
            } finally {
                conn.disconnect()
            }
        }
        return DownloadResult.Failure("模拟器回环重定向次数超限")
    }

    private fun downloadFromSingleUrl(
        url: String,
        partFile: File,
        targetFile: File,
        expectedSize: Long,
        expectedSha256Hex: String,
        allowedCustomHosts: Set<String>,
        cancelSignal: AtomicBoolean,
        onProgress: (Long, Long) -> Unit
    ): DownloadResult<File> {
        if (partFile.isFile && partFile.length() >= expectedSize) {
            runCatching { partFile.delete() }
        }
        val existingOffset = if (partFile.isFile) partFile.length().coerceAtLeast(0L) else 0L
        val reqHeaders = LinkedHashMap<String, String>()
        if (existingOffset > 0L) {
            reqHeaders["Range"] = "bytes=$existingOffset-"
        }

        if (SimLoopbackPinnedTls.isSimLoopbackHttpsUrl(url)) {
            return downloadViaPinnedLoopback(
                urlStr = url,
                existingOffset = existingOffset,
                partFile = partFile,
                targetFile = targetFile,
                expectedSize = expectedSize,
                expectedSha256Hex = expectedSha256Hex,
                cancelSignal = cancelSignal,
                onProgress = onProgress
            )
        }

        val urlHost = extractLowerHost(url).orEmpty()
        val effectiveAllowedHosts = allowedCustomHosts + setOfNotNull(urlHost.takeIf { it.isNotEmpty() })
        if (!isTrustedPublicOtaHost(urlHost, effectiveAllowedHosts)) {
            return DownloadResult.Failure("安全沙箱已拦截非受信升级包下载源: $urlHost")
        }

        val streamOutcome = publicTransport.executeWithStream(
            request = SafePublicHttpsTransport.SafeHttpRequest(
                url = url,
                method = "GET",
                headers = reqHeaders,
                connectTimeoutMs = 10_000,
                readTimeoutMs = 25_000,
                maxRedirects = 5,
                allowCrossOriginRedirect = true
            )
        ) { finalUrl, status, stream ->
            val finalHost = extractLowerHost(finalUrl).orEmpty()
            if (!isTrustedPublicOtaHost(finalHost, effectiveAllowedHosts)) {
                return@executeWithStream DownloadResult.Failure("安全沙箱已阻断跨域重定向至非受信 CDN 域名: $finalHost")
            }
            consumeDownloadStreamToPartAndVerify(
                status = status,
                stream = stream,
                requestedOffset = existingOffset,
                partFile = partFile,
                targetFile = targetFile,
                expectedSize = expectedSize,
                expectedSha256Hex = expectedSha256Hex,
                cancelSignal = cancelSignal,
                onProgress = onProgress
            )
        }

        return when (streamOutcome) {
            is SafePublicHttpsTransport.SafeStreamOutcome.Blocked ->
                DownloadResult.Failure(streamOutcome.reason)
            is SafePublicHttpsTransport.SafeStreamOutcome.TransportError ->
                if (cancelSignal.get()) DownloadResult.Cancelled
                else DownloadResult.Failure("升级包下载网络中断: ${streamOutcome.message}")
            is SafePublicHttpsTransport.SafeStreamOutcome.Success -> streamOutcome.payload
        }
    }

    private fun downloadViaPinnedLoopback(
        urlStr: String,
        existingOffset: Long,
        partFile: File,
        targetFile: File,
        expectedSize: Long,
        expectedSha256Hex: String,
        cancelSignal: AtomicBoolean,
        onProgress: (Long, Long) -> Unit
    ): DownloadResult<File> {
        if (!isSimLoopbackBridgeEligible()) {
            return DownloadResult.Failure("非模拟器环境已硬禁用 127.0.0.1 回环下载通道")
        }
        val pinnedCertBytes = SimLoopbackPinnedTls.decodeCertSha256Hex(simLoopbackCertHexProvider())
            ?: return DownloadResult.Failure("模拟器回环下载缺少有效的 64 位证书 SHA-256 指纹")
        val parsed = runCatching { URL(urlStr) }.getOrNull()
            ?: return DownloadResult.Failure("模拟器下载地址解析失败")

        val conn = try {
            SimLoopbackPinnedTls.openPinnedLoopbackConnection(
                targetUrl = parsed,
                expectedCertSha256Bytes = pinnedCertBytes,
                connectTimeoutMs = 8_000,
                readTimeoutMs = 25_000
            )
        } catch (t: Throwable) {
            return DownloadResult.Failure("模拟器 TLS 连接建立失败: ${t.message}")
        }

        return try {
            conn.requestMethod = "GET"
            conn.setRequestProperty("Connection", "close")
            if (existingOffset > 0L) {
                conn.setRequestProperty("Range", "bytes=$existingOffset-")
            }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            consumeDownloadStreamToPartAndVerify(
                status = status,
                stream = stream,
                requestedOffset = existingOffset,
                partFile = partFile,
                targetFile = targetFile,
                expectedSize = expectedSize,
                expectedSha256Hex = expectedSha256Hex,
                cancelSignal = cancelSignal,
                onProgress = onProgress
            )
        } catch (t: Throwable) {
            if (cancelSignal.get()) DownloadResult.Cancelled
            else DownloadResult.Failure("模拟器回环 TLS 证书校验或下载失败: ${t.message}")
        } finally {
            conn.disconnect()
        }
    }

    private fun consumeDownloadStreamToPartAndVerify(
        status: Int,
        stream: InputStream?,
        requestedOffset: Long,
        partFile: File,
        targetFile: File,
        expectedSize: Long,
        expectedSha256Hex: String,
        cancelSignal: AtomicBoolean,
        onProgress: (Long, Long) -> Unit
    ): DownloadResult<File> {
        if (status == 416) {
            runCatching { partFile.delete() }
            return DownloadResult.Failure("断点续传区间失效 (HTTP 416)，已重置临时分块，请点击重试")
        }
        if (status != 200 && status != 206) {
            return DownloadResult.Failure("下载服务器返回错误状态码 (HTTP $status)")
        }
        val body = stream ?: return DownloadResult.Failure("下载响应流为空")

        val appendResume = status == 206 && requestedOffset > 0L && partFile.isFile && partFile.length() == requestedOffset
        val sha256 = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var totalWritten = if (appendResume) requestedOffset else 0L

        if (appendResume) {
            FileInputStream(partFile).use { existingIn ->
                while (true) {
                    if (cancelSignal.get()) return DownloadResult.Cancelled
                    val n = existingIn.read(buf)
                    if (n <= 0) break
                    sha256.update(buf, 0, n)
                }
            }
        }

        var lastEmittedBytes = totalWritten
        onProgress(totalWritten, expectedSize)

        body.use { input ->
            FileOutputStream(partFile, appendResume).use { fos ->
                while (true) {
                    if (cancelSignal.get()) {
                        runCatching {
                            fos.flush()
                            fos.fd.sync()
                        }
                        return DownloadResult.Cancelled
                    }
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    totalWritten += n
                    if (totalWritten > expectedSize) {
                        runCatching { fos.close() }
                        runCatching { partFile.delete() }
                        return DownloadResult.Failure("下载数据流超出清单声明体积 ($expectedSize 字节)，已中止并清理")
                    }
                    fos.write(buf, 0, n)
                    sha256.update(buf, 0, n)
                    if (totalWritten - lastEmittedBytes >= PROGRESS_EMIT_STEP_BYTES || totalWritten == expectedSize) {
                        lastEmittedBytes = totalWritten
                        onProgress(totalWritten, expectedSize)
                    }
                }
                fos.flush()
                fos.fd.sync()
            }
        }

        if (cancelSignal.get()) return DownloadResult.Cancelled
        if (totalWritten != expectedSize) {
            return DownloadResult.Failure("升级包传输未完整结束（已收 $totalWritten / $expectedSize 字节，支持下次断点续传）")
        }

        val expectedShaBytes = SimLoopbackPinnedTls.decodeCertSha256Hex(expectedSha256Hex)
            ?: return DownloadResult.Failure("清单声明的 SHA-256 格式无效")
        val actualShaBytes = sha256.digest()
        if (!MessageDigest.isEqual(expectedShaBytes, actualShaBytes)) {
            runCatching { partFile.delete() }
            return DownloadResult.Failure("升级包流式 SHA-256 哈希校验未通过，已自动丢弃损坏文件")
        }

        val rustVerifyJson = RustCoreBridge.otaVerifyApkFile(
            partFile.absolutePath,
            expectedSize,
            expectedSha256Hex
        )
        if (!rustVerifyJson.contains("\"ok\":true")) {
            runCatching { partFile.delete() }
            return DownloadResult.Failure("微内核二次完整性校验未通过: $rustVerifyJson")
        }

        if (targetFile.exists()) {
            runCatching { targetFile.delete() }
        }
        if (!partFile.renameTo(targetFile)) {
            partFile.copyTo(targetFile, overwrite = true)
            runCatching { partFile.delete() }
        }
        return DownloadResult.Success(targetFile)
    }

    private fun isUiMainThread(): Boolean =
        runCatching { Looper.getMainLooper() != null && Looper.myLooper() == Looper.getMainLooper() }
            .getOrDefault(false)
}
