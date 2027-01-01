package cc.dicore.caros.bridge

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/**
 * 宿主公网 HTTPS 安全传输层（零明文 HTTP、SSRF 私网硬拦截、套接字 IP 固定防 DNS 重绑定与受控重定向执行器）。
 *
 * 安全保证：
 * 1. 严格对齐 `AndroidManifest.xml` `usesCleartextTraffic="false"`，拒绝一切 `http://` 明文请求或明文降级跳转；
 * 2. 预解析并拦截 `localhost`、回环、未指定地址、链路本地、CGNAT、RFC1918 私网、IPv6 ULA/Link-Local、
 *    IPv4-compatible IPv6（`::/96`）、IPv4-mapped IPv6（`::ffff:a.b.c.d`）、NAT64（`64:ff9b::/96` 与 RFC 8215 `64:ff9b:1::/48`）、
 *    6to4（`2002::/16`）与 Teredo（`2001:0000::/32`）内网映射地址；
 * 3. 连接期执行双层防 `TTL=0` DNS 重绑定校验：发起 I/O 前复核域名解析与预验证公网 IP 集合一致，
 *    并在 [PinnedPublicIpSslSocketFactory] 底层 TLS 握手前核验真实 TCP 远端 `InetAddress`，违例立即关闭套接字；
 * 4. 强制 `instanceFollowRedirects = false`，手工接管 `301/302/303/307/308` 每一跳目标校验，
 *    硬拦截重定向至私网/明文地址及携带密钥的跨域重定向，跨域普通请求自动剥离敏感认证头。
 */
