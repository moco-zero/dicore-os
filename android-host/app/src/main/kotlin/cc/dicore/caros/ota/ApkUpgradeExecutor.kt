package cc.dicore.caros.ota

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import cc.dicore.caros.BuildConfig
import cc.dicore.caros.MainActivity
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.lan.ApkInstallFileProvider
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.service.BootFlagStore
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.jar.JarFile
import java.util.zip.ZipFile

/**
 * 公共 APK 升级与安装执行器（统一收口主动在线升级 OTA 与 `LanCompanionServer` 局域网快传双通道安装能力）。
 *
 * 安装前置安全门禁：
 * 1. 包名校验：OTA 模式下待装包名必须严格等于 `cc.dicore.caros`；
 * 2. 防降级校验：OTA 模式下 `archiveVersionCode > currentVersionCode`；
 * 3. **同源签名证书强核验**：升级 `cc.dicore.caros` 自身时，待装 APK 签名证书 `SHA-256` 必须与当前已安装宿主自身签名证书一致，
 *    不一致立即拦截并返回中文诊断；
 * 4. 免拦截防呆校验：非 `UID 2000` 模式下禁止下发包含 `android.intent.category.HOME` 的桌面包；
 * 5. 触发自升级安装前落盘 `3 分钟` 有效的一次性自唤醒标记（[BootFlagStore.markPendingOtaRelaunch]）；
 * 6. **轨道 B（`UID 2000`）**：OTA 路径严格执行 `pm install -r`（**严禁携带 `-d` 降级参数**），且严禁执行 `set-home-activity` 或 `add-role-holder` 静默锁死默认桌面。
 */
