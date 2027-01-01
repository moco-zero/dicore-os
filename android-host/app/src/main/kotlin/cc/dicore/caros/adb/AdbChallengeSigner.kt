package cc.dicore.caros.adb

/**
 * 供 Rust 微内核 `LocalAdbClient` 跨 JNI 回调的本机 ADB `CMD_AUTH` 挑战签名接口。
 *
 * 注意：方法名与字节数组签名被 `crates/dicore-ffi/src/adb_keystore_signer.rs` 通过 JNI 反射调用，
 * 已在 `proguard-rules.pro` 中显式 `-keep` 保护，严禁重命名。
 */
interface AdbChallengeSigner {
    /**
     * 对 `dicore-adb` 组装好的 35 字节 ASN.1 SHA-1 DigestInfo 执行 RSA PKCS#1 v1.5 (`NONEwithRSA`) 私钥签名。
     *
     * @return 256 字节（RSA-2048）签名字节数组；密钥不可用或签名失败时返回 `null`。
     */
    fun signDigestInfo(digestInfo: ByteArray): ByteArray?

    /**
     * 获取 Android `adbd` `AUTH_RSAPUBLICKEY (arg0=3)` 标准格式公钥负载（524 字节小端结构 Base64 + `" dicore@caros\u0000"`），
     * 仅在用户主动触发交互式授权且本机 `adbd` 尚未信任当前密钥时调用。
     */
    fun getEnrollPublicKey(): ByteArray?
}
