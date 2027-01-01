package cc.dicore.caros.adb

import android.util.Base64
import cc.dicore.caros.ffi.RustCoreBridge
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPublicKey

/**
 * L3 Android 宿主安全回归测试：验证 `AndroidKeyStoreAdbSigner` 的 RSA-2048 `NONEwithRSA` `CMD_AUTH` 挑战签名、
 * AOSP 524 字节 `RSAPublicKey` 公钥结构数学正确性以及一键自授权脚本真实失败码透传契约。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class AndroidKeyStoreAdbSignerTest {

    companion object {
        /** 与 `crates/dicore-adb/src/protocol.rs` 完全一致的 15 字节 ASN.1 SHA-1 DigestInfo 算法前缀。 */
        private val ASN1_SHA1_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2B, 0x0E,
            0x03, 0x02, 0x1A, 0x05, 0x00, 0x04, 0x14
        )
    }

    @After
    fun tearDown() {
        AndroidKeyStoreAdbSigner.testKeyPairOverride = null
        AndroidKeyStoreAdbSigner.testKeyPairGeneratorHook = null
    }

    @Test
    fun testRsa2048DigestInfoSignatureMatchesAdbdSha1WithRsaVerification() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        AndroidKeyStoreAdbSigner.testKeyPairOverride = kp

        // 1. 非 35 字节非法挑战摘要必须立即拒绝返回 null
        assertNull(AndroidKeyStoreAdbSigner.signDigestInfo(ByteArray(20)))
        assertNull(AndroidKeyStoreAdbSigner.signDigestInfo(ByteArray(36)))

        // 2. 模拟 ro.adb.secure=1 adbd 下发 20 字节 SHA-1 挑战 Token，封装为 35 字节 DigestInfo 后执行签名
        val rawChallenge = "dicore-dilink4-adb-auth-challenge".toByteArray(Charsets.UTF_8)
        val token20 = MessageDigest.getInstance("SHA-1").digest(rawChallenge)
        assertEquals(20, token20.size)

        val digestInfo35 = ASN1_SHA1_PREFIX + token20
        assertEquals(35, digestInfo35.size)

        val signature = AndroidKeyStoreAdbSigner.signDigestInfo(digestInfo35)
        assertNotNull("有效 35 字节 DigestInfo 必须产出非空 RSA-2048 签名", signature)
        assertEquals(256, signature!!.size)

        // 3. 使用标准 JCA SHA1withRSA 公钥验签，证明 build_sha1_digest_info + NONEwithRSA 与 adbd RSA_verify 100% 等价
        val verifier = Signature.getInstance("SHA1withRSA").apply {
            initVerify(kp.public)
            update(rawChallenge)
        }
        assertTrue("生成的 AUTH_SIGNATURE 必须通过标准 RSA-SHA1 公钥密码学校验", verifier.verify(signature))

        // 4. 直接做 RSA 模幂验算 sig^e mod n，确认末尾 35 字节与 DigestInfo 完全一致（兼容任意随机 20 字节 adbd Token）
        val rsaPub = kp.public as RSAPublicKey
        val recovered = BigInteger(1, signature).modPow(rsaPub.publicExponent, rsaPub.modulus).toByteArray()
        val tail35 = recovered.copyOfRange(recovered.size - 35, recovered.size)
        assertArrayEquals(digestInfo35, tail35)
    }

    @Test
    fun testAosp524ByteRsaPublicKeyEncodingAndAuthorizeScriptNoExitCodeMasking() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        AndroidKeyStoreAdbSigner.testKeyPairOverride = kp
        val rsaPub = kp.public as RSAPublicKey

        val payload = AndroidKeyStoreAdbSigner.getEnrollPublicKey()
        assertNotNull(payload)
        assertEquals(0, payload!!.last().toInt())

        val text = String(payload, 0, payload.size - 1, Charsets.US_ASCII)
        assertTrue(text.endsWith(" ${AndroidKeyStoreAdbSigner.ADB_KEY_COMMENT}"))
        val b64Part = text.substringBefore(' ')
        val decodedStruct = Base64.decode(b64Part, Base64.DEFAULT)
        assertEquals(AndroidKeyStoreAdbSigner.ANDROID_PUBKEY_STRUCT_BYTES, decodedStruct.size)

        val buf = ByteBuffer.wrap(decodedStruct).order(ByteOrder.LITTLE_ENDIAN)
        val words = buf.int
        val n0inv = Integer.toUnsignedLong(buf.int)
        val modLe = ByteArray(256).also { buf.get(it) }
        val rrLe = ByteArray(256).also { buf.get(it) }
        val exponent = buf.int

        assertEquals(64, words)
        assertEquals(rsaPub.publicExponent.toInt(), exponent)

        val r32 = BigInteger.ONE.shiftLeft(32)
        val checkInv = rsaPub.modulus.mod(r32)
            .multiply(BigInteger.valueOf(n0inv))
            .add(BigInteger.ONE)
            .mod(r32)
        assertEquals("Montgomery 参数必须满足 (n * n0inv + 1) mod 2^32 == 0", BigInteger.ZERO, checkInv)

        val decodedMod = BigInteger(1, modLe.reversedArray())
        val decodedRr = BigInteger(1, rrLe.reversedArray())
        assertEquals(rsaPub.modulus, decodedMod)
        assertEquals(BigInteger.ONE.shiftLeft(4096).mod(rsaPub.modulus), decodedRr)

        // 校验 JVM 离线兜底自授权与无线 ADB 切换脚本同样不以无条件 echo AUTH_DONE / echo ADB_ON 掩盖退出码
        val authScript = RustCoreBridge.getOneClickAuthorizeScript()
        assertFalse(authScript.endsWith("; echo AUTH_DONE"))
        assertTrue(authScript.contains("exit \"\$rc\""))
        assertTrue(RustCoreBridge.getToggleWirelessAdbScript(true).contains("exit \"\$rc\""))
        assertTrue(RustCoreBridge.getToggleWirelessAdbScript(false).contains("exit \"\$rc\""))
    }

    @Test
    fun testAllowAutoCreateFalseNeverSilentlyGeneratesKeyPairWhileInteractiveTrueCreatesIdentity() {
        AndroidKeyStoreAdbSigner.testKeyPairOverride = null
        var keyGenInvocations = 0
        AndroidKeyStoreAdbSigner.testKeyPairGeneratorHook = {
            keyGenInvocations++
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        }

        val token20 = MessageDigest.getInstance("SHA-1").digest("silent-probe".toByteArray(Charsets.UTF_8))
        val digestInfo35 = ASN1_SHA1_PREFIX + token20

        // 1. 初始无密钥，且后台静默调用 (allowAutoCreate = false 及默认单参重载) 严禁触发自动建钥
        assertFalse(AndroidKeyStoreAdbSigner.hasExistingIdentity())
        assertNull(AndroidKeyStoreAdbSigner.signDigestInfo(digestInfo35, allowAutoCreate = false))
        assertNull(AndroidKeyStoreAdbSigner.signDigestInfo(digestInfo35))
        assertEquals("后台 allowEnroll=false 路径严禁静默生成 KeyStore 密钥对", 0, keyGenInvocations)
        assertFalse(AndroidKeyStoreAdbSigner.hasExistingIdentity())

        // 2. 用户主动点击交互配对入口 (allowAutoCreate = true) 方可按需生成 RSA-2048 密钥对并完成签名
        val sig = AndroidKeyStoreAdbSigner.signDigestInfo(digestInfo35, allowAutoCreate = true)
        assertNotNull(sig)
        assertEquals(256, sig!!.size)
        assertEquals(1, keyGenInvocations)
        assertTrue(AndroidKeyStoreAdbSigner.hasExistingIdentity())
    }
}