class ApkUpgradeExecutor(
    private val context: Context,
    private val emitter: HostEventEmitter
) {

    /** 待装离线 APK 包静态核验元数据快照。 */
    data class ArchiveApkMeta(
        val packageName: String,
        val versionCode: Long,
        val versionName: String,
        val certSha256Bytes: ByteArray?,
        val hasHomeCategory: Boolean
    )

    companion object {
        const val SELF_PACKAGE_NAME = "cc.dicore.caros"
        const val CERT_MISMATCH_ERROR =
            "安装包签名证书与当前已安装版本不一致，为保护现有权限与配置已拦截覆盖"
        const val OTA_STAGE_APK_PATH = "/data/local/tmp/dicore_ota_upgrade.apk"
        const val LAN_STAGE_APK_PATH = "/data/local/tmp/dicore_upload.apk"
        private const val HOME_CATEGORY_UTF8 = "android.intent.category.HOME"

        /** 直接扫描 APK 压缩包内 `AndroidManifest.xml` 是否包含 `android.intent.category.HOME`（兼容编译态 AXML UTF-8 / UTF-16LE）。 */
        internal fun detectHomeCategoryInApk(apkFile: File): Boolean = runCatching {
            ZipFile(apkFile).use { zf ->
                val entry = zf.getEntry("AndroidManifest.xml") ?: return@use false
                val raw = zf.getInputStream(entry).use { it.readBytes() }
                val utf8Needle = HOME_CATEGORY_UTF8.toByteArray(Charsets.UTF_8)
                val utf16Needle = HOME_CATEGORY_UTF8.toByteArray(Charsets.UTF_16LE)
                containsBytes(raw, utf8Needle) || containsBytes(raw, utf16Needle)
            }
        }.getOrDefault(false)

        private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
            if (needle.isEmpty() || haystack.size < needle.size) return false
            outer@ for (i in 0..(haystack.size - needle.size)) {
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) continue@outer
                }
                return true
            }
            return false
        }
    }

    private val lock = Any()
    private var pendingPermApk: File? = null
    private var pendingPermTargetVersionName: String? = null
    private var pendingPermIsSelfUpgrade: Boolean = false

    /** 可注入「允许安装未知应用」权限探针（供 L3 单元测试覆盖引导跳转与 `onHostResumed` 自动续装双分支）。 */
    internal var canRequestPackageInstallsChecker: (Context) -> Boolean = { ctx ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { ctx.packageManager?.canRequestPackageInstalls() != false }.getOrDefault(true)
        } else {
            true
        }
    }

    /** 仅供 L3 单元测试注入当前宿主版本号、当前宿主证书指纹与离线 APK 解析钩子。 */
    internal var currentVersionCodeProviderForTest: (() -> Long)? = null
    internal var selfCertSha256ProviderForTest: (() -> ByteArray?)? = null
    internal var archiveInspectorOverrideForTest: ((File) -> ArchiveApkMeta?)? = null

    fun hasPendingInstallAfterPerm(): Boolean = synchronized(lock) { pendingPermApk != null }

    fun clearPendingState() {
        synchronized(lock) {
            pendingPermApk = null
            pendingPermTargetVersionName = null
            pendingPermIsSelfUpgrade = false
        }
    }

    /**
     * 执行 OTA 升级安装前置四重包体与同源签名证书核验，返回核验通过的 [ArchiveApkMeta] 或中文拦截原因。
     */
    fun validateApkForInstall(
        apkFile: File,
        isOtaMode: Boolean,
        requireNoHomeCategory: Boolean
    ): Result<ArchiveApkMeta> {
        if (!apkFile.isFile) {
            return Result.failure(IllegalArgumentException("待安装的 APK 文件不存在"))
        }
        val meta = inspectArchiveApk(apkFile)
            ?: return Result.failure(IllegalArgumentException("无法解析安装包清单信息，APK 文件可能已损坏"))

        if (isOtaMode && meta.packageName != SELF_PACKAGE_NAME) {
            return Result.failure(
                IllegalArgumentException("升级包应用包名非法 (${meta.packageName})，必须为 $SELF_PACKAGE_NAME")
            )
        }

        val currentCode = currentVersionCodeProviderForTest?.invoke() ?: BuildConfig.VERSION_CODE.toLong()
        if (isOtaMode && meta.versionCode <= currentCode) {
            return Result.failure(
                IllegalArgumentException(
                    "安全防降级拦截：待装包版本号 (${meta.versionCode}) 未高于当前已安装版本 ($currentCode)"
                )
            )
        }

        if (meta.packageName == SELF_PACKAGE_NAME || isOtaMode) {
            val selfCert = resolveSelfSigningCertSha256()
            val archiveCert = meta.certSha256Bytes
            if (isOtaMode && (selfCert == null || archiveCert == null)) {
                return Result.failure(IllegalArgumentException("无法读取安装包或当前宿主签名证书，已安全中止覆盖"))
            }
            if (selfCert != null && archiveCert != null && !MessageDigest.isEqual(selfCert, archiveCert)) {
                return Result.failure(SecurityException(CERT_MISMATCH_ERROR))
            }
        }

        if (requireNoHomeCategory && meta.hasHomeCategory) {
            return Result.failure(
                IllegalArgumentException(
                    "当前未开启 UID 2000 特权通道，禁止下发含系统桌面类别 (CATEGORY_HOME) 的安装包以免触发车机拦截"
                )
            )
        }
        return Result.success(meta)
    }

    /**
     * 轨道 A（普通无特权模式）：通过 [ApkInstallFileProvider] 调起系统原生覆盖安装器（含未知来源授权引导与 `onHostResumed` 自动续装）。
     */
    fun launchSystemPackageInstaller(
        activityContext: Context,
        apkFile: File,
        isSelfUpgrade: Boolean = false,
        targetVersionName: String = ""
    ): Boolean {
        if (!canRequestPackageInstallsChecker(activityContext)) {
            synchronized(lock) {
                pendingPermApk = apkFile
                pendingPermIsSelfUpgrade = isSelfUpgrade
                pendingPermTargetVersionName = targetVersionName
            }
            emitter.showToast("请先开启「允许安装未知应用」权限，授权返回迪核后将自动继续安装")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    activityContext.startActivity(permIntent)
                }
            }
            return false
        }
        synchronized(lock) {
            if (pendingPermApk == apkFile) {
                pendingPermApk = null
                pendingPermTargetVersionName = null
                pendingPermIsSelfUpgrade = false
            }
        }
        if (isSelfUpgrade) {
            BootFlagStore.markPendingOtaRelaunch(context, targetVersionName)
        }
        return runCatching {
            val contentUri = ApkInstallFileProvider.buildUriForApkFile(context, apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, ApkInstallFileProvider.APK_MIME_TYPE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activityContext.startActivity(installIntent)
            true
        }.onFailure {
            emitter.showToast("安装包已保存至：${apkFile.absolutePath}，可在车机文件管理中点击安装")
        }.getOrDefault(false)
    }

    /** 宿主 `MainActivity.onResume` 回到前台时检查是否刚从「允许安装未知应用」授权页返回并自动续装。 */
    fun resumePendingSystemInstallIfPermitted(
        activityContext: Context? = MainActivity.getActiveActivity()
    ): Boolean {
        val (pendingApk, isSelf, targetVer) = synchronized(lock) {
            Triple(pendingPermApk, pendingPermIsSelfUpgrade, pendingPermTargetVersionName.orEmpty())
        }
        if (pendingApk == null) return false
        if (!pendingApk.isFile) {
            clearPendingState()
            return false
        }
        val targetCtx = activityContext ?: context
        if (!canRequestPackageInstallsChecker(targetCtx)) return false
        clearPendingState()
        return launchSystemPackageInstaller(
            activityContext = targetCtx,
            apkFile = pendingApk,
            isSelfUpgrade = isSelf,
            targetVersionName = targetVer
        )
    }

    /**
     * 轨道 B（`UID 2000` Shizuku / LocalADB 特权已就绪）：
     * - `isOtaMode == true`：严格执行 `pm install -r`（**绝不带 `-d` 降级标志**），中转至 `/data/local/tmp/dicore_ota_upgrade.apk`；
     * - `isOtaMode == false`（局域网快传助手）：兼容第三方应用与开发包中转至 `/data/local/tmp/dicore_upload.apk`；
     * - **两条路径均严禁执行 `set-home-activity` 或 `add-role-holder` 静默锁死系统默认桌面**。
     */
    fun installViaUid2000(
        apkFile: File,
        isOtaMode: Boolean,
        targetVersionName: String = "",
        resolvedPackageOverride: String? = null
    ): JSONObject {
        if (!apkFile.isFile) {
            return JSONObject().put("ok", false).put("error", "待安装的 APK 文件不存在")
        }
        val uid2000Ready = Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = true) ||
            ShizukuPrivilegeClient.isAuthorized()
        if (!uid2000Ready) {
            return JSONObject()
                .put("ok", false)
                .put("privileged", false)
                .put("error", "当前 Shizuku 或本机无线 ADB (UID 2000) 未就绪，请先授权特权通道")
        }

        var effectiveTargetVer = targetVersionName
        if (isOtaMode) {
            val validated = validateApkForInstall(
                apkFile = apkFile,
                isOtaMode = true,
                requireNoHomeCategory = false
            ).getOrElse { err ->
                return JSONObject()
                    .put("ok", false)
                    .put("privileged", true)
                    .put("error", err.message ?: "安装包前置安全校验未通过")
            }
            if (effectiveTargetVer.isBlank()) {
                effectiveTargetVer = validated.versionName
            }
        } else {
            val meta = inspectArchiveApk(apkFile)
            if (meta != null && (meta.packageName == SELF_PACKAGE_NAME || resolvedPackageOverride == SELF_PACKAGE_NAME)) {
                val selfCert = resolveSelfSigningCertSha256()
                if (selfCert != null && meta.certSha256Bytes != null &&
                    !MessageDigest.isEqual(selfCert, meta.certSha256Bytes)
                ) {
                    return JSONObject()
                        .put("ok", false)
                        .put("privileged", true)
                        .put("error", CERT_MISMATCH_ERROR)
                }
                if (effectiveTargetVer.isBlank()) {
                    effectiveTargetVer = meta.versionName
                }
            }
        }

        val shellReadableFile = prepareShellReadableApkSource(apkFile)
        val quotedSrc = quoteSingleForPosixSh(shellReadableFile.absolutePath)
        val archivePkg = resolvedPackageOverride
            ?: inspectArchiveApk(apkFile)?.packageName
        val selfPkg = context.packageName
        val isSelfUpgrade = isOtaMode ||
            archivePkg == selfPkg ||
            (archivePkg == null && apkFile.name.startsWith(SELF_PACKAGE_NAME, ignoreCase = true))

        val stagePath = if (isOtaMode) OTA_STAGE_APK_PATH else LAN_STAGE_APK_PATH
        // OTA 路径严禁带 -d 降级标志！
        val pmInstallFlags = if (isOtaMode) "-r" else "-r -d"

        if (isSelfUpgrade && PipDisplayHost.isSafeShellPackageName(selfPkg)) {
            BootFlagStore.markPendingOtaRelaunch(context, effectiveTargetVer)
            val selfUpgCmd = "STAGE='$stagePath'; " +
                "cp -f $quotedSrc \"\$STAGE\" && chmod 644 \"\$STAGE\" || exit \$?; " +
                "nohup sh -c 'sleep 0.4; pm install $pmInstallFlags \"$stagePath\" >/data/local/tmp/dicore_upg.log 2>&1; " +
                "rc=\$?; rm -f \"$stagePath\" >/dev/null 2>&1 || true; " +
                "if [ \"\$rc\" -eq 0 ]; then " +
                "am start -n $selfPkg/.MainActivity >/dev/null 2>&1 || true; " +
                "fi' >/dev/null 2>&1 & echo SELF_UPGRADE_DISPATCHED"

            val res = Uid2000PrivilegeEngine.execPrivilegedCommand(
                cmd = selfUpgCmd,
                timeoutMs = 25_000,
                allowAdbEnroll = false
            )
            if (shellReadableFile != apkFile) runCatching { shellReadableFile.delete() }
            if (!res.optBoolean("ok", false)) {
                return JSONObject()
                    .put("ok", false)
                    .put("privileged", true)
                    .put("selfUpgrade", true)
                    .put("channel", res.optString("channel", ""))
                    .put("error", res.optString("error", "中转 APK 至 /data/local/tmp 失败"))
            }
            clearPendingState()
            val ch = res.optString("channel", "UID 2000")
            val msg = if (isOtaMode) {
                "⚡ 已通过 $ch 启动零弹窗静默覆盖升级，完成后将自动唤醒回到迪核桌面"
            } else {
                "⚡ 已通过 $ch 启动免拦截覆盖安装（不静默锁死默认桌面），安装后按主页键可由系统原生选择主屏幕应用"
            }
            emitter.showToast(msg)
            return JSONObject()
                .put("ok", true)
                .put("privileged", true)
                .put("selfUpgrade", true)
                .put("channel", ch)
                .put("fileName", apkFile.name)
                .put("message", msg)
        }

        val installCmd = "STAGE='$stagePath'; " +
            "cp -f $quotedSrc \"\$STAGE\" && chmod 644 \"\$STAGE\" && pm install $pmInstallFlags \"\$STAGE\"; " +
            "rc=\$?; rm -f \"\$STAGE\" >/dev/null 2>&1 || true; exit \$rc"
        val res = Uid2000PrivilegeEngine.execPrivilegedCommand(
            cmd = installCmd,
            timeoutMs = 110_000,
            allowAdbEnroll = false
        )
        if (shellReadableFile != apkFile) runCatching { shellReadableFile.delete() }
        val rawOutput = res.optString("output", "").trim()
        val ok = res.optBoolean("ok", false) && !rawOutput.contains("Failure [", ignoreCase = true)
        val ch = res.optString("channel", "UID 2000")
        return if (ok) {
            clearPendingState()
            val msg = "⚡ 已通过 $ch 特权免拦截静默安装完成：${apkFile.name}"
            emitter.showToast(msg)
            JSONObject()
                .put("ok", true)
                .put("privileged", true)
                .put("selfUpgrade", false)
                .put("channel", ch)
                .put("fileName", apkFile.name)
                .put("output", rawOutput)
                .put("message", msg)
        } else {
            val err = res.optString("error", "").ifEmpty {
                rawOutput.lineSequence().lastOrNull { it.isNotBlank() } ?: "pm install 执行失败"
            }
            JSONObject()
                .put("ok", false)
                .put("privileged", true)
                .put("selfUpgrade", false)
                .put("channel", ch)
                .put("error", err)
                .put("output", rawOutput)
        }
    }

    /** 解析离线 `.apk` 的包名、版本号、签名证书 `SHA-256` 与是否包含 `CATEGORY_HOME`。 */
    @Suppress("DEPRECATION")
    internal fun inspectArchiveApk(apkFile: File): ArchiveApkMeta? {
        archiveInspectorOverrideForTest?.let { hook -> return hook(apkFile) }
        val pm = context.packageManager ?: return null
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val info = runCatching { pm.getPackageArchiveInfo(apkFile.absolutePath, flags) }.getOrNull()
            ?: runCatching { pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES) }.getOrNull()
            ?: runCatching { pm.getPackageArchiveInfo(apkFile.absolutePath, 0) }.getOrNull()
            ?: return null

        val pkgName = info.packageName?.trim().orEmpty()
        if (pkgName.isEmpty()) return null
        val verCode = extractVersionCode(info)
        val verName = info.versionName?.trim().orEmpty()
        val certSha = extractCertSha256FromPackageInfo(info) ?: extractV1JarCertSha256Fallback(apkFile)
        val hasHome = detectHomeCategoryInApk(apkFile)
        return ArchiveApkMeta(
            packageName = pkgName,
            versionCode = verCode,
            versionName = verName,
            certSha256Bytes = certSha,
            hasHomeCategory = hasHome
        )
    }

    @Suppress("DEPRECATION")
    internal fun resolveSelfSigningCertSha256(): ByteArray? {
        selfCertSha256ProviderForTest?.let { hook -> return hook() }
        val pm = context.packageManager ?: return null
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
                )
            }.getOrNull()
        } else {
            null
        } ?: runCatching {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        }.getOrNull() ?: return null
        return extractCertSha256FromPackageInfo(info)
    }

    @Suppress("DEPRECATION")
    private fun extractVersionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }

    @Suppress("DEPRECATION")
    private fun extractCertSha256FromPackageInfo(info: PackageInfo): ByteArray? {
        val signerBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val si = info.signingInfo
            val s = si?.apkContentsSigners?.firstOrNull()
                ?: si?.signingCertificateHistory?.firstOrNull()
                ?: info.signatures?.firstOrNull()
            s?.toByteArray()
        } else {
            info.signatures?.firstOrNull()?.toByteArray()
        } ?: return null
        if (signerBytes.isEmpty()) return null
        return MessageDigest.getInstance("SHA-256").digest(signerBytes)
    }

    private fun extractV1JarCertSha256Fallback(apkFile: File): ByteArray? = runCatching {
        JarFile(apkFile, true).use { jar ->
            val entry = jar.getJarEntry("AndroidManifest.xml") ?: return@use null
            jar.getInputStream(entry).use { input ->
                val buf = ByteArray(4096)
                while (input.read(buf) >= 0) { /* 读完触发 JAR V1 签名证书链填充 */ }
            }
            val cert = entry.certificates?.firstOrNull() ?: return@use null
            MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        }
    }.getOrNull()

    private fun prepareShellReadableApkSource(apkFile: File): File {
        runCatching { apkFile.setReadable(true, false) }
        val internalRoot = runCatching { context.filesDir?.canonicalPath }.getOrNull()
        val apkCanonical = runCatching { apkFile.canonicalPath }.getOrNull()
        if (internalRoot != null && apkCanonical != null && apkCanonical.startsWith(internalRoot)) {
            val extStageDir = runCatching {
                context.externalCacheDir ?: context.getExternalFilesDir("downloads")
            }.getOrNull()
            if (extStageDir != null && extStageDir.canonicalPath != apkFile.parentFile?.canonicalPath) {
                val staged = File(extStageDir, "dicore_uid2000_stage.apk")
                if (runCatching {
                        extStageDir.mkdirs()
                        apkFile.copyTo(staged, overwrite = true)
                        staged.setReadable(true, false)
                        true
                    }.getOrDefault(false)
                ) {
                    return staged
                }
            }
        }
        return apkFile
    }

    private fun quoteSingleForPosixSh(raw: String): String =
        "'" + raw.replace("'", "'\\''") + "'"
}
