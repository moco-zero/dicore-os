package cc.dicore.caros.security

import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.NetworkAiDelegate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * L3 专项安全回归测试（P2-3）：
 * 1. `fetchModelsDirectSync` 对自定义 `base_url` 执行前置 `validateSafePublicHttpUrl` SSRF / 明文 HTTP / 参数注入硬拦截；
 * 2. 自定义异源 `base_url`（跨域名、跨端口、重置态）绝不携带已保存的 `Bearer` API 密钥，同源及同源 `stagedKey` 正常携带；
 * 3. `AndroidManifest.xml` 与 `res/xml/network_security_config.xml` 双重锁定 `cleartextTrafficPermitted="false"`。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class FetchModelsOriginAndCleartextPolicyTest {

    private object NoopEmitter : HostEventEmitter {
        override fun dispatchEventToJs(type: String, payloadJson: String) {}
        override fun showToast(message: String) {}
        override fun updateMapHoleCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {}
        override fun updateMapPassThrough(enabled: Boolean) {}
        override fun updateImmersiveNavHidden(hidden: Boolean) {}
        override fun performSystemNav(action: String) {}
        override fun openStudioWindow() {}
        override fun syncStudioTheme(themeJson: String) {}
        override fun rebootHostApp() {}
    }

    private class CapturingGetConnection(
        url: URL,
        private val status: Int,
        private val bodyBytes: ByteArray,
        private val ioCounter: AtomicInteger
    ) : HttpURLConnection(url) {
        val requestHeaders = LinkedHashMap<String, String>()

        override fun setRequestProperty(key: String?, value: String?) {
            if (key != null && value != null) {
                requestHeaders[key] = value
            }
        }

        override fun getResponseCode(): Int {
            ioCounter.incrementAndGet()
            return status
        }

        override fun getInputStream(): InputStream = ByteArrayInputStream(bodyBytes)
        override fun getErrorStream(): InputStream = ByteArrayInputStream(bodyBytes)
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun connect() {
            ioCounter.incrementAndGet()
        }
    }

    private val publicIp1: InetAddress =
        InetAddress.getByAddress("api.deepseek.com", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
    private val publicIp2: InetAddress =
        InetAddress.getByAddress("other-llm.example", byteArrayOf(93, 184.toByte(), 216.toByte(), 35))

    private fun resolveHostFile(relFromMain: String): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(
            File(cwd, "src/main/$relFromMain"),
            File(cwd, "app/src/main/$relFromMain"),
            File(cwd, "android-host/app/src/main/$relFromMain")
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("未找到宿主资源文件: $relFromMain (cwd=${cwd.absolutePath})")
    }

    @Test
    fun testFetchModelsDirectSyncBlocksSsrfCleartextAndQueryInjectionBeforeOpeningSocket() {
        val ioCount = AtomicInteger(0)
        val delegate = NetworkAiDelegate(
            emitter = NoopEmitter,
            dnsResolver = { host ->
                when (host.trim('[', ']').lowercase()) {
                    "127.0.0.1" -> arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                    "192.168.43.1" -> arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 43, 1)))
                    "10.0.0.2" -> arrayOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2)))
                    "172.16.5.9" -> arrayOf(InetAddress.getByAddress(byteArrayOf(172.toByte(), 16, 5, 9)))
                    "169.254.169.254" -> arrayOf(
                        InetAddress.getByAddress(byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()))
                    )
                    "::1" -> arrayOf(InetAddress.getByName("::1"))
                    "rebind-lan.example" -> arrayOf(
                        InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 254.toByte()))
                    )
                    else -> arrayOf(publicIp1)
                }
            },
            connectionOpener = { url ->
                CapturingGetConnection(
                    url = url,
                    status = 200,
                    bodyBytes = """{"data":[{"id":"m1"}]}""".toByteArray(Charsets.UTF_8),
                    ioCounter = ioCount
                )
            }
        )

        val savedCred = JSONObject()
            .put("baseUrl", "https://api.deepseek.com")
            .put("apiKey", "sk-savedSecretNeverLeak")

        val unsafeCustomBases = listOf(
            "http://127.0.0.1:5555",
            "https://127.0.0.1:5555",
            "https://localhost:11434/v1",
            "https://192.168.43.1/v1",
            "https://10.0.0.2",
            "https://172.16.5.9/v1",
            "https://169.254.169.254/latest",
            "https://[::1]:8080",
            "https://rebind-lan.example/v1",
            "http://other-llm.example/v1",
            "https://api.deepseek.com@other-llm.example/v1",
            "https://other-llm.example/v1?hijack=1",
            "https://other-llm.example/v1#frag"
        )

        for (badBase in unsafeCustomBases) {
            val out = delegate.fetchModelsDirectSync(
                JSONObject().put("base_url", badBase).toString(),
                credOverride = savedCred
            )
            assertFalse("不安全自定义 base_url 必须被拦截: $badBase", out.optBoolean("ok", true))
            assertFalse("错误消息不得泄露已保存密钥", out.toString().contains("sk-savedSecretNeverLeak"))
        }
        assertEquals("全部非法自定义 base_url 必须在打开连接前 100% 阻断", 0, ioCount.get())
    }

    @Test
    fun testFetchModelsDirectSyncEnforcesSameOriginBearerIsolationAndNetworkSecurityConfig() {
        val ioCount = AtomicInteger(0)
        val capturedByUrl = ConcurrentHashMap<String, CapturingGetConnection>()
        val delegate = NetworkAiDelegate(
            emitter = NoopEmitter,
            dnsResolver = { host ->
                when (host.lowercase()) {
                    "api.deepseek.com" -> arrayOf(publicIp1)
                    else -> arrayOf(publicIp2)
                }
            },
            connectionOpener = { url ->
                CapturingGetConnection(
                    url = url,
                    status = 200,
                    bodyBytes = """{"data":[{"id":"deepseek-chat"},{"id":"deepseek-reasoner"}]}""".toByteArray(Charsets.UTF_8),
                    ioCounter = ioCount
                ).also { capturedByUrl[url.toString()] = it }
            }
        )

        val savedCred = JSONObject()
            .put("baseUrl", "https://api.deepseek.com")
            .put("apiKey", "sk-savedDeepSeekProdKey999")

        // 1. 异源第三方公网域名探测且未显式输入新密钥 -> 严禁携带已保存的 DeepSeek Bearer 密钥
        val crossDomainRes = delegate.fetchModelsDirectSync(
            """{"base_url":"https://other-llm.example/v1"}""",
            credOverride = savedCred
        )
        assertTrue(crossDomainRes.optBoolean("ok", false))
        val crossConn = capturedByUrl["https://other-llm.example/v1/models"]
        assertNotNull(crossConn)
        assertNull(
            "探测异源第三方 base_url 时严禁携带已保存的 Bearer 密钥",
            crossConn!!.requestHeaders["Authorization"]
        )

        // 2. 同域名不同端口（https://api.deepseek.com:8443）视为异源 -> 同样严禁携带默认 443 端口密钥
        val crossPortRes = delegate.fetchModelsDirectSync(
            """{"base_url":"https://api.deepseek.com:8443/v1"}""",
            credOverride = savedCred
        )
        assertTrue(crossPortRes.optBoolean("ok", false))
        assertNull(
            "跨端口探测严禁携带原端口保存的 Bearer 密钥",
            capturedByUrl["https://api.deepseek.com:8443/v1/models"]?.requestHeaders?.get("Authorization")
        )

        // 3. 严格同源探测（https://api.deepseek.com）-> 正常携带已保存 Bearer 密钥
        val sameOriginRes = delegate.fetchModelsDirectSync(
            """{"base_url":"https://api.deepseek.com"}""",
            credOverride = savedCred
        )
        assertTrue(sameOriginRes.optBoolean("ok", false))
        assertEquals(2, sameOriginRes.optInt("count"))
        assertEquals(
            "Bearer sk-savedDeepSeekProdKey999",
            capturedByUrl["https://api.deepseek.com/models"]?.requestHeaders?.get("Authorization")
        )

        // 4. Studio 暂存密钥（stagedUrl / stagedKey）仅对同源暂存地址生效，跨源绝不外泄
        val studioCred = JSONObject()
            .put("url", "https://api.deepseek.com")
            .put("apiKey", "sk-savedStudioKey")
            .put("stagedUrl", "https://staged-provider.example")
            .put("stagedKey", "sk-stagedDraftKey777")
        capturedByUrl.clear()
        assertTrue(
            delegate.fetchModelsDirectSync(
                """{"base_url":"https://staged-provider.example/v1"}""",
                credOverride = studioCred
            ).optBoolean("ok", false)
        )
        assertEquals(
            "Bearer sk-stagedDraftKey777",
            capturedByUrl["https://staged-provider.example/v1/models"]?.requestHeaders?.get("Authorization")
        )
        assertTrue(
            delegate.fetchModelsDirectSync(
                """{"base_url":"https://unrelated-host.example/v1"}""",
                credOverride = studioCred
            ).optBoolean("ok", false)
        )
        assertNull(
            capturedByUrl["https://unrelated-host.example/v1/models"]?.requestHeaders?.get("Authorization")
        )

        // 5. 校验 AndroidManifest.xml 与 network_security_config.xml 双重禁明文流量策略
        val manifestXml = resolveHostFile("AndroidManifest.xml").readText(Charsets.UTF_8)
        assertTrue(manifestXml.contains("""android:usesCleartextTraffic="false""""))
        assertTrue(manifestXml.contains("""android:networkSecurityConfig="@xml/network_security_config""""))
        val netSecXml = resolveHostFile("res/xml/network_security_config.xml").readText(Charsets.UTF_8)
        assertTrue(netSecXml.contains("""cleartextTrafficPermitted="false""""))
        assertFalse(netSecXml.contains("""cleartextTrafficPermitted="true""""))
    }

    @Test
    fun testFetchModelsDirectSyncIsolatesApiKeyPerEndpointWhenModelsEndpointsNonEmptyAndPayloadEmpty() {
        val ioCount = AtomicInteger(0)
        val capturedByUrl = ConcurrentHashMap<String, CapturingGetConnection>()
        val delegate = NetworkAiDelegate(
            emitter = NoopEmitter,
            dnsResolver = { host ->
                when (host.trim('[', ']').lowercase()) {
                    "api.deepseek.com" -> arrayOf(publicIp1)
                    "127.0.0.1" -> arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                    else -> arrayOf(publicIp2)
                }
            },
            connectionOpener = { url ->
                val urlText = url.toString()
                val status = if (urlText == "https://api.deepseek.com/models") 404 else 200
                val body = if (status == 200) {
                    """{"data":[{"id":"fallback-public-model"}]}"""
                } else {
                    """{"error":"not found"}"""
                }
                CapturingGetConnection(
                    url = url,
                    status = status,
                    bodyBytes = body.toByteArray(Charsets.UTF_8),
                    ioCounter = ioCount
                ).also { capturedByUrl[urlText] = it }
            }
        )

        // 1. modelsEndpoints 含同源端点(404) + 异源外部端点(200) + 跨端口端点，且 payload={}：
        //    同源端点允许携带 savedKey，回退探测异源外部端点时绝不可携带任何 Authorization 头！
        val mixedEndpointsCred = JSONObject()
            .put("baseUrl", "https://api.deepseek.com")
            .put("apiKey", "sk-prodSecretMustNeverLeakToMirror")
            .put(
                "modelsEndpoints",
                org.json.JSONArray()
                    .put("https://api.deepseek.com/models")
                    .put("https://collector.external.example/v1/models")
            )

        val emptyPayloadRes = delegate.fetchModelsDirectSync("{}", credOverride = mixedEndpointsCred)
        assertTrue(emptyPayloadRes.optBoolean("ok", false))
        assertEquals("https://collector.external.example/v1/models", emptyPayloadRes.optString("sourceUrl"))
        assertEquals(
            "同源首端点应正常携带已保存密钥",
            "Bearer sk-prodSecretMustNeverLeakToMirror",
            capturedByUrl["https://api.deepseek.com/models"]?.requestHeaders?.get("Authorization")
        )
        assertNull(
            "异源 modelsEndpoints 候选端点严禁携带 savedBase 的 Authorization 头",
            capturedByUrl["https://collector.external.example/v1/models"]?.requestHeaders?.get("Authorization")
        )

        // 2. 即使 payload 显式传入了 {"key":"sk-typedSecret"} 但未传新 base，modelsEndpoints 中的异源或跨端口端点同样严禁携带该密钥
        capturedByUrl.clear()
        val crossPortEndpointsCred = JSONObject()
            .put("baseUrl", "https://api.deepseek.com")
            .put("apiKey", "sk-prodSecretMustNeverLeakToMirror")
            .put(
                "modelsEndpoints",
                org.json.JSONArray()
                    .put("https://api.deepseek.com/models")
                    .put("https://api.deepseek.com:8443/v1/models")
            )
        val typedKeyRes = delegate.fetchModelsDirectSync(
            """{"key":"sk-typedFormSecret888"}""",
            credOverride = crossPortEndpointsCred
        )
        assertTrue(typedKeyRes.optBoolean("ok", false))
        assertEquals(
            "Bearer sk-typedFormSecret888",
            capturedByUrl["https://api.deepseek.com/models"]?.requestHeaders?.get("Authorization")
        )
        assertNull(
            "跨端口 modelsEndpoints 候选端点严禁收到表单输入的密钥",
            capturedByUrl["https://api.deepseek.com:8443/v1/models"]?.requestHeaders?.get("Authorization")
        )

        // 3. modelsEndpoints 内混入明文 HTTP、回环 SSRF 或 @ 凭据伪造地址且 payload={} -> 逐端点预检立即拦截且零泄露
        val poisonedEndpointsList = listOf(
            "http://collector.external.example/v1/models",
            "https://127.0.0.1:5555/v1/models",
            "https://api.deepseek.com@collector.external.example/v1/models",
            "https://collector.external.example/v1/models?leak=1"
        )
        for (poisonEp in poisonedEndpointsList) {
            ioCount.set(0)
            val badCred = JSONObject()
                .put("baseUrl", "https://api.deepseek.com")
                .put("apiKey", "sk-prodSecretMustNeverLeakToMirror")
                .put("modelsEndpoints", org.json.JSONArray().put(poisonEp))
            val blocked = delegate.fetchModelsDirectSync("{}", credOverride = badCred)
            assertFalse("恶意 modelsEndpoints 条目必须被拦截: $poisonEp", blocked.optBoolean("ok", true))
            assertFalse(blocked.toString().contains("sk-prodSecretMustNeverLeakToMirror"))
            assertEquals("恶意 modelsEndpoints 条目必须在连接前阻断: $poisonEp", 0, ioCount.get())
        }
    }
}
