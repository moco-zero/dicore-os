package cc.dicore.caros.bridge

import android.content.Context
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * APK `assets/builtin_plugins/` 14 个核心内置插件解包同步与远程 ZIP 插件安装辅助器。
 */
object PluginAssetUnpacker {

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
     * 首次启动时将 APK `assets/builtin_plugins/core-*` 解包至 `<filesDir>/plugins/`（交由 Rust `PluginManager` 原子落盘，保留用户已有编辑）。
     */
    fun ensureAllBuiltinsExtracted(context: Context): Int {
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
        return unpacked
    }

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
     * 从 HTTPS ZIP 地址下载并安全安装第三方插件（强制扁平路径防穿越，安装后默认置 `enabled = false`）。
     */
    fun installZipFromUrl(urlStr: String): JSONObject {
        val trimmed = urlStr.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) {
            return JSONObject().put("ok", false).put("error", "插件 ZIP 安装仅允许安全的 https:// 地址")
        }
        val conn = (URL(trimmed).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            requestMethod = "GET"
        }
        return try {
            val extractedFiles = linkedMapOf<String, String>()
            ZipInputStream(BufferedInputStream(conn.inputStream)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val rawName = entry.name ?: ""
                    if (!entry.isDirectory && !rawName.contains("..")) {
                        val flatName = rawName.substringAfterLast('/')
                        if (flatName.isNotBlank() && extractedFiles.size < 32) {
                            val bytes = zis.readBytes()
                            if (bytes.size <= 512 * 1024) {
                                extractedFiles[flatName] = String(bytes, Charsets.UTF_8)
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            val manifestRaw = extractedFiles["manifest.json"]
                ?: return JSONObject().put("ok", false).put("error", "ZIP 包缺少 manifest.json")
            val manifest = JSONObject(manifestRaw)
            val id = manifest.optString("id", "pkg_${System.currentTimeMillis()}").trim()
            val entryJs = manifest.optString("entry", "plugin.js").trim()
            if (!extractedFiles.containsKey(entryJs)) {
                return JSONObject().put("ok", false).put("error", "ZIP 包缺少入口脚本: $entryJs")
            }
            manifest.put("id", id)
            manifest.put("enabled", false)
            manifest.put("builtin", false)
            extractedFiles["manifest.json"] = manifest.toString(2)
            for ((fname, content) in extractedFiles) {
                RustCoreBridge.pluginWrite(id, fname, content)
            }
            JSONObject().put("ok", true).put("id", id).put("manifest", manifest)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "ZIP 插件下载安装失败")
        } finally {
            conn.disconnect()
        }
    }
}