class SafePublicHttpsTransport(
    val dnsResolver: (String) -> Array<InetAddress> = { host -> InetAddress.getAllByName(host) },
    private val connectionOpener: (URL) -> HttpURLConnection = { url ->
        url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
    }
) {

    /** 单次受控 HTTPS 请求参数契约。 */
    data class SafeHttpRequest(
        val url: String,
        val method: String = "GET",
        val headers: Map<String, String> = emptyMap(),
        val bearerToken: String = "",
        val bodyBytes: ByteArray? = null,
        val connectTimeoutMs: Int = 8_000,
        val readTimeoutMs: Int = 12_000,
        val maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
        val allowCrossOriginRedirect: Boolean = false,
        val allowPostToGetDowngrade: Boolean = true
    )

    /** 受控流式请求结果。 */
    sealed class SafeStreamOutcome<out T> {
        data class Success<T>(val finalUrl: String, val status: Int, val payload: T) : SafeStreamOutcome<T>()
        data class Blocked(val reason: String) : SafeStreamOutcome<Nothing>()
        data class TransportError(val message: String) : SafeStreamOutcome<Nothing>()
    }

    internal data class ValidatedHttpsTarget(
        val url: URL,
        val rawHost: String,
        val cleanHost: String,
        val pinnedAddresses: List<InetAddress>
    )

    internal sealed class TargetValidation {
        data class Allowed(val target: ValidatedHttpsTarget) : TargetValidation()
        data class Blocked(val reason: String) : TargetValidation()
    }

    /** 执行受控公网 HTTPS 文本请求并按 [maxResponseBytes] 有界解码 UTF-8 响应。 */
    fun executeText(request: SafeHttpRequest, maxResponseBytes: Int): SafeStreamOutcome<String> =
        executeWithStream(request) { _, _, stream ->
            readBoundedUtf8(stream, maxResponseBytes)
        }

    /** 执行受控公网 HTTPS 流式请求（用于大模型/HTTP 文本读取及远程插件 ZIP 二进制有界解压）。 */
    fun <T> executeWithStream(
        request: SafeHttpRequest,
        reader: (finalUrl: String, status: Int, stream: InputStream?) -> T
    ): SafeStreamOutcome<T> {
        var currentUrl = request.url.trim()
        var activeMethod = request.method.trim().uppercase(Locale.ROOT).ifEmpty { "GET" }
        var activeHeaders = LinkedHashMap(request.headers)
        var activeBearer = request.bearerToken.trim()
        var activeBody = request.bodyBytes

        for (hop in 0..request.maxRedirects.coerceAtLeast(0)) {
            val target = when (val checked = validateAndResolveTarget(currentUrl, dnsResolver)) {
                is TargetValidation.Blocked -> return SafeStreamOutcome.Blocked(checked.reason)
                is TargetValidation.Allowed -> checked.target
            }
            val conn = runCatching { connectionOpener(target.url) }.getOrNull()
                ?: return SafeStreamOutcome.Blocked("URL 连接初始化失败")
            try {
                conn.connectTimeout = request.connectTimeoutMs
                conn.readTimeout = request.readTimeoutMs
                conn.instanceFollowRedirects = false
                conn.requestMethod = activeMethod
                if (conn is HttpsURLConnection) {
                    conn.sslSocketFactory = PinnedPublicIpSslSocketFactory(
                        delegate = HttpsURLConnection.getDefaultSSLSocketFactory(),
                        pinnedAddresses = target.pinnedAddresses,
                        connectTimeoutMs = request.connectTimeoutMs
                    )
                    conn.hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
                }
                for ((rawKey, rawVal) in activeHeaders) {
                    val k = rawKey.trim()
                    if (k.isNotEmpty() && k.lowercase(Locale.ROOT) !in FORBIDDEN_OVERRIDE_HEADERS) {
                        conn.setRequestProperty(k, rawVal)
                    }
                }
                if (activeBearer.isNotEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer $activeBearer")
                }

                // 连接触发前二次核验 DNS 解析集合，阻断 TTL=0 TOCTOU 域名重绑定攻击
                val rebindErr = verifyDnsPinBeforeConnect(target, dnsResolver)
                if (rebindErr != null) {
                    return SafeStreamOutcome.Blocked(rebindErr)
                }

                if (activeBody != null && activeBody.isNotEmpty() && activeMethod != "GET" && activeMethod != "HEAD") {
                    conn.doOutput = true
                    conn.outputStream.use { it.write(activeBody) }
                }
                val status = conn.responseCode
                if (status in REDIRECT_STATUS_CODES) {
                    val location = conn.getHeaderField("Location")?.trim().orEmpty()
                    if (location.isEmpty()) {
                        return SafeStreamOutcome.Blocked("安全沙箱已拦截缺少 Location 的 HTTP 重定向 (HTTP $status)")
                    }
                    val nextUrl = runCatching { URL(target.url, location).toString() }.getOrNull()
                        ?: return SafeStreamOutcome.Blocked("重定向目标 URL 解析失败")
                    val nextValidation = validateAndResolveTarget(nextUrl, dnsResolver)
                    if (nextValidation is TargetValidation.Blocked) {
                        return SafeStreamOutcome.Blocked("安全沙箱已拦截不安全的重定向目标: ${nextValidation.reason}")
                    }
                    val sameOrigin = extractNormalizedOrigin(currentUrl) == extractNormalizedOrigin(nextUrl)
                    val hasSensitiveAuth = activeBearer.isNotEmpty() || activeHeaders.keys.any {
                        it.lowercase(Locale.ROOT) in SENSITIVE_CROSS_ORIGIN_HEADERS
                    }
                    if (!sameOrigin && activeBearer.isNotEmpty()) {
                        return SafeStreamOutcome.Blocked("安全沙箱已拦截携带密钥的跨域重定向，防止 API 密钥泄露")
                    }
                    if (!sameOrigin && !request.allowCrossOriginRedirect) {
                        return SafeStreamOutcome.Blocked("安全沙箱已拦截跨域 HTTP 重定向")
                    }
                    if (hop >= request.maxRedirects) {
                        return SafeStreamOutcome.Blocked("安全沙箱已拦截超过上限 (${request.maxRedirects} 次) 的重定向链")
                    }
                    if (!sameOrigin && hasSensitiveAuth) {
                        val cleaned = LinkedHashMap<String, String>()
                        for ((hk, hv) in activeHeaders) {
                            if (hk.lowercase(Locale.ROOT) !in SENSITIVE_CROSS_ORIGIN_HEADERS) {
                                cleaned[hk] = hv
                            }
                        }
                        activeHeaders = cleaned
                    }
                    if (status == 303 || ((status == 301 || status == 302) && activeMethod == "POST")) {
                        if (!request.allowPostToGetDowngrade && activeMethod == "POST") {
                            return SafeStreamOutcome.Blocked("安全沙箱已拦截 POST 接口降级为 GET 的重定向 (HTTP $status)")
                        }
                        activeMethod = "GET"
                        activeBody = null
                    }
                    currentUrl = nextUrl
                    continue
                }

                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val result = reader(currentUrl, status, stream)
                return SafeStreamOutcome.Success(finalUrl = currentUrl, status = status, payload = result)
            } catch (sec: SecurityException) {
                return SafeStreamOutcome.Blocked(sec.message ?: "安全沙箱已阻断异常连接")
            } catch (t: Throwable) {
                return SafeStreamOutcome.TransportError(t.message ?: "网络传输异常")
            } finally {
                conn.disconnect()
            }
        }
        return SafeStreamOutcome.Blocked("安全沙箱已中止异常重定向请求")
    }

    companion object {
        const val DEFAULT_MAX_REDIRECTS = 3
        private val REDIRECT_STATUS_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)
        internal val FORBIDDEN_OVERRIDE_HEADERS: Set<String> = setOf(
            "host",
            "content-length",
            "transfer-encoding",
            "connection"
        )
        private val SENSITIVE_CROSS_ORIGIN_HEADERS: Set<String> = setOf(
            "authorization",
            "proxy-authorization",
            "cookie"
        )

        /** 校验目标 URL 是否为安全的公网 HTTPS 地址（安全返回 `null`，违规返回中文拦截原因）。 */
        internal fun validateSafePublicHttpUrl(
            urlStr: String,
            resolver: (String) -> Array<InetAddress> = { host -> InetAddress.getAllByName(host) }
        ): String? = when (val res = validateAndResolveTarget(urlStr, resolver)) {
            is TargetValidation.Allowed -> null
            is TargetValidation.Blocked -> res.reason
        }

        internal fun validateAndResolveTarget(
            urlStr: String,
            resolver: (String) -> Array<InetAddress>
        ): TargetValidation {
            val trimmed = urlStr.trim()
            if (!trimmed.startsWith("https://", ignoreCase = true) &&
                !trimmed.startsWith("http://", ignoreCase = true)
            ) {
                return TargetValidation.Blocked("仅支持 HTTPS 加密请求")
            }
            val parsed = runCatching { URL(trimmed) }.getOrNull()
                ?: return TargetValidation.Blocked("URL 解析失败")
            if (!parsed.userInfo.isNullOrEmpty()) {
                return TargetValidation.Blocked("安全沙箱禁止 URL 携带用户信息 (@)")
            }
            val rawHost = parsed.host?.trim().orEmpty()
            val cleanHost = rawHost.trim('[', ']').lowercase(Locale.ROOT)
            if (cleanHost.isEmpty()) {
                return TargetValidation.Blocked("URL 缺少有效主机名")
            }
            if (cleanHost == "localhost" || cleanHost.endsWith(".localhost") || cleanHost.endsWith(".local")) {
                return TargetValidation.Blocked("安全沙箱已拦截本机回环或局域网主机访问: $cleanHost")
            }
            val effectivePort = if (parsed.port != -1) parsed.port else parsed.defaultPort
            if (effectivePort !in 1..65535) {
                return TargetValidation.Blocked("URL 端口号非法")
            }

            val addresses = try {
                resolver(rawHost)
            } catch (_: Throwable) {
                return TargetValidation.Blocked("目标域名解析失败: $cleanHost")
            }
            if (addresses.isEmpty()) {
                return TargetValidation.Blocked("目标域名无可用地址: $cleanHost")
            }
            for (addr in addresses) {
                if (isForbiddenPrivateOrLocalAddress(addr)) {
                    return TargetValidation.Blocked("安全沙箱已拦截本机回环或内网地址访问 (SSRF 防护): $cleanHost")
                }
            }
            if (!parsed.protocol.equals("https", ignoreCase = true)) {
                return TargetValidation.Blocked("安全沙箱已禁用明文 HTTP 流量，仅允许 HTTPS 加密请求: $cleanHost")
            }
            return TargetValidation.Allowed(
                ValidatedHttpsTarget(
                    url = parsed,
                    rawHost = rawHost,
                    cleanHost = cleanHost,
                    pinnedAddresses = addresses.toList()
                )
            )
        }

        private fun verifyDnsPinBeforeConnect(
            target: ValidatedHttpsTarget,
            resolver: (String) -> Array<InetAddress>
        ): String? {
            val live = try {
                resolver(target.rawHost)
            } catch (_: Throwable) {
                return "连接期域名复核解析失败: ${target.cleanHost}"
            }
            if (live.isEmpty()) {
                return "连接期域名无可用公网地址: ${target.cleanHost}"
            }
            for (addr in live) {
                if (isForbiddenPrivateOrLocalAddress(addr)) {
                    return "安全沙箱已阻断 DNS 重绑定至本机回环或内网地址: ${target.cleanHost}"
                }
            }
            val hasPinnedOverlap = live.any { cur ->
                target.pinnedAddresses.any { pin -> pin.address.contentEquals(cur.address) }
            }
            return if (hasPinnedOverlap) {
                null
            } else {
                "安全沙箱检测到 TTL=0 DNS 地址漂移重绑定并已阻断连接: ${target.cleanHost}"
            }
        }

        internal fun isForbiddenPrivateOrLocalAddress(addr: InetAddress): Boolean {
            if (addr.isLoopbackAddress ||
                addr.isAnyLocalAddress ||
                addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress ||
                addr.isMulticastAddress
            ) {
                return true
            }
            val bytes = addr.address ?: return true
            if (bytes.size == 4) {
                return isPrivateOrReservedIpv4(bytes, 0)
            }
            if (bytes.size == 16) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                val b2 = bytes[2].toInt() and 0xFF
                val b3 = bytes[3].toInt() and 0xFF
                if ((b0 and 0xFE) == 0xFC || (b0 == 0xFE && (b1 and 0xC0) == 0x80)) {
                    return true
                }
                // 6to4 隧道前缀 (2002::/16)：bytes[2..5] 直接承载 32 位 IPv4 地址
                if (b0 == 0x20 && b1 == 0x02 && isPrivateOrReservedIpv4(bytes, 2)) {
                    return true
                }
                // Teredo 隧道前缀 (2001:0000::/32)：bytes[12..15] 按位取反后为真实客户端 IPv4 地址
                if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) {
                    val teredoClientIpv4 = ByteArray(4) { idx ->
                        (bytes[12 + idx].toInt().inv() and 0xFF).toByte()
                    }
                    if (isPrivateOrReservedIpv4(teredoClientIpv4, 0)) {
                        return true
                    }
                }
                // 已废弃 IPv4-compatible IPv6 (::/96)：前 12 字节全 0，校验 bytes[12..15] 内嵌回环/私网 IPv4
                val isV4Compatible = (0 until 12).all { bytes[it].toInt() == 0 }
                if (isV4Compatible && isPrivateOrReservedIpv4(bytes, 12)) {
                    return true
                }
                val isV4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
                    (bytes[10].toInt() and 0xFF) == 0xFF &&
                    (bytes[11].toInt() and 0xFF) == 0xFF
                if (isV4Mapped && isPrivateOrReservedIpv4(bytes, 12)) {
                    return true
                }
                // RFC 8215 本地专用 NAT64 前缀 (64:ff9b:1::/48)：非全球路由地址段，一律按内网映射拦截
                val isNat64LocalUse = b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B &&
                    (bytes[4].toInt() and 0xFF) == 0x00 && (bytes[5].toInt() and 0xFF) == 0x01
                if (isNat64LocalUse) {
                    return true
                }
                val isNat64WellKnown = (bytes[0].toInt() and 0xFF) == 0x00 &&
                    (bytes[1].toInt() and 0xFF) == 0x64 &&
                    (bytes[2].toInt() and 0xFF) == 0xFF &&
                    (bytes[3].toInt() and 0xFF) == 0x9B &&
                    (4 until 12).all { bytes[it].toInt() == 0 }
                if (isNat64WellKnown && isPrivateOrReservedIpv4(bytes, 12)) {
                    return true
                }
            }
            return false
        }

        private fun isPrivateOrReservedIpv4(bytes: ByteArray, offset: Int): Boolean {
            val b0 = bytes[offset].toInt() and 0xFF
            val b1 = bytes[offset + 1].toInt() and 0xFF
            return b0 == 0 ||
                b0 == 10 ||
                (b0 == 100 && b1 in 64..127) ||
                b0 == 127 ||
                (b0 == 169 && b1 == 254) ||
                (b0 == 172 && b1 in 16..31) ||
                (b0 == 192 && b1 == 0) ||
                (b0 == 192 && b1 == 168) ||
                (b0 == 198 && b1 in 18..19) ||
                b0 >= 224
        }

        /** 提取规范化源标识 `scheme://host:effectivePort` 用于严格的同源密钥隔离判定。 */
        internal fun extractNormalizedOrigin(urlStr: String): String? {
            val trimmed = urlStr.trim()
            if (trimmed.isEmpty()) return null
            val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return null
            val scheme = parsed.protocol?.lowercase(Locale.ROOT).orEmpty()
            if (scheme != "https" && scheme != "http") return null
            val host = parsed.host?.trim()?.trim('[', ']')?.lowercase(Locale.ROOT).orEmpty()
            if (host.isEmpty()) return null
            val port = when {
                parsed.port > 0 -> parsed.port
                parsed.defaultPort > 0 -> parsed.defaultPort
                scheme == "https" -> 443
                else -> 80
            }
            return "$scheme://$host:$port"
        }

        /** 从输入流中有界读取最多 [maxBytes] 字节并解码为 UTF-8 字符串，杜绝超大流 OOM。 */
        internal fun readBoundedUtf8(stream: InputStream?, maxBytes: Int): String {
            if (stream == null || maxBytes <= 0) return ""
            return stream.use { input ->
                val baos = ByteArrayOutputStream(minOf(maxBytes, 8 * 1024))
                val buf = ByteArray(4 * 1024)
                var remaining = maxBytes
                while (remaining > 0) {
                    val n = input.read(buf, 0, minOf(buf.size, remaining))
                    if (n < 0) break
                    if (n == 0) continue
                    baos.write(buf, 0, n)
                    remaining -= n
                }
                baos.toByteArray().toString(Charsets.UTF_8)
            }
        }
    }
}
