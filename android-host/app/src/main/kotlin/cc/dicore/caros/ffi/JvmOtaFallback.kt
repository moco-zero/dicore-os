package cc.dicore.caros.ffi

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Locale

/**
 * 宿主机纯 JVM / Robolectric L3 单测环境下的 `dicore-ota` 1:1 契约镜像。
 *
 * 与 Rust `crates/dicore-ota` + `jni_ota.rs` 保持 100% 字节级一致：
 * 1. 基于 JDK 标准 JCA `Ed25519`（RFC 8032）校验 12 段规范化签名原文；
 * 2. 执行 `versionCode > currentVersionCode` 防降级门禁与双变体智能选包；
 * 3. `16 KB` 分块流式校验 APK `PK\x03\x04` 魔数头、字节长度与 `MessageDigest.isEqual` 恒定时间 `SHA-256`；
 * 4. 校验 `D / R / N` 挡与 `speedKmh > 0.1` 驻车 P 挡安装门禁。
 */
internal object JvmOtaFallback {

    /** 与 Rust `dicore_ota::DEFAULT_OTA_PUBKEY_HEX` 完全一致的正式版永久内置 32 字节 Ed25519 公钥。 */
    const val DEFAULT_OTA_PUBKEY_HEX =
        "1d50131b9dae441b1a627f5aa872763d74ecb739ced30acfa7f4fffc13df04e8"

    private const val OTA_CANONICAL_PREFIX = "dicore-ota-v1"
    private const val OTA_SCHEMA_VERSION = 1
    private const val MAX_OTA_PACKAGE_BYTES = 250L * 1024L * 1024L
    private const val MAX_PARKED_SPEED_KMH = 0.1

