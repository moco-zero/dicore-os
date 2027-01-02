package cc.dicore.caros.bridge

import android.content.Context
import cc.dicore.caros.BuildConfig
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * APK `assets/builtin_plugins/` 14 个核心内置插件解包同步与远程 ZIP 插件有界流安全安装辅助器。
 */
object PluginAssetUnpacker {

    /** 内置插件版本解包完成标记文件名（存放于 `<filesDir>/plugins/.builtin_unpacked_vc`）。 */
    const val BUILTIN_UNPACKED_MARKER = ".builtin_unpacked_vc"

    /** 远程 ZIP 安装单文件最大解压字节上限（512 KB）。 */
    const val MAX_SINGLE_FILE_BYTES = 512 * 1024

    /** 远程 ZIP 安装整包累计最大解压字节上限（4 MB，根绝 ZIP 内存炸弹）。 */
    const val MAX_TOTAL_UNPACK_BYTES = 4 * 1024 * 1024

    /** 远程 ZIP 安装允许包含的最大文件条目数。 */
    const val MAX_ZIP_FILE_ENTRIES = 32

    private val VALID_PLUGIN_ID_REGEX = Regex("^[A-Za-z0-9_-][A-Za-z0-9._-]{0,63}$")

    private fun isValidFlatZipFileName(rawName: String): Boolean {
        val f = rawName.trim()
        if (f.isEmpty() || f.length > 120 || f == "." || f == "..") return false
        if (f.contains("..") || f.contains('/') || f.contains('\\') || f.contains('\u0000')) return false
        if (f.endsWith(".tmp", ignoreCase = true) || f.endsWith(".bak", ignoreCase = true)) return false
        return true
    }

    /** 全部 14 个原版核心内置插件标准目录名清单。 */
    val CORE_BUILTIN_IDS: List<String> = listOf(
        "core-ai-voice",
        "core-energy-trip",
        "core-music-card",
        "core-quick-seats",
        "core-settings-studio",
        "core-soc-card",
        "core-speed-rpm",
        "core-steering-keys",
        "core-time-weather",
        "core-top-bar",
        "core-trip-reports",
        "core-tyre-compass",
        "core-virtual-navbar",
        "core-wiper-linkage"
    )

    /**
     * 首次启动或 APK 升级时将 `assets/builtin_plugins/core-*` 解包至 `<filesDir>/plugins/`。
     *
     * 性能优化：当 `<filesDir>/plugins/.builtin_unpacked_vc` 记录的 `VERSION_CODE` 与当前包版本一致，
     * 且全部 14 个核心内置插件 `manifest.json` 均已就绪时，冷启动 `0ms` 直接短路返回，跳过主线程重复读取 APK Assets。
     */
    fun ensureAllBuiltinsExtracted(
        context: Context,
        currentVersionCode: Int = BuildConfig.VERSION_CODE
    ): Int {
        val filesDir = context.filesDir
        val pluginsRoot = filesDir?.let { File(it, "plugins") }
        val markerFile = pluginsRoot?.let { File(it, BUILTIN_UNPACKED_MARKER) }
        val expectedStamp = currentVersionCode.toString()

        if (pluginsRoot != null && markerFile != null) {
            val stampMatched = runCatching {
                markerFile.isFile && markerFile.readText(Charsets.UTF_8).trim() == expectedStamp
            }.getOrDefault(false)
            if (stampMatched && hasAllCorePluginManifests(pluginsRoot)) {
                return 0
            }
        }

        val assetMgr = context.assets
        val fromAssets = runCatching {
            assetMgr?.list("builtin_plugins")?.toList()
        }.getOrNull().orEmpty()
        val discovered = (CORE_BUILTIN_IDS + fromAssets).distinct()

        var unpacked = 0
        for (id in discovered) {
            if (id.isBlank() || id.startsWith(".")) continue
            val filesJson = readStockPluginFilesJson(context, id) ?: continue
            val res = RustCoreBridge.ensureBuiltinUnpacked(id, filesJson)
            if (res.contains("\"unpacked\":true")) {
                unpacked++
            }
        }

        if (pluginsRoot != null && markerFile != null && hasAllCorePluginManifests(pluginsRoot)) {
            runCatching {
                pluginsRoot.mkdirs()
                markerFile.writeText(expectedStamp, Charsets.UTF_8)
            }
        }
        return unpacked
    }

