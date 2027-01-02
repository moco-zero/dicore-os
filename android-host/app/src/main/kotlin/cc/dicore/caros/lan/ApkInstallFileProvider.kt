package cc.dicore.caros.lan

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale

/**
 * 手机局域网快传 `.apk` 安全安装只读 [ContentProvider]（纯 Android SDK 原生实现，零第三方库依赖）。
 *
 * 设计目标与安全边界：
 * 1. 彻底根治 Android 7.0+ / DiLink 4.0 (Android 10, `targetSdk=30`) 下 `Uri.fromFile` 触发
 *    `FileUriExposedException` 导致车机端点击「立即安装」崩溃失败的问题；
 * 2. `android:exported="false"` + `android:grantUriPermissions="true"`，仅通过单次 Intent 临时读授权暴露给系统安装器；
 * 3. [query] 与 [openFile] 均强制执行原始路径穿越特征拦截与 `canonicalPath` 受控下载目录白名单及 `.apk` 后缀三重校验，
 *    100% 阻断 `../` 越界读取宿主私有配置与密钥文件。
 */
class ApkInstallFileProvider : ContentProvider() {

    companion object {
        /** Android 安装包标准 MIME 类型。 */
        const val APK_MIME_TYPE = "application/vnd.android.package-archive"

        private val DEFAULT_PROJECTION = arrayOf(
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE
        )

        /** 返回当前应用包名对应的 FileProvider Authority。 */
        fun authorityFor(context: Context): String = "${context.packageName}.fileprovider"

        /**
         * 为已落盘至受控下载目录的 APK 文件构造 `content://<pkg>.fileprovider/apk/<fileName>` 安全安装 URI。
         */
        fun buildUriForApkFile(context: Context, apkFile: File): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(authorityFor(context))
                .appendPath("apk")
                .appendPath(apkFile.name)
                .build()

        /**
         * 解析车机端优先使用的 APK 落盘目录：
         * 1. 在真实 Android 文件系统下若 `/sdcard/Download` 存在且可写，优先使用 `/sdcard/Download/DiCore`（方便车主在文件管理中查找）；
         * 2. 否则回退至应用专属外置目录 `getExternalFilesDir("downloads")` 或内置 `filesDir/downloads`。
         * 所有候选目录均受本 Provider 白名单根严格纳管。
         */
        fun resolvePreferredApkDownloadDir(context: Context): File {
            if (File.separatorChar == '/') {
                val publicBase = File("/sdcard/Download")
                if (publicBase.isDirectory && publicBase.canWrite()) {
                    val pubDiCore = File(publicBase, "DiCore")
                    if ((pubDiCore.isDirectory || runCatching { pubDiCore.mkdirs() }.getOrDefault(false)) &&
                        pubDiCore.canWrite()
                    ) {
                        return pubDiCore
                    }
                }
            }
            val extDir = runCatching { context.getExternalFilesDir("downloads") }.getOrNull()
            if (extDir != null) {
                runCatching { extDir.mkdirs() }
                return extDir
            }
            val intDir = File(context.filesDir, "downloads")
            runCatching { intDir.mkdirs() }
            return intDir
        }

        /** 返回受控允许暴露给系统安装器的全部 APK 下载根目录列表。 */
        internal fun allowedApkDownloadRoots(context: Context): List<File> {
            val roots = ArrayList<File>(4)
            if (File.separatorChar == '/') {
                roots.add(File("/sdcard/Download/DiCore"))
            }
            runCatching { context.getExternalFilesDir("downloads") }.getOrNull()?.let { roots.add(it) }
            context.filesDir?.let {
                roots.add(File(it, "downloads"))
                roots.add(File(it, "ota"))
            }
            return roots
        }

        /**
         * 严格校验传入 URI 并解析对应受控下载目录内的真实 `.apk` 文件。
         * 若存在路径穿越、非法后缀或越出受控根目录则立即抛出 [SecurityException]。
         */
        internal fun resolveValidatedApkFile(context: Context, uri: Uri): File {
            val expectedAuthority = authorityFor(context)
            if (uri.authority != expectedAuthority) {
                throw SecurityException("非法 FileProvider authority: ${uri.authority}")
            }
            val rawEncodedPath = uri.encodedPath.orEmpty()
            val rawDecodedPath = uri.path.orEmpty()
            val lowEncoded = rawEncodedPath.lowercase(Locale.ROOT)
            if (rawDecodedPath.contains("..") ||
                rawDecodedPath.contains('\\') ||
                lowEncoded.contains("..") ||
                lowEncoded.contains("%2e") ||
                lowEncoded.contains("%2f") ||
                lowEncoded.contains("%5c")
            ) {
                throw SecurityException("拒绝包含路径穿越特征的 APK 安装 URI")
            }

            val segments = uri.pathSegments
            if (segments == null || segments.size != 2 || segments[0] != "apk") {
                throw SecurityException("非法 APK URI 路径结构，仅允许 /apk/<fileName>")
            }
            val fileName = segments[1]?.trim().orEmpty()
            if (fileName.isEmpty() ||
                fileName.contains('/') ||
                fileName.contains('\\') ||
                fileName.contains("..") ||
                !fileName.endsWith(".apk", ignoreCase = true)
            ) {
                throw SecurityException("仅允许访问受控目录内的 .apk 安装包文件")
            }

            for (root in allowedApkDownloadRoots(context)) {
                val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: continue
                val candidate = runCatching { File(canonicalRoot, fileName).canonicalFile }.getOrNull() ?: continue
                val rootPrefix = if (canonicalRoot.path.endsWith(File.separator)) {
                    canonicalRoot.path
                } else {
                    canonicalRoot.path + File.separator
                }
                if (candidate.parentFile != canonicalRoot || !candidate.path.startsWith(rootPrefix)) {
                    throw SecurityException("目标文件 canonicalPath 越出受控 APK 下载目录")
                }
                if (!candidate.name.endsWith(".apk", ignoreCase = true)) {
                    throw SecurityException("目标文件后缀非 .apk")
                }
                if (candidate.isFile) {
                    return candidate
                }
            }
            throw FileNotFoundException("未找到待安装的 APK 文件: $fileName")
        }
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val ctx = context ?: throw SecurityException("Provider Context 未初始化")
        val apkFile = resolveValidatedApkFile(ctx, uri)
        val requestedCols = projection ?: DEFAULT_PROJECTION
        val cols = ArrayList<String>(requestedCols.size)
        val values = ArrayList<Any?>(requestedCols.size)

        for (col in requestedCols) {
            when (col) {
                OpenableColumns.DISPLAY_NAME -> {
                    cols.add(OpenableColumns.DISPLAY_NAME)
                    values.add(apkFile.name)
                }
                OpenableColumns.SIZE -> {
                    cols.add(OpenableColumns.SIZE)
                    values.add(apkFile.length())
                }
                "mime_type" -> {
                    cols.add("mime_type")
                    values.add(APK_MIME_TYPE)
                }
            }
        }
        return MatrixCursor(cols.toTypedArray(), 1).apply {
            addRow(values.toTypedArray())
        }
    }

    override fun getType(uri: Uri): String {
        val ctx = context ?: throw SecurityException("Provider Context 未初始化")
        resolveValidatedApkFile(ctx, uri)
        return APK_MIME_TYPE
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            throw SecurityException("ApkInstallFileProvider 仅支持只读模式 (mode=r)")
        }
        val ctx = context ?: throw SecurityException("Provider Context 未初始化")
        val apkFile = resolveValidatedApkFile(ctx, uri)
        return ParcelFileDescriptor.open(apkFile, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        throw UnsupportedOperationException("只读 APK 安装源不支持 insert")
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        throw UnsupportedOperationException("只读 APK 安装源不支持 delete")
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int {
        throw UnsupportedOperationException("只读 APK 安装源不支持 update")
    }
}
