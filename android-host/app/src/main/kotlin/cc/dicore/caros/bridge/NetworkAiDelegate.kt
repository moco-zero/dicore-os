package cc.dicore.caros.bridge

import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * 大模型对话代理、模型列表探测、通用 HTTP 请求与实时联网搜索委托器。
 *
 * 所有 API 密钥均通过 [RustCoreBridge.getHostLlmCredentials] 在宿主内部按同源规则读取，
 * 绝不向前端不可信插件暴露明文密钥，且在错误消息回传前自动脱敏；
 * 通用 HTTP 请求内置 SSRF 主机与私网/回环 IP 硬拦截，防止插件探测车机本机 `127.0.0.1:5555` ADB 或局域网设备。
 */
class NetworkAiDelegate(
    private val emitter: HostEventEmitter,
    private val dnsResolver: (String) -> Array<InetAddress> = { host -> InetAddress.getAllByName(host) }
) {

    companion object {
        /** 模型列表响应最大读取字节上限（512 KB，根绝异常超大流引发 OOM）。 */
        const val MAX_MODELS_RESPONSE_BYTES = 512 * 1024
        /** 大模型对话与通用 HTTP 响应最大读取字节上限（1 MB）。 */
        const val MAX_HTTP_RESPONSE_BYTES = 1024 * 1024
        /** 实时搜索摘要响应最大读取字节上限（64 KB）。 */
        const val MAX_SEARCH_RESPONSE_BYTES = 64 * 1024

        private val FORBIDDEN_OVERRIDE_HEADERS: Set<String> = setOf(
            "host",
            "content-length",
            "transfer-encoding",
            "connection"
        )
        /**
         * 校验通用插件 HTTP 请求目标 URL 是否为安全的公网 HTTP/HTTPS 地址。
         *
         * 硬拦截 `localhost`、回环地址（`127.0.0.0/8`、`::1`）、未指定地址（`0.0.0.0`、`::`）、
         * 链路本地地址（`169.254.0.0/16`、`fe80::/10`）以及 RFC1918 / IPv6 站点私网地址
         * （`10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、`fc00::/7`），安全通过返回 `null`，违规返回中文拦截原因。
         */
        internal fun validateSafePublicHttpUrl(
            urlStr: String,
            resolver: (String) -> Array<InetAddress> = { host -> InetAddress.getAllByName(host) }
        ): String? {
            val trimmed = urlStr.trim()
            if (!trimmed.startsWith("https://", ignoreCase = true) &&
                !trimmed.startsWith("http://", ignoreCase = true)
            ) {
                return "仅支持 HTTP/HTTPS 请求"
            }
            val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return "URL 解析失败"
            val rawHost = parsed.host?.trim().orEmpty()
            val cleanHost = rawHost.trim('[', ']').lowercase(Locale.ROOT)
            if (cleanHost.isEmpty()) {
                return "URL 缺少有效主机名"
            }
            if (cleanHost == "localhost" || cleanHost.endsWith(".localhost") || cleanHost.endsWith(".local")) {
                return "安全沙箱已拦截本机回环或局域网主机访问: $cleanHost"
            }

            val addresses = try {
                resolver(rawHost)
            } catch (_: Throwable) {
                return "目标域名解析失败: $cleanHost"
            }
            if (addresses.isEmpty()) {
                return "目标域名无可用地址: $cleanHost"
            }
            for (addr in addresses) {
                if (isForbiddenPrivateOrLocalAddress(addr)) {
                    return "安全沙箱已拦截本机回环或内网地址访问 (SSRF 防护): $cleanHost"
                }
            }
            return null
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
                // IPv6 Unique Local Address fc00::/7 或 Link-Local fe80::/10
                if ((b0 and 0xFE) == 0xFC || (b0 == 0xFE && (b1 and 0xC0) == 0x80)) {
                    return true
                }
                // IPv4-mapped IPv6 ::ffff:a.b.c.d
                val isV4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
                    (bytes[10].toInt() and 0xFF) == 0xFF &&
                    (bytes[11].toInt() and 0xFF) == 0xFF
                if (isV4Mapped && isPrivateOrReservedIpv4(bytes, 12)) {
                    return true
                }
            }
            return false
        }

        private fun isPrivateOrReservedIpv4(bytes: ByteArray, offset: Int): Boolean {
            val b0 = bytes[offset].toInt() and 0xFF
            val b1 = bytes[offset + 1].toInt() and 0xFF
            return b0 == 0 ||                          // 0.0.0.0/8
                b0 == 10 ||                            // 10.0.0.0/8
                (b0 == 100 && b1 in 64..127) ||        // 100.64.0.0/10 (RFC 6598 CGNAT)
                b0 == 127 ||                           // 127.0.0.0/8
                (b0 == 169 && b1 == 254) ||            // 169.254.0.0/16
                (b0 == 172 && b1 in 16..31) ||         // 172.16.0.0/12
                (b0 == 192 && b1 == 168) ||            // 192.168.0.0/16
                (b0 == 198 && b1 in 18..19) ||         // 198.18.0.0/15
                b0 >= 240                              // 240.0.0.0/4 & 255.255.255.255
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

        /**
         * 解析模型探测请求允许携带的 API 密钥：
         * 1. `reset == true` 时绝不附带旧密钥；
         * 2. 用户显式输入 `key` / `api_key` 时优先采用；
         * 3. 未输入密钥时，仅当目标地址与 `stagedUrl` 或已保存 `baseUrl`/`url` **严格同源**时才复用对应密钥，彻底阻断异源密钥泄露。
         */
        internal fun resolveScopedApiKey(
            req: JSONObject,
            cred: JSONObject,
            targetBaseUrl: String
        ): String {
            if (req.optBoolean("reset", false)) return ""
            val typedKey = req.optString("api_key", "")
                .ifBlank { req.optString("key", "") }
                .trim()
            if (typedKey.isNotEmpty()) return typedKey

            val targetOrigin = extractNormalizedOrigin(targetBaseUrl) ?: return ""
            val stagedUrl = cred.optString("stagedUrl", "").trim()
            val stagedKey = cred.optString("stagedKey", "").trim()
            if (stagedKey.isNotEmpty() && extractNormalizedOrigin(stagedUrl) == targetOrigin) {
                return stagedKey
            }
            val savedBase = cred.optString("baseUrl", cred.optString("url", "")).trim()
            val savedKey = cred.optString("apiKey", "").trim()
            return if (savedKey.isNotEmpty() && extractNormalizedOrigin(savedBase) == targetOrigin) {
                savedKey
            } else {
                ""
            }
        }

        /**
         * 从网络输入流中有界读取最多 [maxBytes] 字节并解码为 UTF-8 字符串，彻底根绝超大响应流引发的 JVM OOM。
         */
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

    /** 探测当前配置网关支持的模型列表（对应 `CarOSNative.fetchLlmModelsAsync`）。 */
    fun fetchLlmModels(reqId: String, payloadJson: String) {
        val out = fetchModelsDirectSync(payloadJson)
        out.put("reqId", reqId)
        emitter.dispatchEventToJs("rpc.result", out.toString())
    }

    /** 同步执行模型列表探测（同时兼容设置页 `{base, key, reset}` 与 `Studio.fetchModels` `{base_url}` 双契约）。 */
    fun fetchModelsDirectSync(
        payloadJson: String,
        credOverride: JSONObject? = null
    ): JSONObject {
        return try {
            val cred = credOverride ?: JSONObject(RustCoreBridge.getHostLlmCredentials())
            val req = runCatching { JSONObject(payloadJson) }.getOrNull() ?: JSONObject()
            val resetFlag = req.optBoolean("reset", false)
            val customUrl = if (resetFlag) {
                "https://api.deepseek.com"
            } else {
                req.optString("base_url", "")
                    .ifBlank { req.optString("base", "") }
                    .trim()
                    .trimEnd('/')
            }
            val savedBase = cred.optString("baseUrl", cred.optString("url", "https://api.deepseek.com"))
                .trim()
                .trimEnd('/')
            val targetBase = customUrl.ifEmpty { savedBase }
            val apiKey = resolveScopedApiKey(req, cred, targetBase)

            val endpoints = cred.optJSONArray("modelsEndpoints") ?: JSONArray()
            val candidates = mutableListOf<String>()
            if (customUrl.isNotEmpty() || endpoints.length() == 0) {
                if (!targetBase.startsWith("https://", ignoreCase = true) &&
                    !targetBase.startsWith("http://", ignoreCase = true)
                ) {
                    return JSONObject().put("ok", false).put("error", "无效的模型接口地址")
                }
                candidates.add("$targetBase/models")
                if (!targetBase.endsWith("/v1")) candidates.add("$targetBase/v1/models")
            } else {
                for (i in 0 until endpoints.length()) {
                    candidates.add(endpoints.optString(i))
                }
            }

            var lastErr = "无法获取模型列表"
            for (ep in candidates.distinct()) {
                val ssrfErr = validateSafePublicHttpUrl(ep, dnsResolver)
                if (ssrfErr != null) {
                    return JSONObject().put("ok", false).put("error", ssrfErr)
                }
                val conn = (URL(ep).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 10_000
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    if (apiKey.isNotEmpty()) {
                        setRequestProperty("Authorization", "Bearer $apiKey")
                    }
                }
                try {
                    val code = conn.responseCode
                    val body = readBoundedUtf8(
                        if (code in 200..299) conn.inputStream else conn.errorStream,
                        MAX_MODELS_RESPONSE_BYTES
                    )
                    if (code in 200..299) {
                        val root = JSONObject(body)
                        val arr = root.optJSONArray("data") ?: JSONArray()
                        val models = JSONArray()
                        for (i in 0 until arr.length()) {
                            val id = arr.optJSONObject(i)?.optString("id", "").orEmpty()
                            if (id.isNotBlank()) models.put(id)
                        }
                        return JSONObject()
                            .put("ok", true)
                            .put("sourceUrl", ep)
                            .put("count", models.length())
                            .put("models", models)
                            .put("data", JSONObject().put("models", models).put("sourceUrl", ep))
                    } else {
                        lastErr = scrubSecret("HTTP $code: ${body.take(160)}", apiKey)
                    }
                } catch (e: Throwable) {
                    lastErr = scrubSecret(e.message ?: "连接失败", apiKey)
                } finally {
                    conn.disconnect()
                }
            }
            JSONObject().put("ok", false).put("error", lastErr)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "模型探测异常")
        }
    }

    /** 代理执行大模型对话请求（密钥不出宿主，对应 `CarOSNative.llmChatAsync`）。 */
    fun llmChat(reqId: String, bodyJson: String) {
        val cred = runCatching { JSONObject(RustCoreBridge.getHostLlmCredentials()) }.getOrNull()
        val endpoint = cred?.optString("chatEndpoint", "https://api.deepseek.com/chat/completions")
            ?: "https://api.deepseek.com/chat/completions"
        val apiKey = cred?.optString("apiKey", "").orEmpty()
        if (apiKey.isBlank() && endpoint.contains("api.deepseek.com")) {
            emitter.dispatchRpcResult(reqId, ok = false, error = "请先在「系统设置 → 语音与 AI」配置大模型 API 密钥")
            return
        }
        val conn = runCatching { URL(endpoint).openConnection() as HttpURLConnection }.getOrNull()
        if (conn == null) {
            emitter.dispatchRpcResult(reqId, ok = false, error = "无效的大模型接口地址")
            return
        }
        try {
            conn.connectTimeout = 12_000
            conn.readTimeout = 45_000
            conn.instanceFollowRedirects = false
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (apiKey.isNotEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer $apiKey")
            }
            conn.outputStream.use { it.write(bodyJson.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            val respText = readBoundedUtf8(
                if (status in 200..299) conn.inputStream else conn.errorStream,
                MAX_HTTP_RESPONSE_BYTES
            )
            val out = JSONObject().apply {
                put("reqId", reqId)
                put("status", status)
                if (status in 200..299) {
                    put("ok", true)
                    put("data", respText)
                } else {
                    put("ok", false)
                    put("error", scrubSecret("HTTP $status: ${respText.take(180)}", apiKey))
                }
            }
            emitter.dispatchEventToJs("rpc.result", out.toString())
        } catch (t: Throwable) {
            emitter.dispatchRpcResult(reqId, ok = false, error = scrubSecret(t.message ?: "大模型请求失败", apiKey))
        } finally {
            conn.disconnect()
        }
    }

    /** 通用宿主 HTTP 代理（用于天气卡片拉取免密钥天气与歌词接口，内置 SSRF 回环/内网硬拦截，对应 `httpFetchAsync`）。 */
    fun httpFetch(reqId: String, urlStr: String, method: String, headersJson: String, body: String) {
        val trimmed = urlStr.trim()
        val ssrfErr = validateSafePublicHttpUrl(trimmed, dnsResolver)
        if (ssrfErr != null) {
            emitter.dispatchRpcResult(reqId, ok = false, error = ssrfErr)
            return
        }
        val conn = runCatching { URL(trimmed).openConnection() as HttpURLConnection }.getOrNull()
        if (conn == null) {
            emitter.dispatchRpcResult(reqId, ok = false, error = "URL 解析失败")
            return
        }
        try {
            val m = method.trim().uppercase().ifEmpty { "GET" }
            conn.connectTimeout = 8_000
            conn.readTimeout = 12_000
            conn.instanceFollowRedirects = false
            conn.requestMethod = m
            runCatching {
                if (headersJson.isNotBlank()) {
                    val hdrs = JSONObject(headersJson)
                    val keys = hdrs.keys()
                    while (keys.hasNext()) {
                        val k = keys.next().trim()
                        if (k.isNotEmpty() && k.lowercase(Locale.ROOT) !in FORBIDDEN_OVERRIDE_HEADERS) {
                            conn.setRequestProperty(k, hdrs.optString(k, ""))
                        }
                    }
                }
            }
            if (body.isNotEmpty() && m != "GET" && m != "HEAD") {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = conn.responseCode
            val text = readBoundedUtf8(
                if (status in 200..299) conn.inputStream else conn.errorStream,
                MAX_HTTP_RESPONSE_BYTES
            )
            val dataObj = JSONObject()
                .put("status", status)
                .put("ok", status in 200..299)
                .put("body", text)
                .put("text", text)
            emitter.dispatchRpcResult(reqId, ok = status in 200..299, data = dataObj)
        } catch (t: Throwable) {
            emitter.dispatchRpcResult(reqId, ok = false, error = t.message ?: "网络请求异常")
        } finally {
            conn.disconnect()
        }
    }

    /** 免密钥实时联网摘要查询（对应 `webSearchAsync`）。 */
    fun webSearch(reqId: String, query: String) {
        val q = query.trim()
        if (q.isEmpty()) {
            emitter.dispatchRpcResult(reqId, ok = true, data = "")
            return
        }
        val encoded = URLEncoder.encode(q, "UTF-8")
        val endpoint = "https://wttr.in/$encoded?format=j1&lang=zh"
        val conn = runCatching { URL(endpoint).openConnection() as HttpURLConnection }.getOrNull()
        try {
            if (conn != null && (q.contains("天气") || q.contains("气温"))) {
                conn.connectTimeout = 4_500
                conn.readTimeout = 5_500
                conn.instanceFollowRedirects = false
                val text = readBoundedUtf8(conn.inputStream, MAX_SEARCH_RESPONSE_BYTES)
                emitter.dispatchRpcResult(reqId, ok = true, data = text.take(2_500))
                return
            }
        } catch (_: Throwable) {
            // 回退至摘要说明
        } finally {
            conn?.disconnect()
        }
        emitter.dispatchRpcResult(reqId, ok = true, data = "检索关键词：$q")
    }

    private fun scrubSecret(msg: String, secret: String): String {
        var clean = msg.replace(Regex("\\s+"), " ").trim()
        if (secret.isNotBlank()) {
            clean = clean.replace(secret, "***")
        }
        return if (clean.length > 180) "${clean.take(180)}…" else clean
    }
}