    private fun hasAllCorePluginManifests(pluginsRoot: File): Boolean =
        CORE_BUILTIN_IDS.all { id -> File(File(pluginsRoot, id), "manifest.json").isFile }

    /**
     * 读取指定内置插件在 APK `assets/builtin_plugins/<id>/` 下的出厂原始文件映射 JSON（用于解包与恢复出厂）。
     */
    fun readStockPluginFilesJson(context: Context, pluginId: String): String? {
        val safeId = pluginId.trim()
        if (safeId.isEmpty() || safeId.contains("..") || safeId.contains("/")) return null
        val assetMgr = context.assets
        val basePath = "builtin_plugins/$safeId"
        val listed = runCatching { assetMgr?.list(basePath)?.toList() }.getOrNull().orEmpty()
        val entries = (listOf("manifest.json", "plugin.js", "plugin.css") + listed).distinct()

        val fileMap = JSONObject()
        for (rawEntry in entries) {
            val entryName = rawEntry.substringAfterLast('/').substringAfterLast('\\').trim()
            if (entryName.isBlank() || entryName.contains("..")) continue
            val text = runCatching {
                assetMgr?.open("$basePath/$entryName")?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: readHostDevSourceAssetFallback(basePath, entryName)
                ?: continue
            fileMap.put(entryName, text.trimStart('\uFEFF'))
        }
        return if (fileMap.has("manifest.json")) fileMap.toString() else null
    }

    private fun readHostDevSourceAssetFallback(basePath: String, entryName: String): String? {
        val cwd = java.io.File(System.getProperty("user.dir") ?: ".")
        val roots = listOf(
            java.io.File(cwd, "src/main/assets"),
            java.io.File(cwd, "app/src/main/assets"),
            java.io.File(cwd, "android-host/app/src/main/assets"),
            java.io.File(cwd.parentFile ?: cwd, "app/src/main/assets")
        )
        for (root in roots) {
            val candidate = java.io.File(root, "$basePath/$entryName")
            if (candidate.isFile) {
                return runCatching { candidate.readText(Charsets.UTF_8) }.getOrNull()
            }
        }
        return null
    }

    /**
     * 从公网 HTTPS ZIP 地址下载并有界安全安装第三方插件（单文件上限 `512 KB`、整包累计上限 `4 MB`、
     * 内置防 DNS 重绑定与受控 HTTPS 重定向校验，安装后默认置 `enabled = false`）。
     */
    @JvmOverloads
    fun installZipFromUrl(
        urlStr: String,
        transport: SafePublicHttpsTransport = SafePublicHttpsTransport(),
        pluginsRoot: File? = null
    ): JSONObject {
        val trimmed = urlStr.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) {
            return JSONObject().put("ok", false).put("error", "插件 ZIP 安装仅允许安全的 https:// 地址")
        }
        val outcome = transport.executeWithStream(
            request = SafePublicHttpsTransport.SafeHttpRequest(
                url = trimmed,
                method = "GET",
                connectTimeoutMs = 15_000,
                readTimeoutMs = 30_000,
                maxRedirects = SafePublicHttpsTransport.DEFAULT_MAX_REDIRECTS,
                allowCrossOriginRedirect = true
            )
        ) { _, status, stream ->
            if (status !in 200..299 || stream == null) {
                JSONObject().put("ok", false).put("error", "ZIP 插件下载失败 (HTTP $status)")
            } else {
                installZipFromStream(stream, pluginsRoot)
            }
        }
        return when (outcome) {
            is SafePublicHttpsTransport.SafeStreamOutcome.Blocked ->
                JSONObject().put("ok", false).put("error", outcome.reason)
            is SafePublicHttpsTransport.SafeStreamOutcome.TransportError ->
                JSONObject().put("ok", false).put("error", outcome.message)
            is SafePublicHttpsTransport.SafeStreamOutcome.Success ->
                outcome.payload
        }
    }

