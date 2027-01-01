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
     * @param digestInfo 35 字节 ASN.1 SHA-1 DigestInfo
     * @param allowAutoCreate 仅在用户主动交互配对入口 (`allowEnroll == true`) 为 `true` 时允许按需生成 KeyStore 密钥；
     *                        后台静默调用与状态探针 (`false`) 仅加载已有密钥，严禁静默建钥。
     * @return 256 字节（RSA-2048）签名字节数组；密钥不存在或签名失败时返回 `null`。
     */
    fun signDigestInfo(digestInfo: ByteArray, allowAutoCreate: Boolean): ByteArray?

    /** 兼容单参数调用：默认关闭自动建钥 (`allowAutoCreate = false`)。 */
    fun signDigestInfo(digestInfo: ByteArray): ByteArray? =
        signDigestInfo(digestInfo, allowAutoCreate = false)

    /**
     * 获取 Android `adbd` `AUTH_RSAPUBLICKEY (arg0=3)` 标准格式公钥负载（524 字节小端结构 Base64 + `" dicore@caros\u0000"`），
     * 仅在用户主动触发交互式授权且本机 `adbd` 尚未信任当前密钥时调用。
     */
    fun getEnrollPublicKey(): ByteArray?
}