    /** RFC 8410 Ed25519 `SubjectPublicKeyInfo` ASN.1 DER 固定 12 字节前缀（OID `1.3.101.112`）。 */
    private val ED25519_X509_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    )

    /** 仅供 L3 Robolectric 单元测试注入临时生成的 Ed25519 测试公钥（`@JvmSynthetic` 对 Java/JS 不可见）。 */
    @Volatile
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var pubkeyHexOverrideForTest: String? = null

    fun resetForTest() {
        pubkeyHexOverrideForTest = null
    }

    fun activePubkeyHex(): String {
        val overrideKey = pubkeyHexOverrideForTest?.trim().orEmpty()
        if (overrideKey.isNotEmpty()) return overrideKey
        val envKey = System.getenv("DICORE_OTA_PUBKEY_HEX")?.trim().orEmpty()
        return if (envKey.isNotEmpty()) envKey else DEFAULT_OTA_PUBKEY_HEX
    }

    fun verifyAndEvaluateManifest(
        manifestJson: String,
        currentVersionCode: Int,
        currentIsBydDirect: Boolean,
        uid2000Ready: Boolean,
        preferStandardLauncher: Boolean
    ): String {
        if (currentVersionCode < 0) {
            return errorJson("INVALID_PAYLOAD", "当前宿主 versionCode 非法 ($currentVersionCode)")
        }
        val root = runCatching { JSONObject(manifestJson) }.getOrNull()
            ?: return errorJson("INVALID_PAYLOAD", "升级清单 JSON 解析失败")

        val schemaVersion = root.optInt("schemaVersion", -1)
        if (schemaVersion != OTA_SCHEMA_VERSION) {
            return errorJson("INVALID_PAYLOAD", "不支持的升级清单 schemaVersion=$schemaVersion，当前仅支持版本 1")
        }
        val versionCode = root.optInt("versionCode", 0)
        if (versionCode <= 0) {
            return errorJson("INVALID_PAYLOAD", "升级清单 versionCode 必须大于 0")
        }
        val versionName = root.optString("versionName", "")
        val publishedAt = root.optString("publishedAt", "")
        val minCompatibleCode = root.optInt("minCompatibleCode", 0)
        if (minCompatibleCode < 0) {
            return errorJson("INVALID_PAYLOAD", "升级清单 minCompatibleCode 非法")
        }
        validateSingleLineField(versionName, "versionName")?.let { return errorJson("INVALID_PAYLOAD", it) }
        validateSingleLineField(publishedAt, "publishedAt")?.let { return errorJson("INVALID_PAYLOAD", it) }

        val packagesObj = root.optJSONObject("packages")
            ?: return errorJson("INVALID_PAYLOAD", "升级清单缺少 packages 字段")
        val bydObj = packagesObj.optJSONObject("bydDirect")
            ?: return errorJson("INVALID_PAYLOAD", "升级清单缺少 packages.bydDirect")
        val stdObj = packagesObj.optJSONObject("standardLauncher")
            ?: return errorJson("INVALID_PAYLOAD", "升级清单缺少 packages.standardLauncher")

        val bydPkg = parseAndValidateAsset(bydObj, "packages.bydDirect")
            .getOrElse { return errorJson("INVALID_PAYLOAD", it.message ?: "bydDirect 字段非法") }
        val stdPkg = parseAndValidateAsset(stdObj, "packages.standardLauncher")
            .getOrElse { return errorJson("INVALID_PAYLOAD", it.message ?: "standardLauncher 字段非法") }

        val changelogArr = root.optJSONArray("changelog") ?: JSONArray()
        val changelogList = ArrayList<String>(changelogArr.length())
        for (i in 0 until changelogArr.length()) {
            changelogList.add(changelogArr.optString(i, ""))
        }

        val sigHex = root.optString("signatureEd25519", "").trim()
        val sigBytes = decodeExactHex(sigHex, 64)
            ?: return errorJson("INVALID_PAYLOAD", "升级清单 signatureEd25519 必须为 128 位十六进制字符串")
        val pubBytes = decodeExactHex(activePubkeyHex().trim(), 32)
            ?: return errorJson("INVALID_PAYLOAD", "OTA Ed25519 公钥格式非法")

        val canonical = buildString {
            append(OTA_CANONICAL_PREFIX).append('\n')
            append(versionCode).append('\n')
            append(versionName).append('\n')
            append(minCompatibleCode).append('\n')
            append(publishedAt).append('\n')
            append(bydPkg.fileName).append('\n')
            append(bydPkg.size).append('\n')
            append(bydPkg.sha256Lower).append('\n')
            append(stdPkg.fileName).append('\n')
            append(stdPkg.size).append('\n')
            append(stdPkg.sha256Lower).append('\n')
            append(changelogList.joinToString("\n"))
        }

        val sigVerified = verifyEd25519Signature(pubBytes, canonical.toByteArray(Charsets.UTF_8), sigBytes)
        if (!sigVerified) {
            return errorJson(
                "INVALID_PAYLOAD",
                "升级清单 Ed25519 数字签名校验失败，清单元数据可能已被篡改或签名密钥不匹配"
            )
        }

        if (versionCode < currentVersionCode) {
            return errorJson(
                "CONFLICT",
                "安全防降级拦截：更新源清单版本 (Build $versionCode) 低于当前已安装版本 (Build $currentVersionCode)"
            )
        }

        val selectedVariant = when {
            !uid2000Ready -> "bydDirect"
            preferStandardLauncher || !currentIsBydDirect -> "standardLauncher"
            else -> "bydDirect"
        }
        val selectedAsset = if (selectedVariant == "standardLauncher") stdPkg else bydPkg
        val canSwitchStd = uid2000Ready && currentIsBydDirect

        if (versionCode > currentVersionCode && currentVersionCode < minCompatibleCode) {
            return errorJson(
                "CONFLICT",
                "当前版本 (Build $currentVersionCode) 低于目标版本最低在线升级基线 (Build $minCompatibleCode)，请使用手机扫码快传升级"
            )
        }

        val hasUpdate = versionCode > currentVersionCode
        val upToDate = versionCode == currentVersionCode

        return JSONObject()
            .put("ok", true)
            .put("hasUpdate", hasUpdate)
            .put("upToDate", upToDate)
            .put("versionCode", versionCode)
            .put("versionName", versionName)
            .put("minCompatibleCode", minCompatibleCode)
            .put("publishedAt", publishedAt)
            .put("changelog", JSONArray(changelogList))
            .put("selectedVariant", selectedVariant)
            .put("canSwitchToStandardLauncher", canSwitchStd)
            .put("selectedPackage", selectedAsset.toJson())
            .put(
                "packages",
                JSONObject()
                    .put("bydDirect", bydPkg.toJson())
                    .put("standardLauncher", stdPkg.toJson())
            )
            .toString()
    }

    fun verifyApkFile(apkPath: String, expectedSize: Long, expectedSha256Hex: String): String {
        if (expectedSize < 4L) {
            return errorJson("INVALID_PAYLOAD", "期望 APK 字节大小非法 ($expectedSize)")
        }
        val expectedDigest = decodeExactHex(expectedSha256Hex.trim(), 32)
            ?: return errorJson("INVALID_PAYLOAD", "期望 APK SHA-256 必须为 64 位十六进制字符串")
        val file = File(apkPath)
        if (!file.isFile) {
            return errorJson("IO_FAILURE", "无法打开待校验的升级安装包: $apkPath")
        }

        return try {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(16 * 1024)
            val magic = ByteArray(4)
            var magicFilled = 0
            var totalRead = 0L

            FileInputStream(file).use { fis ->
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    if (magicFilled < 4) {
                        val copyLen = minOf(4 - magicFilled, n)
                        System.arraycopy(buf, 0, magic, magicFilled, copyLen)
                        magicFilled += copyLen
                        if (magicFilled == 4 && !isApkZipMagic(magic)) {
                            return errorJson("INVALID_PAYLOAD", "下载文件不是合法的 APK (ZIP) 二进制安装包")
                        }
                    }
                    totalRead += n
                    if (totalRead > expectedSize) {
                        return errorJson(
                            "INVALID_PAYLOAD",
                            "升级包实际文件大小超出清单声明大小 (实际 > $expectedSize 字节)"
                        )
                    }
                    md.update(buf, 0, n)
                }
            }
            if (magicFilled < 4 || !isApkZipMagic(magic)) {
                return errorJson("INVALID_PAYLOAD", "下载文件长度不足或不是合法的 APK 安装包")
            }
            if (totalRead != expectedSize) {
                return errorJson(
                    "INVALID_PAYLOAD",
                    "升级包字节大小不匹配：清单声明 $expectedSize 字节，实际下载 $totalRead 字节"
                )
            }
            val actualDigest = md.digest()
            if (!MessageDigest.isEqual(expectedDigest, actualDigest)) {
                return errorJson(
                    "INVALID_PAYLOAD",
                    "升级包 SHA-256 哈希校验不一致，已拒绝安装并丢弃损坏文件"
                )
            }
            JSONObject()
                .put("ok", true)
                .put("size", expectedSize)
                .put("sha256", actualDigest.joinToString("") { "%02x".format(it) })
                .toString()
        } catch (t: Throwable) {
            errorJson("IO_FAILURE", "读取待校验升级安装包失败: ${t.message}")
        }
    }

    fun evaluateParkGate(rawGear: String, speedKmh: Double): String {
        val trimmed = rawGear.trim().uppercase(Locale.ROOT)
        val normGear = if (trimmed.isEmpty() || trimmed == "--" || trimmed == "UNKNOWN") "P" else trimmed
        val isNonPark = trimmed in setOf("D", "R", "N", "S", "M", "DRIVE", "REVERSE", "NEUTRAL") ||
            (trimmed.isNotEmpty() && trimmed != "P" && trimmed != "PARK" && trimmed != "--" && trimmed != "UNKNOWN")
        val speedUnsafe = !speedKmh.isFinite() || speedKmh < 0.0 || speedKmh > MAX_PARKED_SPEED_KMH

        if (isNonPark || speedUnsafe) {
            val dispSpeed = if (speedKmh.isFinite() && speedKmh >= 0.0) speedKmh else 0.0
            val speedStr = String.format(Locale.US, "%.1f", dispSpeed)
            val reason = when {
                isNonPark && speedUnsafe ->
                    "当前处于 $trimmed 挡且车速 $speedStr km/h，行车途中暂缓安装以防中断导航，挂入 P 挡停稳后自动解锁"
                isNonPark ->
                    "当前处于 $trimmed 挡未挂入驻车挡，行车途中暂缓安装以防中断导航，挂入 P 挡后自动解锁"
                else ->
                    "检测到车辆移动（车速 $speedStr km/h > 0.1 km/h），为保障行车安全已暂缓安装，停稳挂入 P 挡后自动解锁"
            }
            return JSONObject()
                .put("ok", true)
                .put("allowed", false)
                .put("state", "WaitingParkGear")
                .put("phase", "waiting_park_gear")
                .put("gear", if (trimmed.isEmpty()) "UNKNOWN" else trimmed)
                .put("speedKmh", dispSpeed)
                .put("reason", reason)
                .toString()
        }

        return JSONObject()
            .put("ok", true)
            .put("allowed", true)
            .put("state", "ReadyToInstall")
            .put("phase", "ready_to_install")
            .put("gear", if (normGear == "PARK") "P" else normGear)
            .put("speedKmh", speedKmh)
            .put("reason", "P 挡驻车静止安全校验通过，保留全部桌面配置与插件数据即可覆盖升级")
            .toString()
    }

    private data class ParsedAsset(
        val fileName: String,
        val size: Long,
        val sha256Lower: String,
        val urls: List<String>
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("fileName", fileName)
            .put("size", size)
            .put("sha256", sha256Lower)
            .put("urls", JSONArray(urls))
    }

    private fun parseAndValidateAsset(obj: JSONObject, label: String): Result<ParsedAsset> {
        val rawName = obj.optString("fileName", "")
        val trimName = rawName.trim()
        if (trimName.isEmpty() || trimName.length > 128 ||
            rawName.contains('\n') || rawName.contains('\r') ||
            trimName.contains('/') || trimName.contains('\\') || trimName.contains("..") ||
            !trimName.lowercase(Locale.ROOT).endsWith(".apk")
        ) {
            return Result.failure(IllegalArgumentException("升级清单 $label.fileName 非法，必须为纯 .apk 文件名"))
        }
        val size = obj.optLong("size", 0L)
        if (size <= 0L || size > MAX_OTA_PACKAGE_BYTES) {
            return Result.failure(IllegalArgumentException("升级清单 $label.size 超出合法范围 (1 B ~ 250 MB)"))
        }
        val sha = obj.optString("sha256", "").trim()
        if (decodeExactHex(sha, 32) == null) {
            return Result.failure(IllegalArgumentException("升级清单 $label.sha256 必须为 64 位十六进制摘要"))
        }
        val urlsArr = obj.optJSONArray("urls")
        if (urlsArr == null || urlsArr.length() == 0) {
            return Result.failure(IllegalArgumentException("升级清单 $label.urls 至少需包含 1 个 HTTPS 下载地址"))
        }
        val urls = ArrayList<String>(urlsArr.length())
        for (i in 0 until urlsArr.length()) {
            val u = urlsArr.optString(i, "").trim()
            if (!u.lowercase(Locale.ROOT).startsWith("https://") || u.contains('\n') || u.contains('\r')) {
                return Result.failure(IllegalArgumentException("升级清单 $label.urls 仅允许 HTTPS 加密地址: $u"))
            }
            urls.add(u)
        }
        return Result.success(ParsedAsset(rawName, size, sha.lowercase(Locale.ROOT), urls))
    }

    private fun validateSingleLineField(raw: String, fieldName: String): String? {
        if (raw.trim().isEmpty() || raw.trim().length > 128) {
            return "升级清单字段 $fieldName 不能为空或超过 128 字符"
        }
        if (raw.contains('\n') || raw.contains('\r')) {
            return "升级清单字段 $fieldName 严禁包含换行符"
        }
        return null
    }

    private fun verifyEd25519Signature(rawPub32: ByteArray, message: ByteArray, sig64: ByteArray): Boolean =
        runCatching {
            val x509Der = ByteArray(ED25519_X509_PREFIX.size + rawPub32.size)
            System.arraycopy(ED25519_X509_PREFIX, 0, x509Der, 0, ED25519_X509_PREFIX.size)
            System.arraycopy(rawPub32, 0, x509Der, ED25519_X509_PREFIX.size, rawPub32.size)
            val pubKey = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(x509Der))
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(pubKey)
            verifier.update(message)
            verifier.verify(sig64)
        }.getOrDefault(false)

    private fun isApkZipMagic(magic: ByteArray): Boolean =
        magic.size >= 4 &&
            magic[0] == 0x50.toByte() &&
            magic[1] == 0x4B.toByte() &&
            magic[2] == 0x03.toByte() &&
            magic[3] == 0x04.toByte()

    private fun decodeExactHex(hex: String, expectedBytes: Int): ByteArray? {
        if (hex.length != expectedBytes * 2) return null
        val out = ByteArray(expectedBytes)
        var i = 0
        while (i < hex.length) {
            val hi = Character.digit(hex[i], 16)
            val lo = Character.digit(hex[i + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i / 2] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        return out
    }

    private fun errorJson(code: String, msg: String): String =
        JSONObject()
            .put("ok", false)
            .put("error_code", code)
            .put("error", msg)
            .toString()
}