    /**
     * 对输入 ZIP 字节流执行有界缓冲读取与原子安装校验：
     * 1. 单文件 `> 512 KB` 或累计 `> 4 MB` 立即抛错中止，根绝 `readBytes()` 内存炸弹；
     * 2. 先在内存完成 `manifest.json`、`id`、`entry`、`style` 与全部平坦文件名合法性校验（拒绝空名、`.`、`..`、`/`、`\`、`\u0000`、`.tmp`），
     *    并硬拦截覆盖已存在的同名插件目录；
     * 3. 先写入全部非 `manifest.json` 脚本资源，**最后一步原子写入 `manifest.json`**（任一步失败清理半成品目录），确保新装插件 `backupCount == 0` 零残缺快照。
     */
    @JvmOverloads
    internal fun installZipFromStream(rawStream: InputStream, pluginsRoot: File? = null): JSONObject {
        return try {
            val extractedFiles = linkedMapOf<String, String>()
            var totalUnpackedBytes = 0
            val chunkBuffer = ByteArray(8 * 1024)

            ZipInputStream(BufferedInputStream(rawStream)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val rawName = entry.name.orEmpty()
                    if (!entry.isDirectory) {
                        if (rawName.isEmpty() || rawName.startsWith('/') || rawName.contains("..") ||
                            rawName.contains('\\') || rawName.contains('\u0000')
                        ) {
                            throw IllegalArgumentException("ZIP 包含非法路径穿越或特殊字符条目: $rawName")
                        }
                        val segments = rawName.split('/')
                        if (segments.size > 2 || segments.any { it.isEmpty() || it == "." || it == ".." }) {
                            throw IllegalArgumentException("ZIP 仅允许单层平坦插件文件结构: $rawName")
                        }
                        val flatName = segments.last().trim()
                        if (!isValidFlatZipFileName(flatName)) {
                            throw IllegalArgumentException("ZIP 包含非法插件文件名: $flatName")
                        }
                        if (extractedFiles.containsKey(flatName)) {
                            throw IllegalArgumentException("ZIP 包含同名文件覆盖冲突: $flatName")
                        }
                        if (extractedFiles.size >= MAX_ZIP_FILE_ENTRIES) {
                            throw IllegalArgumentException("ZIP 包文件条目数超过安全上限 ($MAX_ZIP_FILE_ENTRIES)")
                        }
                        val baos = ByteArrayOutputStream()
                        var singleEntryBytes = 0
                        while (true) {
                            val readLen = zis.read(chunkBuffer)
                            if (readLen < 0) break
                            if (readLen == 0) continue
                            singleEntryBytes += readLen
                            totalUnpackedBytes += readLen
                            if (singleEntryBytes > MAX_SINGLE_FILE_BYTES) {
                                throw IllegalArgumentException("ZIP 单文件解压体积超过 512KB 安全上限: $flatName")
                            }
                            if (totalUnpackedBytes > MAX_TOTAL_UNPACK_BYTES) {
                                throw IllegalArgumentException("ZIP 整包累计解压体积超过 4MB 安全上限")
                            }
                            baos.write(chunkBuffer, 0, readLen)
                        }
                        extractedFiles[flatName] = baos.toString(Charsets.UTF_8.name())
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            val manifestRaw = extractedFiles["manifest.json"]
                ?: return JSONObject().put("ok", false).put("error", "ZIP 包缺少 manifest.json")
            val manifest = JSONObject(manifestRaw)
            val id = manifest.optString("id", "pkg_${System.currentTimeMillis()}").trim()
            if (id.isEmpty() || id.startsWith(".") || id.contains("..") || !VALID_PLUGIN_ID_REGEX.matches(id)) {
                return JSONObject().put("ok", false).put("error", "ZIP 插件 ID 格式非法: $id")
            }
            if (id == "__dashboard__" || id.startsWith("__")) {
                return JSONObject().put("ok", false).put("denied", true).put("error", "安全沙箱禁止第三方 ZIP 抢注系统保留主体标识: $id")
            }
            if (id in CORE_BUILTIN_IDS || id.startsWith("core-", ignoreCase = true)) {
                return JSONObject().put("ok", false).put("denied", true).put("error", "安全沙箱禁止第三方 ZIP 覆盖或抢注核心内置插件前缀: $id")
            }
            val entryJs = manifest.optString("entry", "plugin.js").trim()
            if (!isValidFlatZipFileName(entryJs) || !extractedFiles.containsKey(entryJs)) {
                return JSONObject().put("ok", false).put("error", "ZIP 包缺少合法入口脚本: $entryJs")
            }
            val styleCss = manifest.optString("style", "").trim()
            if (styleCss.isNotEmpty() && (!isValidFlatZipFileName(styleCss) || !extractedFiles.containsKey(styleCss))) {
                return JSONObject().put("ok", false).put("error", "ZIP 包声明的样式文件非法或缺失: $styleCss")
            }

            if (isPluginAlreadyInstalled(id, pluginsRoot)) {
                return JSONObject().put("ok", false).put("error", "插件 '$id' 已存在，禁止 ZIP 覆盖安装")
            }

            manifest.put("id", id)
            manifest.put("entry", entryJs)
            manifest.put("enabled", false)
            manifest.put("builtin", false)
            val sanitizedManifestText = manifest.toString(2)
            extractedFiles["manifest.json"] = sanitizedManifestText

            // 先写入全部非 manifest.json 脚本与样式资源，最后一步原子写入 manifest.json，
            // 确保全新安装插件不触发 PluginManager 的既有清单快照分支（backupCount == 0）且不暴露半成品目录。
            for ((fname, content) in extractedFiles) {
                if (fname == "manifest.json") continue
                val writeRes = JSONObject(RustCoreBridge.pluginWrite(id, fname, content))
                if (!writeRes.optBoolean("ok", false)) {
                    cleanupPartialInstall(id, pluginsRoot)
                    return writeRes
                }
            }
            val manifestWriteRes = JSONObject(RustCoreBridge.pluginWrite(id, "manifest.json", sanitizedManifestText))
            if (!manifestWriteRes.optBoolean("ok", false)) {
                cleanupPartialInstall(id, pluginsRoot)
                return manifestWriteRes
            }
            JSONObject().put("ok", true).put("id", id).put("manifest", manifest)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "ZIP 插件解析失败")
        }
    }

    private fun isPluginAlreadyInstalled(id: String, pluginsRoot: File?): Boolean {
        if (pluginsRoot != null && File(pluginsRoot, id).exists()) {
            return true
        }
        if (RustCoreBridge.pluginRead(id, "manifest.json").isNotEmpty()) {
            return true
        }
        return runCatching {
            val arr = org.json.JSONArray(RustCoreBridge.pluginsList())
            (0 until arr.length()).any { idx -> arr.optJSONObject(idx)?.optString("id") == id }
        }.getOrDefault(false)
    }

    private fun cleanupPartialInstall(id: String, pluginsRoot: File?) {
        if (pluginsRoot != null) {
            runCatching { File(pluginsRoot, id).deleteRecursively() }
        } else {
            runCatching { RustCoreBridge.pluginDelete(id) }
        }
    }
}
