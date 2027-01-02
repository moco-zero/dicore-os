package cc.dicore.caros.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject
import java.io.File

/**
 * 车机开机自启广播接收器：当用户在设置页勾选 `launcher.boot == true` 时自动唤醒 DiCore 桌面。
 *
 * 实车竞态防护（v0.2.4 P2-BOOT1）：
 * 1. 若无障碍服务 `CarAccessibilityService.onServiceConnected` 或系统 Launcher 已率先拉起 [MainActivity]（已完成真车
 *    `useMockSource = false` 初始化与 2860+ `FeatureId` 注入），立即短路返回；
 * 2. 严禁在广播接收器内调用 `initKernel(useMockSource = true)`，直接只读解析持久化 `kv_store.json` 中的 `launcher.boot`，
 *    将硬件反射探测与微内核初始化 100% 留给 `MainActivity.onCreate -> bydRawBridge.initialize()`。
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        /** 只读判定是否已开启开机自启（优先检查磁盘 `kv_store.json`，绝不触发 `initKernel` 重置微内核状态）。 */
        internal fun isBootAutoLaunchEnabled(ctx: Context): Boolean {
            val kvFile = runCatching { File(ctx.filesDir, "kv_store.json") }.getOrNull()
            if (kvFile != null && kvFile.isFile) {
                val diskFlag = runCatching {
                    JSONObject(kvFile.readText(Charsets.UTF_8)).optString("launcher.boot", "")
                }.getOrDefault("")
                if (diskFlag.isNotEmpty()) {
                    return diskFlag.equals("true", ignoreCase = true)
                }
            }
            return RustCoreBridge.getKv("launcher.boot", "false").equals("true", ignoreCase = true)
        }
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (MainActivity.hasActiveInstance()) return

        if (isBootAutoLaunchEnabled(ctx)) {
            runCatching {
                val launch = Intent(ctx, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                }
                ctx.startActivity(launch)
            }
        }
    }
}
