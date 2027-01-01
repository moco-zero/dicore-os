package cc.dicore.caros.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge

/**
 * 车机开机自启广播接收器：当用户在设置页勾选 `launcher.boot == true` 时自动唤醒 DiCore 桌面。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return

        RustCoreBridge.initKernel(useMockSource = true, filesDir = ctx.filesDir.absolutePath)
        if (RustCoreBridge.getKv("launcher.boot", "false").equals("true", ignoreCase = true)) {
            runCatching {
                val launch = Intent(ctx, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(launch)
            }
        }
    }
}
