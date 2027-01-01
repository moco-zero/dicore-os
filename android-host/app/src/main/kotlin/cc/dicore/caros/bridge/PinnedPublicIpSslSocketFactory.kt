package cc.dicore.caros.bridge

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import javax.net.ssl.SSLSocketFactory

/**
 * 固定公网 IP 的带超时多地址容灾 TLS 套接字包装工厂。
 *
 * 在 TLS 握手与任何 HTTP 请求头（如 `Authorization`）/请求体发送前，
 * 强制核验底层已连接 TCP [Socket] 的真实远端 [InetAddress]：
 * 1. 严禁落入任何回环、私网、链路本地、CGNAT、ULA、NAT64、6to4 或 Teredo 内网映射地址；
 * 2. 按序遍历预解析锁定的公网 IP 白名单 [pinnedAddresses]，每次连接均强制携带 [connectTimeoutMs] 超时参数，
 *    避免首 IP 黑洞导致工作线程无限挂起，并支持同域名多公网 IP 自动故障切换；
 * 3. 任一候选地址连接建立后仍无条件执行 [verifyConnectedPeerOrClose] 二次校验，彻底封堵 `TTL=0` DNS 重绑定。
 */
internal class PinnedPublicIpSslSocketFactory(
    private val delegate: SSLSocketFactory,
    private val pinnedAddresses: List<InetAddress>,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val rawSocketSupplier: () -> Socket = { Socket(Proxy.NO_PROXY) }
) : SSLSocketFactory() {

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 8_000
    }

    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    /** 确保传给 `Socket.connect(endpoint, timeout)` 的超时恒为正整数（严禁出现 `0` 无限阻塞）。 */
    private fun effectiveConnectTimeoutMs(): Int =
        if (connectTimeoutMs > 0) connectTimeoutMs else DEFAULT_CONNECT_TIMEOUT_MS

    private fun verifyConnectedPeerOrClose(socket: Socket, labelHost: String) {
        val peer = socket.inetAddress ?: (socket.remoteSocketAddress as? InetSocketAddress)?.address
        if (peer == null || SafePublicHttpsTransport.isForbiddenPrivateOrLocalAddress(peer)) {
            runCatching { socket.close() }
            throw SecurityException("安全沙箱已阻断底层套接字 DNS 重绑定至本机回环或内网地址: $labelHost")
        }
        val matchedPin = pinnedAddresses.any { it.address.contentEquals(peer.address) }
        if (!matchedPin) {
            runCatching { socket.close() }
            throw SecurityException("安全沙箱已阻断底层套接字未固定 IP 漂移连接: $labelHost")
        }
    }

    private fun openPinnedRawSocket(
        host: String,
        port: Int,
        localAddr: InetAddress? = null,
        localPort: Int = 0
    ): Socket {
        if (pinnedAddresses.isEmpty()) {
            throw SecurityException("缺少已验证的固定公网 IP: $host")
        }
        for (candidate in pinnedAddresses) {
            if (SafePublicHttpsTransport.isForbiddenPrivateOrLocalAddress(candidate)) {
                throw SecurityException("安全沙箱已阻断内网固定地址连接: $host")
            }
        }
        val timeoutMs = effectiveConnectTimeoutMs()
        var lastIoError: IOException? = null
        for (candidate in pinnedAddresses) {
            val pinned = InetAddress.getByAddress(host, candidate.address)
            val raw = rawSocketSupplier()
            try {
                if (localAddr != null) {
                    raw.bind(InetSocketAddress(localAddr, localPort))
                }
                raw.connect(InetSocketAddress(pinned, port), timeoutMs)
                verifyConnectedPeerOrClose(raw, host)
                return raw
            } catch (sec: SecurityException) {
                runCatching { raw.close() }
                throw sec
            } catch (ioe: IOException) {
                runCatching { raw.close() }
                lastIoError = ioe
            } catch (t: Throwable) {
                runCatching { raw.close() }
                lastIoError = IOException("连接固定公网 IP 异常 ($host): ${t.message}", t)
            }
        }
        throw lastIoError ?: IOException("所有已固定公网 IP 连接均超时或失败: $host")
    }

    private fun wrapVerifiedRawSocket(raw: Socket, host: String, port: Int): Socket {
        try {
            verifyConnectedPeerOrClose(raw, host)
            return delegate.createSocket(raw, host, port, true)
        } catch (t: Throwable) {
            runCatching { raw.close() }
            throw t
        }
    }

    override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
        val sock = s ?: throw SecurityException("TLS 底层套接字为空")
        verifyConnectedPeerOrClose(sock, host.orEmpty())
        return delegate.createSocket(sock, host, port, autoClose)
    }

    override fun createSocket(host: String?, port: Int): Socket {
        val h = host.orEmpty()
        val raw = openPinnedRawSocket(h, port)
        return wrapVerifiedRawSocket(raw, h, port)
    }

    override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int
    ): Socket {
        val h = host.orEmpty()
        val raw = openPinnedRawSocket(h, port, localHost, localPort)
        return wrapVerifiedRawSocket(raw, h, port)
    }

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        createDirectAddressSocket(host, port, null, 0)

    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int
    ): Socket = createDirectAddressSocket(address, port, localAddress, localPort)

    private fun createDirectAddressSocket(
        target: InetAddress?,
        port: Int,
        localAddr: InetAddress?,
        localPort: Int
    ): Socket {
        val addr = target ?: throw SecurityException("目标地址为空")
        if (SafePublicHttpsTransport.isForbiddenPrivateOrLocalAddress(addr) ||
            pinnedAddresses.none { it.address.contentEquals(addr.address) }
        ) {
            throw SecurityException("安全沙箱已阻断未授权的直接 IP TLS 连接")
        }
        val labelHost = addr.hostName.orEmpty().ifEmpty { addr.hostAddress.orEmpty() }
        val raw = rawSocketSupplier()
        try {
            if (localAddr != null) {
                raw.bind(InetSocketAddress(localAddr, localPort))
            }
            raw.connect(InetSocketAddress(addr, port), effectiveConnectTimeoutMs())
            return wrapVerifiedRawSocket(raw, labelHost, port)
        } catch (sec: SecurityException) {
            runCatching { raw.close() }
            throw sec
        } catch (ioe: IOException) {
            runCatching { raw.close() }
            throw ioe
        } catch (t: Throwable) {
            runCatching { raw.close() }
            throw IOException("直接 IP TLS 套接字连接失败: ${t.message}", t)
        }
    }
}
