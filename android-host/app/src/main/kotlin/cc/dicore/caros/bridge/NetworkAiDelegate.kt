package cc.dicore.caros.bridge

import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * 大模型对话代理、模型列表探测、通用 HTTP 请求与实时联网搜索委托器。
 *
 * - 所有 API 密钥均通过 [RustCoreBridge.getHostLlmCredentials] 在宿主内部按严格同源规则读取，
 *   绝不向前端不可信插件暴露明文密钥，并在错误消息回传前自动脱敏；
 * - 全部出站请求统一收敛至 [SafePublicHttpsTransport]，强制执行 HTTPS 加密、SSRF 私网硬拦截、
 *   双层防 `TTL=0` DNS 重绑定校验与受控重定向凭据保护。
 */
class NetworkAiDelegate(
    private val emitter: HostEventEmitter,
    private val dnsResolver: (String) -> Array<InetAddress> = { host -> InetAddress.getAllByName(host) },
    connectionOpener: (URL) -> HttpURLConnection = { url ->
        url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
    }
) {

    internal val transport = SafePublicHttpsTransport(
        dnsResolver = dnsResolver,
        connectionOpener = connectionOpener
    )

    companion object {
        /** 模型列表响应最大读取字节上限（512 KB，根绝异常超大流引发 OOM）。 */
        const val MAX_MODELS_RESPONSE_BYTES = 512 * 1024
        /** 大模型对话与通用 HTTP 响应最大读取字节上限（1 MB）。 */
        const val MAX_HTTP_RESPONSE_BYTES = 1024 * 1024
        /** 实时搜索摘要响应最大读取字节上限（64 KB）。 */
        const val MAX_SEARCH_RESPONSE_BYTES = 64 * 1024

        /** 校验目标 URL 是否为安全的公网 HTTPS 地址（安全返回 `null`，违规返回中文拦截原因）。 */
        internal fun validateSafePublicHttpUrl(
            urlStr: String,
            resolver: (String) -> Array<InetAddress> = { host -> InetAddress.getAllByName(host) }
        ): String? = SafePublicHttpsTransport.validateSafePublicHttpUrl(urlStr, resolver)

        internal fun isForbiddenPrivateOrLocalAddress(addr: InetAddress): Boolean =
            SafePublicHttpsTransport.isForbiddenPrivateOrLocalAddress(addr)

        /** 提取规范化源标识 `scheme://host:effectivePort` 用于严格的同源密钥隔离判定。 */
        internal fun extractNormalizedOrigin(urlStr: String): String? =
            SafePublicHttpsTransport.extractNormalizedOrigin(urlStr)

        /**
         * 按单个探测端点 URL 严格执行同源校验并单独解析允许携带的 API 密钥：
         * 1. `reset == true` 时绝不附带旧密钥；
         * 2. 目标端点必须具备合法的公网 `https://host:port` 规范化源标识；
         * 3. 用户显式输入 `key` / `api_key` 时，仅当 [expectedTypedOrigin] 为空或与当前端点源严格同源时才携带，异源端点绝不附带；
         * 4. 未输入密钥（如 `payload = "{}"`）时，逐端点分别比对 `stagedUrl` 与已保存 `baseUrl`/`url` 的规范化源，
         *    异源端点一律返回空串 `""`（绝不发送 `Authorization` 头）。
         */
        internal fun resolveScopedApiKeyForEndpoint(
            req: JSONObject,
            cred: JSONObject,
            endpointUrl: String,
            expectedTypedOrigin: String? = null
        ): String {
            if (req.optBoolean("reset", false)) return ""
            val endpointOrigin = extractNormalizedOrigin(endpointUrl) ?: return ""
            if (!endpointOrigin.startsWith("https://")) return ""

            val typedKey = req.optString("api_key", "")
                .ifBlank { req.optString("key", "") }
                .trim()
            if (typedKey.isNotEmpty()) {
                return if (expectedTypedOrigin == null || endpointOrigin == expectedTypedOrigin) {
                    typedKey
                } else {
                    ""
                }
            }

            val stagedUrl = cred.optString("stagedUrl", "").trim()
            val stagedKey = cred.optString("stagedKey", "").trim()
            if (stagedKey.isNotEmpty() && extractNormalizedOrigin(stagedUrl) == endpointOrigin) {
                return stagedKey
            }
            val savedBase = cred.optString("baseUrl", cred.optString("url", "")).trim()
            val savedKey = cred.optString("apiKey", "").trim()
            return if (savedKey.isNotEmpty() && extractNormalizedOrigin(savedBase) == endpointOrigin) {
                savedKey
            } else {
                ""
            }
        }

        internal fun resolveScopedApiKey(
            req: JSONObject,
            cred: JSONObject,
            targetBaseUrl: String
        ): String = resolveScopedApiKeyForEndpoint(
            req = req,
            cred = cred,
            endpointUrl = targetBaseUrl,
            expectedTypedOrigin = null
        )

        internal fun readBoundedUtf8(stream: InputStream?, maxBytes: Int): String =
            SafePublicHttpsTransport.readBoundedUtf8(stream, maxBytes)
    }

    /** 探测当前配置网关支持的模型列表（对应 `CarOSNative.fetchLlmModelsForAsync`）。 */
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
            if (targetBase.contains('?') || targetBase.contains('#') || targetBase.contains('@')) {
                return JSONObject().put("ok", false).put("error", "模型接口基础地址不允许包含 ? 查询参数、# 锚点或 @ 用户凭据")
            }
            val typedRawSecret = req.optString("api_key", "").ifBlank { req.optString("key", "") }.trim()
            val savedRawSecret = cred.optString("apiKey", "").trim()
            val stagedRawSecret = cred.optString("stagedKey", "").trim()
            fun scrubAllSecrets(text: String): String =
                scrubSecret(scrubSecret(scrubSecret(text, typedRawSecret), savedRawSecret), stagedRawSecret)

            val expectedBaseOrigin = extractNormalizedOrigin(targetBase)
            if (expectedBaseOrigin == null || !expectedBaseOrigin.startsWith("https://")) {
                return JSONObject().put("ok", false).put("error", "无效的模型接口地址（仅支持公网 HTTPS）")
            }
            val baseSsrfErr = validateSafePublicHttpUrl(targetBase, dnsResolver)
            if (baseSsrfErr != null) {
                return JSONObject().put("ok", false).put("error", scrubAllSecrets(baseSsrfErr))
            }

            val endpoints = cred.optJSONArray("modelsEndpoints") ?: JSONArray()
            val candidates = mutableListOf<String>()
            if (customUrl.isNotEmpty() || endpoints.length() == 0) {
                candidates.add("$targetBase/models")
                if (!targetBase.endsWith("/v1")) candidates.add("$targetBase/v1/models")
            } else {
                for (i in 0 until endpoints.length()) {
                    val epItem = endpoints.optString(i, "").trim()
                    if (epItem.isNotEmpty()) {
                        candidates.add(epItem)
                    }
                }
                if (candidates.isEmpty()) {
                    return JSONObject().put("ok", false).put("error", "模型探测端点列表为空")
                }
            }

            var lastErr = "无法获取模型列表"
            for (ep in candidates.distinct()) {
                if (ep.contains('?') || ep.contains('#') || ep.contains('@')) {
                    return JSONObject().put("ok", false).put("error", "模型探测端点不允许包含 ? 查询参数、# 锚点或 @ 用户凭据")
                }
                val epOrigin = extractNormalizedOrigin(ep)
                if (epOrigin == null || !epOrigin.startsWith("https://")) {
                    return JSONObject().put("ok", false).put("error", "模型探测端点必须为合法的公网 HTTPS 地址")
                }
                val epSsrfErr = validateSafePublicHttpUrl(ep, dnsResolver)
                if (epSsrfErr != null) {
                    return JSONObject().put("ok", false).put("error", scrubAllSecrets(epSsrfErr))
                }
                val epApiKey = resolveScopedApiKeyForEndpoint(
                    req = req,
                    cred = cred,
                    endpointUrl = ep,
                    expectedTypedOrigin = expectedBaseOrigin
                )
                val outcome = transport.executeText(
                    request = SafePublicHttpsTransport.SafeHttpRequest(
                        url = ep,
                        method = "GET",
                        bearerToken = epApiKey,
                        connectTimeoutMs = 8_000,
                        readTimeoutMs = 10_000,
                        maxRedirects = 2,
                        allowCrossOriginRedirect = false
                    ),
                    maxResponseBytes = MAX_MODELS_RESPONSE_BYTES
                )
                when (outcome) {
                    is SafePublicHttpsTransport.SafeStreamOutcome.Blocked -> {
                        return JSONObject().put("ok", false).put("error", scrubAllSecrets(outcome.reason))
                    }
                    is SafePublicHttpsTransport.SafeStreamOutcome.TransportError -> {
                        lastErr = scrubAllSecrets(outcome.message)
                    }
                    is SafePublicHttpsTransport.SafeStreamOutcome.Success -> {
                        if (outcome.status in 200..299) {
                            val root = JSONObject(outcome.payload)
                            val arr = root.optJSONArray("data") ?: JSONArray()
                            val models = JSONArray()
                            for (i in 0 until arr.length()) {
                                val id = arr.optJSONObject(i)?.optString("id", "").orEmpty()
                                if (id.isNotBlank()) models.put(id)
                            }
                            return JSONObject()
                                .put("ok", true)
                                .put("sourceUrl", outcome.finalUrl)
                                .put("count", models.length())
                                .put("models", models)
                                .put("data", JSONObject().put("models", models).put("sourceUrl", outcome.finalUrl))
                        } else {
                            lastErr = scrubAllSecrets("HTTP ${outcome.status}: ${outcome.payload.take(160)}")
                        }
                    }
                }
            }
            JSONObject().put("ok", false).put("error", lastErr)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "模型探测异常")
        }
    }

    /** 代理执行大模型对话请求（密钥不出宿主，强制校验同源与公网 HTTPS/防 DNS 重绑定，对应 `llmChatForAsync`）。 */
    fun llmChat(reqId: String, bodyJson: String, credOverride: JSONObject? = null) {
        val cred = credOverride ?: runCatching { JSONObject(RustCoreBridge.getHostLlmCredentials()) }.getOrNull()
        val endpoint = cred?.optString("chatEndpoint", "")
            ?.trim()
            .orEmpty()
            .ifEmpty { "https://api.deepseek.com/chat/completions" }

        val endpointOrigin = extractNormalizedOrigin(endpoint)
        val configuredBase = cred?.let { it.optString("baseUrl", it.optString("url", "")) }?.trim().orEmpty()
        if (endpointOrigin != null && configuredBase.isNotEmpty()) {
            val baseOrigin = extractNormalizedOrigin(configuredBase)
            if (baseOrigin == null || baseOrigin != endpointOrigin) {
                emitter.dispatchRpcResult(reqId, ok = false, error = "安全沙箱已拦截大模型对话端点与配置源不一致的异源请求")
                return
            }
        }

        val rawKey = cred?.optString("apiKey", "")?.trim().orEmpty()
        val safeScopedKey = if (endpointOrigin != null && endpointOrigin.startsWith("https://")) rawKey else ""
        if (safeScopedKey.isBlank() && endpointOrigin == "https://api.deepseek.com:443") {
            emitter.dispatchRpcResult(reqId, ok = false, error = "请先在「系统设置 → 语音与 AI」配置大模型 API 密钥")
            return
        }

        val outcome = transport.executeText(
            request = SafePublicHttpsTransport.SafeHttpRequest(
                url = endpoint,
                method = "POST",
                headers = mapOf("Content-Type" to "application/json; charset=utf-8"),
                bearerToken = safeScopedKey,
                bodyBytes = bodyJson.toByteArray(Charsets.UTF_8),
                connectTimeoutMs = 12_000,
                readTimeoutMs = 45_000,
                maxRedirects = 2,
                allowCrossOriginRedirect = false,
                allowPostToGetDowngrade = false
            ),
            maxResponseBytes = MAX_HTTP_RESPONSE_BYTES
        )
        when (outcome) {
            is SafePublicHttpsTransport.SafeStreamOutcome.Blocked -> {
                emitter.dispatchRpcResult(reqId, ok = false, error = scrubSecret(outcome.reason, safeScopedKey))
            }
            is SafePublicHttpsTransport.SafeStreamOutcome.TransportError -> {
                emitter.dispatchRpcResult(reqId, ok = false, error = scrubSecret(outcome.message, safeScopedKey))
            }
            is SafePublicHttpsTransport.SafeStreamOutcome.Success -> {
                val status = outcome.status
                val respText = outcome.payload
                val out = JSONObject().apply {
                    put("reqId", reqId)
                    put("status", status)
                    if (status in 200..299) {
                        put("ok", true)
                        put("data", respText)
                    } else {
                        put("ok", false)
                        put("error", scrubSecret("HTTP $status: ${respText.take(180)}", safeScopedKey))
                    }
                }
                emitter.dispatchEventToJs("rpc.result", out.toString())
            }
        }
    }

    /** 通用宿主 HTTPS 代理（内置 SSRF、防 DNS 重绑定与受控重定向保护，对应 `httpFetchForAsync`）。 */
    fun httpFetch(reqId: String, urlStr: String, method: String, headersJson: String, body: String) {
        val m = method.trim().uppercase(Locale.ROOT).ifEmpty { "GET" }
        val safeHeaders = LinkedHashMap<String, String>()
        runCatching {
            if (headersJson.isNotBlank()) {
                val hdrs = JSONObject(headersJson)
                val keys = hdrs.keys()
                while (keys.hasNext()) {
                    val k = keys.next().trim()
                    if (k.isNotEmpty() && k.lowercase(Locale.ROOT) !in SafePublicHttpsTransport.FORBIDDEN_OVERRIDE_HEADERS) {
                        safeHeaders[k] = hdrs.optString(k, "")
                    }
                }
            }
        }
        val outcome = transport.executeText(
            request = SafePublicHttpsTransport.SafeHttpRequest(
                url = urlStr.trim(),
                method = m,
                headers = safeHeaders,
                bodyBytes = if (body.isNotEmpty() && m != "GET" && m != "HEAD") {
                    body.toByteArray(Charsets.UTF_8)
                } else {
                    null
                },
                connectTimeoutMs = 8_000,
                readTimeoutMs = 12_000,
                maxRedirects = SafePublicHttpsTransport.DEFAULT_MAX_REDIRECTS,
                allowCrossOriginRedirect = true,
                allowPostToGetDowngrade = true
            ),
            maxResponseBytes = MAX_HTTP_RESPONSE_BYTES
        )
        when (outcome) {
            is SafePublicHttpsTransport.SafeStreamOutcome.Blocked -> {
                emitter.dispatchRpcResult(reqId, ok = false, error = outcome.reason)
            }
            is SafePublicHttpsTransport.SafeStreamOutcome.TransportError -> {
                emitter.dispatchRpcResult(reqId, ok = false, error = outcome.message)
            }
            is SafePublicHttpsTransport.SafeStreamOutcome.Success -> {
                val ok = outcome.status in 200..299
                val dataObj = JSONObject()
                    .put("status", outcome.status)
                    .put("ok", ok)
                    .put("body", outcome.payload)
                    .put("text", outcome.payload)
                emitter.dispatchRpcResult(reqId, ok = ok, data = dataObj)
            }
        }
    }

    /** 免密钥实时联网摘要查询（对应 `webSearchForAsync`）。 */
    fun webSearch(reqId: String, query: String) {
        val q = query.trim()
        if (q.isEmpty()) {
            emitter.dispatchRpcResult(reqId, ok = true, data = "")
            return
        }
        if (q.contains("天气") || q.contains("气温")) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val endpoint = "https://wttr.in/$encoded?format=j1&lang=zh"
            val outcome = transport.executeText(
                request = SafePublicHttpsTransport.SafeHttpRequest(
                    url = endpoint,
                    method = "GET",
                    connectTimeoutMs = 4_500,
                    readTimeoutMs = 5_500,
                    maxRedirects = 2,
                    allowCrossOriginRedirect = false
                ),
                maxResponseBytes = MAX_SEARCH_RESPONSE_BYTES
            )
            if (outcome is SafePublicHttpsTransport.SafeStreamOutcome.Success && outcome.status in 200..299) {
                emitter.dispatchRpcResult(reqId, ok = true, data = outcome.payload.take(2_500))
                return
            }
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
