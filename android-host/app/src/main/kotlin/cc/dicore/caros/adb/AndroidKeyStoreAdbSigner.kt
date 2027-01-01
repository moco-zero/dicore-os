package cc.dicore.caros.adb

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * 基于 Android 硬件级 `AndroidKeyStore` 的 RSA-2048 本机 ADB `CMD_AUTH` 签名器。
 *
 * 核心能力：
 * 1. 优先复用设备已信任的 `dicore.adb.local` 或历史兼容别名 `caros.map.local` 密钥对；
 * 2. 若本机尚无密钥，则在 `AndroidKeyStore` 安全硬件域内按需生成 2048 位 RSA 签名密钥（私钥永不出硬件库）；
 * 3. 使用 `NONEwithRSA` 对 35 字节 ASN.1 SHA-1 `DigestInfo` 完成符合 `ro.adb.secure=1` `adbd` 规范的 `AUTH_SIGNATURE`；
 * 4. 严格遵循 AOSP `libcrypto_utils/android_pubkey.cpp` 编码 524 字节小端 `RSAPublicKey` 二进制结构以支持首次信任配对。
 */
object AndroidKeyStoreAdbSigner : AdbChallengeSigner {

    const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
    const val PRIMARY_KEY_ALIAS = "dicore.adb.local"
    const val LEGACY_COMPAT_KEY_ALIAS = "caros.map.local"
    const val ADB_KEY_COMMENT = "dicore@caros"

    /** ASN.1 SHA-1 DigestInfo 固定总长度（15 字节算法头 + 20 字节挑战 Token = 35 字节）。 */
    const val SHA1_DIGEST_INFO_BYTES = 35
    /** AOSP RSA-2048 公钥结构体固定字节长度（4 + 4 + 256 + 256 + 4 = 524 字节）。 */
    const val ANDROID_PUBKEY_STRUCT_BYTES = 524
    private const val RSA_2048_WORDS = 64
    private const val RSA_2048_BYTES = 256

    private val keyLock = Any()

    /** 仅供 L3 无头 JVM 单测注入标准 JCA RSA 密钥对验证签名与 524 字节公钥编码逻辑。 */
    @Volatile
    internal var testKeyPairOverride: KeyPair? = null

    /** 仅供 L3 无头 JVM 单测验证 `allowAutoCreate = false` 不静默建钥、`allowAutoCreate = true` 按需建钥契约。 */
    @Volatile
    internal var testKeyPairGeneratorHook: (() -> KeyPair?)? = null

    override fun signDigestInfo(digestInfo: ByteArray, allowAutoCreate: Boolean): ByteArray? {
        if (digestInfo.size != SHA1_DIGEST_INFO_BYTES) return null
        val keyPair = resolveOrGenerateIdentity(autoCreate = allowAutoCreate) ?: return null
        return runCatching {
            val sig = Signature.getInstance("NONEwithRSA")
            sig.initSign(keyPair.private)
            sig.update(digestInfo)
            sig.sign()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    override fun getEnrollPublicKey(): ByteArray? {
        val keyPair = resolveOrGenerateIdentity(autoCreate = true) ?: return null
        val rsaPub = keyPair.public as? RSAPublicKey ?: return null
        return runCatching { encodeAndroidAdbPublicKeyPayload(rsaPub, ADB_KEY_COMMENT) }.getOrNull()
    }

    /** 检查当前 `AndroidKeyStore` 是否已存在可用 ADB RSA 密钥（不主动触发创建）。 */
    fun hasExistingIdentity(): Boolean = resolveOrGenerateIdentity(autoCreate = false) != null

    private fun resolveOrGenerateIdentity(autoCreate: Boolean): KeyPair? {
        testKeyPairOverride?.let { return it }
        synchronized(keyLock) {
            testKeyPairOverride?.let { return it }
            testKeyPairGeneratorHook?.let { generator ->
                if (!autoCreate) return null
                val created = generator()
                if (created != null) {
                    testKeyPairOverride = created
                }
                return created
            }
            return try {
                val ks = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
                loadAliasFromStore(ks, PRIMARY_KEY_ALIAS)?.let { return it }
                loadAliasFromStore(ks, LEGACY_COMPAT_KEY_ALIAS)?.let { return it }
                if (!autoCreate) return null
                generateKeyStoreRsa2048Identity()
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun loadAliasFromStore(ks: KeyStore, alias: String): KeyPair? {
        if (!ks.containsAlias(alias)) return null
        val priv = ks.getKey(alias, null) as? PrivateKey ?: return null
        val pub = ks.getCertificate(alias)?.publicKey as? RSAPublicKey ?: return null
        return KeyPair(pub, priv)
    }

    private fun generateKeyStoreRsa2048Identity(): KeyPair? = runCatching {
        val now = System.currentTimeMillis()
        val kpg = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_RSA,
            ANDROID_KEYSTORE_PROVIDER
        )
        val spec = KeyGenParameterSpec.Builder(
            PRIMARY_KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
        )
            .setKeySize(2048)
            .setDigests(
                KeyProperties.DIGEST_NONE,
                KeyProperties.DIGEST_SHA1,
                KeyProperties.DIGEST_SHA256
            )
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
            .setCertificateSubject(X500Principal("CN=DiCore CarOS Local ADB"))
            .setCertificateSerialNumber(BigInteger.ONE)
            .setCertificateNotBefore(Date(now - 86_400_000L))
            .setCertificateNotAfter(Date(now + 315_360_000_000L))
            .build()
        kpg.initialize(spec)
        kpg.generateKeyPair()
    }.getOrNull()

    /**
     * 按 AOSP `android_pubkey_encode` 规范将 RSA-2048 公钥编码为 524 字节小端二进制结构。
     */
    internal fun encodeAndroidRsaPublicKeyStruct(pubKey: RSAPublicKey): ByteArray {
        val n = pubKey.modulus
        require(n.bitLength() == 2048 && n.testBit(0)) {
            "ADB 公钥模数必须为 2048 位正奇数 (实际 bitLength=${n.bitLength()})"
        }
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0 = n.mod(r32)
        // n0inv = - (n[0]^-1) mod 2^32，满足 (n * n0inv + 1) % 2^32 == 0
        val n0inv = r32.subtract(n0.modInverse(r32)).mod(r32).toLong().toInt()
        val rr = BigInteger.ONE.shiftLeft(4096).mod(n)

        val buf = ByteBuffer.allocate(ANDROID_PUBKEY_STRUCT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(RSA_2048_WORDS)
        buf.putInt(n0inv)
        buf.put(toLittleEndian256(n))
        buf.put(toLittleEndian256(rr))
        buf.putInt(pubKey.publicExponent.toInt())
        return buf.array()
    }

    /**
     * 构造 `AUTH_RSAPUBLICKEY` 帧负载：`<Base64(524B struct)> <comment>\0`。
     */
    internal fun encodeAndroidAdbPublicKeyPayload(
        pubKey: RSAPublicKey,
        comment: String = ADB_KEY_COMMENT
    ): ByteArray {
        val rawStruct = encodeAndroidRsaPublicKeyStruct(pubKey)
        val b64 = Base64.encodeToString(rawStruct, Base64.NO_WRAP)
        return "$b64 $comment\u0000".toByteArray(Charsets.US_ASCII)
    }

    private fun toLittleEndian256(value: BigInteger): ByteArray {
        val be = value.toByteArray()
        val le = ByteArray(RSA_2048_BYTES)
        var src = be.size - 1
        var dst = 0
        while (src >= 0 && dst < RSA_2048_BYTES) {
            le[dst++] = be[src--]
        }
        return le
    }
}
