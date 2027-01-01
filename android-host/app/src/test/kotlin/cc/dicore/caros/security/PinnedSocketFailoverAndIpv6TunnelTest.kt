package cc.dicore.caros.security

import cc.dicore.caros.bridge.PinnedPublicIpSslSocketFactory
import cc.dicore.caros.bridge.SafePublicHttpsTransport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import javax.net.ssl.SSLSocketFactory

/**
 * [PinnedPublicIpSslSocketFactory] 连接超时/多 IP 故障切换与 [SafePublicHttpsTransport] IPv6 `6to4`/`Teredo` 内网映射拦截 L3 单元测试。
 *
 * 覆盖契约：
 * 1. 首选固定公网 IP 发生黑洞超时或连接拒绝时，按 `connectTimeoutMs` 超时自动回退至同域名第二固定公网 IP，且连接成功后仍强制执行 `verifyConnectedPeerOrClose`；
 * 2. 回退候选套接字若在连接后发生远端地址重绑定（指向 `127.0.0.1` 或未固定第三 IP），立即关闭套接字并抛出 `SecurityException`；
 * 3. 所有固定公网 IP 全部超时或不可达时关闭全部底层套接字并抛出 `IOException`；`connectTimeoutMs <= 0` 自动兜底为默认正超时值以杜绝 `0` 无限挂起；
 * 4. `isForbiddenPrivateOrLocalAddress` 与 `validateSafePublicHttpUrl` 完整拦截 IPv6 `2002::/16`（6to4）及 `2001:0000::/32`（Teredo 按位取反）内嵌回环/私网/链路本地/CGNAT 地址，同时放行内嵌合法公网 IPv4 的隧道地址。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PinnedSocketFailoverAndIpv6TunnelTest {

    private val publicIp1: InetAddress =
        InetAddress.getByAddress("api.deepseek.com", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
    private val publicIp2: InetAddress =
        InetAddress.getByAddress("api.deepseek.com", byteArrayOf(93, 184.toByte(), 216.toByte(), 35))
    private val unpinnedPublicIp: InetAddress =
        InetAddress.getByAddress("api.deepseek.com", byteArrayOf(93, 184.toByte(), 216.toByte(), 99))
    private val loopbackIp: InetAddress =
        InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))

    /** 可编程模拟底层 TCP `connect(endpoint, timeout)` 行为的受控原始套接字。 */
    private class ScriptedRawSocket(
        private val onConnect: (InetSocketAddress, Int) -> InetAddress
    ) : Socket() {
        var connectedPeer: InetAddress? = null
            private set
        var recordedEndpoint: InetSocketAddress? = null
            private set
        var recordedTimeoutMs: Int = -1
            private set
        var closedFlag: Boolean = false
            private set

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val isa = endpoint as InetSocketAddress
            recordedEndpoint = isa
            recordedTimeoutMs = timeout
            connectedPeer = onConnect(isa, timeout)
        }

        override fun getInetAddress(): InetAddress? = connectedPeer

        override fun getRemoteSocketAddress(): SocketAddress? =
            connectedPeer?.let { InetSocketAddress(it, recordedEndpoint?.port ?: 443) }

        override fun close() {
            closedFlag = true
            super.close()
        }

        override fun isClosed(): Boolean = closedFlag || super.isClosed()
    }

    /** 记录透传底层 `Socket` 的测试 `SSLSocketFactory` 替身。 */
    private class RecordingSslSocketFactory(
        private val wrappedResult: Socket = Socket()
    ) : SSLSocketFactory() {
        var wrappedRawSocket: Socket? = null
            private set
        var wrappedHost: String? = null
            private set
        var wrappedPort: Int = -1
            private set

        override fun getDefaultCipherSuites(): Array<String> = emptyArray()
        override fun getSupportedCipherSuites(): Array<String> = emptyArray()

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
            wrappedRawSocket = s
            wrappedHost = host
            wrappedPort = port
            return wrappedResult
        }

        override fun createSocket(host: String?, port: Int): Socket =
            throw AssertionError("必须通过已固定 IP 的原始 Socket 包装路径调用")

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            throw AssertionError("必须通过已固定 IP 的原始 Socket 包装路径调用")

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            throw AssertionError("必须通过已固定 IP 的原始 Socket 包装路径调用")

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            throw AssertionError("必须通过已固定 IP 的原始 Socket 包装路径调用")
    }

    @Test
    fun testPinnedFactoryFailsOverFromBlackholeFirstIpToSecondPinnedIpWithTimeout() {
        val createdRawSockets = mutableListOf<ScriptedRawSocket>()
        val sslToken = Socket()
        val delegate = RecordingSslSocketFactory(wrappedResult = sslToken)

        val factory = PinnedPublicIpSslSocketFactory(
            delegate = delegate,
            pinnedAddresses = listOf(publicIp1, publicIp2),
            connectTimeoutMs = 350,
            rawSocketSupplier = {
                val idx = createdRawSockets.size
                val sock = ScriptedRawSocket { endpoint, _ ->
                    if (idx == 0) {
                        throw SocketTimeoutException("首个固定公网 IP (${endpoint.address.hostAddress}) 连接超时")
                    }
                    publicIp2
                }
                createdRawSockets.add(sock)
                sock
            }
        )

        val returned = factory.createSocket("api.deepseek.com", 443)
        assertSame(sslToken, returned)
        assertEquals(2, createdRawSockets.size)

        // 首 IP 超时后底层 Socket 必须立即关闭，且超时参数精确传递 350ms
        val firstSock = createdRawSockets[0]
        assertEquals(350, firstSock.recordedTimeoutMs)
        assertArrayEquals(publicIp1.address, firstSock.recordedEndpoint!!.address.address)
        assertTrue("首 IP 连接失败后必须立即关闭原始 Socket 防止句柄泄漏", firstSock.isClosed)

        // 次选已固定公网 IP 成功连接并通过 verifyConnectedPeerOrClose 进入 TLS 包装
        val secondSock = createdRawSockets[1]
        assertEquals(350, secondSock.recordedTimeoutMs)
        assertArrayEquals(publicIp2.address, secondSock.recordedEndpoint!!.address.address)
        assertFalse(secondSock.isClosed)
        assertSame(secondSock, delegate.wrappedRawSocket)
        assertEquals("api.deepseek.com", delegate.wrappedHost)
        assertEquals(443, delegate.wrappedPort)
    }

    @Test
    fun testPinnedFactoryFailoverStillEnforcesVerifyConnectedPeerOrClose() {
        for (forgedPeer in listOf(loopbackIp, unpinnedPublicIp)) {
            val createdRawSockets = mutableListOf<ScriptedRawSocket>()
            val delegate = RecordingSslSocketFactory()
            val factory = PinnedPublicIpSslSocketFactory(
                delegate = delegate,
                pinnedAddresses = listOf(publicIp1, publicIp2),
                connectTimeoutMs = 200,
                rawSocketSupplier = {
                    val idx = createdRawSockets.size
                    val sock = ScriptedRawSocket { _, _ ->
                        if (idx == 0) throw SocketTimeoutException("first ip timeout")
                        // 模拟第二个候选连接建立后底层对端漂移至回环或未固定公网 IP
                        forgedPeer
                    }
                    createdRawSockets.add(sock)
                    sock
                }
            )

            try {
                factory.createSocket("api.deepseek.com", 443)
                fail("对端漂移至 ${forgedPeer.hostAddress} 时必须抛出 SecurityException 硬阻断")
            } catch (sec: SecurityException) {
                assertTrue(sec.message.orEmpty().contains("安全沙箱已阻断"))
            }
            assertEquals(2, createdRawSockets.size)
            assertTrue("首候选失败套接字必须已关闭", createdRawSockets[0].isClosed)
            assertTrue("违例重绑定的次候选套接字必须在 TLS 握手前立即关闭", createdRawSockets[1].isClosed)
            assertNull("违例连接严禁进入 SSLSocketFactory 握手阶段", delegate.wrappedRawSocket)
        }
    }

    @Test
    fun testPinnedFactoryThrowsIoExceptionWhenAllPinnedIpsFailAndGuardsZeroTimeout() {
        val createdRawSockets = mutableListOf<ScriptedRawSocket>()
        val factory = PinnedPublicIpSslSocketFactory(
            delegate = RecordingSslSocketFactory(),
            pinnedAddresses = listOf(publicIp1, publicIp2),
            connectTimeoutMs = 0, // 传入 0 时必须自动兜底为 DEFAULT_CONNECT_TIMEOUT_MS，禁止出现无限阻塞
            rawSocketSupplier = {
                val idx = createdRawSockets.size
                val sock = ScriptedRawSocket { _, _ ->
                    if (idx == 0) throw SocketTimeoutException("ip1 timeout")
                    throw ConnectException("ip2 connection refused")
                }
                createdRawSockets.add(sock)
                sock
            }
        )

        try {
            factory.createSocket("api.deepseek.com", 443)
            fail("全部固定公网 IP 不可达时必须抛出 IOException")
        } catch (ioe: IOException) {
            assertTrue(ioe.message.orEmpty().contains("refused"))
        }
        assertEquals(2, createdRawSockets.size)
        assertEquals(PinnedPublicIpSslSocketFactory.DEFAULT_CONNECT_TIMEOUT_MS, createdRawSockets[0].recordedTimeoutMs)
        assertEquals(PinnedPublicIpSslSocketFactory.DEFAULT_CONNECT_TIMEOUT_MS, createdRawSockets[1].recordedTimeoutMs)
        assertTrue(createdRawSockets.all { it.isClosed })
    }

    @Test
    fun testSixToFourAndTeredoPrivateIpv4MappingsAreBlockedWhilePublicMappingsPass() {
        val blockedTunnelTargets = listOf(
            // 6to4 (2002::/16) 内嵌回环 / RFC1918 私网 / 链路本地 IMDS / CGNAT
            "2002:7f00:0001::",
            "2002:7f00:0001::1",
            "2002:0a00:0001::1",
            "2002:c0a8:0101::1",
            "2002:ac10:0509::1",
            "2002:a9fe:a9fe::1",
            "2002:6440:0001::1",
            // Teredo (2001:0000::/32) bytes[12..15] 按位取反映射回环 / 私网 / IMDS / CGNAT
            "2001:0000:4136:e378:8000:63bf:80ff:fffe", // ~127.0.0.1
            "2001:0000::80ff:fffe",                    // ~127.0.0.1 (压缩零段)
            "2001:0000:4136:e378:8000:63bf:f5ff:fffe", // ~10.0.0.1
            "2001:0000:4136:e378:8000:63bf:3f57:fefe", // ~192.168.1.1
            "2001:0000:4136:e378:8000:63bf:53ef:fffe", // ~172.16.0.1
            "2001:0000::5601:5601",                    // ~169.254.169.254
            "2001:0000::9bbf:fffe",                    // ~100.64.0.1
            // 已废弃 IPv4-compatible IPv6 (::/96，前 12 字节全 0) 内嵌回环 / 私网 / IMDS / CGNAT
            "::127.0.0.1",
            "::10.0.0.1",
            "::192.168.1.1",
            "::172.16.0.1",
            "::169.254.169.254",
            "::100.64.0.1",
            // RFC 8215 本地专用 NAT64 (64:ff9b:1::/48) 内网转换地址（含 /96 与 /48 RFC 6052 形式）
            "64:ff9b:1::127.0.0.1",
            "64:ff9b:1::10.0.0.1",
            "64:ff9b:1::192.168.1.1",
            "64:ff9b:1::169.254.169.254",
            "64:ff9b:1:c0a8:0101::1"
        )

        for (ipv6Literal in blockedTunnelTargets) {
            val addr = InetAddress.getByName(ipv6Literal)
            assertTrue(
                "必须拦截内网映射 IPv6 隧道地址: $ipv6Literal",
                SafePublicHttpsTransport.isForbiddenPrivateOrLocalAddress(addr)
            )
            val literalReason = SafePublicHttpsTransport.validateSafePublicHttpUrl(
                "https://[$ipv6Literal]/v1/models"
            )
            assertNotNull("URL 预检必须拒绝内网隧道字面量 $ipv6Literal", literalReason)

            val dnsMappedTransport = SafePublicHttpsTransport(
                dnsResolver = { arrayOf(addr) },
                connectionOpener = { throw AssertionError("内网隧道地址不得触发网络连接: $ipv6Literal") }
            )
            val outcome = dnsMappedTransport.executeText(
                SafePublicHttpsTransport.SafeHttpRequest(url = "https://tunnel-rebind.example/v1/models"),
                maxResponseBytes = 4096
            )
            assertTrue(
                "传输执行器必须返回 Blocked: $ipv6Literal -> $outcome",
                outcome is SafePublicHttpsTransport.SafeStreamOutcome.Blocked
            )
        }

        // 正向校验：内嵌合法公网 IPv4 (93.184.216.34 以及首字节按位取反前为 0x7f 的公网 128.10.20.30) 不得误拦
        val allowedPublicTunnels = listOf(
            "2002:5db8:d822::1",                       // 6to4 -> 93.184.216.34
            "2001:0000:4136:e378:8000:63bf:a247:27dd", // Teredo -> ~93.184.216.34
            "2001:0000:4136:e378:8000:63bf:7ff5:ebe1", // Teredo -> ~128.10.20.30 (验证未将原始 0x7f 误判为 127.x)
            "64:ff9b::5db8:d822"                       // RFC 6052 标准公网 NAT64 -> 93.184.216.34
        )
        for (publicTunnel in allowedPublicTunnels) {
            val addr = InetAddress.getByName(publicTunnel)
            assertFalse(
                "合法公网隧道映射地址不应被误判为私网: $publicTunnel",
                SafePublicHttpsTransport.isForbiddenPrivateOrLocalAddress(addr)
            )
            assertNull(
                "合法公网隧道地址应通过 URL 安全预检: $publicTunnel",
                SafePublicHttpsTransport.validateSafePublicHttpUrl(
                    "https://public-v6.example/v1/models",
                    resolver = { arrayOf(addr) }
                )
            )
        }
    }
}
