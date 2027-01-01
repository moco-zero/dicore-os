package cc.dicore.caros.bridge

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import javax.net.ssl.SSLSocketFactory

/**
 * 固定公网 IP 的 TLS 套接字包装工厂。
 *
 * 在 TLS 握手与任何 HTTP 请求头（如 `Authorization`）/请求体发送前，
 * 强制核验底层已连接 TCP [Socket] 的真实远端 [InetAddress]：
 * 1. 严禁落入任何回环、私网、链路本地、CGNAT、ULA 或 NAT64 内网地址；
 * 2. 必须命中预解析阶段锁定的公网 IP 白名单 [pinnedAddresses]，彻底封堵 `TTL=0` 底层套接字二次解析 DNS 重绑定。
 */
internal class PinnedPublicIpSslSocketFactory(
    private val delegate: SSLSocketFactory,
    private val pinnedAddresses: List<InetAddress>
) : SSLSocketFactory() {

    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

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
        val first = pinnedAddresses.firstOrNull()
            ?: throw SecurityException("缺少已验证的固定公网 IP: $host")
        if (SafePublicHttpsTransport.isForbiddenPrivateOrLocalAddress(first)) {
            throw SecurityException("安全沙箱已阻断内网固定地址连接: $host")
        }
        val pinned = InetAddress.getByAddress(host, first.address)
        val raw = Socket(Proxy.NO_PROXY)
        if (localAddr != null) {
            raw.bind(InetSocketAddress(localAddr, localPort))
        }
        raw.connect(InetSocketAddress(pinned, port))
        return raw
    }

    override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
        val sock = s ?: throw SecurityException("TLS 底层套接字为空")
        verifyConnectedPeerOrClose(sock, host.orEmpty())
        return delegate.createSocket(sock, host, port, autoClose)
    }

    override fun createSocket(host: String?, port: Int): Socket {
        val h = host.orEmpty()
        val raw = openPinnedRawSocket(h, port)
        verifyConnectedPeerOrClose(raw, h)
        return delegate.createSocket(raw, h, port, true)
    }

    override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int
    ): Socket {
        val h = host.orEmpty()
        val raw = openPinnedRawSocket(h, port, localHost, localPort)
        verifyConnectedPeerOrClose(raw, h)
        return delegate.createSocket(raw, h, port, true)
    }

    override fun createSocket(host: InetAddress?, port: Int): Socket {
        val addr = host ?: throw SecurityException("目标地址为空")
        if (SafePublicHttpsTransport.isForbiddenPrivateOrLocalAddress(addr) ||
            pinnedAddresses.none { it.address.contentEquals(addr.address) }
        ) {
            throw SecurityException("安全沙箱已阻断未授权的直接 IP TLS 连接")
        }
        return delegate.createSocket(addr, port)
    }

    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int
    ): Socket {
        val addr = address ?: throw SecurityException("目标地址为空")
        if (SafePublicHttpsTransport.isForbiddenPrivateOrLocalAddress(addr) ||
            pinnedAddresses.none { it.address.contentEquals(addr.address) }
        ) {
            throw SecurityException("安全沙箱已阻断未授权的直接 IP TLS 连接")
        }
        return delegate.createSocket(addr, port, localAddress, localPort)
    }
}
