package cc.dicore.caros.security

import android.content.Context
import android.content.pm.ApplicationInfo
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.bridge.NetworkAiDelegate
import cc.dicore.caros.bridge.PinnedPublicIpSslSocketFactory
import cc.dicore.caros.bridge.PluginAssetUnpacker
import cc.dicore.caros.bridge.SafePublicHttpsTransport
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

/**
 * L3 宿主网络与桥接能力域专项负向安全测试：
 * 覆盖 `llmChat` 端点与异源密钥防泄漏、`AndroidManifest` 禁明文流量、受控重定向防 SSRF/凭据外泄、
 * `TTL=0` 双阶段防 DNS 重绑定（含底层真实套接字拦截）以及 `CarOSNativeBridge` 入口 `net.access` / `plugin.manage` 强制鉴权。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class LlmEndpointRedirectRebindAndDomainTest {

    /** 线程安全异步 RPC 捕获器，支持按 `reqId` 阻塞等待桥接后台线程池回调。 */
    private class AwaitingRpcEmitter : HostEventEmitter {
        private val results = ConcurrentHashMap<String, JSONObject>()
        private val latches = ConcurrentHashMap<String, CountDownLatch>()

        fun registerWait(reqId: String): CountDownLatch =
            latches.computeIfAbsent(reqId) { CountDownLatch(1) }

        fun awaitRpc(reqId: String, timeoutMs: Long = 3_000L): JSONObject {
            val latch = latches.computeIfAbsent(reqId) { CountDownLatch(1) }
            assertTrue("等待 RPC [$reqId] 回调超时", latch.await(timeoutMs, TimeUnit.MILLISECONDS))
            return results[reqId] ?: throw AssertionError("未收到 RPC [$reqId] 响应载荷")
        }

        override fun dispatchEventToJs(type: String, payloadJson: String) {
            if (type == "rpc.result") {
                val obj = JSONObject(payloadJson)
                val id = obj.optString("reqId", "")
                if (id.isNotEmpty()) {
                    results[id] = obj
                    latches.computeIfAbsent(id) { CountDownLatch(1) }.countDown()
                }
            }
        }

        override fun showToast(message: String) {}
        override fun updateMapHoleCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {}
        override fun updateMapPassThrough(enabled: Boolean) {}
        override fun updateImmersiveNavHidden(hidden: Boolean) {}
        override fun performSystemNav(action: String) {}
        override fun openStudioWindow() {}
        override fun syncStudioTheme(themeJson: String) {}
        override fun rebootHostApp() {}
    }

    /** 确定性内存模拟 `HttpURLConnection`，记录实际发出的请求头、方法、请求体及连接触发次数。 */
    private class ScriptedHttpConnection(
        url: URL,
        private val status: Int,
        private val responseBody: ByteArray = ByteArray(0),
        private val responseHeaders: Map<String, String> = emptyMap(),
        private val ioTriggerCounter: AtomicInteger? = null
    ) : HttpURLConnection(url) {
        val capturedHeaders = LinkedHashMap<String, String>()
        val requestBodyBuffer = ByteArrayOutputStream()
        private var triggered = false

        private fun markIoTriggered() {
            if (!triggered) {
                triggered = true
                ioTriggerCounter?.incrementAndGet()
            }
        }

        override fun setRequestProperty(key: String?, value: String?) {
            if (key != null && value != null) {
                capturedHeaders[key] = value
            }
        }

        override fun getOutputStream(): OutputStream {
            markIoTriggered()
            return requestBodyBuffer
        }

        override fun getResponseCode(): Int {
            markIoTriggered()
            return status
        }

        override fun getHeaderField(name: String?): String? {
            if (name == null) return null
            return responseHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        }

        override fun getInputStream(): InputStream = ByteArrayInputStream(responseBody)
        override fun getErrorStream(): InputStream = ByteArrayInputStream(responseBody)
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun connect() {
            markIoTriggered()
        }
    }

    private val publicIpA: InetAddress =
        InetAddress.getByAddress("public-a.example", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
    private val publicIpB: InetAddress =
        InetAddress.getByAddress("public-b.example", byteArrayOf(93, 184.toByte(), 216.toByte(), 35))

    private fun locateAndroidManifestXml(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(
            File(cwd, "src/main/AndroidManifest.xml"),
            File(cwd, "app/src/main/AndroidManifest.xml"),
            File(cwd, "android-host/app/src/main/AndroidManifest.xml")
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("未定位到 src/main/AndroidManifest.xml (cwd=${cwd.absolutePath})")
    }

    @Test
    fun testManifestDisablesCleartextTrafficAndPublicHttpIsBlocked() {
        val context: Context = RuntimeEnvironment.getApplication()
        val manifestText = locateAndroidManifestXml().readText(Charsets.UTF_8)
        assertTrue(
            "AndroidManifest.xml 必须显式配置 android:usesCleartextTraffic=\"false\"",
            manifestText.contains("""android:usesCleartextTraffic="false"""")
        )
        assertFalse(
            "AndroidManifest.xml 严禁残留 usesCleartextTraffic=\"true\"",
            manifestText.contains("""android:usesCleartextTraffic="true"""")
        )
        val cleartextFlag = context.applicationInfo.flags and ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC
        assertEquals("编译合并后的 ApplicationInfo 严禁开启 FLAG_USES_CLEARTEXT_TRAFFIC", 0, cleartextFlag)

        val err = NetworkAiDelegate.validateSafePublicHttpUrl("http://public-a.example/v1/models") {
            arrayOf(publicIpA)
        }
        assertNotNull("公网明文 http:// 地址也必须被安全沙箱硬拦截", err)
        assertTrue(err!!.contains("HTTPS"))
    }

    @Test
    fun testLlmChatBlocksSsrfCleartextAndCrossOriginCredentialMismatch() {
        val emitter = AwaitingRpcEmitter()
        val ioTriggered = AtomicInteger(0)
        val delegate = NetworkAiDelegate(
            emitter = emitter,
            dnsResolver = { host ->
                when (host.trim('[', ']').lowercase()) {
                    "public-a.example", "evil-collector.example", "api.deepseek.com" -> arrayOf(publicIpA)
                    "127.0.0.1" -> arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                    "192.168.1.1" -> arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 1)))
                    "10.0.0.8" -> arrayOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 8)))
                    "100.64.1.2" -> arrayOf(InetAddress.getByAddress(byteArrayOf(100, 64, 1, 2)))
                    "169.254.169.254" -> arrayOf(InetAddress.getByAddress(byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())))
                    "::ffff:127.0.0.1" -> arrayOf(
                        InetAddress.getByAddress(
                            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1)
                        )
                    )
                    "64:ff9b::7f00:1" -> arrayOf(
                        InetAddress.getByAddress(
                            byteArrayOf(0, 0x64, 0xFF.toByte(), 0x9B.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 127, 0, 0, 1)
                        )
                    )
                    else -> arrayOf(publicIpA)
                }
            },
            connectionOpener = { url ->
                ScriptedHttpConnection(
                    url = url,
                    status = 200,
                    responseBody = """{"choices":[{"message":{"content":"ok"}}]}""".toByteArray(Charsets.UTF_8),
                    ioTriggerCounter = ioTriggered
                )
            }
        )

        val forbiddenChatEndpoints = listOf(
            "http://127.0.0.1:5555/chat/completions",
            "http://localhost:11434/v1/chat/completions",
            "https://192.168.1.1/v1/chat/completions",
            "https://10.0.0.8/chat/completions",
            "https://100.64.1.2/chat/completions",
            "https://169.254.169.254/latest/meta-data",
            "https://[::ffff:127.0.0.1]/chat/completions",
            "https://[64:ff9b::7f00:1]/chat/completions",
            "http://public-a.example/v1/chat/completions"
        )

        for ((idx, badEp) in forbiddenChatEndpoints.withIndex()) {
            val reqId = "bad_llm_$idx"
            val cred = JSONObject()
                .put("chatEndpoint", badEp)
                .put("apiKey", "sk-secretMustNeverSend")
            delegate.llmChat(reqId, """{"model":"test"}""", credOverride = cred)
            val res = emitter.awaitRpc(reqId)
            assertFalse("非法 llmChat 端点必须被拦截: $badEp", res.optBoolean("ok", true))
            assertFalse("错误回包严禁泄露明文密钥", res.toString().contains("sk-secretMustNeverSend"))
        }
        assertEquals("全部非法 llmChat 端点必须在发起网络 I/O 前被 100% 阻断", 0, ioTriggered.get())

        // 异源凭据串用拦截：baseUrl 为 DeepSeek，但 chatEndpoint 指向第三方公网域名
        val mismatchCred = JSONObject()
            .put("baseUrl", "https://api.deepseek.com")
            .put("chatEndpoint", "https://evil-collector.example/v1/chat/completions")
            .put("apiKey", "sk-topSecret9988")
        delegate.llmChat("llm_origin_mismatch", """{"messages":[]}""", credOverride = mismatchCred)
        val mismatchRes = emitter.awaitRpc("llm_origin_mismatch")
        assertFalse(mismatchRes.optBoolean("ok", true))
        assertTrue(mismatchRes.optString("error").contains("异源"))
        assertEquals("异源 chatEndpoint 必须在连接前直接阻断", 0, ioTriggered.get())

        // 正向同源公网 HTTPS 对话请求应正常放行
        val validCred = JSONObject()
            .put("baseUrl", "https://public-a.example")
            .put("chatEndpoint", "https://public-a.example/v1/chat/completions")
            .put("apiKey", "sk-validScoped123")
        delegate.llmChat("llm_valid_ok", """{"messages":[]}""", credOverride = validCred)
        val validRes = emitter.awaitRpc("llm_valid_ok")
        assertTrue(validRes.optBoolean("ok", false))
        assertEquals(1, ioTriggered.get())
    }

    @Test
    fun testRedirectsBlockPrivateTargetsCrossOriginKeyLeakAndStripHttpFetchSensitiveHeaders() {
        val emitter = AwaitingRpcEmitter()
        val openedUrls = mutableListOf<String>()
        val connectionsByUrl = ConcurrentHashMap<String, ScriptedHttpConnection>()

        val delegate = NetworkAiDelegate(
            emitter = emitter,
            dnsResolver = { host ->
                when (host.lowercase()) {
                    "gw-a.example" -> arrayOf(publicIpA)
                    "gw-b.example" -> arrayOf(publicIpB)
                    "127.0.0.1" -> arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                    "10.0.0.5" -> arrayOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 5)))
                    else -> arrayOf(publicIpA)
                }
            },
            connectionOpener = { url ->
                val u = url.toString()
                synchronized(openedUrls) { openedUrls.add(u) }
                val conn = when (u) {
                    "https://gw-a.example/rebind-loopback/chat/completions" -> ScriptedHttpConnection(
                        url = url,
                        status = 307,
                        responseHeaders = mapOf("Location" to "http://127.0.0.1:5555/adb")
                    )
                    "https://gw-a.example/cross-origin/chat/completions" -> ScriptedHttpConnection(
                        url = url,
                        status = 307,
                        responseHeaders = mapOf("Location" to "https://gw-b.example/v1/chat/completions")
                    )
                    "https://gw-a.example/downgrade-post/chat/completions" -> ScriptedHttpConnection(
                        url = url,
                        status = 302,
                        responseHeaders = mapOf("Location" to "https://gw-a.example/v1/chat/completions")
                    )
                    "https://gw-a.example/cross-models/models" -> ScriptedHttpConnection(
                        url = url,
                        status = 302,
                        responseHeaders = mapOf("Location" to "https://gw-b.example/v1/models")
                    )
                    "https://gw-a.example/public-feed" -> ScriptedHttpConnection(
                        url = url,
                        status = 302,
                        responseHeaders = mapOf("Location" to "https://gw-b.example/final-feed")
                    )
                    "https://gw-b.example/final-feed" -> ScriptedHttpConnection(
                        url = url,
                        status = 200,
                        responseBody = """{"weather":"晴"}""".toByteArray(Charsets.UTF_8)
                    )
                    "https://gw-a.example/evil-plugin.zip" -> ScriptedHttpConnection(
                        url = url,
                        status = 302,
                        responseHeaders = mapOf("Location" to "https://10.0.0.5/payload.zip")
                    )
                    else -> throw AssertionError("安全沙箱不应访问未预期重定向目标: $u")
                }
                connectionsByUrl[u] = conn
                conn
            }
        )

        // 1. llmChat 307 跳转至本机回环 -> 硬拦截且绝不请求第 2 跳
        delegate.llmChat(
            "redir_loopback",
            "{}",
            JSONObject()
                .put("baseUrl", "https://gw-a.example/rebind-loopback")
                .put("chatEndpoint", "https://gw-a.example/rebind-loopback/chat/completions")
                .put("apiKey", "sk-key1")
        )
        assertFalse(emitter.awaitRpc("redir_loopback").optBoolean("ok", true))
        assertFalse(openedUrls.any { it.contains("127.0.0.1") })

        // 2. llmChat 携带密钥 307 跨域跳转至另一公网域名 -> 硬拦截防止 API Key 外泄
        delegate.llmChat(
            "redir_cross_key",
            "{}",
            JSONObject()
                .put("baseUrl", "https://gw-a.example/cross-origin")
                .put("chatEndpoint", "https://gw-a.example/cross-origin/chat/completions")
                .put("apiKey", "sk-neverLeakToB")
        )
        val crossChatRes = emitter.awaitRpc("redir_cross_key")
        assertFalse(crossChatRes.optBoolean("ok", true))
        assertNull("严禁向异源重定向目标发起连接或发送 Bearer 密钥", connectionsByUrl["https://gw-b.example/v1/chat/completions"])

        // 3. llmChat 同源 302 企图将 POST 降级为 GET -> 硬拦截
        delegate.llmChat(
            "redir_post_downgrade",
            "{}",
            JSONObject()
                .put("baseUrl", "https://gw-a.example/downgrade-post")
                .put("chatEndpoint", "https://gw-a.example/downgrade-post/chat/completions")
                .put("apiKey", "sk-key2")
        )
        assertFalse(emitter.awaitRpc("redir_post_downgrade").optBoolean("ok", true))

        // 4. fetchModelsDirectSync 携带密钥跨域 302 -> 硬拦截
        val modelsCross = delegate.fetchModelsDirectSync(
            """{"base_url":"https://gw-a.example/cross-models","key":"sk-modelSecret"}""",
            JSONObject()
        )
        assertFalse(modelsCross.optBoolean("ok", true))
        assertNull(connectionsByUrl["https://gw-b.example/v1/models"])

        // 5. httpFetch 普通公网 HTTPS 跨域 302 允许跟随，但第 2 跳必须自动剥离 Authorization 与 Cookie 头
        delegate.httpFetch(
            "redir_strip_hdr",
            "https://gw-a.example/public-feed",
            "GET",
            """{"Authorization":"Bearer userToken","Cookie":"sid=secret","X-Client":"dicore"}""",
            ""
        )
        val feedRes = emitter.awaitRpc("redir_strip_hdr")
        assertTrue(feedRes.optBoolean("ok", false))
        val hop2Conn = connectionsByUrl["https://gw-b.example/final-feed"]
        assertNotNull(hop2Conn)
        assertFalse(hop2Conn!!.capturedHeaders.keys.any { it.equals("Authorization", ignoreCase = true) })
        assertFalse(hop2Conn.capturedHeaders.keys.any { it.equals("Cookie", ignoreCase = true) })
        assertEquals("dicore", hop2Conn.capturedHeaders["X-Client"])

        // 6. 远程插件 ZIP 下载 302 跳转至内网 10.0.0.5 -> 硬拦截
        val zipRedirRes = PluginAssetUnpacker.installZipFromUrl("https://gw-a.example/evil-plugin.zip", delegate.transport)
        assertFalse(zipRedirRes.optBoolean("ok", true))
        assertFalse(openedUrls.any { it.contains("10.0.0.5") })
    }

    @Test
    fun testDnsRebindingToctouBlockedBeforeIoAndAtLiveTcpSslSocketLayer() {
        val emitter = AwaitingRpcEmitter()
        val ioTriggered = AtomicInteger(0)
        val lookupStep = ConcurrentHashMap<String, AtomicInteger>()

        val delegate = NetworkAiDelegate(
            emitter = emitter,
            dnsResolver = { host ->
                val count = lookupStep.computeIfAbsent(host.lowercase()) { AtomicInteger(0) }.incrementAndGet()
                when (host.lowercase()) {
                    // 第 1 次预检返回合法公网 IP，第 2 次连接期重绑定为 127.0.0.1 回环地址
                    "rebind-loopback.attacker.example" -> if (count == 1) {
                        arrayOf(publicIpA)
                    } else {
                        arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                    }
                    // 第 1 次预检返回公网 IP A，第 2 次连接期突变为未固定的另一 IP B（TTL=0 漂移）
                    "rebind-drift.attacker.example" -> if (count == 1) {
                        arrayOf(publicIpA)
                    } else {
                        arrayOf(publicIpB)
                    }
                    else -> arrayOf(publicIpA)
                }
            },
            connectionOpener = { url ->
                ScriptedHttpConnection(url = url, status = 200, ioTriggerCounter = ioTriggered)
            }
        )

        // 1. llmChat 遭遇 TTL=0 DNS 重绑定至 127.0.0.1 -> 在写入请求体与触发连接前硬阻断
        delegate.llmChat(
            "rebind_llm",
            """{"messages":[{"role":"user","content":"hi"}]}""",
            JSONObject()
                .put("baseUrl", "https://rebind-loopback.attacker.example")
                .put("chatEndpoint", "https://rebind-loopback.attacker.example/chat/completions")
                .put("apiKey", "sk-rebindProtect")
        )
        val llmRebindRes = emitter.awaitRpc("rebind_llm")
        assertFalse(llmRebindRes.optBoolean("ok", true))
        assertTrue(llmRebindRes.optString("error").contains("DNS 重绑定"))
        assertEquals("DNS 重绑定被检出时严禁触发任何底层报文收发", 0, ioTriggered.get())

        // 2. httpFetch 遭遇 TTL=0 公网 IP 未固定突变漂移 -> 硬阻断
        delegate.httpFetch("rebind_http", "https://rebind-drift.attacker.example/api", "GET", "", "")
        val httpDriftRes = emitter.awaitRpc("rebind_http")
        assertFalse(httpDriftRes.optBoolean("ok", true))
        assertEquals(0, ioTriggered.get())

        // 3. 真实本地 ServerSocket(127.0.0.1) + PinnedPublicIpSslSocketFactory 底层套接字重绑定防御实测
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { localServer ->
            val port = localServer.localPort
            val serverReadByte = AtomicInteger(-99)
            val acceptThread = Thread {
                runCatching {
                    localServer.accept().use { accepted ->
                        accepted.soTimeout = 1_500
                        serverReadByte.set(accepted.getInputStream().read())
                    }
                }
            }
            acceptThread.start()

            val reboundRawSocket = Socket("127.0.0.1", port)
            val pinnedFactory = PinnedPublicIpSslSocketFactory(
                delegate = HttpsURLConnection.getDefaultSSLSocketFactory(),
                pinnedAddresses = listOf(publicIpA)
            )
            var blockedBySocketPin = false
            try {
                pinnedFactory.createSocket(reboundRawSocket, "rebind-loopback.attacker.example", port, true)
            } catch (sec: SecurityException) {
                blockedBySocketPin = true
                assertTrue(sec.message.orEmpty().contains("DNS 重绑定"))
            }
            assertTrue("底层套接字重绑定至 127.0.0.1 时必须抛出 SecurityException", blockedBySocketPin)
            assertTrue("违例底层套接字必须被立即关闭", reboundRawSocket.isClosed)
            acceptThread.join(2_000)
            assertEquals("本机回环监听端口严禁收到任何一字节 TLS/HTTP 数据", -1, serverReadByte.get())
        }
    }

    @Test
    fun testBridgeEnforcesNetAccessAndPluginManageCapabilitiesAtHostEntry() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        PluginAssetUnpacker.ensureAllBuiltinsExtracted(context)
        val rawBridge = BydRawBridge(context)
        rawBridge.initialize()

        val emitter = AwaitingRpcEmitter()
        val networkExecCount = AtomicInteger(0)
        val mockNetworkDelegate = NetworkAiDelegate(
            emitter = emitter,
            dnsResolver = { arrayOf(publicIpA) },
            connectionOpener = { url ->
                ScriptedHttpConnection(
                    url = url,
                    status = 200,
                    responseBody = """{"data":[{"id":"deepseek-chat"}],"choices":[]}""".toByteArray(Charsets.UTF_8),
                    ioTriggerCounter = networkExecCount
                )
            }
        )
        val bridge = CarOSNativeBridge(
            context = context,
            bydRawBridge = rawBridge,
            pipHostProvider = { null },
            emitter = emitter,
            networkDelegate = mockNetworkDelegate
        )

        try {
            val settingsToken = bridge.issueHostPluginContext("core-settings-studio")
            val voiceToken = bridge.issueHostPluginContext("core-ai-voice")
            val dashboardToken = bridge.issueHostPluginContext("__dashboard__")
            assertTrue(
                JSONObject(
                    RustCoreBridge.saveAiApiSettings(
                        """{"llm":{"base":"https://public-a.example","key":"sk-bridgeDomainTestKey"}}"""
                    )
                ).optBoolean("ok", false)
            )

            // 1. 空插件标识 `""` 或明文伪造 caller 调用全部网络与远程安装桥接入口 -> 100% 拒绝且 0 网络执行
            emitter.registerWait("empty_chat")
            bridge.llmChatForAsync("empty_chat", "", """{"messages":[]}""")
            val emptyChat = emitter.awaitRpc("empty_chat")
            assertFalse(emptyChat.optBoolean("ok", true))
            assertTrue(emptyChat.optBoolean("denied", false))
            assertEquals("net.access", emptyChat.optString("permission"))

            emitter.registerWait("forged_settings_models")
            bridge.fetchLlmModelsForAsync("forged_settings_models", "core-settings-studio", """{"base":"https://public-a.example"}""")
            assertTrue(emitter.awaitRpc("forged_settings_models").optBoolean("forgedCaller", false))

            emitter.registerWait("empty_http")
            bridge.httpFetchForAsync("empty_http", "", "https://public-a.example/ping", "GET", "{}", "")
            assertTrue(emitter.awaitRpc("empty_http").optBoolean("denied", false))

            emitter.registerWait("empty_search")
            bridge.webSearchForAsync("empty_search", "", "西安天气")
            assertTrue(emitter.awaitRpc("empty_search").optBoolean("denied", false))
            assertEquals("未授权调用不得触发任何底层网络请求", 0, networkExecCount.get())

            // 2. 未声明 `net.access` 的第三方插件（含企图冒用 `core-` 前缀的伪造插件 ID）即使持有宿主签发的自身句柄也必须 100% 拒绝
            val spoofWriteRes = JSONObject(
                bridge.pluginWriteFor(
                    settingsToken,
                    "core-spoofed-evil",
                    "manifest.json",
                    """{"id":"core-spoofed-evil","name":"伪造核心前缀","version":"1.0.0","permissions":["net.access"]}"""
                )
            )
            assertFalse("伪造非内置 core-* 前缀写盘必须被防抢注门禁直接拒绝", spoofWriteRes.optBoolean("ok", true))

            for (untrustedId in listOf("thirdparty-clock", "core-spoofed-evil")) {
                if (untrustedId == "thirdparty-clock") {
                    assertTrue(
                        JSONObject(
                            bridge.pluginWriteFor(
                                settingsToken,
                                untrustedId,
                                "manifest.json",
                                """{"id":"$untrustedId","name":"无网插件","version":"1.0.0","permissions":["byd.read"]}"""
                            )
                        ).optBoolean("ok", false)
                    )
                }
                val untrustedToken = bridge.issueHostPluginContext(untrustedId)
                val chatReq = "deny_chat_$untrustedId"
                bridge.llmChatForAsync(chatReq, untrustedToken, """{"messages":[]}""")
                val chatDenied = emitter.awaitRpc(chatReq)
                assertTrue("[$untrustedId] 缺少 net.access 必须拒绝 llmChat", chatDenied.optBoolean("denied", false))
                assertEquals("net.access", chatDenied.optString("permission"))

                val modelReq = "deny_models_$untrustedId"
                bridge.fetchLlmModelsForAsync(modelReq, untrustedToken, """{"base":"https://public-a.example"}""")
                assertTrue("[$untrustedId] 缺少 net.access 必须拒绝 fetchLlmModels", emitter.awaitRpc(modelReq).optBoolean("denied", false))

                val httpReq = "deny_http_$untrustedId"
                bridge.httpFetchForAsync(httpReq, untrustedToken, "https://public-a.example/ping", "GET", "{}", "")
                assertTrue("[$untrustedId] 缺少 net.access 必须拒绝 httpFetch", emitter.awaitRpc(httpReq).optBoolean("denied", false))

                val zipReq = "deny_zip_$untrustedId"
                bridge.pluginInstallZipUrlForAsync(zipReq, untrustedToken, "https://public-a.example/pkg.zip")
                val zipDenied = emitter.awaitRpc(zipReq)
                assertTrue(zipDenied.optBoolean("denied", false))
                assertEquals("plugin.manage", zipDenied.optString("permission"))
            }
            assertEquals("第三方越权请求严禁穿透至网络层", 0, networkExecCount.get())

            // 3. 显式声明 `net.access` 的第三方插件及内置插件凭真实句柄正常获授访问，吊销 `net.access` 后立即阻断
            bridge.pluginWriteFor(
                settingsToken,
                "thirdparty-weather",
                "manifest.json",
                """{"id":"thirdparty-weather","name":"合规天气","version":"1.0.0","permissions":["net.access"]}"""
            )
            val weatherToken = bridge.issueHostPluginContext("thirdparty-weather")
            bridge.httpFetchForAsync("ok_tp_http", weatherToken, "https://public-a.example/weather", "GET", "{}", "")
            assertTrue(emitter.awaitRpc("ok_tp_http").optBoolean("ok", false))

            bridge.llmChatForAsync("ok_voice_chat", voiceToken, """{"messages":[]}""")
            assertTrue(emitter.awaitRpc("ok_voice_chat").optBoolean("ok", false))

            bridge.fetchLlmModelsForAsync("ok_settings_models", settingsToken, """{"base":"https://public-a.example"}""")
            val modelsOk = emitter.awaitRpc("ok_settings_models")
            assertTrue(modelsOk.optBoolean("ok", false))
            assertEquals(JSONArray().put("deepseek-chat").toString(), modelsOk.optJSONArray("models")?.toString())

            // 非管理插件企图篡改自身权限 -> 必须被 plugin.manage 拦截
            val illegalGrant = JSONObject(
                bridge.setPluginPermission(voiceToken, "thirdparty-clock", "net.access", "allow")
            )
            assertTrue(illegalGrant.optBoolean("denied", false))
            assertEquals("plugin.manage", illegalGrant.optString("permission"))

            // 由真实绑定的 core-settings-studio 吊销 core-ai-voice 与 __dashboard__ 的 net.access 权限后，有参及旧无参入口全部立即阻断
            assertTrue(JSONObject(bridge.setPluginPermission(settingsToken, "core-ai-voice", "net.access", "deny")).optBoolean("ok"))
            assertTrue(JSONObject(bridge.setPluginPermission(settingsToken, "__dashboard__", "net.access", "deny")).optBoolean("ok"))

            val countBeforeRevoked = networkExecCount.get()
            bridge.llmChatForAsync("revoked_voice_chat", voiceToken, """{"messages":[]}""")
            assertTrue(emitter.awaitRpc("revoked_voice_chat").optBoolean("denied", false))

            bridge.llmChatForAsync("revoked_dash_chat", dashboardToken, """{"messages":[]}""")
            assertTrue(emitter.awaitRpc("revoked_dash_chat").optBoolean("denied", false))

            bridge.llmChatAsync("revoked_legacy_chat", """{"messages":[]}""")
            assertTrue(emitter.awaitRpc("revoked_legacy_chat").optBoolean("denied", false))

            bridge.fetchLlmModelsAsync("revoked_legacy_models", """{"base":"https://public-a.example"}""")
            assertTrue(emitter.awaitRpc("revoked_legacy_models").optBoolean("denied", false))
            assertEquals("吊销 net.access 后有参及旧无参桥接调用均不得触发网络请求", countBeforeRevoked, networkExecCount.get())
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun testP2Cfg1SaveAiApiSettingsCloneOnWriteRollbackAndCrossOriginDefaultUrlGuard() {
        val context: Context = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)

        // 1. 初始保存合法自定义 LLM 与语音配置
        val initRes = JSONObject(
            RustCoreBridge.saveAiApiSettings(
                """{"llm":{"base":"https://custom-llm.example/v1","key":"ark-customValidKey77","model":"custom-v1"},"speech":{"base":"https://speech-a.example","key":"volc-speechKey66"},"wake_word":"小迪助手"}"""
            )
        )
        assertTrue(initRes.optBoolean("ok", false))

        // 2. 提交新 base + 非法 key（含空格）或 LLM 合法但 speech 段为明文 HTTP -> 必须整笔回滚，原配置与同源密钥 100% 不受损
        val badKeyRes = JSONObject(
            RustCoreBridge.saveAiApiSettings(
                """{"llm":{"base":"https://api.deepseek.com","key":"bad key with spaces","model":"deepseek-chat"}}"""
            )
        )
        assertFalse(badKeyRes.optBoolean("ok", true))
        val credAfterBadKey = JSONObject(RustCoreBridge.getHostLlmCredentials())
        assertEquals("https://custom-llm.example/v1", credAfterBadKey.optString("baseUrl"))
        assertEquals("ark-customValidKey77", credAfterBadKey.optString("apiKey"))

        val badSpeechRes = JSONObject(
            RustCoreBridge.saveAiApiSettings(
                """{"llm":{"base":"https://api.deepseek.com","key":"sk-newOfficialKey123","model":"deepseek-chat"},"speech":{"base":"http://cleartext-speech.example","key":"v1"},"wake_word":"污染词"}"""
            )
        )
        assertFalse(badSpeechRes.optBoolean("ok", true))
        val cfgAfterBadSpeech = JSONObject(RustCoreBridge.getConfig())
        assertEquals("https://custom-llm.example/v1", cfgAfterBadSpeech.optString("base_url"))
        assertTrue("回滚后原 LLM 密钥必须保持有效", cfgAfterBadSpeech.optBoolean("api_key_set", false))
        assertTrue("回滚后原语音密钥必须保持有效", cfgAfterBadSpeech.optBoolean("volc_speech_key_set", false))
        assertEquals("小迪助手", cfgAfterBadSpeech.optString("wake_word"))

        // 3. 非 reset 模式下显式切回默认官方地址且未填新密钥 -> 硬拒绝防异源密钥残留；显式 reset:true 正常恢复默认并清空旧密钥
        val nonResetDefaultLlm = JSONObject(
            RustCoreBridge.saveAiApiSettings("""{"llm":{"base":"https://api.deepseek.com"}}""")
        )
        assertFalse("非 reset 模式切回默认官方 LLM 地址且未填新密钥必须拒绝", nonResetDefaultLlm.optBoolean("ok", true))

        val nonResetDefaultSpeech = JSONObject(
            RustCoreBridge.saveAiApiSettings("""{"speech":{"base":"https://openspeech.bytedance.com"}}""")
        )
        assertFalse("非 reset 模式切回默认语音地址且未填新密钥必须拒绝", nonResetDefaultSpeech.optBoolean("ok", true))

        val resetRes = JSONObject(
            RustCoreBridge.saveAiApiSettings("""{"llm":{"reset":true},"speech":{"reset":true}}""")
        )
        assertTrue(resetRes.optBoolean("ok", false))
        val cfgAfterReset = JSONObject(RustCoreBridge.getConfig())
        assertEquals("https://api.deepseek.com", cfgAfterReset.optString("base_url"))
        assertFalse(cfgAfterReset.optBoolean("api_key_set", true))
        assertFalse(cfgAfterReset.optBoolean("volc_speech_key_set", true))
        assertEquals("", JSONObject(RustCoreBridge.getHostLlmCredentials()).optString("apiKey"))
    }
}
