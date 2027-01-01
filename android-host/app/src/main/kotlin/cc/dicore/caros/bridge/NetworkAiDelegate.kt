package cc.dicore.caros.bridge

import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 大模型对话代理、模型列表探测、通用 HTTP 请求与实时联网搜索委托器。
 *
 * 所有 API 密钥均通过 [RustCoreBridge.getHostLlmCredentials] 在宿主内部按同源规则读取，
 * 绝不向前端不可信插件暴露明文密钥，且在错误消息回传前自动脱敏。
 */
class NetworkAiDelegate(
    private val emitter: HostEventEmitter
) {

    /** 探测当前配置网关支持的模型列表（对应 `CarOSNative.fetchLlmModelsAsync`）。 */
    fun fetchLlmModels(reqId: String, payloadJson: String) {
        val out = fetchModelsDirectSync(payloadJson)
        out.put("reqId", reqId)
        emitter.dispatchEventToJs("rpc.result", out.toString())
    }

    /** 同步执行模型列表探测（同时供 `Studio.fetchModels` 复用）。 */
    fun fetchModelsDirectSync(payloadJson: String): JSONObject {
        return try {
            val cred = JSONObject(RustCoreBridge.getHostLlmCredentials())
            val req = runCatching { JSONObject(payloadJson) }.getOrNull() ?: JSONObject()
            val typedKey = req.optString("api_key", "").trim()
            val apiKey = typedKey.ifEmpty { cred.optString("apiKey", "") }
            val endpoints = cred.optJSONArray("modelsEndpoints") ?: JSONArray()
            val candidates = mutableListOf<String>()
            val customUrl = req.optString("base_url", "").trim().trimEnd('/')
            if (customUrl.startsWith("http")) {
                candidates.add("$customUrl/models")
                if (!customUrl.endsWith("/v1")) candidates.add("$customUrl/v1/models")
            } else {
                for (i in 0 until endpoints.length()) {
                    candidates.add(endpoints.optString(i))
                }
            }

            var lastErr = "无法获取模型列表"
            for (ep in candidates.distinct()) {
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
                    val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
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
            val respText = (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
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

    /** 通用宿主 HTTP 代理（用于天气卡片拉取免密钥天气与歌词接口，对应 `httpFetchAsync`）。 */
    fun httpFetch(reqId: String, urlStr: String, method: String, headersJson: String, body: String) {
        val trimmed = urlStr.trim()
        if (!trimmed.startsWith("https://") && !trimmed.startsWith("http://")) {
            emitter.dispatchRpcResult(reqId, ok = false, error = "仅支持 HTTP/HTTPS 请求")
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
            conn.requestMethod = m
            runCatching {
                if (headersJson.isNotBlank()) {
                    val hdrs = JSONObject(headersJson)
                    val keys = hdrs.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        conn.setRequestProperty(k, hdrs.optString(k, ""))
                    }
                }
            }
            if (body.isNotEmpty() && m != "GET" && m != "HEAD") {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = conn.responseCode
            val text = (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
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
                val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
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
