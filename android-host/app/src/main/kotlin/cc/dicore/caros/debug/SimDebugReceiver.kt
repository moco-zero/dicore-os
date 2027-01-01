package cc.dicore.caros.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Process
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge

/**
 * ADB 仿真车况广播注入入口（供电脑端 1920x1080@280dpi 车机模拟器实时驱动桌面卡片与联动）。
 *
 * 严格遵循《DiCore 架构与测试总纲 v2.0》三.5 安全与兼容规范：
 * 1. 同时监听 `cc.dicore.caros.SIM_STATE` 与向后兼容的 `com.xiaodi.caros.SIM_STATE`；
 * 2. 仅接受 `UID 2000`（ADB Shell）或应用自身进程 UID 调用；当真车 `bydSdkAvailable == true` 时自动忽略；
 * 3. 支持 `--ez reset true`、`--es state '{"speed":68,"gear":"D","soc":82}'`、`--es key <field> --es value <val>`，
 *    经 JNI 更新 Rust `SimCar`（原子持久化 `files/sim_car.json`）并实时向前端 WebView 推送 `car.telemetry` 事件。
 */
class SimDebugReceiver(
    private val callingUidProvider: () -> Int = { Binder.getCallingUid() },
    private val isRealCarHardwareProvider: () -> Boolean = { MainActivity.isRealBydHardwareActive() }
) : BroadcastReceiver() {

    companion object {
        const val ACTION_DICORE_SIM_STATE = "cc.dicore.caros.SIM_STATE"
        const val ACTION_LEGACY_XIAODI_SIM_STATE = "com.xiaodi.caros.SIM_STATE"
        const val ADB_SHELL_UID = 2000
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        val ev = intent ?: return
        val act = ev.action ?: return
        if (act != ACTION_DICORE_SIM_STATE && act != ACTION_LEGACY_XIAODI_SIM_STATE) return

        // 1. UID 安全门禁：仅允许应用自身进程或 ADB Shell (UID 2000) 调用
        val callerUid = callingUidProvider()
        if (callerUid != Process.myUid() && callerUid != ADB_SHELL_UID) {
            return
        }

        // 2. 真车硬件保护：连接真实比亚迪 BYDAuto 总线时严禁仿真广播篡改实车显示
        if (isRealCarHardwareProvider()) {
            return
        }

        // 3. 确保微内核已挂载持久化路径（即使桌面尚未启动先收到广播也能正确落盘 sim_car.json）
        if (context != null && !MainActivity.hasActiveInstance()) {
            RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        }

        // 4. 按 reset -> state JSON 补丁 -> key/value 优先级更新 Rust SimCar
        val updatedTelemetryJson = when {
            extractFlag(ev, "reset") -> RustCoreBridge.simApplyCommand("reset", "", "")
            !ev.getStringExtra("state").isNullOrBlank() ->
                RustCoreBridge.simApplyCommand("patch", ev.getStringExtra("state").orEmpty(), "")
            !ev.getStringExtra("key").isNullOrBlank() ->
                RustCoreBridge.simApplyCommand(
                    "set",
                    ev.getStringExtra("key").orEmpty(),
                    ev.getStringExtra("value").orEmpty()
                )
            else -> RustCoreBridge.getBydTelemetry()
        }

        // 5. 立即向当前活跃桌面 WebView 实时推送 car.telemetry 与外设变更事件
        MainActivity.pushTelemetryToActiveWebView(updatedTelemetryJson)
    }

    private fun extractFlag(intent: Intent, key: String): Boolean {
        val extras = intent.extras ?: return false
        if (!extras.containsKey(key)) return false
        @Suppress("DEPRECATION")
        return when (val raw = extras.get(key)) {
            is Boolean -> raw
            is Number -> raw.toInt() != 0
            is String -> raw.trim().equals("true", ignoreCase = true) || raw.trim() == "1"
            else -> false
        }
    }
}
