package cc.dicore.caros.ota

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * 模拟器本地 HTTPS 回环（`https://127.0.0.1:18443/...`）固定 X.509 证书指纹 TLS 连接器。
 *
 * 安全红线：
 * 1. **严格仅在 `versionName.endsWith("-sim") && !isRealBydHardwareActive` 时允许启用**，正式发版包与实车环境 100% 硬禁用；
 * 2. 仅放行 `https://127.0.0.1:18443/...`（单测可通过 `internal` 端口钩子注入临时本地回环端口），绝不放行明文 `http://` 或任何局域网/外网 IP；
 * 3. 在 TLS 握手层强制以恒定时间（`MessageDigest.isEqual`）比对对端叶证书 DER `SHA-256 == expectedCertSha256`，不匹配立即断开。
 */
internal object SimLoopbackPinnedTls {

    /** 车机仿真器约定的默认本地 HTTPS OTA 服务端口。 */
    const val DEFAULT_SIM_LOOPBACK_PORT = 18443

    private val LOOPBACK_IPV4_BYTES = byteArrayOf(127, 0, 0, 1)

    /** 仅供 L3 Robolectric 单测绑定随机空闲本地 TLS 端口使用（`@JvmSynthetic` 对 Java/JS 不可见）。 */
    @Volatile
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var loopbackPortOverrideForTest: Int? = null

    /** 判断目标 URL 是否命中模拟器专属的 `https://127.0.0.1:18443/...` 回环地址。 */
    fun isSimLoopbackHttpsUrl(rawUrl: String): Boolean {
        val parsed = runCatching { URL(rawUrl.trim()) }.getOrNull() ?: return false
        if (!parsed.protocol.equals("https", ignoreCase = true)) return false
        if (!parsed.userInfo.isNullOrEmpty()) return false
        val host = parsed.host?.trim().orEmpty()
        if (host != "127.0.0.1") return false
        val allowedPort = loopbackPortOverrideForTest ?: DEFAULT_SIM_LOOPBACK_PORT
        return parsed.port == allowedPort
    }

    /** 解码并校验 64 位十六进制 SHA-256 证书指纹（非法或为空时返回 `null`）。 */
    fun decodeCertSha256Hex(rawHex: String): ByteArray? {
        val clean = rawHex.trim().lowercase(Locale.ROOT)
        if (clean.length != 64) return null
        val out = ByteArray(32)
        var i = 0
        while (i < 64) {
            val hi = Character.digit(clean[i], 16)
            val lo = Character.digit(clean[i + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i / 2] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        return out
    }

    /** 打开绑定了对端叶证书 DER `SHA-256` 强核验与 `127.0.0.1` 套接字锁定的 [HttpsURLConnection]。 */
    fun openPinnedLoopbackConnection(
        targetUrl: URL,
        expectedCertSha256Bytes: ByteArray,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): HttpsURLConnection {
        val allowedPort = loopbackPortOverrideForTest ?: DEFAULT_SIM_LOOPBACK_PORT
        if (!targetUrl.protocol.equals("https", ignoreCase = true) ||
            targetUrl.host != "127.0.0.1" ||
            targetUrl.port != allowedPort
        ) {
            throw SecurityException("模拟器回环 TLS 仅允许连接 https://127.0.0.1:$allowedPort")
        }
        if (expectedCertSha256Bytes.size != 32) {
            throw SecurityException("模拟器回环 TLS 缺少有效的 32 字节证书 SHA-256 指纹")
        }

        val trustManager = object : X509ExtendedTrustManager() {
            private fun verifyPinnedServerChain(chain: Array<out X509Certificate>?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("模拟器回环 HTTPS 服务未返回 X.509 证书")
                }
                val leafDer = chain[0].encoded
                val actualSha256 = MessageDigest.getInstance("SHA-256").digest(leafDer)
                if (!MessageDigest.isEqual(expectedCertSha256Bytes, actualSha256)) {
                    throw CertificateException("模拟器本地 HTTPS 证书 SHA-256 指纹不匹配，已阻断连接")
                }
            }

            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("客户端证书认证不受支持")
            }

            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
                throw CertificateException("客户端证书认证不受支持")
            }

            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
                throw CertificateException("客户端证书认证不受支持")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                verifyPinnedServerChain(chain)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
                verifyPinnedServerChain(chain)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
                verifyPinnedServerChain(chain)
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())

        val conn = (targetUrl.openConnection(Proxy.NO_PROXY) as? HttpsURLConnection)
            ?: throw IOException("无法打开 HTTPS 回环连接")
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = false
        conn.sslSocketFactory = LoopbackOnlySslSocketFactory(
            delegate = sslContext.socketFactory,
            allowedPort = allowedPort,
            connectTimeoutMs = connectTimeoutMs
        )
        conn.hostnameVerifier = HostnameVerifier { hostname, session ->
            if (hostname != "127.0.0.1") return@HostnameVerifier false
            val peerLeaf = runCatching { session.peerCertificates.firstOrNull() }.getOrNull()
                ?: return@HostnameVerifier false
            val actualSha = MessageDigest.getInstance("SHA-256").digest(peerLeaf.encoded)
            MessageDigest.isEqual(expectedCertSha256Bytes, actualSha)
        }
        return conn
    }

    private class LoopbackOnlySslSocketFactory(
        private val delegate: SSLSocketFactory,
        private val allowedPort: Int,
        private val connectTimeoutMs: Int
    ) : SSLSocketFactory() {

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        private fun connectStrictLoopback(port: Int): Socket {
            if (port != allowedPort) {
                throw SecurityException("模拟器回环 TLS 端口越界: $port != $allowedPort")
            }
            val addr = InetAddress.getByAddress("127.0.0.1", LOOPBACK_IPV4_BYTES)
            val raw = Socket(Proxy.NO_PROXY)
            try {
                raw.connect(InetSocketAddress(addr, port), connectTimeoutMs.coerceAtLeast(1_000))
                return delegate.createSocket(raw, "127.0.0.1", port, true)
            } catch (t: Throwable) {
                runCatching { raw.close() }
                throw t
            }
        }

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
            val sock = s ?: throw SecurityException("底层回环套接字为空")
            val peer = sock.inetAddress
            if (host != "127.0.0.1" || port != allowedPort || peer == null || !peer.address.contentEquals(LOOPBACK_IPV4_BYTES)) {
                runCatching { sock.close() }
                throw SecurityException("模拟器回环 TLS 拦截了非 127.0.0.1:$allowedPort 套接字")
            }
            return delegate.createSocket(sock, "127.0.0.1", port, autoClose)
        }

        override fun createSocket(host: String?, port: Int): Socket {
            if (host != "127.0.0.1") throw SecurityException("非回环主机禁止使用模拟器 TLS 工厂: $host")
            return connectStrictLoopback(port)
        }

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            createSocket(host, port)

        override fun createSocket(host: InetAddress?, port: Int): Socket {
            if (host == null || !host.address.contentEquals(LOOPBACK_IPV4_BYTES)) {
                throw SecurityException("非 127.0.0.1 地址禁止使用模拟器 TLS 工厂")
            }
            return connectStrictLoopback(port)
        }

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int
        ): Socket = createSocket(address, port)
    }
}
